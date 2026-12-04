package dev.myriadclient.harness;

import dev.myriadclient.api.Myriad;
import dev.myriadclient.api.player.Reach;
import dev.myriadclient.api.service.AntiCheat;
import dev.myriadclient.api.service.Breaking;
import dev.myriadclient.api.service.Placement;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Reach as Grim measures it, from every eye height it can't rule out (Grim 2.3.74's FarBreak, FarPlace and Reach), and as
 * the server does, from your real eyes with a block to spare. Standing at (0.7, 1, 0.5): real eyes 1.62 up, the lowest
 * Grim allows 0.4 up.
 */
class ReachHarnessTest {
	/** On the floor's level 4.3 out: 4.32 from the low eyes, 4.59 from your own. */
	private static final BlockPos FLOOR_FAR = new BlockPos(5, 0, 0);
	/** One lower, 3.7 out behind: 3.96 from the low eyes, 4.53 from your own. */
	private static final BlockPos LOWER_BEHIND = new BlockPos(-4, -1, 0);
	/** Two lower, 4.3 out: 4.92 even from the low eyes. */
	private static final BlockPos OUT_OF_REACH = new BlockPos(5, -2, 0);
	/** Straight below: 4.4 from the low eyes, but 5.62 from your own, past the server's 5.5. */
	private static final BlockPos FAR_BELOW = new BlockPos(0, -4, 0);

	private static Harness standing(AntiCheat.Profile profile) {
		Harness h = Harness.start();
		Myriad.antiCheat().choose(profile);
		for (int x = -1; x <= 1; x++) for (int z = -1; z <= 1; z++) h.level.set(new BlockPos(x, 0, z), Blocks.STONE.defaultBlockState());
		for (BlockPos p : List.of(FLOOR_FAR, LOWER_BEHIND, OUT_OF_REACH, FAR_BELOW)) h.level.set(p, Blocks.STONE.defaultBlockState());
		h.standAt(0.7, 1, 0.5, -90, 0).give(0, new ItemStack(Items.DIAMOND_PICKAXE));
		return h;
	}

	@Test
	void grimMeasuresFromEveryEyeHeightItCantRuleOutAndOthersFromYourOwn() {
		try (Harness h = standing(AntiCheat.Profile.GRIM)) {
			double[] heights = Reach.eyeHeights();
			assertEquals(1.62, heights[0], 1e-3, "your own first");
			assertTrue(Arrays.stream(heights).anyMatch(v -> Math.abs(v - 1.27) < 1e-3) && Arrays.stream(heights).anyMatch(v -> Math.abs(v - 0.4) < 1e-3),
				Arrays.toString(heights));
		}
		for (AntiCheat.Profile other : new AntiCheat.Profile[]{AntiCheat.Profile.VANILLA, AntiCheat.Profile.NCP}) {
			try (Harness h = standing(other)) {
				assertArrayEquals(new double[]{1.62}, Reach.eyeHeights(), 1e-3, other.name());
			}
		}
	}

	@Test
	void aBlockOnlyTheLowEyesReachIsInReachWhereGrimMeasuresFromThem() {
		try (Harness h = standing(AntiCheat.Profile.GRIM_2B2T)) {
			assertFalse(Reach.canReach(FLOOR_FAR, 4.5), "your own eyes shouldn't reach it");
			assertTrue(Reach.canReachFromAnyEyes(FLOOR_FAR, 4.5));
			Vec3 eyes = Reach.eyesFor(new AABB(FLOOR_FAR), 4.5);
			assertNotNull(eyes);
			assertEquals(1.4, eyes.y, 1e-6, "measured from the low eyes");
			assertTrue(Reach.canReachFromAnyEyes(LOWER_BEHIND, 4.5));
			assertTrue(Reach.canReachOutlineFromAnyEyes(LOWER_BEHIND, 4.5));
			assertFalse(Reach.canReachFromAnyEyes(OUT_OF_REACH, 4.5), "out of reach from every height");
			assertFalse(Reach.canReachFromAnyEyes(FAR_BELOW, 4.5), "past the server's own limit from your real eyes");
			// Your own eyes when they reach: nothing changes for what's near.
			assertEquals(h.player.getEyePosition(), Reach.eyesFor(new AABB(new BlockPos(2, 0, 0)), 4.5));
			BlockHitResult hit = Reach.hitFor(FLOOR_FAR, false, 4.5, eyes);
			assertNotNull(hit, "no click from the low eyes");
			assertTrue(eyes.distanceTo(hit.getLocation()) <= 4.5);
		}
		try (Harness h = standing(AntiCheat.Profile.VANILLA)) {
			assertFalse(Reach.canReachFromAnyEyes(FLOOR_FAR, 4.5), "only Grim measures from lower eyes");
		}
	}

	@Test
	void theBreakServiceTakesABlockOnlyTheLowEyesReach() {
		try (Harness h = standing(AntiCheat.Profile.GRIM_2B2T)) {
			assertEquals(Breaking.Check.OK, Myriad.breaking().check(FLOOR_FAR, Breaking.Options.forServer()));
			assertEquals(Breaking.Check.OUT_OF_RANGE, Myriad.breaking().check(OUT_OF_REACH, Breaking.Options.forServer()));
		}
		try (Harness h = standing(AntiCheat.Profile.VANILLA)) {
			assertEquals(Breaking.Check.OUT_OF_RANGE, Myriad.breaking().check(FLOOR_FAR, Breaking.Options.forServer()));
		}
	}

	@Test
	void anAwayFaceIsClickedWhereGrimMeasuresToTheClickedBlock() {
		// The floor out to x 4 and the space at 5 empty, with stone under it: that stone's top is just out of reach (4.54
		// from the low eyes), so the click goes on the east face of the floor block at 4, which points away from you. Its
		// block's near side is well in reach, which is what FarPlace measures.
		BlockPos cell = new BlockPos(5, 0, 0);
		for (AntiCheat.Profile profile : new AntiCheat.Profile[]{AntiCheat.Profile.GRIM_2B2T, AntiCheat.Profile.VANILLA}) {
			try (Harness h = standing(profile)) {
				for (int x = 2; x <= 4; x++) h.level.set(new BlockPos(x, 0, 0), Blocks.STONE.defaultBlockState());
				h.level.set(cell, Blocks.AIR.defaultBlockState());
				h.level.set(cell.below(), Blocks.STONE.defaultBlockState());
				h.give(0, new ItemStack(Items.STONE, 64));
				Placement.Attempt[] a = new Placement.Attempt[1];
				Placement.Options o = Placement.Options.forServer().withRotate(false).withVisibleFaces(false);
				h.onTick(() -> a[0] = Myriad.placement().place(this, cell, 0, o)).ticks(2);
				if (profile == AntiCheat.Profile.VANILLA) {
					assertEquals(Placement.Check.OUT_OF_RANGE, a[0].check(), "only Grim measures to the clicked block from lower eyes");
					continue;
				}
				assertTrue(a[0].sent(), "not sent: " + a[0].check());
				BlockHitResult hit = h.sent(ServerboundUseItemOnPacket.class).getFirst().hitResult();
				assertEquals(new BlockPos(4, 0, 0), hit.getBlockPos());
				assertEquals(Direction.EAST, hit.getDirection());
			}
		}
	}
}
