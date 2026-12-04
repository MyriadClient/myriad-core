package dev.myriadclient.harness;

import dev.myriadclient.api.Myriad;
import dev.myriadclient.impl.MyriadImpl;
import dev.myriadclient.impl.network.JoinedVersion;
import dev.myriadclient.impl.service.InventoryLedger;
import dev.myriadclient.api.service.AntiCheat;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerCommandPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerInputPacket;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Input;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The server-side slot: holds between modules, silent swaps, and the slot changes the server sees. */
class InventoryHarnessTest {
	private static List<Integer> slotsSent(Harness h) {
		return h.sent(ServerboundSetCarriedItemPacket.class).stream().map(ServerboundSetCarriedItemPacket::getSlot).toList();
	}

	private static Harness withItems() {
		Harness h = Harness.start();
		h.level.set(BlockPos.ZERO, Blocks.STONE.defaultBlockState());
		h.standAt(0.5, 1, 0.5, 0, 0);
		for (int i = 0; i < 9; i++) h.give(i, new ItemStack(Items.STONE, i + 1));
		return h;
	}

	/** The ledger's checks: a QUICK_MOVE on no slot, as no click of a module's is. */
	private static List<Harness.Sent> checks(Harness h) {
		return h.sent().stream().filter(s -> s.packet() instanceof ServerboundContainerClickPacket p && p.slotNum() == -1
			&& p.containerInput() == ContainerInput.QUICK_MOVE).toList();
	}

	@Test
	void aCheckThatGetsNoAnswerIsGivenUpAndAnotherGoesOut() {
		try (Harness h = withItems()) {
			// The harness runs the ledger watching only (core/build.gradle); checks go out only when it runs the menu.
			InventoryLedger ledger = MyriadImpl.get().inventoryLedger();
			Fields.set(ledger, "enforce", true);
			h.onClose(() -> Fields.set(ledger, "enforce", false));
			h.give(9, new ItemStack(Items.DIAMOND, 3));
			boolean[] moved = {false};
			h.everyTick(() -> {
				if (!moved[0] && Myriad.inventory().prepareClick()) moved[0] = Myriad.inventory().move(9, 8);
			});
			// The server never answers anything: the first check is lost.
			for (int t = 0; t < 300 && checks(h).size() < 2; t++) h.tick();
			assertTrue(moved[0], "the click never went");
			List<Harness.Sent> checks = checks(h);
			assertEquals(2, checks.size(), "no check went out again after one got no answer");
			assertTrue(checks.get(1).tick() - checks.get(0).tick() > 40, "gave up on the check too soon");
		}
	}

	@Test
	void movesThroughTheCursorWaitWhileSomethingIsOnIt() {
		try (Harness h = withItems()) {
			h.give(9, new ItemStack(Items.DIAMOND, 3)).give(10, new ItemStack(Items.GOLD_INGOT, 5))
				.give(11, new ItemStack(Items.DIAMOND, 2));
			// What you're carrying with your inventory open.
			h.player.inventoryMenu.setCarried(new ItemStack(Items.APPLE));
			boolean[] done = new boolean[3];
			h.onTick(() -> {
				done[0] = Myriad.inventory().move(9, 10);
				done[1] = Myriad.inventory().merge(11, 9);
				done[2] = Myriad.inventory().move(9, 2);
			}).tick();
			assertFalse(done[0], "moved through a cursor holding an item");
			assertFalse(done[1], "merged through a cursor holding an item");
			// A swap with the hotbar doesn't touch the cursor.
			assertTrue(done[2], "a hotbar swap waited for the cursor");
			assertEquals(1, h.sent(ServerboundContainerClickPacket.class).size());
			assertTrue(h.player.inventoryMenu.getCarried().is(Items.APPLE), "the carried item moved");

			h.player.inventoryMenu.setCarried(ItemStack.EMPTY);
			h.onTick(() -> done[0] = Myriad.inventory().move(10, 11)).tick();
			assertTrue(done[0], "didn't move once the cursor was free");
			assertTrue(h.sent(ServerboundContainerClickPacket.class).size() >= 3);
		}
	}

