package dev.myriadclient.harness;

import dev.myriadclient.api.Myriad;
import dev.myriadclient.api.build.Blueprint;
import dev.myriadclient.api.build.Target;
import dev.myriadclient.api.job.Job;
import dev.myriadclient.api.job.Steps;
import dev.myriadclient.api.service.AntiCheat;
import dev.myriadclient.api.service.Building;
import dev.myriadclient.api.service.Placement;
import dev.myriadclient.impl.mixin.BlockItemAccessor;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Input;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ScaffoldingBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Scaffolding placed the way players build it: a hanging run carried on from one rooted block by clicking the top of
 * the run (the new one goes on at its end), past reach, and a tower carried up by clicking a side lower down.
 */
class ScaffoldingHarnessTest {
	/** The scaffolding rooted on the edge of the floor; the run hangs off it east, over nothing. */
	private static final BlockPos ROOT = new BlockPos(0, 1, 0);

	/** A floor west of x 1 (the edge under {@link #ROOT}), the player on it facing east, scaffolding in hand. */
	private static Harness overTheEdge(AntiCheat.Profile profile, double standX) {
		Harness h = Harness.start();
		Myriad.antiCheat().choose(profile);
		for (int x = -6; x <= 9; x++) {
			for (int z = -3; z <= 3; z++) {
				h.level.set(new BlockPos(x, 0, z), x <= 0 ? Blocks.STONE.defaultBlockState() : Blocks.AIR.defaultBlockState());
				for (int y = 1; y <= 5; y++) h.level.set(new BlockPos(x, y, z), Blocks.AIR.defaultBlockState());
			}
		}
		h.level.set(ROOT, scaffolding(0));
		h.standAt(standX, 1, 0.5, Direction.EAST.toYRot(), 40).give(0, new ItemStack(Items.SCAFFOLDING, 64));
		return h;
	}

	private static BlockState scaffolding(int distance) {
		return Blocks.SCAFFOLDING.defaultBlockState().setValue(ScaffoldingBlock.DISTANCE, distance).setValue(ScaffoldingBlock.BOTTOM, false);
	}

	/** The run east of the root, {@code length} long. */
	private static void run(Harness h, int length) {
		for (int i = 1; i <= length; i++) h.level.set(ROOT.east(i), scaffolding(i));
	}

	@Test
	void theRunGoesOnByClickingTheTopOfItWithoutSneakingWhereLooksAreChecked() {
		try (Harness h = overTheEdge(AntiCheat.Profile.GRIM, -0.5)) {
			run(h, 2);
			BlockPos target = ROOT.east(3);
			Placement.Solution s = Myriad.placement().solve(target, scaffolding(3), 0, Placement.Options.forServer());
			Placement.Click click = s.click();
			assertNotNull(click, "no click: " + s.check());
			assertFalse(click.sneak(), "sneaked: " + click);
			BlockPos clicked = click.hit().getBlockPos();
			assertTrue(h.level.getBlockState(clicked).is(Blocks.SCAFFOLDING), "clicked " + clicked);
			assertNotEquals(target.below(), clicked);
			BlockState placed = place(h.player, click);
			assertNotNull(placed, "the click put nothing there: " + click);
			assertTrue(placed.is(Blocks.SCAFFOLDING));
		}
	}

	@Test
	void aRunIsCarriedOnPastReachByClickingTheEndInReach() {
		try (Harness h = overTheEdge(AntiCheat.Profile.VANILLA, -1.5)) {
			run(h, 4);
			BlockPos target = ROOT.east(5);
			assertTrue(h.player.getEyePosition().distanceTo(net.minecraft.world.phys.Vec3.atCenterOf(target)) > 6, "the target is in reach");
			Placement.Attempt[] a = new Placement.Attempt[1];
			Placement.Solution[] s = new Placement.Solution[1];
			h.onTick(() -> {
				s[0] = Myriad.placement().solve(target, scaffolding(5), 0, Placement.Options.forServer());
				if (s[0].found()) a[0] = Myriad.placement().place(this, s[0].click(), 0, Placement.Options.forServer());
			}).tick();
			assertTrue(s[0].found(), "no click: " + s[0].check());
			assertTrue(a[0].sent(), "refused: " + a[0].check());
			List<ServerboundUseItemOnPacket> sent = h.sent(ServerboundUseItemOnPacket.class);
			assertEquals(1, sent.size());
			BlockPos clicked = sent.getFirst().hitResult().getBlockPos();
			assertTrue(clicked.getX() >= ROOT.getX() && clicked.getX() < target.getX() && clicked.getY() == ROOT.getY(), "clicked " + clicked);
			assertTrue(h.level.getBlockState(target).is(Blocks.SCAFFOLDING), "the client didn't show it at the end of the run");
		}
	}

