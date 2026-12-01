package dev.myriadclient.impl.elytra;

import dev.myriadclient.api.Myriad;
import dev.myriadclient.api.event.Priority;
import dev.myriadclient.api.event.Subscribe;
import dev.myriadclient.api.event.events.PacketEvent;
import dev.myriadclient.api.event.events.TeleportEvent;
import dev.myriadclient.api.event.events.WorldEvent;
import dev.myriadclient.impl.util.Clock;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.common.ClientboundPingPacket;
import net.minecraft.network.protocol.common.ServerboundPongPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket;
import net.minecraft.world.entity.Entity;

import java.util.ArrayDeque;
import java.util.Arrays;

/**
 * Keeps the local player gliding through a moment the server stops the glide, without Grim (2b2t) noticing: the
 * trick behind No Durability.
 * <p>
 * The server stops a glide (it sees the elytra come off, or you land) by sending your entity flags with the gliding bit
 * cleared. Grim sends one of its pings just before those flags, and only takes the glide as stopped once that ping is
 * answered. So from the ping that came in right before the clear, the answers are held back: Grim keeps expecting
 * gliding, and the client keeps gliding (the clear isn't applied). The owner then sends the answers ({@link #release()})
 * just before it starts gliding again, so Grim sees the stop and then the new start, in order, and nothing in between
 * looks wrong to it. One owner at a time; the hold is let go if the owner doesn't release it within a second.
 * <p>
 * The ping and flags are watched as they arrive, on the network thread (the ping is answered on the game thread
 * before the flags are applied); the mixins call in on the game thread to hold answers and keep the glide.
 */
final class GlideHolder {
	private static final GlideHolder INSTANCE = new GlideHolder();
	private static final int NONE = Integer.MIN_VALUE;
	/** Held answers are sent anyway after this long, so a forgotten hold can't time you out. */
	private static final long MAX_HOLD_MS = 1000;
	/** Vanilla's gliding bit in the entity flag byte ({@code Entity.FLAG_FALL_FLYING}). */
	private static final int GLIDING_BIT = 1 << 7;
	/** How much sooner than the ping an answer to a start can come, and how much later before it's taken as none. */
	private static final long ANSWER_EARLY_MS = 30, ANSWER_LATE_MS = 150;

	private volatile Object owner;
	private boolean subscribed;

	/** Network thread: the last ping to arrive; and, once a clear has arrived, the ping that came just before it. */
	private volatile int lastPing = NONE, holdFrom = NONE;
	/** Network thread: a clear has arrived while armed; answers from {@link #holdFrom} on are held. */
	private volatile boolean clearArriving;
	private volatile long clearArrivedMs;
	/** Network thread: when the server last said it glides you. */
	private volatile long glideArrivedMs;
	/** Network thread: what the server last said of your glide (1 gliding, 0 not, -1 nothing yet), and when. */
	private volatile int ownGlide = -1;
	private volatile long ownGlideMs;
	/** When the last glide start went out. */
	private volatile long startSentMs;

	// Game thread.
	private boolean holdingAnswers, clearApplied, exposed;
	private final ArrayDeque<Integer> held = new ArrayDeque<>();
	/** Recently answered pings, to tell whether a clear's own ping was answered before the hold began. */
	private final int[] answered = new int[64];
	private int answeredNext;

	private GlideHolder() {
		Arrays.fill(answered, NONE);
	}

	/** Holds the next glide clear for {@code owner}; false if another owner has it. */
	public static boolean arm(Object owner) {
		GlideHolder h = INSTANCE;
		if (h.owner != null && h.owner != owner) return false;
		h.owner = owner;
		if (!h.subscribed) {
			Myriad.events().subscribe(h);
			// What a hold may carry you into (see GrimChunks): counted from before the first clear it holds.
			GrimChunks.start();
			h.subscribed = true;
		}
		return true;
	}

	/**
	 * Lets go: any held answers are sent, and nothing more is held for {@code owner}. It keeps listening (it does nothing
	 * unarmed but note what the server last said of your glide, see {@link #serverStopped}).
	 */
	public static void disarm(Object owner) {
		GlideHolder h = INSTANCE;
		if (h.owner != owner) return;
		h.flush();
		h.owner = null;
	}

