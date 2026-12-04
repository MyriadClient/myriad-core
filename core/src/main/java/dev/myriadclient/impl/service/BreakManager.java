package dev.myriadclient.impl.service;

import dev.myriadclient.api.Myriad;
import dev.myriadclient.api.event.Priority;
import dev.myriadclient.api.event.Subscribe;
import dev.myriadclient.api.event.events.PacketEvent;
import dev.myriadclient.api.event.events.TickEvent;
import dev.myriadclient.api.event.events.WorldEvent;
import dev.myriadclient.api.network.Packets;
import dev.myriadclient.api.player.Interactions;
import dev.myriadclient.api.player.Mining;
import dev.myriadclient.api.player.Reach;
import dev.myriadclient.api.service.AntiCheat;
import dev.myriadclient.api.service.Breaking;
import dev.myriadclient.api.service.PacketLimits;
import dev.myriadclient.api.util.Threads;
import dev.myriadclient.api.world.BlockInfo;
import dev.myriadclient.impl.MyriadImpl;
import dev.myriadclient.impl.network.ActionTiming;
import dev.myriadclient.impl.network.BlockAckTracker;
import dev.myriadclient.impl.util.Clock;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket.Action;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundPunchPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Breaks blocks with its own action packets, mirroring how the server times a break:
 *
 * <ul>
 *   <li>A start that would finish the block at once (the held tool's progress per tick is 1 or more) breaks it on the
 *   spot. Instant breaks are batched by tool, so a whole tick's worth needs one swap.</li>
 *   <li>Otherwise the server remembers when the break started and, on the finish packet, accepts it once
 *   {@code progress per tick * (ticks since start + 1)} reaches 0.7, using the tool held at that moment.</li>
 *   <li>Efficiency counts through an attribute that follows the item held at the server's last tick, so a tool swapped
 *   in for just the packet mines at its base speed. Breaks are timed with the Efficiency the server has had, and in
 *   packet modes the tool is held at the server for the last stretch, so its Efficiency counts by the finish.</li>
 *   <li>Grim (2b2t) is stricter: it expects vanilla's full time, {@code ceil(1 / progress per tick)} ticks from the
 *   start, judged by the tool held at the start (or a better one seen on later swings), and about 300 ms between
 *   finishing one block and starting the next. Early finishes and starts build up allowances of about a second; past
 *   them, the packet is refused and the block comes back. Its timing is followed here ({@link GrimBreakTiming}), so
 *   packet modes finish at 0.7 and start the next block at once while those allowances last, and otherwise wait;
 *   only {@link Mode#FAST} ignores them.</li>
 *   <li>A finish sent too early isn't wasted on the server: it keeps mining that block by itself until it reaches 1.
 *   Fast mode's double break uses that to start a second block while the first finishes server-side.</li>
 *   <li>The server keeps the start of the last block it was told to start until another start arrives, so a finish
 *   alone breaks whatever appears there again (rebreak), once enough time has passed for that block.</li>
 * </ul>
 *
 * Everything happens at the start of a tick, before the movement packet, where vanilla sends break packets; with
 * {@code rotate} the server has been told where you look in the tick before. Results come from the server's acknowledgements (see
 * {@link BlockAckTracker}).
 */
// size: the break state machine (queue, mining, double break, rebreak, Grim's timing) shares one set of state across its
// steps, and the rules it follows are written out above; tools, aiming and the job itself are their own classes.
public final class BreakManager implements Breaking {
	static final float PACKET_THRESHOLD = 0.7f;
	/**
	 * Ticks between finishing one block and starting another: vanilla's own gap (its 5-tick delay, then the next tick),
	 * which Grim checks for (about 300 ms).
	 */
	private static final int FINISH_GAP = 6;
	/** How long to wait for the server's word on a finished break, beyond when it's due. */
	private static final int GRACE_TICKS = 40;
	/** How often a finish the server ignored is sent again before waiting out the grace. */
	private static final int MAX_RESENDS = 3;
	/** Breaker ids for the crack overlay, apart from real entities (and the player's own mining). */
	private static final int CRACK_PRIMARY = Integer.MIN_VALUE + 17, CRACK_DELAYED = Integer.MIN_VALUE + 18;

	private final Minecraft mc = Minecraft.getInstance();
	private final List<BreakJob> jobs = new ArrayList<>();
	private BreakJob primary, delayed;
	private final BreakTools tools = new BreakTools(this);
	private final BreakAim aim = new BreakAim(this);

	/** What has handlers of its own besides this: subscribed with it. */
	public List<Object> parts() {
		return List.of(aim);
	}

	/** The breaks asked for, most urgent first, and the one being mined (for {@link BreakAim}). */
	List<BreakJob> jobs() {
		return jobs;
	}

	BreakJob primary() {
		return primary;
	}
	/** The server's remembered break: where it was last told to start, and when (client ticks). */
	private BlockPos rebreakPos;
	private int rebreakStart;
	private boolean rebreakReady;
	/** Grim's view of break timing, followed from every dig packet sent. */
	private final GrimBreakTiming grim = new GrimBreakTiming();
	/** The tick the last decoy went out: a finish waits for the next, and there's never more than one a tick. */
	private int decoyTick = Integer.MIN_VALUE;
	/** The tick the last start or finish went out, from anyone: a decoy sent to pay Grim's balance down never shares one. */
	private int digTick = Integer.MIN_VALUE;
	/**
	 * The block the server is finishing by itself, if any. It has room for one: while it's taken, an early finish is
	 * ignored, so double break waits for it to clear (the block there changes) before using it again.
	 */
	private BlockPos serverDelayedPos;
	private Block serverDelayedBlock;
	private long counter;
	private int tick, finishCooldown;
	/** The tick a swing last went out, from anyone (vanilla's for your click, a module's): one a tick is all Grim wants. */
	private int swungTick = -1;
	/**
	 * When the last finish went out, in wall-clock ms. Grim measures breaks and the pause between them in real time, so
	 * tick counts alone aren't enough: a client that falls behind runs several ticks back to back.
	 */
	private long lastStopMs;
	/**
	 * The on-ground flag of the last movement packet sent: what Grim credits a break with until it has handled the next
	 * one (it samples before applying the packet it samples on, so landing counts a packet late there).
	 */
	private boolean grimOnGround = true;
	/**
	 * Blocks the server sent back as they were, with when (network thread): a finish it refused (Grim cancels and
	 * resends the block), not one it's finishing by itself, which comes with no update.
	 */
	private final Map<BlockPos, PutBack> putBack = new ConcurrentHashMap<>();
	/** Where a packet of ours awaits the server's answer: the only updates worth keeping in {@link #putBack}. */
	private final Set<BlockPos> awaiting = ConcurrentHashMap.newKeySet();

	private record PutBack(BlockState state, long ms) {
	}

	// ---- API ----------------------------------------------------------------------------------------------------

	@Override
	public Check check(BlockPos pos, Options o) {
		if (mc.player == null || mc.level == null) return Check.UNAVAILABLE;
		BlockState state = mc.level.getBlockState(pos);
		if (nothingThere(state)) return Check.NOTHING_THERE;
		if (BlockInfo.isUnbreakable(state) || Mining.delta(state, pos, tools.slotFor(o, state, pos)) <= 0) return Check.UNBREAKABLE;
		if (!inRange(pos, o)) return Check.OUT_OF_RANGE;
		if (Myriad.placement().isPending(pos)) return Check.PENDING;
		return Check.OK;
	}

	@Override
	public Attempt breakBlock(Object owner, BlockPos pos, int priority, Options options) {
		Threads.assertRender();
		BreakJob existing = find(pos);
		if (existing != null) {
			if (priority > existing.priority) {
				existing.priority = priority;
				sort();
			}
			return existing.attempt;
		}
		Check check = check(pos, options);
		if (!check.ok()) return Attempt.refused(pos, check);
		BreakJob job = new BreakJob(owner, pos.immutable(), priority, options, mc.level.getBlockState(pos).getBlock(), counter++);
		jobs.add(job);
		sort();
		return job.attempt;
	}

	@Override
	public void cancel(Object owner) {
		for (BreakJob j : new ArrayList<>(jobs)) if (j.owner == owner) finish(j, false);
	}

	@Override
	public void cancel(BlockPos pos) {
		BreakJob j = find(pos);
		if (j != null) finish(j, false);
	}

	@Override
	public boolean isPending(BlockPos pos) {
		return find(pos) != null;
	}

	@Override
	public float progress(BlockPos pos) {
		BreakJob j = find(pos);
		if (j == null) return 0;
		return switch (j.phase) {
			case QUEUED -> 0;
			case MINING -> Math.min(1, j.progress);
			case DELAYED, AWAITING -> 1;
		};
	}

	@Override
	public boolean canRebreak(BlockPos pos) {
		return rebreakable(pos, false);
	}

	/**
	 * Whether a finish alone breaks {@code pos} again. The server measures from the start it remembers, with the block
	 * there now: it needs 70% of that block's time to have passed. Grim measures from the last finish (see
	 * {@link GrimBreakTiming}), unless {@code fast} (servers that don't check).
	 */
	private boolean rebreakable(BlockPos pos, boolean fast) {
		if (!rebreakReady || !pos.equals(rebreakPos) || mc.player == null || mc.level == null) return false;
		BlockState state = mc.level.getBlockState(pos);
		if (nothingThere(state)) return false;
		float rate = tools.rate(state, pos, tools.slotFor(Options.PACKET, state, pos));
		if (rate <= 0 || rate * ((tick - rebreakStart) * tpsFactor() + 1) < PACKET_THRESHOLD) return false;
		return fast || grim.finishOk(Clock.millis());
	}

	// ---- ticking ------------------------------------------------------------------------------------------------

	/**
	 * Breaks at the start of the tick, before this tick's movement: the server already has the rotation sent last tick,
	 * and it's where vanilla sends break packets (Grim flags them after a movement packet).
	 */
	@Subscribe(priority = RotationManager.ACT_PRIORITY - 20)
	private void onBreakTime(TickEvent.Pre e) {
		step();
	}

	@Subscribe
	private void onTickEnd(TickEvent.Post e) {
		tick++;
		if (finishCooldown > 0) finishCooldown--;
	}

	@Subscribe
	private void onLeave(WorldEvent.Leave e) {
		for (BreakJob j : new ArrayList<>(jobs)) j.result.complete(false);
		jobs.clear();
		primary = delayed = null;
		rebreakReady = false;
		rebreakPos = serverDelayedPos = null;
		grim.reset();
		grimOnGround = true;
		putBack.clear();
		awaiting.clear();
		tools.clear();
	}

	/**
	 * Follows Grim's timing from every dig packet that goes out, ours or anyone's (vanilla mining included): starts and
	 * finishes, and the samples it takes on movement and punch (swing) packets. Lowest priority: what's really sent.
	 */
	@Subscribe(priority = Priority.LOWEST, packets = {ServerboundPlayerActionPacket.class, ServerboundMovePlayerPacket.class, ServerboundPunchPacket.class})
	private void onSend(PacketEvent.Send e) {
		if (e.isCancelled() || mc.player == null || mc.level == null) return;
		long now = Clock.millis();
		switch (e.packet()) {
			case ServerboundPlayerActionPacket p when p.getAction() == Action.START_DESTROY_BLOCK -> {
				grim.started(p.getPos(), grimDamage(p.getPos()), now);
				digTick = tick;
			}
			case ServerboundPlayerActionPacket p when p.getAction() == Action.STOP_DESTROY_BLOCK -> {
				grim.finished(now);
				digTick = tick;
			}
			case ServerboundMovePlayerPacket m -> {
				sampleGrim();
				grimOnGround = m.isOnGround();
			}
			case ServerboundPunchPacket s -> {
				swungTick = tick;
				sampleGrim();
			}
			default -> {
			}
		}
	}

	private void sampleGrim() {
		BlockPos target = grim.target();
		if (target != null) grim.sampled(grimDamage(target));
	}

	/**
	 * The progress per tick Grim credits for {@code pos} now: with what the server holds, at the Efficiency it has had,
	 * on the ground or not as the last movement packet said (mining off the ground is 5 times slower).
	 */
	private double grimDamage(BlockPos pos) {
		BlockState state = mc.level.getBlockState(pos);
		if (state.isAir()) return Double.POSITIVE_INFINITY;
		double rate = tools.rate(state, pos, Myriad.inventory().serverSlot());
		if (mc.player.onGround() != grimOnGround) rate = grimOnGround ? rate * 5 : rate / 5;
		return rate;
	}

	@Subscribe(packets = ClientboundBlockUpdatePacket.class)
	private void onBlockUpdate(PacketEvent.Receive e) {
		ClientboundBlockUpdatePacket p = (ClientboundBlockUpdatePacket) e.packet();
		if (p.getBlockState().isAir() || !awaiting.contains(p.getPos())) return;
		putBack.put(p.getPos(), new PutBack(p.getBlockState(), Clock.millis()));
	}

	/** Whether the server sent {@code j}'s block back since its last packet went out: refused. */
	private boolean refused(BreakJob j) {
		PutBack b = putBack.remove(j.pos);
		return b != null && b.ms >= j.sentMs && b.state.is(j.block);
	}

	private void step() {
		if (mc.player == null || mc.level == null || mc.gameMode == null) return;
		tools.sampleEfficiency();
		if (jobs.isEmpty() && !tools.holding()) return;
		// Another module's swap still to go back is its own business: only ours go back early.
		boolean othersPending = MyriadImpl.get().inventoryManager() instanceof InventoryManager inv && inv.restorePending();
		tools.startStep();
		if (serverDelayedPos != null && !mc.level.getBlockState(serverDelayedPos).is(serverDelayedBlock)) serverDelayedPos = null;
		validate();
		// This tick's actions are held for the next (an aimed placement went out): a start sent now would only reach the
		// server a tick after it was counted from, and the finish would come that much early by Grim's clock (FastBreak).
		if (ActionTiming.get().isLate()) return;
		// Eating or drinking: nothing starts or finishes till it's over, so a bite isn't cut short (vanilla can't break
		// with its hands busy either). A block being mined keeps the server's clock going and finishes after. Other uses
		// (a shield up, a bow drawn) don't hold breaking.
		if (Interactions.isEating()) return;
		tools.fetch(jobs, primary);
		rebreak();
		instants();
		mine();
		tools.updateHold(primary, delayed, jobs, tick);
		if (tools.swappedThisStep() && !othersPending && MyriadImpl.get().inventoryManager() instanceof InventoryManager inv) inv.restoreNow();
	}

	/** Drops finished and impossible jobs, and completes the ones the server has dealt with. */
	private void validate() {
		for (BreakJob j : new ArrayList<>(jobs)) {
			if (j.result.isDone()) {
				finish(j, j.result.getNow(false));
				continue;
			}
			BlockState state = mc.level.getBlockState(j.pos);
			boolean gone = !state.is(j.block);
			switch (j.phase) {
				case QUEUED, MINING -> {
					if (gone) finish(j, true);
					else if (!inRange(j.pos, j.options)) finish(j, false);
				}
				case DELAYED -> {
					if (gone) finish(j, true);
					else if (tick > j.deadline) finish(j, false);
				}
				case AWAITING -> {
					if (!j.acked) continue;
					if (gone) finish(j, true);
					else if (tick > j.deadline) finish(j, false);
					else if (j.fast() && j.resends < MAX_RESENDS && j.pos.equals(rebreakPos) && rebreakReady && !j.pos.equals(serverDelayedPos) && tick - j.lastSent >= 2 && budget(1) && grimLets(j)) {
						// The finish arrived early while the server was already finishing another block by itself, so
						// it was ignored; the server still remembers this start, so finishing again soon works. Only
						// a few times: past them it was refused, not ignored, and the job waits out its grace.
						j.lastSent = tick;
						j.resends++;
						aim.aim(j);
						tools.withTool(tools.slotFor(j.options, state, j.pos), () -> Packets.sendSequenced(j.pos,
							seq -> new ServerboundPlayerActionPacket(Action.STOP_DESTROY_BLOCK, j.pos, j.face, seq)));
						swing(j);
					}
				}
			}
		}
	}

	/** Packet mode: a block back where the server's remembered break was is broken instantly. */
	private void rebreak() {
		if (!rebreakReady) return;
		BreakJob j = find(rebreakPos);
		if (j == null || j.phase != BreakJob.Phase.QUEUED || !j.packet() || !aim.canAct(j) || !budget(1)) return;
		// Its tool still on its way from the inventory: a finish breaks with whatever's held (an ender chest to obsidian).
		if (tools.toolComing() == j) return;
		// Fast Grim: past Grim's allowance, a decoy first and the finish next tick.
		if (!rebreakable(j.pos, j.options.mode() == Mode.FAST) && !(j.grim() && rebreakable(j.pos, true) && grimLets(j))) return;
		BlockState state = mc.level.getBlockState(j.pos);
		tools.withTool(tools.slotFor(j.options, state, j.pos), () -> finishWith(j, Action.STOP_DESTROY_BLOCK, true, false));
	}

	/** Breaks everything waiting that the right tool breaks in one hit, grouped by tool to save swaps. */
	private void instants() {
		List<BreakJob> instant = new ArrayList<>();
		List<Integer> slots = new ArrayList<>();
		boolean vanillaUsed = false;
		// Grim judges each start against the last finish, so a burst right after one adds up: only as many as its
		// allowance covers go now, the rest a moment later.
		int grimStarts = grim.startsAllowed(Clock.millis(), jobs.size());
		for (BreakJob j : jobs) {
			if (j.phase != BreakJob.Phase.QUEUED) continue;
			BlockState state = mc.level.getBlockState(j.pos);
			int slot = tools.slotFor(j.options, state, j.pos);
			if (tools.rate(state, j.pos, slot) < 1) continue;
			// Vanilla can't break more than one block a tick.
			if (!j.packet() && vanillaUsed) continue;
			// Starting anything straight after a finish is too fast for vanilla, and for Grim.
			if (!startAllowed(j)) continue;
			if (j.grimTimed() && grimStarts <= 0) continue;
			// Any start restarts the server's clock for the block being mined, so only more urgent blocks cut in.
			if (primary != null && primary.phase == BreakJob.Phase.MINING && j.priority <= primary.priority) continue;
			if (!aim.canAct(j) || !budget(instant.size() + 1)) continue;
			if (!j.packet()) vanillaUsed = true;
			if (j.grimTimed()) grimStarts--;
			instant.add(j);
			slots.add(slot);
		}
		while (!instant.isEmpty()) {
			int slot = slots.getFirst();
			List<BreakJob> group = new ArrayList<>();
			for (int i = instant.size() - 1; i >= 0; i--) {
				if (slots.get(i) != slot) continue;
				group.addFirst(instant.remove(i));
				slots.remove(i);
			}
			tools.withTool(slot, () -> {
				for (BreakJob j : group) finishWith(j, Action.START_DESTROY_BLOCK, true, false);
			});
			// An instant start also resets when the server thinks the current break started: start counting again.
			rebreakReady = false;
			rebreakStart = tick;
			if (primary != null && primary.phase == BreakJob.Phase.MINING) {
				primary.started = tick;
				primary.startedMs = Clock.millis();
				primary.progress = 0;
			}
		}
	}

	/** The block being mined: progress, finishing, double break, and starting the next one. */
	private void mine() {
		if (primary != null && primary.phase == BreakJob.Phase.MINING) {
			BreakJob p = primary;
			BlockState state = mc.level.getBlockState(p.pos);
			int slot = tools.slotFor(p.options, state, p.pos);
			// What the server credits the tool with at the finish: Efficiency only once it has held it a while.
			float rate = tools.rate(state, p.pos, slot);
			boolean done, answerDue = true;
			if (p.packet()) {
				// The server takes a finish once 70% of the time has passed (ticks it has run since the start). Plain
				// fast mode stops there; the others also wait for Grim's timing to allow it (finishing early only
				// while its allowance lasts), and Fast Grim spends a decoy start when it doesn't.
				float elapsed = (tick - p.started) * tpsFactor();
				p.progress = rate * (elapsed + 1) / PACKET_THRESHOLD;
				// One the server may have broken at the start waits for its answer (a round trip at most): if it's gone, no
				// finish is sent at all (it would be a break of air, Grim's AirLiquidBreak, and a packet for nothing).
				answerDue = !p.maybeBrokenAtStart || p.startAnswered || Clock.millis() - p.startedMs > BreakTools.efficiencyWindowMs();
				done = answerDue && rate * (elapsed + 1) >= PACKET_THRESHOLD && (p.options.mode() == Mode.FAST || budget(1) && grimLets(p));
			} else {
				p.progress += rate;
				done = p.progress >= 1;
			}
			mc.level.destroyBlockProgress(CRACK_PRIMARY, p.pos, Math.min(9, (int) (p.progress * 10)));
			// Holding the attack button swings every tick; packet mining only swings to start and finish.
			if (p.options.swing() && !p.packet()) Interactions.swing(InteractionHand.MAIN_HAND);
			if (done && budget(1) && aim.canAct(p)) {
				tools.withTool(slot, () -> finishWith(p, Action.STOP_DESTROY_BLOCK, true, p.packet()));
				if (p.packet()) rebreakReady = true;
			} else if (!done && answerDue && p.fast() && p.options.doubleBreak() && serverDelayedPos == null) {
				BreakJob next = nextToStart(true);
				// Grim: the early finish has to pass its timing (a decoy first if not), and the next start, straight
				// after it, its start-too-soon allowance.
				if (next != null && p.grim() && (!grim.startOkRightAfterFinish() || !grimLets(p))) next = null;
				if (next != null && budget(2)) {
					// Finish early: the server keeps mining this one by itself, and the next one starts now.
					primary = null;
					mc.level.destroyBlockProgress(CRACK_PRIMARY, p.pos, -1);
					becomeDelayed(p, rate);
					boolean show = grimTakesAway(p);
					Packets.sendSequenced(p.pos, seq -> {
						if (show) mc.gameMode.destroyBlock(p.pos);
						return new ServerboundPlayerActionPacket(Action.STOP_DESTROY_BLOCK, p.pos, p.face, seq);
					});
					swing(p);
				}
			}
			if (primary == p && p.grim() && !done) decoyAhead(p, rate);
		}
		if (delayed != null) {
			int stage = (int) Math.min(9, 10f * (tick - delayed.started) / Math.max(1, delayed.due - delayed.started));
			mc.level.destroyBlockProgress(CRACK_DELAYED, delayed.pos, stage);
		}
		if (primary == null && !mc.gameMode.isDestroying()) {
			BreakJob next = nextToStart(false);
			if (next != null && startAllowed(next) && budget(1)) start(next);
		}
	}

	/**
	 * Whether {@code j} may start now, after the last finish: vanilla mode waits vanilla's own gap, Grim-timed modes as
	 * long as Grim's start-too-soon allowance lasts, and plain fast mode doesn't wait.
	 */
	private boolean startAllowed(BreakJob j) {
		if (j.keepsGap()) return gapOver();
		return !j.grimTimed() || grim.startOk(Clock.millis());
	}

	/**
	 * Whether a finish for {@code j} may go out now as far as Grim's timing goes (always, outside Grim-timed modes).
	 * Past its allowance, Fast Grim sends a decoy start, when one may go, so the finish passes next tick; packet mode
	 * waits for the allowance to come back. Nothing finishes in the tick a decoy went out (one break packet a tick, as
	 * Grim's MultiBreak expects).
	 */
	private boolean grimLets(BreakJob j) {
		if (!j.grimTimed()) return true;
		if (decoyTick == tick) return false;
		long now = Clock.millis();
		if (grim.finishOk(now)) return true;
		if (j.grim() && grim.startOk(now) && budget(1)) decoyStart(j);
		return false;
	}

	/**
	 * Fast Grim: a decoy start while {@code p} mines, in a tick with no other break packet, where one pays. Once 275 ms
	 * have passed since the last finish, while another block waits, it takes 10% off Grim's start-too-soon balance, so
	 * that block (and double break) can start straight after this one finishes. A tick before a finish that would need
	 * one, it lets the finish go on time instead of a tick late. Either way Grim times air from then on, so the finish
	 * passes.
	 */
	private void decoyAhead(BreakJob p, float rate) {
		if (decoyTick == tick || digTick == tick || !budget(3)) return;
		long now = Clock.millis();
		boolean payDown = grim.drainWorth(now) && othersWaiting(p);
		float nextElapsed = (tick + 1 - p.started) * tpsFactor();
		boolean finishNext = rate * (nextElapsed + 1) >= PACKET_THRESHOLD && !grim.finishOk(now + 50) && grim.startOk(now);
		if (payDown || finishNext) decoyStart(p);
	}

	private boolean othersWaiting(BreakJob p) {
		for (BreakJob j : jobs) if (j != p && j.phase == BreakJob.Phase.QUEUED) return true;
		return false;
	}

	/** The first waiting block that takes more than one hit and can be started now; double break wants packet mode. */
	private BreakJob nextToStart(boolean forDoubleBreak) {
		for (BreakJob j : jobs) {
			if (j.phase != BreakJob.Phase.QUEUED) continue;
			if (forDoubleBreak && (!j.fast() || !j.options.doubleBreak())) continue;
			BlockState state = mc.level.getBlockState(j.pos);
			float rate = tools.rate(state, j.pos, tools.slotFor(j.options, state, j.pos));
			if (rate >= 1 || rate <= 0) continue;
			if (j != tools.toolComing() && aim.canAct(j)) return j;
		}
		return null;
	}

	private void start(BreakJob j) {
		aim.aim(j);
		BlockState state = mc.level.getBlockState(j.pos);
		int slot = tools.slotFor(j.options, state, j.pos);
		// Start with the tool in hand: Grim times the break from what you hold as it starts (and the best it sees after).
		j.sentMs = Clock.millis();
		putBack.remove(j.pos);
		awaiting.add(j.pos);
		tools.withTool(slot, () -> {
			Packets.sendSequenced(j.pos, seq -> new ServerboundPlayerActionPacket(Action.START_DESTROY_BLOCK, j.pos, j.face, seq))
				.thenAccept(answered -> {
					j.startAnswered = true;
					// Refused (Grim cancels it and sends the block back): the server has no start here, so a finish alone
					// would be ignored however long it waited. Forget it; asked again, it starts afresh.
					if (j.phase != BreakJob.Phase.MINING || j.result.isDone() || !refused(j)) return;
					forgetStart(j.pos);
					finish(j, false);
				});
			swing(j);
		});
		j.phase = BreakJob.Phase.MINING;
		j.started = tick;
		j.startedMs = Clock.millis();
		j.progress = 0;
		j.startAnswered = false;
		// Paper mines with the tool's own Efficiency (an instant break for it), where Grim credits it a round trip late.
		j.maybeBrokenAtStart = slot >= 0 && Mining.delta(state, j.pos, slot) >= 1 && tools.rate(state, j.pos, slot) < 1;
		primary = j;
		rebreakPos = j.pos;
		rebreakStart = tick;
		rebreakReady = false;
	}

	/**
	 * A start for the spot just over the build limit above {@code j}'s block: the server ignores any break above the
	 * limit ("too high"), while Grim (on servers with ViaVersion) times air from then on, which breaks at once, so the
	 * next finish passes whatever block it's for. Face down, the face you'd see from under it. One a tick at most.
	 */
	private void decoyStart(BreakJob j) {
		BlockPos decoy = new BlockPos(j.pos.getX(), mc.level.getMaxY() + 1, j.pos.getZ());
		decoyTick = tick;
		Packets.sendSequenced(seq -> new ServerboundPlayerActionPacket(Action.START_DESTROY_BLOCK, decoy, Direction.DOWN, seq));
		swing(j);
	}

	/** {@code j} was finished early: the server now finishes it by itself once its progress reaches 1. */
	private void becomeDelayed(BreakJob j, float rate) {
		j.due = j.started + (int) Math.ceil(serverTicksToReach(rate, 1f) / tpsFactor());
		j.deadline = j.due + GRACE_TICKS;
		j.phase = BreakJob.Phase.DELAYED;
		delayed = j;
		serverDelayedPos = j.pos;
		serverDelayedBlock = j.block;
	}

	/**
	 * Sends the packet that should break {@code j}, predicting the break client-side if {@code predict}, and settles
	 * the job from the server's acknowledgement. With {@code finishLater}, a refusal may still turn into a break the
	 * server finishes by itself, so the job waits for that a while.
	 */
	private void finishWith(BreakJob j, Action action, boolean predict, boolean finishLater) {
		aim.aim(j);
		if (j == primary) {
			primary = null;
			mc.level.destroyBlockProgress(CRACK_PRIMARY, j.pos, -1);
		}
		j.phase = BreakJob.Phase.AWAITING;
		j.finishLater = finishLater;
		j.deadline = Integer.MAX_VALUE;
		j.lastSent = tick;
		j.sentMs = Clock.millis();
		putBack.remove(j.pos);
		awaiting.add(j.pos);
		if (action == Action.STOP_DESTROY_BLOCK) {
			lastStopMs = Clock.millis();
			if (j.keepsGap()) finishCooldown = FINISH_GAP;
		}
		// Waiting for the server: the block stays on screen until its update says it's gone. Not one you stand on or
		// against where Grim times breaks: it takes the block away the moment the packet arrives, as a vanilla client does.
		boolean show = predict && (!(j.packet() && j.options.waitForServer()) || grimTakesAway(j));
		CompletableFuture<BlockState> ack = Packets.sendSequenced(j.pos, seq -> {
			if (show) mc.gameMode.destroyBlock(j.pos);
			return new ServerboundPlayerActionPacket(action, j.pos, j.face, seq);
		});
		swing(j);
		ack.whenComplete((state, t) -> {
			if (j.result.isDone()) return;
			if (t != null) {
				finish(j, false);
			} else if (!state.is(j.block)) {
				finish(j, true);
			} else if (refused(j)) {
				// Refused (Grim's timing): the server still has the start, so asked again it's finished once that allows.
				finish(j, false);
			} else if (finishLater && serverDelayedPos == null && delayed == null) {
				// Finished a little early (the server lagged): it keeps mining this one by itself.
				BlockState now = mc.level.getBlockState(j.pos);
				becomeDelayed(j, tools.rate(now, j.pos, tools.slotFor(j.options, now, j.pos)));
			} else if (finishLater) {
				// Early while the server was already finishing another: ignored, so it's finished again shortly.
				j.acked = true;
				j.deadline = tick + GRACE_TICKS;
			} else {
				// Not broken and nothing sent back: a finish alone the server ignored, so it has no start here (its
				// start was refused, or it was told to start another since). The next try starts afresh.
				if (action == Action.STOP_DESTROY_BLOCK) forgetStart(j.pos);
				finish(j, false);
			}
		});
	}

	/** The server isn't remembering a start at {@code pos} after all: no rebreak there. */
	private void forgetStart(BlockPos pos) {
		if (!pos.equals(rebreakPos)) return;
		rebreakPos = null;
		rebreakReady = false;
	}

	private void finish(BreakJob j, boolean broken) {
		if (j == primary) {
			if (j.phase == BreakJob.Phase.MINING && mc.getConnection() != null) {
				// Face DOWN, as vanilla always sends it (Grim's PositionBreakB flags any other).
				mc.getConnection().send(new ServerboundPlayerActionPacket(Action.ABORT_DESTROY_BLOCK, j.pos, Direction.DOWN));
			}
			if (mc.level != null) mc.level.destroyBlockProgress(CRACK_PRIMARY, j.pos, -1);
			primary = null;
		}
		if (j == delayed) {
			if (mc.level != null) mc.level.destroyBlockProgress(CRACK_DELAYED, j.pos, -1);
			delayed = null;
		}
		jobs.remove(j);
		if (find(j.pos) == null) {
			awaiting.remove(j.pos);
			putBack.remove(j.pos);
		}
		j.result.complete(broken);
	}

	// ---- helpers ------------------------------------------------------------------------------------------------

	/**
	 * Server ticks from the start until {@code progress per tick * (ticks + 1)} reaches {@code threshold}: how the
	 * server measures a break.
	 */
	static int serverTicksToReach(float ratePerTick, float threshold) {
		if (ratePerTick <= 0) return Integer.MAX_VALUE;
		return Math.max(0, (int) Math.ceil(threshold / ratePerTick - 1e-4) - 1);
	}

	/** Server ticks per client tick: under 1 while the server lags, so timed finishes wait for it. */
	private static float tpsFactor() {
		return Math.clamp(Myriad.server().tps() / 20f, 0.1f, 1f);
	}

	/**
	 * Swings with a break packet, as vanilla does (Grim's NoSwingBreak, experimental, flags one without): shown if the
	 * options want the hand to swing, otherwise only sent, unless a swing already went out this tick, or the server
	 * doesn't check swings (2b2t, live 2026-11-24: breaks without one all went in). One packet a tick either way: a
	 * shown swing in a tick that has had one only moves the hand, so twenty breaks in a tick aren't twenty more packets
	 * (Paper counts every packet: see PacketLimiter).
	 */
	private void swing(BreakJob j) {
		if (j.options.swing()) {
			if (swungTick == tick && mc.player != null) mc.player.swing(InteractionHand.MAIN_HAND, mc.player.getMainHandItem().getInteractAnimation(), false);
			else Interactions.swing(InteractionHand.MAIN_HAND);
		} else if (swungTick != tick && mc.getConnection() != null && AntiCheat.inEffect().checksSwings()) {
			mc.getConnection().send(ServerboundPunchPacket.INSTANCE);
		}
	}

	/** Vanilla's pause after a finish is over, in ticks and in real time. */
	private boolean gapOver() {
		return finishCooldown == 0 && msSince(lastStopMs) >= FINISH_GAP * 50L;
	}

	private static long msSince(long ms) {
		return Clock.millis() - ms;
	}

	private static boolean budget(int packets) {
		return Myriad.limits().canSend(PacketLimits.Kind.BLOCK_ACTION, packets);
	}

	/**
	 * Measured to the block's real outline: a bud's or a button's can be out of reach while its block space isn't, and
	 * then the only faces left point away, which Grim refuses. From any eye height the anti-cheat allows: Grim's
	 * FarBreak measures from each, so a block below you is in reach from lower than your own eyes.
	 */
	private boolean inRange(BlockPos pos, Options o) {
		return Reach.canReachOutlineFromAnyEyes(pos, o.range());
	}

	/**
	 * Whether {@code j}'s block is one you stand on or against, where Grim times breaks. Grim takes a block away as soon
	 * as a finish for it arrives (or a start that breaks it at once), as a vanilla client predicts, and puts the server's
	 * back with the acknowledgement. Kept on screen till then, you'd stand on a block it thinks is gone, and it sets you
	 * back as it falls you. So these go at once here too; a refused one comes back with the acknowledgement.
	 */
	private boolean grimTakesAway(BreakJob j) {
		return j.grimTimed() && mc.player.getBoundingBox().inflate(0.3, 0, 0.3).expandTowards(0, -0.6, 0).intersects(new AABB(j.pos));
	}

	private static boolean nothingThere(BlockState state) {
		return state.isAir() || state.getBlock() instanceof LiquidBlock;
	}

	private BreakJob find(BlockPos pos) {
		if (pos == null) return null;
		for (BreakJob j : jobs) if (j.pos.equals(pos)) return j;
		return null;
	}

	private void sort() {
		jobs.sort(Comparator.<BreakJob>comparingInt(j -> -j.priority).thenComparingLong(j -> j.order));
	}
}
