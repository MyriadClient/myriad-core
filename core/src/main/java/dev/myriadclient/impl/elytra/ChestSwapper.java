package dev.myriadclient.impl.elytra;

import dev.myriadclient.api.Myriad;
import dev.myriadclient.api.elytra.ChestSwap;
import dev.myriadclient.api.event.Subscribe;
import dev.myriadclient.api.event.events.PacketEvent;
import dev.myriadclient.api.item.ItemInfo;
import dev.myriadclient.api.item.Slots;
import dev.myriadclient.api.network.Packets;
import dev.myriadclient.impl.util.Clock;
import net.minecraft.client.Minecraft;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemPacket;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.equipment.Equippable;

import java.util.HashSet;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Swapping the worn elytra with a chestplate held in the off hand or hotbar: how No Durability
 * keeps the server from gliding long enough to wear the elytra. The chestplate goes on by using it (as a
 * right-click equips armour); the elytra goes back on with one inventory click (as a number key, or F for the off hand,
 * over the chest slot does) whenever the server takes a click, otherwise by using it too. Either way the hotbar, hands,
 * armour and model keep showing what they did (a core display mask). The server stops a glide on its next tick once the elytra is off; {@link GlideHolder} keeps the client
 * (and Grim) gliding meanwhile, and {@link #startGlide()} starts it again with the elytra put back for a moment.
 * <p>
 * The server plays an equip sound for every swap, several times a second while gliding; those are muted here.
 */
final class ChestSwapper {
	/** How long after a swap its equip sound may still arrive. */
	private static final long MUTE_MS = 2000;
	/** How far from you the server may play it (it plays it where it has you, a round trip behind at glide speed). */
	private static final double MUTE_RANGE = 24;

	/** Extra wait past a round trip for the server's answer to the last swap, for jitter. */
	private static final long SETTLE_MARGIN_MS = 150, MAX_SETTLE_MS = 700;

	private static volatile Set<SoundEvent> muted = Set.of();
	private static long lastSwapMs;
	/**
	 * Where the last swap took its item from, so where what came off went: the next swap the other way takes it from
	 * there. With several elytras (or chestplates) at hand, the same one keeps going on.
	 */
	private static Pair home;
	/** The last time {@link #ensurePair()} moved something, and since when it has found nothing to move. */
	private static long lastFetchMs, missingSinceMs;
	private static final long FETCH_GAP_MS = 500, MISSING_MS = 1000;
	private static volatile long muteUntil;
	private static boolean subscribed;
	/** The display mask's owner: the chest slot and the slot the swaps go through look as they did meanwhile. */
	private static final Object MASK = new Object();
	/** How long after the last swap the mask stays: longer than a round of No Durability's swaps. */
	private static final long SHOWN_MS = 1500;
	/** How many swaps were clicks, and how many uses (for the record). */
	private static int clickSwaps, useSwaps;

	private ChestSwapper() {
	}

	/** Where the item to swap with what's worn is: the off hand, or a hotbar slot (used from the main hand). */
	public record Pair(InteractionHand hand, int slot) {
	}

	private static Minecraft mc() {
		return Minecraft.getInstance();
	}

	/** Where the counterpart of what's worn is: a chestplate for the elytra, the elytra for a chestplate; null if none. */
	public static Pair pair() {
		var p = mc().player;
		ItemStack worn = p.getItemBySlot(EquipmentSlot.CHEST);
		boolean gliderOn = ItemInfo.isGlider(worn);
		if (!gliderOn && !isChestArmor(worn)) return null;
		Predicate<ItemStack> counterpart = gliderOn ? ChestSwapper::isChestArmor : s -> ItemInfo.isGlider(s) && chestEquippable(s);
		// Not gear a Preserve put aside (an elytra about to wear out) unless it's all there is: the elytra has to go back on,
		// and a chestplate worn a tick at a time in the air doesn't wear. Nor an elytra one hit from breaking while
		// another will do: the server won't start a glide with it.
		Predicate<ItemStack> usable = s -> !ItemInfo.isGlider(s) || ItemInfo.canGlide(s);
		Pair pair = find(counterpart.and(usable).and(s -> !Myriad.inventory().isSpared(s)));
		if (pair == null) pair = find(counterpart.and(usable));
		return pair != null ? pair : find(counterpart);
	}

	private static Pair find(Predicate<ItemStack> counterpart) {
		var p = mc().player;
		if (home != null && counterpart.test(item(home))) return home;
		if (counterpart.test(p.getOffhandItem())) return new Pair(InteractionHand.OFF_HAND, -1);
		var inv = p.getInventory();
		if (counterpart.test(inv.getItem(inv.getSelectedSlot()))) return new Pair(InteractionHand.MAIN_HAND, inv.getSelectedSlot());
		for (int i = 0; i < 9; i++) if (counterpart.test(inv.getItem(i))) return new Pair(InteractionHand.MAIN_HAND, i);
		return null;
	}

	/** Whether a swap can go now: something to swap with, and no Curse of Binding on either. */
	public static boolean ready() {
		Pair pair = pair();
		return pair != null && !ItemInfo.isBound(mc().player.getItemBySlot(EquipmentSlot.CHEST)) && !ItemInfo.isBound(item(pair));
	}

	/** Whether an elytra is worn, or one is ready to be swapped on. */
	public static boolean hasGlider() {
		if (elytraWorn()) return true;
		Pair pair = pair();
		return pair != null && ItemInfo.isGlider(item(pair));
	}

	/**
	 * Whether a glide could start: an elytra is worn, or ready to be swapped on, that isn't one hit from breaking (the
	 * server refuses a glide start with that one, and Grim sets you back for it).
	 */
	public static boolean canGlide() {
		var worn = mc().player.getItemBySlot(EquipmentSlot.CHEST);
		if (ItemInfo.isGlider(worn)) return ItemInfo.canGlide(worn);
		Pair pair = pair();
		return pair != null && ItemInfo.canGlide(item(pair));
	}

	/**
	 * Swaps what's worn with what {@link #pair()} finds: the elytra on with one click if the server takes one now
	 * ({@link #clicks()}), otherwise by using it, told to the server with the rotation this tick's movement packet carries (Grim's
	 * BadPacketsJ). False if there's nothing to swap with.
	 */
	public static boolean swap() {
		Pair pair = pair();
		if (pair == null) return false;
		long now = Clock.millis();
		int index = pair.hand() == InteractionHand.OFF_HAND ? Slots.OFF_HAND : pair.slot();
		// Masked from the elytra's side (a mask shows what each slot held when it began): the elytra shows as worn
		// throughout, the chestplate where you keep it. Renewed at each swap while it lasts.
		if (elytraWorn() || now - lastSwapMs < SHOWN_MS) Myriad.inventory().mask(MASK, SHOWN_MS, Slots.CHEST, index);
		lastSwapMs = now;
		home = pair;
		mute(item(pair), mc().player.getItemBySlot(EquipmentSlot.CHEST));
		// The elytra goes on with a click; the chestplate with a use. Grim takes a click into its copy of your inventory
		// at once, and with a chestplate there it expects no glide: the client gliding on through the hold is set back.
		// A use only reaches its copy with the server's answer, which comes with the server's stop the hold holds back.
		// (The elytra by a use as well, saving the click, was tried 2026-12-01: Grim 2.3.74 set the glide back now and
		// then, also with the start in the same tick.)
		if (!elytraWorn() && clicks() && (index == Slots.OFF_HAND ? Myriad.inventory().swapWithOffhand(Slots.CHEST) : Myriad.inventory().move(Slots.CHEST, index))) {
			clickSwaps++;
			return true;
		}
		useSwaps++;
		Runnable use = () -> Packets.sendSequenced(seq -> {
			var p = mc().player;
			InteractionHand hand = pair.hand();
			ItemStack stack = p.getItemInHand(hand);
			InteractionResult result = stack.use(mc().level, p, hand);
			ItemStack after = result instanceof InteractionResult.Success s && s.heldItemTransformedTo() != null ? s.heldItemTransformedTo() : p.getItemInHand(hand);
			if (after != stack) p.setItemInHand(hand, after);
			float[] r = Myriad.rotations().rotationForAction();
			return new ServerboundUseItemPacket(hand, seq, r[0], r[1]);
		});
		if (pair.hand() == InteractionHand.OFF_HAND) use.run();
		else Myriad.inventory().silentSwap(pair.slot(), use);
		return true;
	}

	/** Whether the server takes a click now (Grim refuses them while you move or sprint) and your own screen is free for one. */
	public static boolean clicks() {
		var p = mc().player;
		return p != null && p.containerMenu == p.inventoryMenu && p.containerMenu.getCarried().isEmpty() && Myriad.inventory().safeToClick();
	}

	/**
	 * Starts the glide again on the server: the elytra goes on if it isn't, and the start is sent. The caller sends the
	 * answers {@link GlideHolder} held first, presses jump this tick (released the tick before, as Grim's ElytraB wants)
	 * and swaps the chestplate back on after, if it wants to.
	 */
	public static boolean startGlide() {
		if (!elytraWorn() && !swap()) return false;
		Packets.send(new ServerboundPlayerCommandPacket(mc().player, ServerboundPlayerCommandPacket.Action.START_FALL_FLYING));
		return true;
	}

	/**
	 * Whether the server has answered the last swap: what's worn can be trusted again. Until then the client may show a
	 * moment that's already past: two swaps sent in one tick can reach the server in different ticks (jitter), and its
	 * answer to the first puts the elytra back on the client for a tick.
	 */
	public static boolean settled() {
		// Capped, so a glide waiting on it stays well short of the 20 ticks (1 s) that wear the elytra.
		return Clock.millis() - lastSwapMs > Math.min(Myriad.server().ping() + SETTLE_MARGIN_MS, MAX_SETTLE_MS);
	}

	/** Puts the elytra back on if a chestplate is worn and the elytra is at hand. */
	public static void restoreElytra() {
		if (!elytraWorn() && hasGlider()) swap();
	}

	/**
	 * Makes sure the counterpart of what's worn is at hand (see {@link #pair()}), bringing it into the hotbar from the
	 * inventory if it isn't: into an empty slot, or one holding a spare of what's worn (another elytra while one is worn),
	 * which goes back where this came from, so spares don't pile up in the hotbar. Never while a swap is on its way (what
	 * the client shows as worn may be a moment old), and at most one click every half second; with no slot to use it
	 * doesn't click at all. Grim refuses a click while you move or sprint: with {@code mayStop} your keys are let go for
	 * a tick first, otherwise it waits for a moment you're still (a bounce holds sprint, so it can't stop it).
	 */
	public static ChestSwap.Need ensurePair(boolean mayStop) {
		var p = mc().player;
		if (pair() != null) {
			missingSinceMs = 0;
			return ChestSwap.Need.READY;
		}
		if (!settled()) return ChestSwap.Need.WAITING;
		ItemStack worn = p.getItemBySlot(EquipmentSlot.CHEST);
		boolean gliderOn = ItemInfo.isGlider(worn);
		// Nothing worn to swap (a moment between two swaps, or the chest slot is empty): nothing to bring in.
		if (!gliderOn && !isChestArmor(worn)) return ChestSwap.Need.WAITING;
		Predicate<ItemStack> wanted = gliderOn ? ChestSwapper::isChestArmor : s -> ItemInfo.isGlider(s) && chestEquippable(s);
		var inv = p.getInventory();
		int from = -1;
		for (int i = 9; i < 36 && from < 0; i++) if (wanted.test(inv.getItem(i)) && !Myriad.inventory().isSpared(inv.getItem(i))) from = i;
		for (int i = 9; i < 36 && from < 0; i++) if (wanted.test(inv.getItem(i))) from = i;
		long now = Clock.millis();
		if (from < 0) {
			if (missingSinceMs == 0) missingSinceMs = now;
			return now - missingSinceMs > MISSING_MS ? ChestSwap.Need.MISSING : ChestSwap.Need.WAITING;
		}
		missingSinceMs = 0;
		Predicate<ItemStack> spare = gliderOn ? ItemInfo::isGlider : ChestSwapper::isChestArmor;
		int to = -1;
		for (int i = 0; i < 9 && to < 0; i++) if (usable(i) && inv.getItem(i).isEmpty()) to = i;
		for (int i = 0; i < 9 && to < 0; i++) if (usable(i) && spare.test(inv.getItem(i))) to = i;
		if (to < 0) return ChestSwap.Need.NO_ROOM;
		if (now - lastFetchMs < FETCH_GAP_MS) return ChestSwap.Need.WAITING;
		if (mayStop ? !Myriad.inventory().prepareClick() : !Myriad.inventory().safeToClick() || p.isSprinting()) return ChestSwap.Need.WAITING;
		// The gap only after a fetch that went (one refused, its slots unanswered or the budget spent, tries next tick).
		if (Myriad.inventory().move(from, to)) lastFetchMs = now;
		return ChestSwap.Need.WAITING;
	}

	/** A hotbar slot to bring something into: not in hand, and not held by a module. */
	private static boolean usable(int slot) {
		var inv = mc().player.getInventory();
		return slot != inv.getSelectedSlot() && slot != Myriad.inventory().serverSlot();
	}

	public static boolean elytraWorn() {
		return ItemInfo.isGlider(mc().player.getItemBySlot(EquipmentSlot.CHEST));
	}

	/** Mutes the equip sounds the server plays for this swap (whichever of the two goes on). */
	private static void mute(ItemStack a, ItemStack b) {
		if (!subscribed) {
			Myriad.events().subscribe(new Object() {
				@Subscribe(packets = ClientboundSoundPacket.class)
				private void onReceive(PacketEvent.Receive e) {
					if (isSwapSound((ClientboundSoundPacket) e.packet())) e.cancel();
				}
			});
			subscribed = true;
		}
		Set<SoundEvent> sounds = new HashSet<>();
		for (ItemStack stack : new ItemStack[]{a, b}) {
			Equippable equippable = stack.get(DataComponents.EQUIPPABLE);
			if (equippable != null) sounds.add(equippable.equipSound().value());
		}
		muted = sounds;
		muteUntil = Clock.millis() + MUTE_MS;
	}

	/** Network thread: an equip sound from a recent swap, played where the server has you. */
	private static boolean isSwapSound(ClientboundSoundPacket sound) {
		if (Clock.millis() > muteUntil || !muted.contains(sound.getSound().value())) return false;
		var p = mc().player;
		return p != null && p.distanceToSqr(sound.getX(), sound.getY(), sound.getZ()) < MUTE_RANGE * MUTE_RANGE;
	}

	private static ItemStack item(Pair pair) {
		return pair.hand() == InteractionHand.OFF_HAND ? mc().player.getOffhandItem() : mc().player.getInventory().getItem(pair.slot());
	}

	private static boolean chestEquippable(ItemStack stack) {
		Equippable equippable = stack.get(DataComponents.EQUIPPABLE);
		return equippable != null && equippable.swappable() && equippable.slot() == EquipmentSlot.CHEST && stack.getCount() == 1;
	}

	private static boolean isChestArmor(ItemStack stack) {
		return chestEquippable(stack) && !ItemInfo.isGlider(stack);
	}
}