	@Test
	void aTowerGoesUpByClickingASideLowerDown() {
		try (Harness h = overTheEdge(AntiCheat.Profile.GRIM, -1.5)) {
			h.level.set(ROOT.above(), scaffolding(0));
			h.level.set(ROOT.above(2), scaffolding(0));
			BlockPos target = ROOT.above(3);
			Placement.Solution s = Myriad.placement().solve(target, scaffolding(0), 0, Placement.Options.forServer());
			Placement.Click click = s.click();
			assertNotNull(click, "no click: " + s.check());
			assertFalse(click.sneak(), "sneaked: " + click);
			assertTrue(click.hit().getDirection().getAxis().isHorizontal(), "not a side: " + click);
			BlockState placed = place(h.player, click);
			assertNotNull(placed, "the click put nothing there: " + click);
		}
	}

	@Test
	void nothingGoesSevenFromSupport() {
		try (Harness h = overTheEdge(AntiCheat.Profile.VANILLA, -0.5)) {
			run(h, 6);
			Placement.Solution s = Myriad.placement().solve(ROOT.east(7), scaffolding(6), 0, Placement.Options.forServer());
			assertFalse(s.found(), "a click for a block that would fall: " + s.click());
		}
	}

	@Test
	void aBuildHangsAWholeRunFromWhereItsRooted() {
		try (Harness h = overTheEdge(AntiCheat.Profile.VANILLA, -1.5)) {
			Map<BlockPos, Target> blocks = new HashMap<>();
			for (int i = 1; i <= 6; i++) blocks.put(ROOT.east(i), Target.exact(Blocks.SCAFFOLDING.defaultBlockState()));
			Job<Void> job = Myriad.jobs().start("builder", Steps.build(Blueprint.of(blocks), Building.Options.forServer()));
			int acked = 0;
			for (int t = 0; t < 80 && job.state().isActive(); t++) {
				h.tick();
				// The server keeps each: what the client shows goes back to it as the server's, then each click is answered.
				for (BlockPos pos : blocks.keySet()) {
					BlockState shown = h.level.getBlockState(pos);
					if (shown.is(Blocks.SCAFFOLDING)) h.serverBlock(pos, shown);
				}
				List<ServerboundUseItemOnPacket> sent = h.sent(ServerboundUseItemOnPacket.class);
				for (; acked < sent.size(); acked++) h.ack(sent.get(acked).sequence());
			}
			for (BlockPos pos : blocks.keySet()) assertTrue(h.level.getBlockState(pos).is(Blocks.SCAFFOLDING), "nothing at " + pos);
			assertEquals(Job.State.DONE, job.state(), "why: " + job.why());
		}
	}

	/** What {@code click} puts at its position, made as the server would see it: with its look (or the player's) and sneak. */
	private static BlockState place(LocalPlayer player, Placement.Click click) {
		BlockItem item = (BlockItem) Items.SCAFFOLDING;
		if (click.turns()) {
			player.setYRot(click.yaw());
			player.setXRot(click.pitch());
		}
		Input real = player.input.keyPresses;
		player.input.keyPresses = new Input(false, false, false, false, false, click.sneak(), false);
		try {
			BlockPlaceContext ctx = new BlockPlaceContext(player, InteractionHand.MAIN_HAND, new ItemStack(item), click.hit());
			if (!ctx.canPlace()) return null;
			BlockPlaceContext updated = item.updatePlacementContext(ctx);
			if (updated == null || !updated.getClickedPos().equals(click.pos())) return null;
			return ((BlockItemAccessor) item).myriad$placementState(updated);
		} finally {
			player.input.keyPresses = real;
		}
	}
}
