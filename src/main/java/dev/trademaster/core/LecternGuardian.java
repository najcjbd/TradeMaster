package dev.trademaster.core;

import dev.trademaster.compat.McLevel;
import dev.trademaster.compat.McPackets;
import dev.trademaster.compat.McText;
import dev.trademaster.anticheat.LookStep;
import dev.trademaster.anticheat.SafeTeleport;
import dev.trademaster.anticheat.SmoothRotation;
import dev.trademaster.config.TradeMasterConfig;
import dev.trademaster.strategy.LecternRestock;
import dev.trademaster.strategy.RigTarget;
import dev.trademaster.strategy.RerollStrategy;
import dev.trademaster.strategy.RerollStrategy.StepResult;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.List;

/**
 * Watches the configured lectern position and drives it toward the state the
 * current pipeline step needs. Three modes:
 * <ul>
 *   <li>{@link Mode#ENSURE}: a lectern must be present; place it from the
 *       offhand when missing (LTF-style restock). Used so the rig never stays
 *       broken right before a trade check.</li>
 *   <li>{@link Mode#REFRESH}: break the lectern once, then re-place it. Used to
 *       drop a stale profession claim and force the villager to re-bind.</li>
 *   <li>{@link Mode#BREAK_ONLY}: break the lectern and stop, leaving the spot
 *       empty. Used right after a locked villager is sent away: the lectern is
 *       broken to release its claim, but NOT re-placed until the next villager
 *       actually arrives, so no passing/still-falling villager can grab it.</li>
 * </ul>
 */
public class LecternGuardian {

	public enum Mode { ENSURE, REFRESH, BREAK_ONLY }

	private final Mode mode;
	private final LookStep look = new LookStep();
	/** Server-confirmation gate for the break: a client-predicted break must not let the
	 * "present && brokenOnce" terminal finish without the qualification claim actually
	 * dropping. One instance per guardian (created per reroll). */
	private final dev.trademaster.strategy.LecternRestock.BreakGate breakGate =
			new dev.trademaster.strategy.LecternRestock.BreakGate();
	private int ticks = 0;
	private int delay;
	/** slow-mode pacing between repeated break ticks (0 = break immediately). */
	private int breakDelay = 0;
	private boolean brokenOnce = false;
	private boolean announcedBreak = false;
	private boolean announcedClearWait = false;
	private int placeCooldown = 0;
	private int placeAttempts = 0;
	private boolean placementBlocked = false;
	/** A restock reported failure while the player still carries the work block: the
	 * raw batch may still land (or its state was stale). Wait, then reset and retry
	 * once instead of stopping the run on the first false reading. */
	private int restockRetryTicks = 0;
	private boolean restockResetTried = false;
	private Vec3 tpReturnPos = null;
	private ItemEntity lastPickupTarget = null;
	private int pickupTicks = 0;
	private boolean seenDrop = false;
	private int pickupRetryCooldown = 0;
	private boolean pickupDone = false;
	private boolean aimWasBreak = false;
	private boolean aimInitialized = false;
	private RunSession session = null;

	public LecternGuardian() {
		this(Mode.ENSURE);
	}

	private LecternGuardian(Mode mode) {
		this.mode = mode;
		this.delay = TradeMasterConfig.INSTANCE.placeDelay;
		RerollController.debug("lectern guardian started, mode=" + mode);
	}

	public static LecternGuardian refresh() {
		return new LecternGuardian(Mode.REFRESH);
	}

	public static LecternGuardian breakOnly() {
		return new LecternGuardian(Mode.BREAK_ONLY);
	}