	@Test
	void aTotemGoesInWithAContainerOpenAndNothingElseDoes() {
		try (Harness h = withItems()) {
			h.give(9, new ItemStack(Items.TOTEM_OF_UNDYING)).give(10, new ItemStack(Items.GOLDEN_APPLE));
			h.serverOpensChest(5, List.of());
			h.clearSent();
			boolean[] went = new boolean[2];
			h.onTick(() -> {
				went[0] = Myriad.inventory().swapWithOffhand(10);
				Myriad.limits().urgent(() -> went[1] = Myriad.inventory().swapWithOffhand(9));
			}).tick();
			assertFalse(went[0], "a golden apple went in with a chest open");
			assertTrue(went[1], "the totem waited for the chest to close");
			List<ServerboundContainerClickPacket> clicks = h.sent(ServerboundContainerClickPacket.class);
			assertEquals(1, clicks.size());
			ServerboundContainerClickPacket click = clicks.getFirst();
			// The chest's own menu: its slot for inventory index 9 (after the 27 chest slots), the off hand's button.
			assertEquals(5, click.containerId());
			assertEquals(27, click.slotNum());
			assertEquals(40, click.buttonNum());
			assertEquals(ContainerInput.SWAP, click.containerInput());
			assertTrue(h.player.getOffhandItem().is(Items.TOTEM_OF_UNDYING), "the client doesn't show the totem in the off hand");
		}
	}

	@Test
	void oneModuleHoldsAtATimeAndTheOneRefusedTakesOverWhenItLetsGo() {
		try (Harness h = withItems()) {
			boolean[] got = new boolean[2];
			h.onTick(() -> {
				got[0] = Myriad.inventory().hold("a", 2, 20);
				got[1] = Myriad.inventory().hold("b", 5, 20);
			}).tick();
			assertTrue(got[0]);
			assertFalse(got[1], "a second module took a strong hold");
			assertEquals(2, Myriad.inventory().serverSlot());
			// Refused a tick ago: the hold is handed over rather than dropped back to the visible slot and taken again.
			h.onTick(() -> Myriad.inventory().release("a")).tick();
			assertEquals(List.of(2, 5), slotsSent(h));
			h.onTick(() -> Myriad.inventory().release("b")).tick();
			assertEquals(List.of(2, 5, 0), slotsSent(h));
			assertEquals(0, h.player.getInventory().getSelectedSlot(), "the visible slot moved");
		}
	}

	@Test
	void aRefusalFromLongerAgoIsNotHandedTheHold() {
		try (Harness h = withItems()) {
			h.onTick(() -> {
				Myriad.inventory().hold("a", 2, 20);
				Myriad.inventory().hold("b", 5, 20);
			}).ticks(3);
			h.onTick(() -> Myriad.inventory().release("a")).tick();
			assertEquals(List.of(2, 0), slotsSent(h));
		}
	}

	@Test
	void aWeakHoldYieldsToAStrongOne() {
		try (Harness h = withItems()) {
			h.onTick(() -> Myriad.inventory().holdWeakly("charging", 2, 20)).tick();
			boolean[] got = {false};
			h.onTick(() -> got[0] = Myriad.inventory().hold("mining", 5, 20)).tick();
			assertTrue(got[0]);
			assertEquals(5, Myriad.inventory().serverSlot());
			assertEquals(List.of(2, 5), slotsSent(h));
		}
	}

	@Test
	void aSilentSwapGoesBackFirstThingNextTick() {
		try (Harness h = withItems()) {
			int[] inHand = {-1};
			h.onTick(() -> Myriad.inventory().silentSwap(4, () -> inHand[0] = h.player.getMainHandItem().getCount())).tick();
			assertEquals(5, inHand[0], "the action didn't run with slot 4 in hand");
			assertEquals(List.of("SetCarriedItem"), h.kinds(1));
			h.tick();
			assertEquals(List.of("SetCarriedItem"), h.kinds(2));
			assertEquals(List.of(4, 0), slotsSent(h));
		}
	}

