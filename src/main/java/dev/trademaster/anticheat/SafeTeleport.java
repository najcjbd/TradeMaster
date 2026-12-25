package dev.trademaster.anticheat;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Server-friendly replacement for the single-packet teleport. It walks the CLIENT and
 * the SERVER together in small steps, so the server sees a normal player movement
 * instead of a multi-block jump and the client never sends a stale position that snaps
 * the server back.
 *
 * <p>The caller starts a teleport and returns RUNNING; {@link #tick()} is driven from
 * the controller once per tick, and the phase action continues only after arrival.
 * The target is snapped to a standable floor and the path is validated before moving.
 * The position reaches the server through the vanilla client's own position packet
 * (one packet per tick, with its last-sent tracking intact) and the phase is only
 * released one tick AFTER the final step, so the server has the arrival before any
 * interaction is sent and a 26.3 server never sees two position packets in one tick.
 */
public final class SafeTeleport {

	private static final double MAX_STEP = 0.2;
	/** The item pickup box is the player's bounding box inflated by (1, 0.5, 1); keep the
	 * chosen stand position well inside that so arriving on a drop really picks it up. */
	private static final double STAND_RADIUS = 1.0;
	/** A floor only supports the player if it is right under the feet; an earlier 0.65
	 * scan accepted positions floating in the air and made the server report
	 * "standing on air". */
	private static final double FLOOR_SUPPORT_DEPTH = 0.05;
	/** Extra clearance kept from pushable entities (villagers, minecarts, ...), so a
	 * teleport never lands or passes overlapping them and pushes them off the rig. */
	private static final double ENTITY_CLEARANCE = 0.15;

	private static @Nullable SafeTeleport active = null;

	private final LocalPlayer player;
	private final MovementGuard guard;
	private final List<Vec3> path;
	private final @Nullable Runnable after;
	private final boolean prevNoGravity;
	private int index = 1;
	/** Final step was applied; the vanilla position packet goes out on the next client
	 * tick, so the continuation runs one tick later. */
	private boolean settling = false;

	private SafeTeleport(LocalPlayer player, MovementGuard guard, List<Vec3> path,
			@Nullable Runnable after) {
		this.player = player;
		this.guard = guard;
		this.path = path;
		this.after = after;
		this.prevNoGravity = player.isNoGravity();
	}

	public static boolean isActive() {
		return active != null;
	}

	/** Starts a safe teleport; false means the caller should skip/retry this teleport. */
	public static boolean start(Vec3 target, MovementGuard guard, @Nullable Runnable after) {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		if (player == null || mc.level == null || mc.getConnection() == null || active != null) {
			return false;
		}
		Vec3 to = standPos(mc, player, target);
		if (to == null) {
			dev.trademaster.core.RerollController.debug("safe-tp: no stand position for " + target);
			return false;
		}
		Vec3 from = player.position();
		if (from.distanceTo(to) < 0.01) {
			if (after != null) after.run();
			return true;
		}
		List<Vec3> path = planPath(mc, player, from, to);
		if (path == null) {
			dev.trademaster.core.RerollController.debug("safe-tp: no clear path " + from + " -> " + to);
			return false;
		}
		active = new SafeTeleport(player, guard, path, after);
		guard.permitTp(from);
		player.setNoGravity(true);
		dev.trademaster.core.RerollController.debug(
				"safe-tp: " + from + " -> " + to + " in " + (path.size() - 1) + " steps");
		return true;
	}

	/** Unsafe single-packet teleport (safeTp off): one jump step sent through the
	 * vanilla position packet (so the client/server stay in sync and no duplicate
	 * packet is emitted), snapped to a standable spot and validated before sending;
	 * false when the straight line is blocked or no stand position exists. */
	public static boolean startInstant(Vec3 target, MovementGuard guard, @Nullable Runnable after) {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		if (player == null || mc.level == null || mc.getConnection() == null || active != null) {
			return false;
		}
		Vec3 to = standPos(mc, player, target);
		if (to == null) {
			dev.trademaster.core.RerollController.debug("raw-tp: no stand position for " + target);
			return false;
		}
		Vec3 from = player.position();
		if (from.distanceTo(to) < 0.01) {
			if (after != null) after.run();
			return true;
		}
		List<Vec3> check = new ArrayList<>();
		check.add(from);
		addSegment(check, from, to);
		if (!validatePath(mc, player, check)) {
			dev.trademaster.core.RerollController.debug("raw-tp: blocked " + from + " -> " + to);
			return false;
		}
		// one jump step: the server receives a single position packet at `to` via the
		// vanilla client (not a multi-tick path)
		List<Vec3> path = new ArrayList<>();
		path.add(from);
		path.add(to);
		active = new SafeTeleport(player, guard, path, after);
		guard.permitTp(from);
		dev.trademaster.core.RerollController.debug("raw-tp: " + from + " -> " + to);
		return true;
	}

	/** Last-resort restore for abort/stop: places client and server at the target stand
	 * position without requiring a clear straight line (used only when the run is being
	 * torn down and there is no safe path to finish). */
	public static boolean force(Vec3 target, MovementGuard guard) {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		if (player == null || mc.level == null || mc.getConnection() == null) {
			return false;
		}
		Vec3 to = standPos(mc, player, target);
		if (to == null) to = target;
		player.setPos(to.x, to.y, to.z);
		player.setDeltaMovement(Vec3.ZERO);
		player.fallDistance = 0.0f;
		player.setOnGround(false);
		guard.permitTp(to);
		return true;
	}

	/** Advances one tick; true once the teleport has arrived (and ran its continuation). */
	public static boolean tick() {
		SafeTeleport teleport = active;
		if (teleport == null) return true;
		if (teleport.settling) {
			// The vanilla client sent the final position during this tick; now it is safe
			// to let the phase interact from there. Restore gravity only here and give
			// the movement guard a short landing grace.
			active = null;
			teleport.player.setNoGravity(teleport.prevNoGravity);
			teleport.guard.finishTp(teleport.player.position());
			dev.trademaster.core.RerollController.debug("safe-tp: arrived " + teleport.player.position());
			if (teleport.after != null) teleport.after.run();
			return true;
		}
		Vec3 next = teleport.path.get(teleport.index);
		boolean last = teleport.index == teleport.path.size() - 1;
		// Move the client only; LocalPlayer.sendPosition() (driven by Minecraft#tick) sends
		// exactly this position to the server next tick, keeping its last-sent bookkeeping,
		// rotation and onGround handling intact. Never claim onGround here: the real landing
		// is reported by the client's own physics on the settle tick.
		teleport.player.setPos(next.x, next.y, next.z);
		teleport.player.setDeltaMovement(Vec3.ZERO);
		teleport.player.fallDistance = 0.0f;
		teleport.player.setOnGround(false);
		teleport.guard.permitTp(next);
		teleport.index++;
		if (last) {
			teleport.settling = true;
		}
		return false;
	}

	/** Drops an in-flight safe teleport without moving further (stop/abort). */
	public static void abort() {
		if (active != null) {
			active.player.setNoGravity(active.prevNoGravity);
			dev.trademaster.core.RerollController.debug("safe-tp: aborted at " + active.player.position());
		}
		active = null;
	}

	/** A standable position at the target x/z, preferring the player's current floor. */
	private static @Nullable Vec3 standPos(Minecraft mc, LocalPlayer player, Vec3 desired) {
		double baseY = Math.floor(desired.y);
		List<Double> ys = new ArrayList<>();
		ys.add(player.getY());
		ys.add(desired.y);
		ys.add(baseY);
		ys.add(baseY + 0.5);
		ys.add(baseY + 1.0);
		ys.add(baseY - 0.5);
		Vec3 best = null;
		double bestDistance = Double.MAX_VALUE;
		int maxRing = (int) Math.ceil(STAND_RADIUS / 0.5);
		for (int ring = 0; ring <= maxRing; ring++) {
			double radius = ring * 0.5;
			for (int dx = -ring; dx <= ring; dx++) {
				for (int dz = -ring; dz <= ring; dz++) {
					if (ring > 0 && Math.abs(dx) != ring && Math.abs(dz) != ring) continue;
					double x = desired.x + dx * 0.5;
					double z = desired.z + dz * 0.5;
					List<Double> columnYs = new ArrayList<>(ys);
					addSurfaceHeights(mc, x, z, (int) baseY, columnYs);
					for (double y : columnYs) {
						// feet more than 0.7 above the item fall outside its vertical pickup range
						if (y - desired.y > 0.7) continue;
						Vec3 candidate = new Vec3(x, y, z);
						double distance = candidate.distanceTo(desired);
						if (distance > STAND_RADIUS || distance >= bestDistance) continue;
						if (canStand(mc, player, candidate)) {
							best = candidate;
							bestDistance = distance;
						}
					}
				}
			}
		}
		return best;
	}

	/** Adds the exact top heights of collidable blocks in this column around the target
	 * (slabs, carpets, snow layers...), so the stand position lands on the real surface
	 * instead of an approximate whole-block height. */
	private static void addSurfaceHeights(Minecraft mc, double x, double z, int baseY, List<Double> out) {
		int bx = (int) Math.floor(x);
		int bz = (int) Math.floor(z);
		for (int by = baseY - 1; by <= baseY + 2; by++) {
			BlockPos pos = new BlockPos(bx, by, bz);
			var shape = mc.level.getBlockState(pos).getCollisionShape(mc.level, pos);
			if (!shape.isEmpty()) {
				out.add(pos.getY() + shape.max(Direction.Axis.Y));
			}
		}
	}

	private static @Nullable List<Vec3> planPath(Minecraft mc, LocalPlayer player, Vec3 from, Vec3 to) {
		// 1. straight line: the shortest, least visible route and unaffected by low ceilings
		List<Vec3> candidate = new ArrayList<>();
		candidate.add(from);
		addSegment(candidate, from, to);
		if (validatePath(mc, player, candidate)) return candidate;

		// 2. jump arcs above one/two-block obstacles (the old route; kept as fallback)
		double maxY = Math.max(from.y, to.y);
		for (double lift : new double[]{1.0, 2.0}) {
			candidate = arcPath(from, to, maxY + lift);
			if (validatePath(mc, player, candidate)) return candidate;
		}

		// 3. sideways detours around obstacles the direct line hits
		Vec3 flat = new Vec3(to.x - from.x, 0.0, to.z - from.z);
		double len = Math.sqrt(flat.x * flat.x + flat.z * flat.z);
		double nx;
		double nz;
		if (len < 1.0E-4) {
			nx = 1.0;
			nz = 0.0;
		} else {
			nx = -flat.z / len;
			nz = flat.x / len;
		}
		for (double lift : new double[]{0.0, 1.0}) {
			if (lift == 0.0 && Math.abs(from.y - to.y) > 0.1) continue;
			double y = lift == 0.0 ? from.y : maxY + lift;
			for (double offset : new double[]{1.0, -1.0, 2.0, -2.0}) {
				Vec3 mid = new Vec3((from.x + to.x) / 2.0 + nx * offset, y,
						(from.z + to.z) / 2.0 + nz * offset);
				candidate = new ArrayList<>();
				candidate.add(from);
				addSegment(candidate, from, mid);
				addSegment(candidate, mid, to);
				if (validatePath(mc, player, candidate)) return candidate;
			}
		}
		return null;
	}

	private static List<Vec3> arcPath(Vec3 from, Vec3 to, double clearance) {
		List<Vec3> path = new ArrayList<>();
		path.add(from);
		Vec3 aboveFrom = new Vec3(from.x, clearance, from.z);
		Vec3 aboveTo = new Vec3(to.x, clearance, to.z);
		addSegment(path, from, aboveFrom);
		addSegment(path, aboveFrom, aboveTo);
		addSegment(path, aboveTo, to);
		return path;
	}

	private static boolean validatePath(Minecraft mc, LocalPlayer player, List<Vec3> path) {
		if (path.size() < 2) return false;
		for (int i = 1; i < path.size(); i++) {
			if (!canPass(mc, player, path.get(i), i == path.size() - 1)) {
				return false;
			}
		}
		return true;
	}

	private static void addSegment(List<Vec3> path, Vec3 from, Vec3 to) {
		double distance = from.distanceTo(to);
		if (distance < 1.0E-4) return;
		int steps = Math.max(1, (int) Math.ceil(distance / MAX_STEP));
		for (int i = 1; i <= steps; i++) {
			path.add(from.lerp(to, i / (double) steps));
		}
	}

	private static boolean canPass(Minecraft mc, LocalPlayer player, Vec3 position,
			boolean requireFloor) {
		if (mc.level == null) return false;
		AABB box = player.getBoundingBox().move(
				position.x - player.getX(), position.y - player.getY(), position.z - player.getZ());
		if (!mc.level.noCollision(box)) return false;
		if (entityBlocked(mc, player, box)) return false;
		return !requireFloor || hasFloor(mc, player, position);
	}

	/** True when the player box would overlap (or nearly overlap) a pushable entity.
	 * Item drops and XP orbs are excluded because pickup targets intentionally sit on
	 * them; every other pushable entity (villagers, minecarts, mobs, ...) must keep
	 * clearance, otherwise the player pushes it away on landing. */
	private static boolean entityBlocked(Minecraft mc, LocalPlayer player, AABB box) {
		AABB query = box.inflate(ENTITY_CLEARANCE);
		return !mc.level.getEntitiesOfClass(net.minecraft.world.entity.Entity.class, query,
				e -> e != player && e.isAlive() && !e.isSpectator() && e.isPushable()
						&& !(e instanceof net.minecraft.world.entity.item.ItemEntity)
						&& !(e instanceof net.minecraft.world.entity.ExperienceOrb)).isEmpty();
	}

	/** True when a collision shape sits directly under the feet (within a few centimetres),
	 * covering full blocks as well as slabs, carpets and the like. */
	private static boolean hasFloor(Minecraft mc, LocalPlayer player, Vec3 position) {
		AABB box = player.getBoundingBox().move(
				position.x - player.getX(),
				position.y - player.getY() - FLOOR_SUPPORT_DEPTH,
				position.z - player.getZ());
		return !mc.level.noCollision(box);
	}

	private static boolean canStand(Minecraft mc, LocalPlayer player, Vec3 position) {
		return canPass(mc, player, position, true);
	}
}