	public StepResult tick(RunSession session) {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		if (player == null || mc.level == null || mc.gameMode == null) {
			return StepResult.failed(McText.literal("TradeMaster: player/level unavailable"));
		}
		this.session = session;
		BlockPos lecternPos = session.lecternPos;
		boolean present = LecternRestock.isWorkBlockAt(mc.level, lecternPos);
		// update the break gate EVERY tick (a present reading resets it)
		boolean brokenConfirmed = this.breakGate.observe(mc.level, lecternPos);

		if (!this.aimInitialized || this.aimWasBreak != present) {
			// break and place use different aim points; LookStep is sticky, so reset it
			// whenever the aim switches (break centre <-> place top-face)
			this.look.reset();
			this.aimWasBreak = present;
			this.aimInitialized = true;
		}
		this.ticks++;
		// Terminal states are checked BEFORE the timeout: a placement/break/return that
		// completed on the exact timeout tick must succeed, not report reroll-timeout.
		boolean pendingReturn = false;
		if (present && this.mode == Mode.ENSURE) return StepResult.DONE;
		if (present && this.mode == Mode.REFRESH && this.brokenOnce) {
			StepResult done = finishWithReturn(mc, session);
			if (done.step() != RerollStrategy.Step.RUNNING) return done;
			pendingReturn = true;
		}
		if (!present && this.mode == Mode.BREAK_ONLY) {
			// only a SERVER-confirmed break may release the claim or start the pickup
			// timeout: a client-predicted break can still be rolled back, and the drop
			// entity only spawns after the server processes the break
			if (!brokenConfirmed) {
				pendingReturn = true;
			} else if (tickPickupDrops(mc, session, player, lecternPos)) {
				pendingReturn = true;
			} else {
				StepResult done = finishWithReturn(mc, session);
				if (done.step() != RerollStrategy.Step.RUNNING) return done;
				pendingReturn = true;
			}
		}
		if (TradeMasterConfig.INSTANCE.phaseTimeoutsEnabled && this.ticks > 20 * 20) {
			// a timeout while a pickup return is pending is a teleport failure, not the
			// villager blocking the placement spot
			if (!present && this.mode != Mode.BREAK_ONLY && this.tpReturnPos == null) {
				this.placementBlocked = true;
			}
			return StepResult.failed(McText.translatable("trademaster.error.reroll-timeout"));
		}
		if (pendingReturn) return StepResult.RUNNING;
		TradeMasterConfig config = TradeMasterConfig.INSTANCE;
		// break: aim at the lectern block centre; place: aim at the top face of the support block
		Vec3 aimAt = present
				? Vec3.atCenterOf(lecternPos)
				: new Vec3(lecternPos.getX() + 0.5, lecternPos.getY(), lecternPos.getZ() + 0.5);
		if (!this.look.tick(player, aimAt)) return StepResult.RUNNING;

		if (present) {
			// a fresh break invalidates any previous pickup-resolution state
			this.pickupDone = false;
			this.pickupTicks = 0;
			this.seenDrop = false;
			this.pickupRetryCooldown = 0;
			// REFRESH / BREAK_ONLY: break the lectern to drop the previous claim.
			switch (LecternRestock.bringToolToHand(mc, player, RigTarget.stateAt(mc.level, lecternPos))) {
				case NONE -> {
					return StepResult.failed(McText.translatable(RigTarget.toolRequiredKey(RigTarget.stateAt(mc.level, lecternPos), player)));
				}
				case WORKING -> {
					return StepResult.RUNNING;
				}
				case READY -> {}
			}
			if (config.preventAxeBreaking && LecternRestock.toolNearlyBroken(player)) {
				return StepResult.failed(McText.translatable(RigTarget.toolBreakingKey(RigTarget.stateAt(mc.level, lecternPos), player)));
			}
			if (!this.announcedBreak) {
				this.announcedBreak = true;
				RerollController.debug("lectern guardian: breaking lectern at " + lecternPos.toShortString());
			}
			// slow mode paces the break too, not just the place: breaking is the most
			// visible "contact" action and was the only one left ungated
			if (config.slowMode) {
				if (this.breakDelay > 0) {
					this.breakDelay--;
					return StepResult.RUNNING;
				}
				this.breakDelay = config.interactDelay;
			}
			LecternRestock.breakBlock(mc, player, lecternPos);
			return StepResult.RUNNING;
		}

		// Not present: BREAK_ONLY already returned DONE above, so from here on we
		// are placing (ENSURE, or the re-place half of REFRESH). Only a SERVER-confirmed
		// break counts as "we broke it": a rolled-back prediction must not let the
		// line-87 terminal finish without the claim actually dropping. ENSURE never
		// breaks the lectern, so the gate is meaningless there (and would just add 10
		// ticks to a legitimate placement).
		if (this.mode != Mode.ENSURE && !brokenConfirmed) return StepResult.RUNNING;
		this.brokenOnce = true;
		if (lecternPos.getY() >= McLevel.maxY(mc.level)) {
			return StepResult.failed(McText.translatable("trademaster.message.out_of_bounds"));
		}

		// REFRESH broke the lectern: collect the drop before re-placing, otherwise
		// it stays on the ground and restock eventually burns the inventory stock.
		if (this.mode == Mode.REFRESH && tickPickupDrops(mc, session, player, lecternPos)) {
			return StepResult.RUNNING;
		}

		// Back from the pickup trip before any placement attempt.
		if (returningFromPickup(mc, session)) return StepResult.RUNNING;

		// The arriving villager is often still being pushed through the lectern
		// block; the server rejects placements that collide with an entity, so
		// wait for the spot to clear instead of burning place attempts on it
		// (noCollision alone is blind to villagers — lecternSpotClear also
		// scans living entities).
		if (!LecternRestock.lecternSpotClear(mc.level, lecternPos, player)) {
			if (!this.announcedClearWait) {
				this.announcedClearWait = true;
				RerollController.debug("lectern guardian: waiting for the lectern spot to clear");
			}
			return StepResult.RUNNING;
		}

		if (config.slowMode && this.delay > 0) {
			this.delay--;
			return StepResult.RUNNING;
		}

		if (this.placeCooldown > 0) {
			this.placeCooldown--;
			return StepResult.RUNNING;
		}

		// also run while a raw batch is still settling: a partially-applied batch can
		// leave the displaced item on the cursor even though the lectern is already in
		// the offhand, and the recovery lives inside restock()
		if (!LecternRestock.offhandHasWorkItem(player) || LecternRestock.hasPendingBatch()) {
			boolean restocked = LecternRestock.restock(player);
			var work = RigTarget.workItem();
			boolean carried = work != null && Preconditions.countItem(player, work) > 0;
			if (!restocked && !carried) {
				return StepResult.failed(McText.translatable("trademaster.message.lectern_lost"));
			}
			// count BOTH waiting-true and failure-false ticks: the earlier version reset
			// this counter on every true wait, so it could never reach the retry bound
			if (this.restockRetryTicks++ < 100) return StepResult.RUNNING;
			if (!this.restockResetTried) {
				this.restockResetTried = true;
				this.restockRetryTicks = 0;
				// state-only reset: the tool lock/hotbar slot from this run must survive
				LecternRestock.resetRestockState();
				RerollController.debug("lectern guardian: restock still unsettled after 5s; retrying with fresh state");
				return StepResult.RUNNING;
			}
			return StepResult.failed(McText.translatable("trademaster.message.lectern_lost"));
		}
		this.restockRetryTicks = 0;
		this.restockResetTried = false;

		if (this.placeAttempts >= LecternRestock.MAX_PLACE_ATTEMPTS) {
			this.placementBlocked = true;
			return StepResult.failed(McText.translatable("trademaster.message.place_failed"));
		}

		LecternRestock.placeLectern(mc, player, lecternPos);
		this.placeAttempts++;
		RerollController.debug("lectern guardian: placing lectern, attempt " + this.placeAttempts);
		this.placeCooldown = LecternRestock.PLACE_COOLDOWN_TICKS;
		return StepResult.RUNNING;
	}