	@Test
	void onGrimAClickWhileWalkingWaitsForATickWithTheKeysUp() {
		try (Harness h = withItems()) {
			for (int x = -1; x <= 1; x++) for (int z = -1; z <= 30; z++) h.level.set(new BlockPos(x, 0, z), Blocks.STONE.defaultBlockState());
			Myriad.antiCheat().choose(AntiCheat.Profile.GRIM);
			h.give(9, new ItemStack(Items.DIAMOND, 3)).keys("forward").ticks(3);
			boolean[] moved = {false};
			h.everyTick(() -> {
				if (!moved[0] && Myriad.inventory().prepareClick()) moved[0] = Myriad.inventory().move(9, 8);
			});
			h.ticks(5);
			assertTrue(moved[0], "the click never went");
			// The last input the server had before the click: no movement keys.
			Input last = null;
			for (Harness.Sent s : h.sent()) {
				if (s.packet() instanceof ServerboundPlayerInputPacket p) last = p.input();
				if (s.packet() instanceof ServerboundContainerClickPacket) break;
			}
			assertTrue(last != null && !last.forward() && !last.backward() && !last.left() && !last.right() && !last.jump(), "clicked with keys down: " + last);
			// And walking resumes after.
			assertTrue(h.sent(ServerboundPlayerInputPacket.class).getLast().input().forward());
		}
	}

	@Test
	void aPlacementBeforeARespawnDoesNotHoldTheNewPlayersSprintBack() {
		try (Harness h = withItems()) {
			for (int x = -1; x <= 1; x++) for (int z = -1; z <= 30; z++) h.level.set(new BlockPos(x, 0, z), Blocks.STONE.defaultBlockState());
			Myriad.antiCheat().choose(AntiCheat.Profile.GRIM);
			// A placement late in one player's life, then a new one (a rejoin or a portal) counting its ticks from 0.
			h.player.tickCount = 5000;
			BlockPos above = new BlockPos(1, 1, 0);
			h.player.connection.send(new ServerboundUseItemOnPacket(InteractionHand.MAIN_HAND, new BlockHitResult(Vec3.atCenterOf(above), Direction.UP, above, false), 1));
			h.player.tickCount = 0;
			h.clearSent().keys("forward", "sprint").ticks(5);
			assertTrue(h.player.isSprinting(), "not sprinting");
			assertTrue(h.sent(ServerboundPlayerCommandPacket.class).stream().anyMatch(p -> p.getAction() == ServerboundPlayerCommandPacket.Action.START_SPRINTING),
				"no sprint start sent");
		}
	}

	/**
	 * Sprinting and placing every tick (the Printer), a click from the inventory (its swap, or Replenish's top-up), on a
	 * Grim that refuses a sprinting click but not held keys (as a 1.21.1 client): the sprint is stopped for the click and
	 * started again in the same tick, and you never slow to a walk. Held back as a fresh start after a placement, it cost
	 * a tick or two at walking speed for every click.
	 */
	@Test
	void aClickWhilePlacingKeepsTheSprint() {
		try (Harness h = withItems()) {
			Fields.set(JoinedVersion.get(), "resolvedFor", h.player.connection.getConnection());
			Fields.set(JoinedVersion.get(), "protocol", 767);
			h.onClose(() -> Fields.set(JoinedVersion.get(), "resolvedFor", null));
			int[] click = sprintClickWhilePlacing(h);
			assertTrue(click[1] == 1, "no sprint stop with the click: " + click[1]);
			assertTrue(click[2] == 1, "sprint not started again in the click's tick: " + click[2]);
			assertEquals(0, click[3], "walked " + click[3] + " ticks after the click");
		}
	}

	/** The same on 2b2t, whose Grim takes a click while you sprint: no sprint stop at all, two packets fewer a click. */
	@Test
	void onTwoBTwoTAClickWhileSprintingSendsNoSprintPackets() {
		try (Harness h = withItems()) {
			Fields.set(h.player.connection, "serverData", new net.minecraft.client.multiplayer.ServerData("2b2t", "2b2t.org", net.minecraft.client.multiplayer.ServerData.Type.OTHER));
			int[] click = sprintClickWhilePlacing(h);
			assertEquals(0, click[1], "sprint stopped for the click on 2b2t");
			assertEquals(0, click[2], "sprint started for the click on 2b2t");
			assertEquals(0, click[3], "walked " + click[3] + " ticks after the click");
		}
	}