	/**
	 * Whether the server's last word on the local player's glide was that it stopped it, since a hold was first armed
	 * (false before, or if it glides you). A stop held through, then let go, comes only once: a glide still going on the
	 * client after it is one the server ended.
	 */
	static boolean serverStopped() {
		return INSTANCE.ownGlide == 0;
	}

	/**
	 * Sends the held answers and ends this hold (staying armed for the next clear). Call it right before starting the
	 * glide again: Grim then sees the stop before the start. The client keeps gliding until the owner decides otherwise.
	 */
	public static void release(Object owner) {
		if (INSTANCE.owner == owner) INSTANCE.flush();
	}

	/** Whether the server's stop of the glide has come in (held or not), whoever holds: the glide needs starting again. */
	static boolean stopCame() {
		return INSTANCE.clearApplied || INSTANCE.exposed;
	}

	/** Sends any held answers, whoever holds them: for the moment before leaving, so Grim sees the stop before a start. */
	static void releaseAll() {
		INSTANCE.flush();
	}

	/** Whether the server has stopped the glide and the client kept gliding through it (Grim doesn't know yet). */
	public static boolean clearHeld(Object owner) {
		return INSTANCE.owner == owner && INSTANCE.clearApplied && !INSTANCE.exposed;
	}

	/**
	 * Whether a clear came in that Grim already knows about (its ping was answered before it could be held, or a
	 * teleport sent the answers): the glide has to be started again at once, as Grim now expects no gliding.
	 */
	public static boolean exposed(Object owner) {
		return INSTANCE.owner == owner && INSTANCE.exposed;
	}

	/** Whether a clear has come in (held or exposed) and the next start may go: Grim takes the glide as stopped by then. */
	public static boolean cleared(Object owner) {
		return INSTANCE.owner == owner && (INSTANCE.clearApplied || INSTANCE.exposed);
	}

	private void flush() {
		var connection = Minecraft.getInstance().getConnection();
		while (!held.isEmpty()) {
			int id = held.pollFirst();
			if (connection != null) connection.send(new ServerboundPongPacket(id));
			recordAnswered(id);
		}
		holdingAnswers = clearApplied = exposed = false;
		clearArriving = false;
		holdFrom = NONE;
	}

	// ---- network thread ---------------------------------------------------------------------------------------------

	@Subscribe(priority = Priority.HIGHEST, packets = {ClientboundPingPacket.class, ClientboundSetEntityDataPacket.class})
	private void onReceive(PacketEvent.Receive e) {
		if (e.packet() instanceof ClientboundPingPacket ping) {
			lastPing = ping.getId();
			return;
		}
		int bit = e.packet() instanceof ClientboundSetEntityDataPacket data ? ownGlideBit(data) : -1;
		if (bit >= 0) {
			ownGlide = bit;
			ownGlideMs = Clock.millis();
		}
		if (bit == 1) glideArrivedMs = ownGlideMs;
		if (e.packet() instanceof ClientboundSetEntityDataPacket data && owner != null && !clearArriving && endsOwnGlide(data)) {
			holdFrom = lastPing;
			clearArrivedMs = Clock.millis();
			clearArriving = true;
		}
	}

	/** The gliding bit {@code data} sets on the local player: 1, 0, or -1 if it isn't the local player's flags. */
	private static int ownGlideBit(ClientboundSetEntityDataPacket data) {
		if (!aboutOwnPlayer(data)) return -1;
		int flagsId = Entity.DATA_SHARED_FLAGS_ID.id();
		for (var v : data.packedItems()) {
			if (v.id() == flagsId && v.value() instanceof Byte flags) return (flags & GLIDING_BIT) != 0 ? 1 : 0;
		}
		return -1;
	}

	/**
	 * Whether {@code data} is about the local player. Network thread: a player the server hasn't given its id yet (just
	 * after joining or respawning) can't be asked for it, so it isn't.
	 */
	static boolean aboutOwnPlayer(ClientboundSetEntityDataPacket data) {
		LocalPlayer p = Minecraft.getInstance().player;
		return p != null && p.id != 0 && data.id() == p.id;
	}

	/** Whether the server has said it glides you since {@code ms} ({@code Clock.millis()}), while armed. */
	public static boolean glidingSince(long ms) {
		return INSTANCE.glideArrivedMs >= ms;
	}