	/**
	 * Collect the broken lectern's item drop(s): teleport to the drop nearest
	 * to the player among those within 3 blocks of the lectern spot, one at a
	 * time. Returns true while pickup is still in progress; an unpickable drop
	 * (clipped into a block) must not stall the run, so give up after 60 ticks.
	 */
	private boolean tickPickupDrops(Minecraft mc, RunSession session, LocalPlayer player, BlockPos lecternPos) {
		if (this.pickupDone) return false;
		Vec3 center = Vec3.atCenterOf(lecternPos);
		List<ItemEntity> drops = mc.level.getEntitiesOfClass(ItemEntity.class,
				AABB.ofSize(center, 9, 9, 9),
				e -> RigTarget.workItem() != null && e.getItem().is(RigTarget.workItem())
						&& e.position().distanceTo(center) <= 4);
		this.pickupTicks++;
		if (!drops.isEmpty()) this.seenDrop = true;
		// the drop-entity packet trails the client-side block removal by up to a
		// round trip, so an empty read is only "collected" once a drop was seen
		// (or ~1s grace elapsed); an unpickable drop must not stall the run
		// the server's drop entity can trail the client-predicted block removal by a
				// round trip (or more under lag); wait longer before latching "no drop"
				if ((drops.isEmpty() && (this.seenDrop || this.pickupTicks > 40))
						|| this.pickupTicks > 90) {
			this.pickupDone = true;
			this.pickupTicks = 0;
			this.seenDrop = false;
			this.pickupRetryCooldown = 0;
			return false;
		}
		// tpToItem off: wait for the drops to vanish naturally (hopper, water
		// stream, nearby player pickup) instead of teleporting to them
		if (!TradeMasterConfig.INSTANCE.tpToItem) return true;
		ItemEntity nearest = null;
		double best = Double.MAX_VALUE;
		for (ItemEntity drop : drops) {
			double d = drop.position().distanceToSqr(player.position());
			if (d < best) {
				best = d;
				nearest = drop;
			}
		}
		if (mc.getConnection() != null && nearest != null) {
			if (this.pickupRetryCooldown > 0) {
				this.pickupRetryCooldown--;
				return true;
			}
			if (nearest == this.lastPickupTarget) {
				if (!SafeTeleport.isActive()
						&& player.position().distanceToSqr(nearest.position()) > 1.2 * 1.2) {
					this.lastPickupTarget = null;
					this.pickupRetryCooldown = 10;
				}
				return true;
			}
			Vec3 target = nearest.position();
			Vec3 returnPos = this.tpReturnPos == null ? player.position() : null;
			boolean started = TradeMasterConfig.INSTANCE.safeTp
					? SafeTeleport.start(target, session.movementGuard, null, true)
					: SafeTeleport.startInstant(target, session.movementGuard, null, true)
							|| SafeTeleport.start(target, session.movementGuard, null, true);
			if (started) {
				this.lastPickupTarget = nearest;
				if (returnPos != null) this.tpReturnPos = returnPos;
			} else {
				this.pickupRetryCooldown = 5;
			}
		}
		return true;
	}