	/**
	 * Sprints along a floor placing every tick, then clicks once from the inventory. Returns the click's tick, the sprint
	 * stops and starts sent in that tick, and the ticks after it spent not sprinting.
	 */
	private static int[] sprintClickWhilePlacing(Harness h) {
		for (int x = -1; x <= 1; x++) for (int z = -1; z <= 60; z++) h.level.set(new BlockPos(x, 0, z), Blocks.STONE.defaultBlockState());
		Myriad.antiCheat().choose(AntiCheat.Profile.GRIM);
		h.give(9, new ItemStack(Items.DIAMOND, 3)).keys("forward", "sprint").ticks(5);
		assertTrue(h.player.isSprinting(), "not sprinting before the click");
		BlockPos above = new BlockPos(1, 1, 0);
		boolean[] moved = {false};
		h.everyTick(() -> {
			h.player.connection.send(new ServerboundUseItemOnPacket(InteractionHand.MAIN_HAND,
				new BlockHitResult(Vec3.atCenterOf(above), Direction.UP, above, false), 1));
			if (!moved[0] && h.currentTick() > 8 && Myriad.inventory().prepareClick()) moved[0] = Myriad.inventory().move(9, 8);
		});
		int walked = 0;
		for (int t = 0; t < 12; t++) {
			h.tick();
			if (moved[0] && !h.player.isSprinting()) walked++;
		}
		assertTrue(moved[0], "the click never went");
		int clickTick = -1;
		for (Harness.Sent sent : h.sent()) if (sent.packet() instanceof ServerboundContainerClickPacket) {
			clickTick = sent.tick();
			break;
		}
		int stops = 0, starts = 0;
		for (Harness.Sent sent : h.sent()) {
			if (sent.tick() != clickTick || !(sent.packet() instanceof ServerboundPlayerCommandPacket p)) continue;
			if (p.getAction() == ServerboundPlayerCommandPacket.Action.STOP_SPRINTING) stops++;
			if (p.getAction() == ServerboundPlayerCommandPacket.Action.START_SPRINTING) starts++;
		}
		return new int[] {clickTick, stops, starts, walked};
	}

	@Test
	void arrangeSortsYourOwnInventoryAndLeavesTheHotbar() {
		try (Harness h = Harness.start()) {
			Myriad.antiCheat().choose(AntiCheat.Profile.VANILLA);
			h.standAt(0.5, 1, 0.5, 0, 0);
			h.give(0, new ItemStack(Items.DIAMOND_SWORD));
			h.give(12, new ItemStack(Items.DIRT, 3)).give(20, new ItemStack(Items.STONE, 7)).give(30, new ItemStack(Items.DIRT, 5));
			int[] main = java.util.stream.IntStream.range(9, 36).toArray();
			List<ItemStack> layout = new java.util.ArrayList<>();
			for (int i = 0; i < 27; i++) layout.add(i == 0 ? new ItemStack(Items.DIRT, 8) : i == 1 ? new ItemStack(Items.STONE, 7) : ItemStack.EMPTY);
			var done = Myriad.inventory().arrange(dev.myriadclient.api.service.Containers.Arrangement.of(main, layout));
			for (int t = 0; t < 200 && !done.isDone(); t++) h.tick();
			assertTrue(done.isDone() && done.join(), "not arranged: " + done);
			var inv = h.player.getInventory();
			assertTrue(inv.getItem(9).is(Items.DIRT) && inv.getItem(9).getCount() == 8, "slot 9 holds " + inv.getItem(9));
			assertTrue(inv.getItem(10).is(Items.STONE) && inv.getItem(10).getCount() == 7, "slot 10 holds " + inv.getItem(10));
			assertTrue(inv.getItem(0).is(Items.DIAMOND_SWORD));
			assertTrue(h.player.inventoryMenu.getCarried().isEmpty());
		}
	}
}