	@Subscribe(packets = ServerboundPlayerCommandPacket.class)
	private void onSend(PacketEvent.Send e) {
		if (((ServerboundPlayerCommandPacket) e.packet()).getAction() == ServerboundPlayerCommandPacket.Action.START_FALL_FLYING)
			startSentMs = Clock.millis();
	}

	/**
	 * Whether the server has stopped the glide since the last start went out (or never had it going): it last said it
	 * doesn't glide you, in an answer to that start (it came a round trip after it), or the start has had time to be
	 * answered and wasn't. A stop that comes sooner is older than the start, and the start is still on its way.
	 * <p>
	 * Where a start isn't checked against a held ping (vanilla's server, 6b6t's NoCheatPlus) this keeps two starts from
	 * crossing: a start while the server glides you stops the glide, so a second one sent on an old stop ends the glide
	 * the first began, and the two can chase each other through every hop.
	 */
	public static boolean stoppedSinceStart(Object owner) {
		GlideHolder h = INSTANCE;
		if (h.owner != owner || h.ownGlide != 0) return false;
		long rtt = Myriad.server().ping();
		return h.ownGlideMs >= h.startSentMs + rtt - ANSWER_EARLY_MS || Clock.millis() >= h.startSentMs + rtt + ANSWER_LATE_MS;
	}

	/** Whether {@code data} is the server turning the local player's glide off while the client still glides. */
	private static boolean endsOwnGlide(ClientboundSetEntityDataPacket data) {
		LocalPlayer p = Minecraft.getInstance().player;
		if (p == null || !aboutOwnPlayer(data) || !p.isFallFlying()) return false;
		int flagsId = Entity.DATA_SHARED_FLAGS_ID.id();
		return data.packedItems().stream().anyMatch(v -> v.id() == flagsId && v.value() instanceof Byte flags && (flags & GLIDING_BIT) == 0);
	}

	@Subscribe
	private void onTeleport(TeleportEvent e) {
		onTeleport();
	}

	@Subscribe
	private void onLeave(WorldEvent.Leave e) {
		held.clear();
		holdingAnswers = clearApplied = exposed = clearArriving = false;
		holdFrom = lastPing = NONE;
		ownGlide = -1;
	}

	// ---- game thread, from the mixins and events --------------------------------------------------------------------

	/** A ping is being answered: true to hold the answer back. */
	public static boolean holdAnswer(int id) {
		GlideHolder h = INSTANCE;
		if (h.owner != null && h.clearArriving && !h.holdingAnswers && (h.holdFrom == NONE || id == h.holdFrom)) h.holdingAnswers = true;
		if (h.holdingAnswers && Clock.millis() - h.clearArrivedMs > MAX_HOLD_MS) {
			h.flush();
			h.exposed = true;
		}
		if (h.holdingAnswers && h.owner != null) {
			h.held.addLast(id);
			return true;
		}
		h.recordAnswered(id);
		return false;
	}

	/**
	 * The server's clear is being applied to the local player: true to keep gliding (the caller starts the glide
	 * again on the client). If its ping was answered before the hold could begin, Grim already knows, so it's
	 * exposed: the owner has to start the glide again at once.
	 */
	public static boolean keepGliding() {
		GlideHolder h = INSTANCE;
		if (h.owner == null || !h.clearArriving) return false;
		h.clearApplied = true;
		if (!h.holdingAnswers && h.holdFrom != NONE && h.wasAnswered(h.holdFrom)) h.exposed = true;
		return true;
	}

	/** A teleport is being applied: Grim resets around it, so the held answers go out and the hold is exposed. */
	private static void onTeleport() {
		GlideHolder h = INSTANCE;
		if (h.owner == null || h.held.isEmpty() && !h.clearApplied) return;
		boolean applied = h.clearApplied;
		h.flush();
		if (applied) {
			h.clearApplied = true;
			h.exposed = true;
		}
	}

	private void recordAnswered(int id) {
		answered[answeredNext] = id;
		answeredNext = (answeredNext + 1) % answered.length;
	}

	private boolean wasAnswered(int id) {
		for (int a : answered) if (a == id) return true;
		return false;
	}
}
