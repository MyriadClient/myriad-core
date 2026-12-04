package dev.myriadclient.api.player;

import dev.myriadclient.api.Myriad;
import dev.myriadclient.api.service.AntiCheat;
import dev.myriadclient.api.util.MathUtil;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.jetbrains.annotations.ApiStatus;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * What the player can reach and see, measured from the eyes as the server does. Ranges are the player's attribute
 * values (4.5 for blocks and 3 for entities in survival), so they follow creative mode and attribute changes.
 * <p>
 * An anti-cheat that simulates movement (Grim, 2b2t's) can't tell which pose you're in, so it measures every reach
 * check (placements, breaks, hits, and the faces they land on) from each height your eyes could be at, and takes the
 * nearest ({@link #eyeHeights()}). A block below you is then within reach from as low as 0.4 above your feet, a block
 * further than from your own eyes. The server's own check stays from your real eyes, with a block to spare. The
 * {@code ...FromAnyEyes} methods and {@link #eyesFor} measure that way; the others from your own eyes.
 */
public final class Reach {
	/**
	 * Heights above the feet Grim takes the eyes to be at, from 1.14 on: standing, sneaking, and swimming, gliding or
	 * crawling. Before 1.14 sneaking lowered them less; before 1.9 there was no low pose.
	 */
	private static final double[] GRIM_EYE_HEIGHTS = {1.62, 1.27, 0.4}, GRIM_EYE_HEIGHTS_BEFORE_1_14 = {1.62, 1.54, 0.4},
		GRIM_EYE_HEIGHTS_BEFORE_1_9 = {1.62, 1.54};

	private Reach() {
	}

	private static Minecraft mc() {
		return Minecraft.getInstance();
	}

	/** How far blocks can be reached from the eyes, in blocks (4.5 in survival, 5 in creative); 0 outside a world. */
	public static double blockRange() {
		return mc().player == null ? 0 : mc().player.blockInteractionRange();
	}

	/** How far entities can be hit from the eyes, in blocks (3 in survival, 5 in creative); 0 outside a world. */
	public static double entityRange() {
		return mc().player == null ? 0 : mc().player.entityInteractionRange();
	}

	/**
	 * The player's eye position this tick (not interpolated for the frame), where reach is measured from;
	 * {@link Vec3#ZERO} outside a world.
	 */
	public static Vec3 eyes() {
		return mc().player == null ? Vec3.ZERO : mc().player.getEyePosition();
	}

	/**
	 * Whether nothing solid lies between two points: a ray against blocks' collision shapes, fluids ignored (so grass
	 * and other blocks you walk through don't block it). False outside a world.
	 */
	public static boolean canSee(Vec3 from, Vec3 to) {
		if (mc().level == null || mc().player == null) return false;
		return mc().level.clip(new ClipContext(from, to, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, mc().player))
			.getType() == HitResult.Type.MISS;
	}

	/** Whether nothing solid lies between the eyes and {@code point}. */
	public static boolean canSee(Vec3 point) {
		return canSee(eyes(), point);
	}

	/** Whether {@code point} is within block reach of the eyes; false outside a world. */
	public static boolean canReach(Vec3 point) {
		return mc().player != null && eyes().distanceToSqr(point) <= blockRange() * blockRange();
	}

	/** Whether the server would accept hitting {@code entity} (its box within entity reach). */
	public static boolean canReach(Entity entity) {
		return mc().player != null && MathUtil.distanceTo(entity.getBoundingBox(), eyes()) <= entityRange();
	}

	/**
	 * Where a hit on {@code entity} within {@code range} is measured from: your own eyes if its box is in reach of them,
	 * otherwise the nearest of the other {@link #eyeHeights()} it's in reach of (the server allows hits well beyond the
	 * attribute, so only the anti-cheat's measure counts). Aim from there. Null if nothing reaches, or outside a world.
	 */
	@ApiStatus.AvailableSince("2.19")
	public static @Nullable Vec3 eyesFor(Entity entity, double range) {
		var p = mc().player;
		if (p == null) return null;
		AABB box = entity.getBoundingBox();
		double r2 = range * range;
		if (box.distanceToSqr(eyes()) <= r2) return eyes();
		Vec3 best = null;
		for (double h : eyeHeights()) {
			Vec3 e = new Vec3(p.getX(), p.getY() + h, p.getZ());
			double d = box.distanceToSqr(e);
			if (d > r2) continue;
			best = e;
			r2 = d;
		}
		return best;
	}

	/** Whether hitting {@code entity} is within entity reach from one of the {@link #eyeHeights()} (see {@link #eyesFor(Entity, double)}). */
	@ApiStatus.AvailableSince("2.19")
	public static boolean canReachFromAnyEyes(Entity entity) {
		return eyesFor(entity, entityRange()) != null;
	}

	/**
	 * Whether the block at {@code pos} is within reach of your own eyes: the nearest point of its block space is within
	 * block reach of them. Servers measure to that nearest point, so it's the whole reach a click on the block's near
	 * side gets, not a distance to its centre. Grim also measures from lower eyes: see
	 * {@link #canReachFromAnyEyes(BlockPos, double)}.
	 */
	public static boolean canReach(BlockPos pos) {
		return canReach(pos, blockRange());
	}

	/** {@link #canReach(BlockPos)} with a reach of {@code range}. */
	public static boolean canReach(BlockPos pos, double range) {
		return mc().player != null && new AABB(pos).distanceToSqr(eyes()) <= range * range;
	}

	/**
	 * The heights above your feet reach can be measured from, your own first: where the anti-cheat simulates movement
	 * ({@link AntiCheat.Profile#simulatesMovement()}, as Grim does), also every height it can't rule out (standing,
	 * sneaking, swimming or gliding, for the version you joined as, scaled with you); elsewhere only your own. Empty
	 * outside a world.
	 */
	@ApiStatus.AvailableSince("2.19")
	public static double[] eyeHeights() {
		var p = mc().player;
		if (p == null) return new double[0];
		double own = p.getEyeHeight();
		if (!AntiCheat.inEffect().simulatesMovement()) return new double[]{own};
		int protocol = Myriad.isReady() ? Myriad.antiCheat().joinedProtocol() : -1;
		double[] grim = protocol < 0 || protocol >= 477 ? GRIM_EYE_HEIGHTS : protocol >= 107 ? GRIM_EYE_HEIGHTS_BEFORE_1_14 : GRIM_EYE_HEIGHTS_BEFORE_1_9;
		double[] out = new double[grim.length + 1];
		out[0] = own;
		for (int i = 0; i < grim.length; i++) out[i + 1] = grim[i] * p.getScale();
		return out;
	}

	/**
	 * Where reach to {@code box} (part of a block) is measured from: your own eyes if it's within {@code range} of them,
	 * otherwise the nearest of the other {@link #eyeHeights()} it's within {@code range} of, as long as the server's own
	 * limit (block reach and one more, from your real eyes) holds too. Aim a click or a break's look from there. Null if
	 * nothing reaches, or outside a world.
	 */
	@ApiStatus.AvailableSince("2.19")
	public static @Nullable Vec3 eyesFor(AABB box, double range) {
		var p = mc().player;
		if (p == null) return null;
		Vec3 own = eyes();
		double r2 = range * range, d = box.distanceToSqr(own);
		if (d <= r2) return own;
		double limit = blockRange() + 1;
		if (d > limit * limit) return null;
		Vec3 best = null;
		for (double h : eyeHeights()) {
			Vec3 e = new Vec3(p.getX(), p.getY() + h, p.getZ());
			double dh = box.distanceToSqr(e);
			if (dh > r2) continue;
			best = e;
			r2 = dh;
		}
		return best;
	}

	/**
	 * Whether the anti-cheat and the server would take a click or a break on the block at {@code pos} within
	 * {@code range}: its block space is within reach from one of the {@link #eyeHeights()} (see {@link #eyesFor}).
	 */
	@ApiStatus.AvailableSince("2.19")
	public static boolean canReachFromAnyEyes(BlockPos pos, double range) {
		return eyesFor(new AABB(pos), range) != null;
	}

	/**
	 * {@link #canReachOutline(BlockPos, double)} from any of the {@link #eyeHeights()}: the eyes to measure the block's
	 * real outline from (a button or a torch is much smaller than its block space), or null if it's out of reach
	 * from all of them, or outside a world.
	 */
	@ApiStatus.AvailableSince("2.19")
	public static @Nullable Vec3 eyesForOutline(BlockPos pos, double range) {
		if (mc().level == null || mc().player == null) return null;
		// The server measures to the block space; a part of it can't be nearer than that.
		if (eyesFor(new AABB(pos), range) == null) return null;
		Vec3 best = null;
		double bestD = Double.MAX_VALUE;
		for (AABB b : outline(pos)) {
			Vec3 e = eyesFor(b, range);
			if (e == null) continue;
			double d = b.distanceToSqr(e);
			// Your own eyes whenever they reach a part: an aim from them needs no other height.
			if (e.equals(eyes())) return e;
			if (d < bestD) {
				best = e;
				bestD = d;
			}
		}
		return best;
	}

	/** Whether {@link #eyesForOutline} finds eyes that reach the block at {@code pos}. */
	@ApiStatus.AvailableSince("2.19")
	public static boolean canReachOutlineFromAnyEyes(BlockPos pos, double range) {
		return eyesForOutline(pos, range) != null;
	}

	/**
	 * Whether the block at {@code pos} can be hit within {@code range}, measured to its real outline: a bud, a button or
	 * a torch is much smaller than its block space, so it can be out of reach while {@link #canReach(BlockPos, double)}
	 * says yes, and then only faces pointing away are left, which servers that check clicks refuse. No rays: cheap
	 * enough to ask every tick.
	 */
	@ApiStatus.AvailableSince("2.5")
	public static boolean canReachOutline(BlockPos pos, double range) {
		if (mc().level == null || mc().player == null) return false;
		Vec3 e = eyes();
		double r2 = range * range;
		for (AABB b : outline(pos)) if (b.distanceToSqr(e) <= r2) return true;
		return false;
	}

	/** The block's outline at {@code pos} in world space, a full block if it has none. */
	private static List<AABB> outline(BlockPos pos) {
		VoxelShape shape = mc().level.getBlockState(pos).getShape(mc().level, pos);
		if (shape.isEmpty()) shape = Shapes.block();
		List<AABB> out = new ArrayList<>();
		for (AABB part : shape.toAabbs()) out.add(part.move(pos));
		return out;
	}

	/** The point on {@code entity}'s box closest to the eyes, where a hit or rotation should aim. */
	public static Vec3 aimPoint(Entity entity) {
		return MathUtil.closestPoint(entity.getBoundingBox(), eyes());
	}

	/** {@link #aimPoint(Entity)} from {@code eyes} (see {@link #eyesFor(Entity, double)}). */
	@ApiStatus.AvailableSince("2.19")
	public static Vec3 aimPoint(Entity entity, Vec3 eyes) {
		return MathUtil.closestPoint(entity.getBoundingBox(), eyes);
	}

	/** {@link #hitFor(BlockPos, boolean, double)} within block reach. */
	public static @Nullable BlockHitResult hitFor(BlockPos pos, boolean mustSee) {
		return hitFor(pos, mustSee, blockRange());
	}

	/**
	 * A click on the block at {@code pos} for opening, breaking or using it: the nearest point within {@code range}
	 * on the nearest face of its real outline (a slab's top is half way up), preferring faces you can see. Each face is
	 * tried at its point nearest the eyes (so the whole reach counts), then at its centre in case something hides the
	 * edge. With {@code mustSee}, only visible faces count (strict anti-cheats check this); without it, a hidden face
	 * still has to point towards the eyes, as servers that check clicks refuse one pointing away (any face does with the
	 * eyes inside the outline, where none can). Null if no face qualifies, or outside a world.
	 */
	public static @Nullable BlockHitResult hitFor(BlockPos pos, boolean mustSee, double range) {
		return hitFor(pos, mustSee, range, eyes());
	}

	/**
	 * {@link #hitFor(BlockPos, boolean, double)} measured and seen from {@code eyes}: one of the {@link #eyeHeights()},
	 * as {@link #eyesFor} or {@link #eyesForOutline} picks them, for a block only lower eyes reach.
	 */
	@ApiStatus.AvailableSince("2.19")
	public static @Nullable BlockHitResult hitFor(BlockPos pos, boolean mustSee, double range, Vec3 eyes) {
		if (mc().level == null || mc().player == null) return null;
		double r2 = range * range;
		BlockHitResult best = null, bestHidden = null, bestAway = null;
		double bestDist = Double.MAX_VALUE, bestHiddenDist = Double.MAX_VALUE, bestAwayDist = Double.MAX_VALUE;
		for (Direction face : Direction.values()) {
			for (Vec3 point : clickPoints(pos, face, false, eyes)) {
				double d = eyes.distanceToSqr(point);
				if (d > r2) continue;
				BlockHitResult hit = new BlockHitResult(point, face, pos, false);
				if (canSee(hit, eyes)) {
					if (d < bestDist) {
						best = hit;
						bestDist = d;
					}
				} else if (exposed(hit, eyes)) {
					if (d < bestHiddenDist) {
						bestHidden = hit;
						bestHiddenDist = d;
					}
				} else if (d < bestAwayDist) {
					bestAway = hit;
					bestAwayDist = d;
				}
			}
		}
		if (best != null || mustSee) return best;
		if (bestHidden != null) return bestHidden;
		return insideOutline(pos, eyes) ? bestAway : null;
	}

	private static boolean insideOutline(BlockPos pos, Vec3 point) {
		for (AABB b : outline(pos)) if (b.contains(point)) return true;
		return false;
	}

	/** How far a point is moved off the surface to check it's on the outside of the outline there. */
	private static final double PROBE = 0.01;
	/** Where across a face part the spread points sit, as shares of its width from one edge. */
	private static final double[] SPREAD = {0.2, 0.5, 0.8};

	/**
	 * Points where the block at {@code pos} can really be clicked on its side facing {@code face}: on its outline (a
	 * slab's top is half way up, a candle is a sliver in the middle, a stair has two tops), not the cube around it, and
	 * only where no other part of the block covers it. For each part of the outline with a side that way, its centre
	 * and its point nearest your eyes (a little in from the edges), and with {@code spread} a 3x3 grid over it too,
	 * for blocks where where you click matters (a slab's half, a door's hinge). For an empty space (air), the cube's.
	 * Empty outside a world, or if every part of that side is covered. Reach isn't checked.
	 */
	public static List<Vec3> clickPoints(BlockPos pos, Direction face, boolean spread) {
		return clickPoints(pos, face, spread, eyes());
	}

	private static List<Vec3> clickPoints(BlockPos pos, Direction face, boolean spread, Vec3 eyes) {
		List<Vec3> out = new ArrayList<>();
		if (mc().level == null) return out;
		VoxelShape shape = mc().level.getBlockState(pos).getShape(mc().level, pos);
		if (shape.isEmpty()) shape = Shapes.block();
		Direction.Axis axis = face.getAxis();
		Direction.Axis u = axis == Direction.Axis.X ? Direction.Axis.Y : Direction.Axis.X, v = axis == Direction.Axis.Z ? Direction.Axis.Y : Direction.Axis.Z;
		for (AABB part : shape.toAabbs()) {
			AABB b = part.move(pos);
			double at = face.getAxisDirection() == Direction.AxisDirection.POSITIVE ? b.max(axis) : b.min(axis);
			double u0 = b.min(u), u1 = b.max(u), v0 = b.min(v), v1 = b.max(v);
			double inset = Math.min(0.05, Math.min(u1 - u0, v1 - v0) / 4);
			addOutside(out, shape, pos, face, point(axis, at, u, (u0 + u1) / 2, v, (v0 + v1) / 2));
			addOutside(out, shape, pos, face, point(axis, at, u, Math.clamp(eyes.get(u), u0 + inset, u1 - inset), v, Math.clamp(eyes.get(v), v0 + inset, v1 - inset)));
			if (!spread) continue;
			for (double fu : SPREAD) {
				for (double fv : SPREAD) {
					if (fu != 0.5 || fv != 0.5) addOutside(out, shape, pos, face, point(axis, at, u, u0 + (u1 - u0) * fu, v, v0 + (v1 - v0) * fv));
				}
			}
		}
		return out;
	}

	/**
	 * Whether a look from your eyes at {@code hit}'s point would land on that face of that block: the face points
	 * towards you (you're past the plane it's in, a slab's top half way up) and nothing comes first, neither another
	 * block nor another face of this one (from above, a look at the top of a side face enters through the top). Reach
	 * isn't checked; false outside a world.
	 */
	public static boolean canSee(BlockHitResult hit) {
		return canSee(hit, eyes());
	}

	/** {@link #canSee(BlockHitResult)} from {@code e} rather than your own eyes. */
	@ApiStatus.AvailableSince("2.19")
	public static boolean canSee(BlockHitResult hit, Vec3 e) {
		if (mc().level == null || mc().player == null) return false;
		Vec3 p = hit.getLocation();
		if (!exposed(hit, e)) return false;
		BlockHitResult ray = mc().level.clip(new ClipContext(e, p, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, mc().player));
		return ray.getType() == HitResult.Type.MISS || ray.getBlockPos().equals(hit.getBlockPos()) && ray.getDirection() == hit.getDirection();
	}

	/** Whether the eyes at {@code e} are past the plane of {@code hit}'s face, so it points towards them. */
	private static boolean exposed(BlockHitResult hit, Vec3 e) {
		Vec3 p = hit.getLocation();
		return switch (hit.getDirection()) {
			case UP -> e.y > p.y;
			case DOWN -> e.y < p.y;
			case EAST -> e.x > p.x;
			case WEST -> e.x < p.x;
			case SOUTH -> e.z > p.z;
			case NORTH -> e.z < p.z;
		};
	}

	/** Adds {@code p} if it's on the outside of {@code shape}, facing {@code face}. */
	private static void addOutside(List<Vec3> out, VoxelShape shape, BlockPos pos, Direction face, Vec3 p) {
		Vec3 n = Vec3.atLowerCornerOf(face.getUnitVec3i());
		BlockHitResult hit = shape.clip(p.add(n.scale(PROBE)), p.subtract(n.scale(PROBE)), pos);
		if (hit != null && hit.getDirection() == face && hit.getLocation().distanceToSqr(p) < PROBE * PROBE * 4) out.add(p);
	}

	private static Vec3 point(Direction.Axis axis, double at, Direction.Axis u, double uValue, Direction.Axis v, double vValue) {
		double[] xyz = new double[3];
		xyz[axis.ordinal()] = at;
		xyz[u.ordinal()] = uValue;
		xyz[v.ordinal()] = vValue;
		return new Vec3(xyz[0], xyz[1], xyz[2]);
	}

	/**
	 * Whether {@code face} of the block at {@code pos} points towards the eyes (the eyes are past its plane). A face
	 * pointing away can't be seen however the player turns; servers that check clicks reject them. Measured against the
	 * full cube, not the block's real outline.
	 */
	public static boolean faceExposed(BlockPos pos, Direction face) {
		Vec3 e = eyes();
		return switch (face) {
			case UP -> e.y > pos.getY() + 1;
			case DOWN -> e.y < pos.getY();
			case EAST -> e.x > pos.getX() + 1;
			case WEST -> e.x < pos.getX();
			case SOUTH -> e.z > pos.getZ() + 1;
			case NORTH -> e.z < pos.getZ();
		};
	}

	/**
	 * Where looking along {@code yaw}/{@code pitch} from the eyes first meets the full block space at {@code pos},
	 * within {@code range}: the point and face a server would see you aiming at. Null if the look misses it (other
	 * blocks in the way aren't checked), or outside a world.
	 * Pass the server rotation ({@code Myriad.rotations().serverYaw()}) to check what an action will look like.
	 */
	public static @Nullable BlockHitResult rayHit(float yaw, float pitch, BlockPos pos, double range) {
		if (mc().player == null) return null;
		return rayHit(yaw, pitch, pos, range, eyes());
	}

	/** {@link #rayHit(float, float, BlockPos, double)} from {@code from} rather than your own eyes (Grim traces from each of the {@link #eyeHeights()}). */
	@ApiStatus.AvailableSince("2.19")
	public static @Nullable BlockHitResult rayHit(float yaw, float pitch, BlockPos pos, double range, Vec3 from) {
		Vec3 to = from.add(MathUtil.direction(yaw, pitch).scale(range));
		return AABB.clip(FULL_BLOCK, from, to, pos);
	}

	private static final List<AABB> FULL_BLOCK = List.of(new AABB(0, 0, 0, 1, 1, 1));
}
