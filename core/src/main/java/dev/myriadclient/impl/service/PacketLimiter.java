package dev.myriadclient.impl.service;

import dev.myriadclient.api.Myriad;
import dev.myriadclient.api.service.AntiCheat;
import dev.myriadclient.api.service.PacketLimits;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemPacket;

import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Sliding-window packet budget, counted from each packet's exact send time (see {@link SendWindow}). The limits sit
 * under what strict servers (2b2t, Grim setups) tolerate in bursts while leaving normal play and fast modules
 * untouched: about 160 block actions a second, counted over half a second so a burst can't spend a whole second's
 * worth at once. Inventory clicks follow 2b2t, the strictest measured: it drops you (the proxy's "lost connection") on
 * the 80th click within about 4 seconds, sliding, whatever the clicks do; 79 at once pass. Here it's 79 in any 4.5
 * seconds (4.2 got you dropped: two bursts that far apart by your clock can reach the server closer together), all but
 * the last {@value #URGENT_RESERVE} for ordinary clicks, which urgent ones (a totem) may also use: a sort, a refill or a
 * move of up to 76 clicks goes in one tick, and a long run settles at about 17 a second. Every
 * click packet counts, made through the game or sent raw. Recipe book placements don't count with them (2b2t took 75
 * clicks and 10 placements at once); Paper limits those apart, and whoever places them keeps to that. Interactions
 * follow Paper's spam limiter ({@code spam-limiter.incoming-packet-threshold}, 300 ms by default): it keeps 9 use and
 * place packets in a window starting at a packet, and silently drops the rest. Here it's the same 9 in any 300 ms
 * plus {@value #INTERACT_MARGIN_MS} ms for the packets bunching up on their way. Measured on 2b2t (2026-12-11, timed
 * bursts of 9, as 1.20.5 and as 26.3): a 10th use 300 ms after 9 was mostly dropped, one 314 ms or more after them
 * never, so arrival times there vary by only a few ms. Builds act at the start of a tick, so 345 ms lets a burst of 9
 * go every 7 ticks: about 25.7 a second, and a burst of 9 (a surround) still goes at once. An action held for the next
 * tick ({@link #heldWentOut}) counts from when it goes, not from when it was held. Every packet, of any kind, also counts towards
 * Paper's limit on all of them ({@code packet-limiter.all-packets}, by default 500 a second over 7 seconds, a kick past
 * it; a 2b2t client keeps under 1249 in 4 seconds): breaks and placements wait while the last {@value #ALL_WINDOW_MS}
 * ms hold {@value #ALL_LIMIT}, each counted as {@value #ACTION_COST} for the swing and the anti-cheat's ping answer it
 * brings, so a module breaking a wall of netherrack at once spreads it out instead of being kicked. With
 * Vanilla picked by hand (not just detected), none of this applies: a vanilla server limits none of them.
 * Thread-safe: every packet sent passes through here on whichever thread sends it.
 */
public final class PacketLimiter implements PacketLimits {
	private static final int WINDOW_MS = 500;
	/** Paper's spam limiter window, and the margin added to it for packets that bunch up on their way. */
	private static final int PAPER_WINDOW_MS = 300, INTERACT_MARGIN_MS = 45;
	/** Inventory clicks never go past this many in the window, urgent or not: the next one gets you dropped on 2b2t. */
	private static final int INVENTORY_CEILING = 79;
	/** The last few clicks of the window, kept for urgent ones (a totem after a pop mid-sort). */
	private static final int URGENT_RESERVE = 3;
	private static final Map<Kind, Integer> LIMITS = Map.of(Kind.BLOCK_ACTION, 80, Kind.INVENTORY, INVENTORY_CEILING - URGENT_RESERVE);
	/**
	 * Every packet in the last {@link #ALL_WINDOW_MS}: breaks and placements wait while {@link #ALL_LIMIT} have gone, each
	 * counted as {@link #ACTION_COST} (itself, the swing with it and the anti-cheat's ping it's answered with).
	 */
	private static final int ALL_LIMIT = 1000, ALL_WINDOW_MS = 4000, ACTION_COST = 3;
	private static final Map<Kind, Integer> WINDOWS = Map.of(Kind.BLOCK_ACTION, WINDOW_MS,
		Kind.INTERACT, PAPER_WINDOW_MS + INTERACT_MARGIN_MS, Kind.INVENTORY, 4500);

	private final Map<Kind, SendWindow> sent = new EnumMap<>(Kind.class);
	/** Every packet, whatever its kind (Paper's limit on all of them). */
	private final RollingCount all = new RollingCount(ALL_WINDOW_MS, 4096);
	/**
	 * Clicks counted as they were made whose packet hasn't gone through the connection yet: it isn't counted again
	 * there. Only the render thread clicks; reset after each click, so one Via sends itself (never seen) isn't kept.
	 */
	private int clicksAhead;
	/** A smaller inventory budget and window for tests that need a job spread over ticks; 0 for the real ones. */
	private volatile int testInventoryLimit, testInventoryWindowMs;
	/** Nesting of {@link #urgent} on the render thread; other threads never see it raised. */
	private final AtomicInteger urgentDepth = new AtomicInteger();

	public PacketLimiter() {
		for (Kind k : Kind.values()) sent.put(k, new SendWindow(WINDOWS.get(k)));
	}

	/**
	 * Counts a packet the client is sending; called for every outgoing packet, including silent ones. A click packet
	 * counts unless it was counted as it was made ({@link #recordClick}): one sent raw counts here.
	 */
	public void record(Packet<?> packet) {
		if (packet instanceof ServerboundContainerClickPacket) {
			synchronized (this) {
				if (clicksAhead > 0) {
					clicksAhead--;
					return;
				}
			}
			record(Kind.INVENTORY);
			all.record();
			return;
		}
		all.record();
		Kind kind = kindOf(packet);
		if (kind != null) record(kind);
	}

	/**
	 * Actions held for the next tick ({@code ActionTiming}) have just gone out: they were counted when they were held, so
	 * the budget saw them that tick, and now count from this moment. Counted from when they were held, a placement made
	 * after one tick's movement packet looked up to a tick older than it was, and the 10th could reach the server
	 * inside Paper's 300 ms. Everything counted since they were held is held too (every action after the movement
	 * packet is), so they're the newest of their kinds.
	 */
	public void heldWentOut(Iterable<Packet<?>> packets) {
		Map<Kind, Integer> counts = new EnumMap<>(Kind.class);
		for (Packet<?> p : packets) {
			Kind kind = kindOf(p);
			if (kind != null) counts.merge(kind, 1, Integer::sum);
		}
		counts.forEach((kind, n) -> sent.get(kind).restampNewest(n));
	}

	/** Takes back the last {@code kind} counted: a click whose packet went out as a pick instead (see PickSwap). */
	void uncount(Kind kind) {
		sent.get(kind).unrecord();
	}

	void record(Kind kind) {
		sent.get(kind).record();
	}

	/**
	 * Counts an inventory click as it's made. Clicks are counted there, not as packets: ViaFabricPlus sends them to
	 * servers of 1.21.4 and older itself, past the connection where other packets are counted.
	 */
	public void recordClick() {
		record(Kind.INVENTORY);
		all.record();
		synchronized (this) {
			// One click at a time is made and sent; one left over (Via sent it, or the click was called off) is stale.
			clicksAhead = 1;
		}
	}

	/** The click {@link #recordClick} counted is done: its packet went out by now, through the connection or not. */
	public synchronized void clickDone() {
		clicksAhead = 0;
	}

	@Override
	public void count(Kind kind, int packets) {
		for (int i = 0; i < packets; i++) {
			record(kind);
			all.record();
		}
	}

	static Kind kindOf(Packet<?> packet) {
		return switch (packet) {
			case ServerboundPlayerActionPacket p -> Kind.BLOCK_ACTION;
			case ServerboundUseItemOnPacket p -> Kind.INTERACT;
			case ServerboundUseItemPacket p -> Kind.INTERACT;
			// Attacks and using items on entities aren't counted: Paper's limiter only takes uses and placements.
			default -> null;
		};
	}

	/** Whether Vanilla was picked by hand: then there's no budget (see the class doc). Auto's Vanilla keeps it. */
	private static boolean lifted() {
		if (!Myriad.isReady()) return false;
		AntiCheat.Profile chosen = Myriad.antiCheat().choice();
		return chosen != null && chosen.id().equals(AntiCheat.Profile.VANILLA.id());
	}

	@Override
	public boolean canSend(Kind kind, int packets) {
		if (lifted()) return true;
		if (urgentDepth.get() > 0) return kind != Kind.INVENTORY || used(kind) + packets <= INVENTORY_CEILING;
		if (kind != Kind.INVENTORY && all.count() + packets * ACTION_COST > ALL_LIMIT) return false;
		return used(kind) + packets <= limit(kind);
	}

	/** Packets of every kind sent in the last {@link #ALL_WINDOW_MS}. */
	int usedAll() {
		return all.count();
	}

	@Override
	public int used(Kind kind) {
		return sent.get(kind).count();
	}

	/** Interactions are the anti-cheat profile's budget (9 in Myriad's, for Paper's limiter); the rest are fixed. */
	@Override
	public int limit(Kind kind) {
		if (lifted()) return Integer.MAX_VALUE;
		if (kind == Kind.INTERACT) return AntiCheat.inEffect().interactionBudget();
		return kind == Kind.INVENTORY && testInventoryLimit > 0 ? testInventoryLimit : LIMITS.get(kind);
	}

	/** For tests: an inventory budget of {@code limit} clicks per {@code windowMs}, counted afresh. */
	public void inventoryLimitForTests(int limit, int windowMs) {
		testInventoryLimit = limit;
		testInventoryWindowMs = windowMs;
		sent.put(Kind.INVENTORY, new SendWindow(windowMs));
	}

	@Override
	public int windowMs(Kind kind) {
		return kind == Kind.INVENTORY && testInventoryWindowMs > 0 ? testInventoryWindowMs : WINDOWS.get(kind);
	}

	@Override
	public void urgent(Runnable action) {
		urgentDepth.incrementAndGet();
		try {
			action.run();
		} finally {
			urgentDepth.decrementAndGet();
		}
	}
}
