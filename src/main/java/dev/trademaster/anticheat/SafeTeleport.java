package dev.trademaster.anticheat;

import net.minecraft.client.Minecraft;
import dev.trademaster.compat.McEntity;
import dev.trademaster.compat.McPackets;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Server-friendly replacement for the single-packet teleport. It walks the CLIENT and
 * the SERVER together in small steps, so the server sees a normal player movement
 * instead of a multi-block jump and the client never sends a stale position that snaps
 * the server back.
 *
 * <p>The caller starts a teleport and returns RUNNING; {@link #tick()} is driven from
 * the controller once per tick, and the phase action continues only after arrival.
 * The target is snapped to a standable floor and the path is validated against block
 * collisions (and, when requested for TP-to-item, pushable entities) before moving.
 * The position reaches the server through the vanilla client's own position packet
 * (one packet per tick, with its last-sent tracking intact) and the phase is only
 * released one tick AFTER the final step, so the server has the arrival before any
 * interaction is sent and a 26.3 server never sees two position packets in one tick.
 *
 * <p>On an integrated server, pushable entities near the path are snapshotted before
 * moving and restored when the teleport settles (client + integrated server). A remote
 * server is authoritative over its entities, so the client cannot repair a push there:
 * remote play therefore prefers entity-clear stand positions and paths for every safe
 * teleport (not only TP-to-item), avoiding villager/minecart displacement in the first
 * place. The block-only route remains the fallback when no entity-clear route exists;
 * any entity it does touch is then pushed back through small, closed-loop player steps
 * (server-authoritative collision) before the teleport hands control back.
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
	/** Extra clearance kept from pushable entities on an entity-avoiding path. */
	private static final double ENTITY_CLEARANCE = 0.15;
	/** How many client ticks to wait for the integrated-server entity restore task. */
	private static final int SERVER_RESTORE_WAIT_TICKS = 20;

	// Remote-server push-back (a remote server is authoritative; the client cannot set
	// its entities back, so the only legal way to undo an unavoidable push is moving the
	// player into the displaced entity from the opposite side and letting server physics
	// push it back). Everything is conservative and closed-loop on synced positions.
	private static final int PUSH_INITIAL_MIN_TICKS = 8;
	private static final int PUSH_INITIAL_MAX_TICKS = 40;
	private static final int PUSH_STABLE_TICKS = 4;
	private static final double PUSH_STABLE_EPS_SQR = 1.6E-5;
	private static final double PUSH_TOLERANCE = 0.08;
	private static final double PUSH_OVERLAP_DEPTH = 0.03;
	private static final int PUSH_HOLD_MAX_TICKS = 20;
	private static final double PUSH_MOVED_EPS_SQR = 4.0E-4;
	private static final double PUSH_STAGE_DISTANCE = 0.9;
	private static final double PUSH_RETREAT_DISTANCE = 1.1;
	private static final double PUSH_STEP = 0.2;
	private static final int PUSH_MAX_ROUNDS = 16;
	private static final int PUSH_ROUND_TICKS = 80;
	private static final int PUSH_RETREAT_TICKS = 12;
	private static final int PUSH_SYNC_MAX_TICKS = 30;
	private static final int PUSH_APPROACH_TICKS = 200;
	private static final int PUSH_TOTAL_TICKS = 1200;
	private static final int PUSH_MAX_RETURN_CYCLES = 2;

	/** Test hooks: treat the integrated server like a remote server, and/or force the
	 * block-only fallback path so the remote push-back branch is exercised. */
	static boolean forceRemoteForTest = false;
	static boolean forceFallbackForTest = false;

	private enum PushPhase { NONE, INITIAL_WAIT, NEXT_TARGET, APPROACH, PUSH, RETREAT, SYNC, DONE }

	private static @Nullable SafeTeleport active = null;
	/** 26.3 allows server-side only one position packet per client tick; the fall-reset
	 * nudge (target -> up -> target) is driven over client ticks instead of raw bursts. */
	private static @Nullable Vec3 fallResetTarget = null;
	private static int fallResetStage = 0;
	private static boolean fallResetPrevNoGravity = false;
	private static @Nullable ResourceKey<Level> fallResetDimension = null;

	private final LocalPlayer player;
	private final MovementGuard guard;
	private List<Vec3> path;
	private Vec3 destination;
	private final ResourceKey<Level> dimension;
	private final boolean remoteServer;
	private @Nullable Runnable after;
	private final boolean prevNoGravity;
	private final List<EntitySnapshot> entitySnapshots;
	private PushPhase pushPhase = PushPhase.NONE;
	private int pushTargetIndex = 0;
	private int pushRound = 0;
	private int pushBehindMisses = 0;
	private int pushReturnCycles = 0;
	private @Nullable Vec3 pushContactPoint = null;
	private @Nullable Vec3 pushHoldStartPos = null;
	private int pushHoldTicks = 0;
	private int pushPhaseTicks = 0;
	private int pushTotalTicks = 0;
	private int pushStableTicks = 0;
	private int pushRoundTicks = 0;
	private List<Vec3> pushLastPositions = new ArrayList<>();
	private @Nullable List<Vec3> pushPath = null;
	private int pushPathIndex = 1;
	private double pushFloorY = 0.0;
	private double pushDirX = 0.0;
	private double pushDirZ = 0.0;
	private @Nullable Vec3 pushRetreatPoint = null;
	private @Nullable Vec3 pushLastEntityPos = null;
	private volatile boolean serverRestoreDone = true;
	private boolean restoreStarted = false;
	private int settleWaitTicks = 0;
	private int index = 1;
	/** Final step was applied; the vanilla position packet goes out on the next client
	 * tick, so the continuation runs one tick later. */
	private boolean settling = false;
	/** abort() kept this instance alive only to push back already-touched entities. */
	private boolean pushbackOnly = false;

	private record EntitySnapshot(int id, Vec3 position, Vec3 velocity) {}

	private SafeTeleport(LocalPlayer player, MovementGuard guard, List<Vec3> path,
			@Nullable Runnable after, List<EntitySnapshot> entitySnapshots, boolean remoteServer,
			ResourceKey<Level> dimension) {
		this.player = player;
		this.guard = guard;
		this.path = path;
		this.destination = path.get(path.size() - 1);
		this.remoteServer = remoteServer;
		this.dimension = dimension;
		this.after = after;
		this.prevNoGravity = player.isNoGravity();
		this.entitySnapshots = entitySnapshots;
	}

	private static boolean isRemoteServer(Minecraft mc) {
		return forceRemoteForTest || mc.getSingleplayerServer() == null;
	}

	public static boolean isActive() {
		return active != null;
	}

	/** Safe teleport (small steps): block-collision-only on an integrated server, where
	 * touched entities are restored; entity-preferred on a remote server. */
	public static boolean start(Vec3 target, MovementGuard guard, @Nullable Runnable after) {
		return start(target, guard, after, false);
	}

	/** Starts a safe teleport; when {@code avoidEntities} is on, an entity-clear
	 * stand/path is preferred first and a block-only route is used as fallback. Remote
	 * servers always take the entity-clear pass first because their entities cannot be
	 * restored from the client. */
	public static boolean start(Vec3 target, MovementGuard guard, @Nullable Runnable after,
			boolean avoidEntities) {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		if (player == null || mc.level == null || mc.getConnection() == null || active != null
				|| fallResetTarget != null || player.isPassenger()) {
			return false;
		}
		Vec3 from = player.position();
		if (!forceFallbackForTest && (avoidEntities || isRemoteServer(mc))) {
			Vec3 safeTo = standPos(mc, player, target, true);
			if (safeTo != null) {
				if (from.distanceTo(safeTo) < 0.01) {
					if (after != null) after.run();
					return true;
				}
				List<Vec3> safePath = planPath(mc, player, from, safeTo, true);
				if (safePath != null) {
					return begin(mc, player, guard, appendFallResetTail(mc, player, safePath, safeTo),
							after, "safe-tp(entity-safe): ");
				}
			}
			// no entity-clear stand/path: fall back to the normal block-only route
		}
		Vec3 to = standPos(mc, player, target, false);
		if (to == null) {
			dev.trademaster.core.RerollController.debug("safe-tp: no stand position for " + target);
			return false;
		}
		if (from.distanceTo(to) < 0.01) {
			if (after != null) after.run();
			return true;
		}
		List<Vec3> path = planPath(mc, player, from, to, false);
		if (path == null) {
			dev.trademaster.core.RerollController.debug("safe-tp: no clear path " + from + " -> " + to);
			return false;
		}
		return begin(mc, player, guard, appendFallResetTail(mc, player, path, to), after, "safe-tp: ");
	}

	private static boolean begin(Minecraft mc, LocalPlayer player, MovementGuard guard,
			List<Vec3> path, @Nullable Runnable after, String label) {
		List<EntitySnapshot> snapshots = snapshotEntities(mc, player, path);
		active = new SafeTeleport(player, guard, path, after, snapshots, isRemoteServer(mc),
				mc.level.dimension());
		guard.permitTp(player.position());
		player.setNoGravity(true);
		dev.trademaster.core.RerollController.debug(
				label + player.position() + " in " + (path.size() - 1) + " steps");
		return true;
	}

	/** Unsafe single-packet teleport (safeTp off): one jump step sent through the
	 * vanilla position packet (so the client/server stay in sync and no duplicate
	 * packet is emitted), snapped to a standable spot and validated before sending;
	 * false when the straight line is blocked or no stand position exists. */
	public static boolean startInstant(Vec3 target, MovementGuard guard, @Nullable Runnable after) {
		return startInstant(target, guard, after, false);
	}

	public static boolean startInstant(Vec3 target, MovementGuard guard, @Nullable Runnable after,
			boolean avoidEntities) {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		if (player == null || mc.level == null || mc.getConnection() == null || active != null
				|| fallResetTarget != null || player.isPassenger()) {
			return false;
		}
		Vec3 from = player.position();
		if (!forceFallbackForTest && (avoidEntities || isRemoteServer(mc))) {
			Vec3 safeTo = standPos(mc, player, target, true);
			if (safeTo != null) {
				if (from.distanceTo(safeTo) < 0.01) {
					if (after != null) after.run();
					return true;
				}
				List<Vec3> check = new ArrayList<>();
				check.add(from);
				addSegment(check, from, safeTo);
				if (validatePath(mc, player, check, true)) {
					return beginInstant(mc, player, guard, from, safeTo, after);
				}
			}
		}
		Vec3 to = standPos(mc, player, target, false);
		if (to == null) {
			dev.trademaster.core.RerollController.debug("raw-tp: no stand position for " + target);
			return false;
		}
		if (from.distanceTo(to) < 0.01) {
			if (after != null) after.run();
			return true;
		}
		List<Vec3> check = new ArrayList<>();
		check.add(from);
		addSegment(check, from, to);
		if (!validatePath(mc, player, check, false)) {
			dev.trademaster.core.RerollController.debug("raw-tp: blocked " + from + " -> " + to);
			return false;
		}
		return beginInstant(mc, player, guard, from, to, after);
	}

	private static boolean beginInstant(Minecraft mc, LocalPlayer player, MovementGuard guard,
			Vec3 from, Vec3 to, @Nullable Runnable after) {
		// one jump step: the server receives a single position packet at `to` via the
		// vanilla client (not a multi-tick path)
		List<Vec3> path = new ArrayList<>();
		path.add(from);
		path.add(to);
		path = appendFallResetTail(mc, player, path, to);
		// The single move packet sweeps the straight segment, not just its endpoints:
		// sample it so entities crossed mid-jump are captured for restore/push-back too.
		List<Vec3> snapshotPath = new ArrayList<>();
		snapshotPath.add(from);
		addSegment(snapshotPath, from, to);
		for (int i = 2; i < path.size(); i++) snapshotPath.add(path.get(i));
		List<EntitySnapshot> snapshots = snapshotEntities(mc, player, snapshotPath);
		active = new SafeTeleport(player, guard, path, after, snapshots, isRemoteServer(mc),
				mc.level.dimension());
		guard.permitTp(from);
		player.setNoGravity(true);
		dev.trademaster.core.RerollController.debug("raw-tp: " + from + " -> " + to);
		return true;
	}

	/** Last-resort restore for abort/stop: places client and server at the target stand
	 * position without requiring a clear straight line (used only when the run is being
	 * torn down and there is no safe path to finish). */
	public static boolean force(Vec3 target, MovementGuard guard) {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		if (player == null || mc.level == null || mc.getConnection() == null
				|| player.isPassenger()) {
			return false;
		}
		Vec3 to = standPos(mc, player, target, false);
		if (to == null) to = target;
		if (active != null) {
			if (active.pushbackOnly) {
				active.destination = to;
				active.guard.permitTp(active.player.position());
				return true;
			}
			return false;
		}
		Vec3 from = player.position();
		if (from.distanceToSqr(to) < 1.0E-4) {
			guard.permitTp(to);
			sendFallResetPackets(mc, to);
			return true;
		}
		player.setPos(to.x, to.y, to.z);
		player.setDeltaMovement(Vec3.ZERO);
		player.fallDistance = 0.0f;
		player.setOnGround(false);
		guard.permitTp(to);
		// client fallDistance does not reset the SERVER's fall distance; a positive-dy
		// move packet does. Send target -> tiny up -> target so landing cannot hurt.
		sendFallResetPackets(mc, to);
		return true;
	}

	/** Advances one tick; true once the teleport has arrived (and ran its continuation). */
	public static boolean tick() {
		SafeTeleport teleport = active;
		if (teleport == null) return true;
		if (teleport.pushbackOnly && (teleport.player.isDeadOrDying()
				|| !dev.trademaster.compat.McEntity.level(teleport.player).dimension().equals(teleport.dimension))) {
			abandon();
			return true;
		}
		if (teleport.settling) {
			// On a remote server the client cannot set an entity back itself: if the
			// unavoidable fallback path touched something, push it back through normal
			// server-authoritative collision before finishing the teleport.
			if (teleport.remoteServer && !teleport.entitySnapshots.isEmpty()
					&& teleport.pushReturnCycles < PUSH_MAX_RETURN_CYCLES) {
				if (teleport.pushPhase == PushPhase.DONE) teleport.pushPhase = PushPhase.NONE;
				if (!teleport.tickRemotePushBack(Minecraft.getInstance())) return false;
			}
			// The vanilla client sent the final position during this tick. Restore touched
			// entities on the client immediately, schedule the integrated-server restore on
			// its own thread, and keep the teleport settling until that task has run so the
			// next phase cannot interact with a still-displaced villager/minecart.
			if (!teleport.restoreStarted) {
				teleport.restoreStarted = true;
				if (!teleport.remoteServer) {
					teleport.restoreClientEntities();
					if (teleport.queueServerRestore() && teleport.settleWaitTicks++ < SERVER_RESTORE_WAIT_TICKS) {
						return false;
					}
				}
			} else if (!teleport.remoteServer && !teleport.serverRestoreDone) {
				if (teleport.settleWaitTicks++ < SERVER_RESTORE_WAIT_TICKS) return false;
			}
			if (!teleport.remoteServer && teleport.serverRestoreDone) teleport.restoreClientEntities();
			teleport.entitySnapshots.clear();
			active = null;
			// a queued 26.3 fall-reset still owns gravity until its final stage
			teleport.player.setNoGravity(fallResetTarget == null ? teleport.prevNoGravity : true);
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
		Minecraft mc = Minecraft.getInstance();
		if (mc.level != null) {
			// Capture entities that walked into the already-validated path after it was
			// planned, before this step can push them. Never snapshot the current box:
			// an entity already touching us before the teleport must not be "restored".
			snapshotEntitiesAt(mc, teleport.player, next, teleport.entitySnapshots);
		}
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

	private boolean tickRemotePushBack(Minecraft mc) {
		LocalPlayer p = this.player;
		if (p == null || mc == null || mc.level == null) {
			this.pushPhase = PushPhase.DONE;
			this.entitySnapshots.clear();
			return true;
		}
		this.guard.permitTp(p.position());
		if (this.pushPhase == PushPhase.NONE) {
			this.pushPhase = PushPhase.INITIAL_WAIT;
			this.pushPhaseTicks = 0;
			this.pushTotalTicks = 0;
			this.pushTargetIndex = 0;
			this.pushStableTicks = 0;
			this.pushLastPositions.clear();
			for (EntitySnapshot snapshot : this.entitySnapshots) {
				Entity entity = mc.level.getEntity(snapshot.id());
				this.pushLastPositions.add(entity != null ? entity.position() : snapshot.position());
			}
			return false;
		}
		this.pushPhaseTicks++;
		this.pushTotalTicks++;
		if (this.pushTotalTicks > PUSH_TOTAL_TICKS) {
			dev.trademaster.core.RerollController.debug("safe-tp: push-back budget exhausted");
			return finishPushBack(mc, p);
		}
		switch (this.pushPhase) {
			case INITIAL_WAIT -> {
				boolean stable = true;
				for (int i = 0; i < this.entitySnapshots.size(); i++) {
					EntitySnapshot snapshot = this.entitySnapshots.get(i);
					Entity entity = mc.level.getEntity(snapshot.id());
					Vec3 now = entity != null ? entity.position() : snapshot.position();
					if (now.distanceToSqr(this.pushLastPositions.get(i)) > PUSH_STABLE_EPS_SQR) {
						stable = false;
					}
					this.pushLastPositions.set(i, now);
				}
				if (stable) this.pushStableTicks++;
				else this.pushStableTicks = 0;
				if ((this.pushPhaseTicks >= PUSH_INITIAL_MIN_TICKS
						&& this.pushStableTicks >= PUSH_STABLE_TICKS)
						|| this.pushPhaseTicks >= PUSH_INITIAL_MAX_TICKS) {
					this.pushPhase = PushPhase.NEXT_TARGET;
					this.pushPhaseTicks = 0;
					this.pushTargetIndex = 0;
				}
				return false;
			}
			case NEXT_TARGET -> {
				return nextPushTarget(mc, p);
			}
			case APPROACH -> {
				return tickPushApproach(mc, p);
			}
			case PUSH -> {
				return tickPushForward(mc, p);
			}
			case RETREAT -> {
				return tickPushRetreat(mc, p);
			}
			case SYNC -> {
				return tickPushSync(mc, p);
			}
			case DONE -> {
				return true;
			}
			case NONE -> {
				return false;
			}
		}
		return false;
	}

	private boolean nextPushTarget(Minecraft mc, LocalPlayer p) {
		if (this.pushTargetIndex >= this.entitySnapshots.size()) {
			return finishPushBack(mc, p);
		}
		EntitySnapshot snapshot = this.entitySnapshots.get(this.pushTargetIndex);
		Entity entity = mc.level.getEntity(snapshot.id());
		if (entity == null || !entity.isAlive()) {
			this.pushTargetIndex++;
			return false;
		}
		Vec3 cur = entity.position();
		double dx = snapshot.position().x - cur.x;
		double dz = snapshot.position().z - cur.z;
		double dist = Math.sqrt(dx * dx + dz * dz);
		double dy = Math.abs(snapshot.position().y - cur.y);
		if (dist <= PUSH_TOLERANCE && dy <= PUSH_TOLERANCE) {
			this.pushTargetIndex++;
			return false;
		}
		if (dy > PUSH_TOLERANCE) {
			dev.trademaster.core.RerollController.debug("safe-tp: push-back entity " + snapshot.id()
					+ " has vertical mismatch " + String.format("%.2f", dy) + ", cannot push back");
			this.pushTargetIndex++;
			return false;
		}
		this.pushRound = 0;
		this.pushBehindMisses = 0;
		this.pushContactPoint = null;
		this.pushHoldStartPos = null;
		this.pushPath = null;
		this.pushPhaseTicks = 0;
		return startPushApproach(mc, p, snapshot, entity);
	}

	private boolean startPushApproach(Minecraft mc, LocalPlayer p, EntitySnapshot snapshot, Entity entity) {
		Vec3 cur = entity.position();
		double dx = snapshot.position().x - cur.x;
		double dz = snapshot.position().z - cur.z;
		double dist = Math.sqrt(dx * dx + dz * dz);
		if (dist < 1.0E-4) {
			this.pushTargetIndex++;
			this.pushPhase = PushPhase.NEXT_TARGET;
			return false;
		}
		double ux = dx / dist;
		double uz = dz / dist;
		// The player must get behind the entity without crossing it; a staging point
		// just over one block back (or slightly off-axis if that spot is blocked) is
		// enough, and the approach path itself avoids all pushable entities.
		Vec3 stage = null;
		for (double back : new double[]{PUSH_STAGE_DISTANCE, 1.15, 1.35}) {
			for (double side : new double[]{0.0, 0.4, -0.4}) {
				Vec3 cand = new Vec3(cur.x - ux * back - uz * side, cur.y,
						cur.z - uz * back + ux * side);
				if (canStand(mc, p, cand, true)) {
					stage = cand;
					break;
				}
			}
			if (stage != null) break;
		}
		if (stage == null) {
			dev.trademaster.core.RerollController.debug("safe-tp: no push-back staging spot for entity " + snapshot.id());
			this.pushTargetIndex++;
			this.pushPhase = PushPhase.NEXT_TARGET;
			return false;
		}
		this.pushFloorY = stage.y;
		if (p.position().distanceToSqr(stage) < 0.0025) {
			// No walking needed; let tickPushApproach consume the one-point staged path
			// next tick instead of recursing straight into beginPushRound.
			List<Vec3> staged = new ArrayList<>();
			staged.add(p.position());
			this.pushPath = staged;
			this.pushPathIndex = 1;
			this.pushPhase = PushPhase.APPROACH;
			this.pushPhaseTicks = 0;
			return false;
		}
		List<Vec3> approach = planPath(mc, p, p.position(), stage, true);
		if (approach == null) {
			dev.trademaster.core.RerollController.debug("safe-tp: no push-back approach path for entity " + snapshot.id());
			this.pushTargetIndex++;
			this.pushPhase = PushPhase.NEXT_TARGET;
			return false;
		}
		this.pushPath = approach;
		this.pushPathIndex = 1;
		this.pushPhase = PushPhase.APPROACH;
		this.pushPhaseTicks = 0;
		return false;
	}

	private boolean tickPushApproach(Minecraft mc, LocalPlayer p) {
		if (this.pushPath == null) {
			Entity snapshotEntity = mc.level.getEntity(
					this.entitySnapshots.get(this.pushTargetIndex).id());
			if (snapshotEntity == null || !snapshotEntity.isAlive()) {
				this.pushTargetIndex++;
				this.pushPhase = PushPhase.NEXT_TARGET;
				this.pushPhaseTicks = 0;
				return false;
			}
			return startPushApproach(mc, p, this.entitySnapshots.get(this.pushTargetIndex), snapshotEntity);
		}
		if (this.pushPhaseTicks > PUSH_APPROACH_TICKS) {
			dev.trademaster.core.RerollController.debug("safe-tp: push-back approach timed out");
			this.pushTargetIndex++;
			this.pushPhase = PushPhase.NEXT_TARGET;
			this.pushPhaseTicks = 0;
			return false;
		}
		if (this.pushPathIndex >= this.pushPath.size()) {
			this.pushPath = null;
			Entity snapshotEntity = mc.level.getEntity(
					this.entitySnapshots.get(this.pushTargetIndex).id());
			if (snapshotEntity == null || !snapshotEntity.isAlive()) {
				this.pushTargetIndex++;
				this.pushPhase = PushPhase.NEXT_TARGET;
				this.pushPhaseTicks = 0;
				return false;
			}
			return beginPushRound(mc, p, this.entitySnapshots.get(this.pushTargetIndex), snapshotEntity);
		}
		Vec3 next = this.pushPath.get(this.pushPathIndex++);
		applyPushStep(mc, p, next);
		return false;
	}

	private boolean beginPushRound(Minecraft mc, LocalPlayer p, EntitySnapshot snapshot, Entity entity) {
		Vec3 cur = entity.position();
		double dx = snapshot.position().x - cur.x;
		double dz = snapshot.position().z - cur.z;
		double dist = Math.sqrt(dx * dx + dz * dz);
		if (dist < 0.01) {
			this.pushTargetIndex++;
			this.pushPhase = PushPhase.NEXT_TARGET;
			this.pushPhaseTicks = 0;
			return false;
		}
		this.pushDirX = dx / dist;
		this.pushDirZ = dz / dist;
		// Make sure the player really is behind the entity; otherwise a blind push
		// would move it the wrong way.
		double ox = p.getX() - cur.x;
		double oz = p.getZ() - cur.z;
		if (ox * this.pushDirX + oz * this.pushDirZ > -0.3) {
			if (++this.pushBehindMisses <= 3) {
				// The entity moved while we approached; route around it again instead of
				// abandoning its push-back.
				this.pushPath = null;
				this.pushPhase = PushPhase.APPROACH;
				this.pushPhaseTicks = 0;
				return false;
			}
			dev.trademaster.core.RerollController.debug("safe-tp: not behind entity for push-back");
			this.pushTargetIndex++;
			this.pushPhase = PushPhase.NEXT_TARGET;
			this.pushPhaseTicks = 0;
			return false;
		}
		this.pushRound++;
		this.pushRoundTicks = 0;
		this.pushHoldTicks = 0;
		this.pushHoldStartPos = null;
		// Stop just inside the collision distance and then stand still: the server
		// pushes the entity away for a few ticks until the boxes separate. Chasing it
		// every tick would keep accelerating it and overshoot on normal latency.
		double reach = (p.getBbWidth() + entity.getBbWidth()) * 0.5;
		double offset = Math.max(0.01, reach - PUSH_OVERLAP_DEPTH);
		this.pushContactPoint = new Vec3(cur.x - this.pushDirX * offset, this.pushFloorY,
				cur.z - this.pushDirZ * offset);
		this.pushPhase = PushPhase.PUSH;
		this.pushPhaseTicks = 0;
		return false;
	}

	private boolean tickPushForward(Minecraft mc, LocalPlayer p) {
		EntitySnapshot snapshot = this.entitySnapshots.get(this.pushTargetIndex);
		Entity entity = mc.level.getEntity(snapshot.id());
		if (entity == null || !entity.isAlive()) {
			this.pushTargetIndex++;
			this.pushPhase = PushPhase.NEXT_TARGET;
			this.pushPhaseTicks = 0;
			return false;
		}
		Vec3 cur = entity.position();
		double dx = snapshot.position().x - cur.x;
		double dz = snapshot.position().z - cur.z;
		double dist = Math.sqrt(dx * dx + dz * dz);
		if (dist <= PUSH_TOLERANCE || this.pushRoundTicks >= PUSH_ROUND_TICKS) {
			return stopPushRound();
		}
		Vec3 contact = this.pushContactPoint;
		if (contact == null) return stopPushRound();
		if (p.position().distanceToSqr(contact) > 0.0025) {
			Vec3 next = stepHorizontal(p.position(), contact, PUSH_STEP, this.pushFloorY);
			if (next.distanceToSqr(p.position()) > 1.0E-8) {
				if (!canPass(mc, p, next, true, false)) return stopPushRound();
				applyPushStep(mc, p, next);
			}
			this.pushRoundTicks++;
			return false;
		}
		// Stand still just inside collision range and let server collision push the
		// entity until it separates (or the hold budget ends).
		if (this.pushHoldStartPos == null) this.pushHoldStartPos = cur;
		this.pushHoldTicks++;
		boolean moved = cur.distanceToSqr(this.pushHoldStartPos) > PUSH_MOVED_EPS_SQR;
		if (!moved && this.pushHoldTicks < PUSH_HOLD_MAX_TICKS) {
			this.pushRoundTicks++;
			return false;
		}
		return stopPushRound();
	}

	private boolean stopPushRound() {
		this.pushRetreatPoint = null;
		this.pushPhase = PushPhase.RETREAT;
		this.pushPhaseTicks = 0;
		return false;
	}

	private boolean tickPushRetreat(Minecraft mc, LocalPlayer p) {
		EntitySnapshot snapshot = this.entitySnapshots.get(this.pushTargetIndex);
		Entity entity = mc.level.getEntity(snapshot.id());
		if (entity == null || !entity.isAlive()) {
			this.pushTargetIndex++;
			this.pushPhase = PushPhase.NEXT_TARGET;
			this.pushPhaseTicks = 0;
			return false;
		}
		if (this.pushRetreatPoint == null) {
			Vec3 cur = entity.position();
			double ax = p.getX() - cur.x;
			double az = p.getZ() - cur.z;
			double len = Math.sqrt(ax * ax + az * az);
			if (len < 0.01) {
				ax = -this.pushDirX;
				az = -this.pushDirZ;
				len = 1.0;
			}
			ax /= len;
			az /= len;
			this.pushRetreatPoint = new Vec3(cur.x + ax * PUSH_RETREAT_DISTANCE,
					this.pushFloorY, cur.z + az * PUSH_RETREAT_DISTANCE);
		}
		Vec3 wanted = this.pushRetreatPoint;
		Vec3 next = stepHorizontal(p.position(), wanted, PUSH_STEP, this.pushFloorY);
		if (p.position().distanceToSqr(wanted) < 0.0025
				|| this.pushPhaseTicks >= PUSH_RETREAT_TICKS
				|| p.position().distanceToSqr(next) < 1.0E-8) {
			this.pushLastEntityPos = null;
			this.pushStableTicks = 0;
			this.pushPhase = PushPhase.SYNC;
			this.pushPhaseTicks = 0;
			return false;
		}
		if (canPass(mc, p, next, true, false)) {
			applyPushStep(mc, p, next);
		} else {
			this.pushLastEntityPos = null;
			this.pushStableTicks = 0;
			this.pushPhase = PushPhase.SYNC;
			this.pushPhaseTicks = 0;
			return false;
		}
		return false;
	}

	private boolean tickPushSync(Minecraft mc, LocalPlayer p) {
		EntitySnapshot snapshot = this.entitySnapshots.get(this.pushTargetIndex);
		Entity entity = mc.level.getEntity(snapshot.id());
		if (entity == null || !entity.isAlive()) {
			this.pushTargetIndex++;
			this.pushPhase = PushPhase.NEXT_TARGET;
			this.pushPhaseTicks = 0;
			return false;
		}
		Vec3 cur = entity.position();
		if (this.pushLastEntityPos == null || cur.distanceToSqr(this.pushLastEntityPos) > PUSH_STABLE_EPS_SQR) {
			this.pushLastEntityPos = cur;
			this.pushStableTicks = 0;
		} else {
			this.pushStableTicks++;
			this.pushLastEntityPos = cur;
		}
		boolean settled = this.pushPhaseTicks >= 8 && this.pushStableTicks >= PUSH_STABLE_TICKS
				|| this.pushPhaseTicks >= PUSH_SYNC_MAX_TICKS;
		if (!settled) return false;
		double dx = snapshot.position().x - cur.x;
		double dz = snapshot.position().z - cur.z;
		double dist = Math.sqrt(dx * dx + dz * dz);
		double dy = Math.abs(snapshot.position().y - cur.y);
		dev.trademaster.core.RerollController.debug("safe-tp: push-back entity " + snapshot.id()
				+ " round=" + this.pushRound + " dist=" + String.format("%.2f", dist)
				+ " dy=" + String.format("%.2f", dy));
		if ((dist <= PUSH_TOLERANCE && dy <= PUSH_TOLERANCE) || this.pushRound >= PUSH_MAX_ROUNDS) {
			this.pushTargetIndex++;
			this.pushPhase = PushPhase.NEXT_TARGET;
			this.pushPhaseTicks = 0;
			return false;
		}
		if (dy > PUSH_TOLERANCE) {
			dev.trademaster.core.RerollController.debug("safe-tp: push-back vertical mismatch, finishing target");
			this.pushTargetIndex++;
			this.pushPhase = PushPhase.NEXT_TARGET;
			this.pushPhaseTicks = 0;
			return false;
		}
		this.pushPath = null;
		this.pushPhase = PushPhase.APPROACH;
		this.pushPhaseTicks = 0;
		return startPushApproach(mc, p, snapshot, entity);
	}

	private boolean finishPushBack(Minecraft mc, LocalPlayer p) {
		this.pushPhase = PushPhase.DONE;
		this.pushPath = null;
		this.pushLastPositions.clear();
		Vec3 from = p.position();
		this.entitySnapshots.clear();
		if (from.distanceTo(this.destination) >= 0.01) {
			List<Vec3> returnPath = planPath(mc, p, from, this.destination, true);
			if (returnPath == null) returnPath = planPath(mc, p, from, this.destination, false);
			if (returnPath != null) {
				this.pushReturnCycles++;
				this.path = appendFallResetTail(mc, p, returnPath, this.destination);
				this.index = 1;
				this.settling = false;
				this.guard.permitTp(from);
				return false;
			}
			// no walkable return path: end the trip at `from` on both sides rather than
			// sending a raw jump (which can exceed the server movement threshold or pass
			// through blocks and snap back)
			dev.trademaster.core.RerollController.debug(
					"safe-tp: no return path after push-back; ending at " + from);
			this.destination = from;
		}
		// already at destination (or no return path): reset the server's fall distance
		// before handing control back, otherwise a descent during push-back can hurt
		sendFallResetPackets(mc, this.destination);
		return true;
	}

	/** Appends a tiny up-then-down pair just before the final point. The client's own
	 * fallDistance reset is not sent to the server: the server only resets on a positive-dy
	 * move packet, so a deep descent would apply fall damage on landing without this. */
	private static List<Vec3> appendFallResetTail(Minecraft mc, LocalPlayer player, List<Vec3> path,
			Vec3 to) {
		if (path.size() < 2) return path;
		Vec3 up = new Vec3(to.x, to.y + 0.05, to.z);
		if (!canPass(mc, player, up, false, false)) return path;
		List<Vec3> adjusted = new ArrayList<>(path);
		adjusted.add(up);
		adjusted.add(to);
		return adjusted;
	}

	/** Fall-damage reset used when no path tick remains (force/finish push-back).
	 * On <26.3 three raw position packets (target, tiny upward nudge, target) are sent;
	 * 26.3 disconnects on a second position packet in one server tick, so the same
	 * three positions are instead driven through the vanilla per-tick position send. */
	private static void sendFallResetPackets(Minecraft mc, Vec3 to) {
		if (mc == null || mc.getConnection() == null) return;
		//? if >=26.3 {
		/*LocalPlayer p = mc.player;
		if (p == null) return;
		if (fallResetTarget == null) {
			fallResetPrevNoGravity = active != null ? active.prevNoGravity : p.isNoGravity();
		}
		fallResetTarget = to;
		fallResetStage = 0;
		fallResetDimension = mc.level != null ? mc.level.dimension() : null;
		p.setNoGravity(true);
		p.setDeltaMovement(Vec3.ZERO);
		return;*/
		//?} else {
		Vec3 up = new Vec3(to.x, to.y + 0.05, to.z);
		McPackets.sendMovePlayerPos(mc.getConnection(), to.x, to.y, to.z, false, false);
		McPackets.sendMovePlayerPos(mc.getConnection(), up.x, up.y, up.z, false, false);
		McPackets.sendMovePlayerPos(mc.getConnection(), to.x, to.y, to.z, false, false);
		//?}
	}

	/** Whether a deferred 26.3 fall-reset position sequence is still running. */
	public static boolean isFallResetPending() {
		return fallResetTarget != null;
	}

	/** Advances the 26.3 fall-reset sequence one client tick; true while it owns the
	 * player position and the pipeline must wait. */
	public static boolean tickPendingFallReset(Minecraft mc) {
		//? if >=26.3 {
		/*if (fallResetTarget == null) return false;
		LocalPlayer p = mc == null ? null : mc.player;
		if (p == null || mc.level == null || mc.getConnection() == null) {
			if (p != null) p.setNoGravity(fallResetPrevNoGravity);
			fallResetTarget = null;
			fallResetStage = 0;
			fallResetDimension = null;
			return false;
		}
		if (fallResetDimension != null && !mc.level.dimension().equals(fallResetDimension)) {
			p.setNoGravity(fallResetPrevNoGravity);
			fallResetTarget = null;
			fallResetStage = 0;
			return false;
		}
		if (p.isDeadOrDying()) {
			p.setNoGravity(fallResetPrevNoGravity);
			fallResetTarget = null;
			fallResetStage = 0;
			fallResetDimension = null;
			return false;
		}
		if (mc.isPaused() || mc.gui.screen() != null) return true;
		if (fallResetStage == 0) {
			fallResetStage = 1;
			return true;
		}
		if (fallResetStage == 1) {
			Vec3 up = new Vec3(fallResetTarget.x, fallResetTarget.y + 0.05, fallResetTarget.z);
			p.setPos(up.x, up.y, up.z);
			p.setDeltaMovement(Vec3.ZERO);
			p.fallDistance = 0.0f;
			p.setOnGround(false);
			fallResetStage = 2;
			return true;
		}
		if (fallResetStage == 2) {
			Vec3 dest = fallResetTarget;
			p.setPos(dest.x, dest.y, dest.z);
			p.setDeltaMovement(Vec3.ZERO);
			p.fallDistance = 0.0f;
			p.setOnGround(false);
			fallResetStage = 3;
			return true;
		}
		p.setNoGravity(fallResetPrevNoGravity);
		fallResetTarget = null;
		fallResetStage = 0;
		fallResetDimension = null;
		return false;*/
		//?} else {
		return false;
		//?}
	}

	private static Vec3 stepHorizontal(Vec3 from, Vec3 to, double maxStep, double y) {
		double dx = to.x - from.x;
		double dz = to.z - from.z;
		double d = Math.sqrt(dx * dx + dz * dz);
		if (d <= maxStep || d < 1.0E-6) {
			return new Vec3(to.x, y, to.z);
		}
		return new Vec3(from.x + dx * maxStep / d, y, from.z + dz * maxStep / d);
	}

	private void applyPushStep(Minecraft mc, LocalPlayer p, Vec3 pos) {
		if (mc != null && mc.level != null) {
			// entities entering the push-back route (or touched while retreating) must be
			// snapshotted too, otherwise server-authoritative pushes would leave them displaced
			snapshotEntitiesAt(mc, p, pos, this.entitySnapshots);
		}
		p.setPos(pos.x, pos.y, pos.z);
		p.setDeltaMovement(Vec3.ZERO);
		p.fallDistance = 0.0f;
		p.setOnGround(false);
		this.guard.permitTp(pos);
	}

	/** Drops an in-flight safe teleport without moving further (stop/abort). */
	public static void abort() {
		SafeTeleport teleport = active;
		if (teleport == null) return;
		if (teleport.pushbackOnly) return;
		if (teleport.remoteServer && !teleport.entitySnapshots.isEmpty()) {
			// a remote server cannot restore touched entities from the client: keep this
			// instance alive in push-back-only mode anchored at the abort position
			teleport.pushbackOnly = true;
			teleport.destination = teleport.player.position();
			teleport.path = java.util.List.of(teleport.destination);
			teleport.index = 0;
			teleport.settling = true;
			teleport.settleWaitTicks = 0;
			teleport.restoreStarted = false;
			teleport.after = null;
			teleport.pushPhase = PushPhase.NONE;
			teleport.pushReturnCycles = 0;
			teleport.pushTargetIndex = 0;
			teleport.pushPhaseTicks = 0;
			teleport.pushTotalTicks = 0;
			return;
		}
		teleport.player.setNoGravity(teleport.prevNoGravity);
		teleport.restoreEntities();
		dev.trademaster.core.RerollController.debug("safe-tp: aborted at " + teleport.player.position());
		active = null;
	}

	/** Drops any in-flight abort push-back immediately (disconnect/teardown). */
	public static void abandon() {
		SafeTeleport teleport = active;
		if (teleport != null) {
			teleport.player.setNoGravity(teleport.prevNoGravity);
			teleport.entitySnapshots.clear();
			active = null;
		}
		if (fallResetTarget != null) {
			Minecraft mc = Minecraft.getInstance();
			if (mc != null && mc.player != null) mc.player.setNoGravity(fallResetPrevNoGravity);
			fallResetTarget = null;
			fallResetStage = 0;
			fallResetDimension = null;
		}
	}

	public static boolean isAbortPushbackActive() {
		return active != null && active.pushbackOnly;
	}

	/** Restores pushable entities that overlapped the path/landing to their pre-trip
	 * positions. The client copy is restored at once; the integrated-server entity is
	 * restored on the server thread so singleplayer rigs keep their villagers/minecarts
	 * in place without touching server state off-thread. */
	private void restoreEntities() {
		if (this.entitySnapshots.isEmpty()) return;
		if (!this.remoteServer) {
			this.restoreClientEntities();
			this.queueServerRestore();
		}
		this.entitySnapshots.clear();
	}

	private void restoreClientEntities() {
		if (this.entitySnapshots.isEmpty()) return;
		Minecraft mc = Minecraft.getInstance();
		if (mc.level == null || !mc.level.dimension().equals(this.dimension)) return;
		for (EntitySnapshot snapshot : this.entitySnapshots) {
			restoreEntity(mc.level.getEntity(snapshot.id()), snapshot);
		}
	}

	/** Queues the integrated-server restore; true when a server task is pending. */
	private boolean queueServerRestore() {
		if (this.entitySnapshots.isEmpty()) return false;
		Minecraft mc = Minecraft.getInstance();
		var server = mc.getSingleplayerServer();
		if (server == null || mc.level == null) return false;
		List<EntitySnapshot> snapshots = new ArrayList<>(this.entitySnapshots);
		ResourceKey<Level> dimension = this.dimension;
		this.serverRestoreDone = false;
		try {
			server.execute(() -> {
				try {
					ServerLevel serverLevel = server.getLevel(dimension);
					if (serverLevel == null) return;
					for (EntitySnapshot snapshot : snapshots) {
						restoreEntity(serverLevel.getEntity(snapshot.id()), snapshot);
					}
				} catch (RuntimeException ignored) {
					// server stopping / level unavailable: nothing left to restore
				} finally {
					this.serverRestoreDone = true;
				}
			});
		} catch (RuntimeException ignored) {
			this.serverRestoreDone = true;
			return false;
		}
		return true;
	}

	private static void restoreEntity(@Nullable Entity entity, EntitySnapshot snapshot) {
		if (entity == null || !entity.isAlive()) return;
		McEntity.snapPosition(entity, snapshot.position());
		entity.setDeltaMovement(snapshot.velocity());
	}

	private static List<EntitySnapshot> snapshotEntities(Minecraft mc, LocalPlayer player,
			List<Vec3> path) {
		List<EntitySnapshot> snapshots = new ArrayList<>();
		if (mc.level == null) return snapshots;
		Set<Integer> seen = new HashSet<>();
		// path.get(0) is the player's current position: entities already touching there
		// were not touched by the teleport
		for (int i = 1; i < path.size(); i++) {
			snapshotEntitiesAt(mc, player, path.get(i), snapshots, seen);
		}
		return snapshots;
	}

	private static void snapshotEntitiesAt(Minecraft mc, LocalPlayer player, Vec3 point,
			List<EntitySnapshot> snapshots) {
		if (mc.level == null) return;
		Set<Integer> seen = new HashSet<>();
		for (EntitySnapshot snapshot : snapshots) seen.add(snapshot.id());
		snapshotEntitiesAt(mc, player, point, snapshots, seen);
	}

	private static void snapshotEntitiesAt(Minecraft mc, LocalPlayer player, Vec3 point,
			List<EntitySnapshot> snapshots, Set<Integer> seen) {
		if (mc.level == null) return;
		AABB box = player.getBoundingBox().move(
				point.x - player.getX(), point.y - player.getY(), point.z - player.getZ())
				.inflate(0.05);
		AABB current = player.getBoundingBox().inflate(0.05);
		for (Entity entity : mc.level.getEntitiesOfClass(Entity.class, box,
				e -> isTouchRestorable(player, e) && !current.intersects(e.getBoundingBox()))) {
			if (!seen.add(entity.getId())) continue;
			snapshots.add(new EntitySnapshot(entity.getId(), entity.position(),
					entity.getDeltaMovement()));
		}
	}

	/** Pushable entities the player must keep clearance from on an entity-avoiding path. */
	private static boolean isPushableObstacle(LocalPlayer player, Entity entity) {
		return entity != player && entity.isAlive() && !entity.isSpectator() && entity.isPushable()
				&& !(entity instanceof ItemEntity) && !(entity instanceof ExperienceOrb);
	}

	/** Pushable entities we may snapshot/restore: other players are never moved back. */
	private static boolean isTouchRestorable(LocalPlayer player, Entity entity) {
		return isPushableObstacle(player, entity)
				&& !(entity instanceof net.minecraft.world.entity.player.Player);
	}

	/** A standable position at the target x/z, preferring the player's current floor. */
	private static @Nullable Vec3 standPos(Minecraft mc, LocalPlayer player, Vec3 desired,
			boolean avoidEntities) {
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
						if (canStand(mc, player, candidate, avoidEntities)) {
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

	private static @Nullable List<Vec3> planPath(Minecraft mc, LocalPlayer player, Vec3 from,
			Vec3 to, boolean avoidEntities) {
		// 1. straight line: the shortest, least visible route and unaffected by low ceilings
		List<Vec3> candidate = new ArrayList<>();
		candidate.add(from);
		addSegment(candidate, from, to);
		if (validatePath(mc, player, candidate, avoidEntities)) return candidate;

		// 2. low jump arcs above one/two-block obstacles (the old route; kept as fallback)
		double maxY = Math.max(from.y, to.y);
		for (double lift : new double[]{1.0, 2.0}) {
			candidate = arcPath(from, to, maxY + lift);
			if (validatePath(mc, player, candidate, avoidEntities)) return candidate;
		}

		// 3. sideways detours around obstacles the direct line hits; ground-level first,
		// because walking around a villager/minecart is much less conspicuous than flying over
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
		for (double lift : new double[]{0.0, 1.0, 2.0}) {
			if (lift == 0.0 && Math.abs(from.y - to.y) > 0.1) continue;
			double y = lift == 0.0 ? from.y : maxY + lift;
			// Try detours at the middle and nearer each end: a villager/minecart often
			// sits right next to the lectern (near one endpoint), not at the midpoint.
			for (double fraction : new double[]{0.5, 0.25, 0.75}) {
				double baseX = from.x + (to.x - from.x) * fraction;
				double baseZ = from.z + (to.z - from.z) * fraction;
				for (double offset : new double[]{1.0, -1.0, 2.0, -2.0, 3.0, -3.0}) {
					Vec3 mid = new Vec3(baseX + nx * offset, y, baseZ + nz * offset);
					candidate = new ArrayList<>();
					candidate.add(from);
					addSegment(candidate, from, mid);
					addSegment(candidate, mid, to);
					if (validatePath(mc, player, candidate, avoidEntities)) return candidate;
				}
			}
		}

		// 4. high arc as the last resort (3+ clears a standing villager with clearance)
		candidate = arcPath(from, to, maxY + 3.0);
		if (validatePath(mc, player, candidate, avoidEntities)) return candidate;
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

	private static boolean validatePath(Minecraft mc, LocalPlayer player, List<Vec3> path,
			boolean avoidEntities) {
		if (path.size() < 2) return false;
		for (int i = 1; i < path.size(); i++) {
			if (!canPass(mc, player, path.get(i), i == path.size() - 1, avoidEntities)) {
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
			boolean requireFloor, boolean avoidEntities) {
		if (mc.level == null) return false;
		AABB box = player.getBoundingBox().move(
				position.x - player.getX(), position.y - player.getY(), position.z - player.getZ());
		if (!mc.level.noCollision(box)) return false;
		if (hazardAt(mc, box)) return false;
		if (avoidEntities && entityBlocked(mc, player, box)) return false;
		return !requireFloor || hasFloor(mc, player, position);
	}

	/** True when the player box would overlap (or nearly overlap) a pushable entity
	 * during the entity-avoiding pass (TP-to-item and every remote-server teleport). */
	private static boolean entityBlocked(Minecraft mc, LocalPlayer player, AABB box) {
		AABB query = box.inflate(ENTITY_CLEARANCE);
		return !mc.level.getEntitiesOfClass(Entity.class, query,
				e -> isPushableObstacle(player, e)).isEmpty();
	}

	/** True when a collision shape sits directly under the feet (within a few centimetres),
	 * covering full blocks as well as slabs, carpets and the like. */
	/** Non-colliding blocks the player must not stand or pass through during a teleport:
	 * lava/fire/powder snow/cobweb/berry bush/wither rose would damage or trap the body. */
	private static boolean hazardAt(Minecraft mc, AABB box) {
		int minX = (int) Math.floor(box.minX);
		// include the supporting block cell: a full-block hazard floor (magma,
		// campfire) sits just below the feet and is not inside the player box
		int minY = (int) Math.floor(box.minY - FLOOR_SUPPORT_DEPTH);
		int minZ = (int) Math.floor(box.minZ);
		int maxX = (int) Math.floor(box.maxX - 1.0E-7);
		int maxY = (int) Math.floor(box.maxY - 1.0E-7);
		int maxZ = (int) Math.floor(box.maxZ - 1.0E-7);
		for (BlockPos pos : BlockPos.betweenClosed(minX, minY, minZ, maxX, maxY, maxZ)) {
			var state = mc.level.getBlockState(pos);
			if (state.is(net.minecraft.world.level.block.Blocks.LAVA)
					|| state.is(net.minecraft.world.level.block.Blocks.FIRE)
					|| state.is(net.minecraft.world.level.block.Blocks.SOUL_FIRE)
					|| state.is(net.minecraft.world.level.block.Blocks.POWDER_SNOW)
					|| state.is(net.minecraft.world.level.block.Blocks.COBWEB)
					|| state.is(net.minecraft.world.level.block.Blocks.SWEET_BERRY_BUSH)
					|| state.is(net.minecraft.world.level.block.Blocks.WITHER_ROSE)
					|| state.is(net.minecraft.world.level.block.Blocks.MAGMA_BLOCK)
					|| state.is(net.minecraft.world.level.block.Blocks.CAMPFIRE)
					|| state.is(net.minecraft.world.level.block.Blocks.SOUL_CAMPFIRE)
					|| state.is(net.minecraft.world.level.block.Blocks.CACTUS)) {
				return true;
			}
		}
		return false;
	}

	private static boolean hasFloor(Minecraft mc, LocalPlayer player, Vec3 position) {
		AABB box = player.getBoundingBox().move(
				position.x - player.getX(),
				position.y - player.getY() - FLOOR_SUPPORT_DEPTH,
				position.z - player.getZ());
		return !mc.level.noCollision(box);
	}

	private static boolean canStand(Minecraft mc, LocalPlayer player, Vec3 position,
			boolean avoidEntities) {
		return canPass(mc, player, position, true, avoidEntities);
	}
}