	/** Starts/continues the return teleport the pickup trip left pending. Returns true
	 * while the caller must keep waiting (in flight or retrying a blocked safe path). */
	private boolean returningFromPickup(Minecraft mc, RunSession session) {
		if (this.tpReturnPos == null || mc.getConnection() == null) return false;
		LocalPlayer player = mc.player;
		Vec3 returnPos = this.tpReturnPos;
		if (player != null && player.position().distanceToSqr(returnPos) < 1.0E-4) {
			this.tpReturnPos = null;
			return false;
		}
		if (TradeMasterConfig.INSTANCE.safeTp) {
			if (SafeTeleport.start(returnPos, session.movementGuard, () -> this.tpReturnPos = null)) {
				return true;
			}
			if (SafeTeleport.isActive()) return true;
			// blocked safe path: retry next tick instead of a raw jump the server rejects
			return true;
		}
		if (SafeTeleport.startInstant(returnPos, session.movementGuard,
				() -> this.tpReturnPos = null)
				|| SafeTeleport.start(returnPos, session.movementGuard,
						() -> this.tpReturnPos = null)) {
			return true;
		}
		// blocked straight line in unsafe mode too: retry while blocked
		return true;
	}

	/** Ends the guardian, first sending the return teleport a pickup trip left pending:
	 * the arrival point is defined relative to the PLAYER, so finishing while still
	 * displaced would make CHECK_TRADE read the villager as having walked off it. */
	private StepResult finishWithReturn(Minecraft mc, RunSession session) {
		if (returningFromPickup(mc, session)) return StepResult.RUNNING;
		if (this.tpReturnPos != null) return StepResult.RUNNING;
		return StepResult.DONE;
	}

	/** True when the failure happened on the placement side (recoverable by swapping villagers). */
	public boolean placementBlocked() {
		return this.placementBlocked;
	}

	public void abort() {
		SafeTeleport.abort();
		// interrupted mid pickup-trip: bring the player back to the rig, otherwise
		// they are stranded at the last teleport target
		if (this.tpReturnPos != null) {
			Minecraft mc = Minecraft.getInstance();
			if (mc.getConnection() != null && this.session != null) {
				SafeTeleport.force(this.tpReturnPos, this.session.movementGuard);
			}
			this.tpReturnPos = null;
		}
		this.look.reset();
		SmoothRotation.reset();
	}
}
