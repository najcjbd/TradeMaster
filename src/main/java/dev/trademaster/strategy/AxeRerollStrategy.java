package dev.trademaster.strategy;

import dev.trademaster.compat.McLevel;
import dev.trademaster.compat.McPackets;
import dev.trademaster.compat.McText;
import dev.trademaster.anticheat.LookStep;
import dev.trademaster.anticheat.SafeTeleport;
import dev.trademaster.anticheat.SmoothRotation;
import dev.trademaster.config.TradeMasterConfig;
import dev.trademaster.core.RunSession;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * Axe break / offhand place reroll (ported from LibrarianTradeFinder,
 * GPL-3.0, Greenman999). Keeps all of LTF's anti-cheat behavior: legit
 * rotation, slow-mode delays, axe durability protection, optional teleport.
 */
public class AxeRerollStrategy implements RerollStrategy {

	private static final int PHASE_TIMEOUT_TICKS = 200;

	private enum Phase { BREAK, PICKUP, PLACE }

	private final LookStep look = new LookStep();
	private @Nullable RunSession session;
	private Phase phase = Phase.BREAK;
	private int phaseTicks = 0;
	private int delayCounter = 0;
	/** slow-mode pacing between repeated break ticks, separate from the place
	 * counter so the two never consume each other's budget. */
	private int breakDelayCounter = 0;
	private @Nullable Vec3 tpReturnPos = null;
	private @Nullable ItemEntity lastPickupTarget = null;
	private boolean seenDrop = false;
	private int pickupRetryCooldown = 0;
	private int placeAttempts = 0;
	private int placeCooldown = 0;
	private boolean placementBlocked = false;
	/** Server-confirmation gate for the break: a client-predicted break must not be
	 * placed over. Per strategy instance, so it cannot leak across rerolls. */
	private final LecternRestock.BreakGate breakGate = new LecternRestock.BreakGate();
	private final LecternRestock.RestockWait restockWait = new LecternRestock.RestockWait();

	@Override
	public void begin(RunSession session) {
		this.session = session;
		this.phase = Phase.BREAK;
		this.phaseTicks = 0;
		this.delayCounter = 0;
		this.breakDelayCounter = 0;
		this.look.reset();
		this.tpReturnPos = null;
		this.lastPickupTarget = null;
		this.seenDrop = false;
		this.pickupRetryCooldown = 0;
		this.placeAttempts = 0;
		this.placeCooldown = 0;
		this.placementBlocked = false;
		this.breakGate.reset();
	}

	@Override
	public boolean placementBlocked() {
		return this.placementBlocked;
	}

	@Override
	public StepResult tick() {
		Minecraft mc = Minecraft.getInstance();
		RunSession session = this.session;
		if (mc.player == null || mc.level == null || mc.gameMode == null || session == null) {
			return StepResult.failed(McText.literal("TradeMaster: player/level unavailable"));
		}
		this.phaseTicks++;
		if (TradeMasterConfig.INSTANCE.phaseTimeoutsEnabled && this.phaseTicks > PHASE_TIMEOUT_TICKS) {
			if (this.phase == Phase.PLACE) this.placementBlocked = true;
			return StepResult.failed(McText.translatable("trademaster.error.reroll-timeout"));
		}
		return switch (this.phase) {
			case BREAK -> tickBreak(mc, session);
			case PICKUP -> tickPickup(mc, session);
			case PLACE -> tickPlace(mc, session);
		};
	}

	private StepResult tickBreak(Minecraft mc, RunSession session) {
		TradeMasterConfig config = TradeMasterConfig.INSTANCE;
		LocalPlayer player = mc.player;
		BlockPos lecternPos = session.lecternPos;
		// update the break gate EVERY tick (a present reading resets it), BEFORE the
		// look/axe guards below can return early: "10 consecutive absent reads" must mean
		// 10 consecutive TICKS, not 10 calls
		boolean brokenConfirmed = this.breakGate.observe(mc.level, lecternPos);

		if (LecternRestock.isWorkBlockAt(mc.level, lecternPos)) {
			// aim at the lectern itself: a lectern block covers the block below it, so
			// in normal play the crosshair rests on the lectern — servers that validate
			// the look direction refuse a break aimed anywhere else
			Vec3 aimAt = Vec3.atCenterOf(lecternPos);
			if (!this.look.tick(player, aimAt)) return StepResult.RUNNING;

			// Never break empty-handed: put an axe into the main hand first.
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

			// slow mode paces the break as well as the place
			if (config.slowMode) {
				if (this.breakDelayCounter > 0) {
					this.breakDelayCounter--;
					return StepResult.RUNNING;
				}
				this.breakDelayCounter = config.interactDelay;
			}
			LecternRestock.breakBlock(mc, player, lecternPos);
			return StepResult.RUNNING;
		}

		// client-side absent: wait for the server to confirm the break before placing, or
		// a rejected break (rolled back within a round trip) would be placed over. The
		// tool/durability guards are deliberately ABOVE only: once the lectern is gone,
		// an axe that just crossed the nearly-broken threshold must not discard the
		// successful break (and the roll that follows it).
		if (!brokenConfirmed) return StepResult.RUNNING;

		// Lectern is gone: optional teleport to the villager, then place. Never
		// tp to a dead or departing villager (falling down the send-away chute),
		// otherwise the player ends up displaced mid-void.
		if (config.tpToVillager && mc.getConnection() != null && session.villager != null
				&& session.villager.isAlive()
				&& session.villager.position().distanceTo(Vec3.atCenterOf(lecternPos)) <= 2) {
			Vec3 returnPos = player.position();
			Vec3 villagerPos = new Vec3(session.villager.getX(), session.villager.getY(), session.villager.getZ());
			// never land INSIDE the villager: its collision push would move the player
			// past the movement guard's tolerance right after the tp exemption ends.
			// Step 0.8 blocks away HORIZONTALLY (ignoring the Y difference, which would
			// otherwise eat the offset); the Y stays at the villager's feet.
			Vec3 away = new Vec3(player.getX() - villagerPos.x, 0.0, player.getZ() - villagerPos.z);
			Vec3 tpTarget = villagerPos.add(away.lengthSqr() > 1.0E-4
					? away.normalize().scale(0.8)
					: new Vec3(0.8, 0.0, 0.0));
			if (config.safeTp) {
				if (SafeTeleport.start(tpTarget, session.movementGuard,
						() -> this.enterAfterVillagerTp(config))) {
					this.tpReturnPos = returnPos;
					return StepResult.RUNNING;
				}
				// blocked safe path: never fall back to a raw jump; just skip the tp
			} else if (SafeTeleport.instant(tpTarget, session.movementGuard)) {
				this.tpReturnPos = returnPos;
			} else if (SafeTeleport.start(tpTarget, session.movementGuard,
					() -> this.enterAfterVillagerTp(config))) {
				this.tpReturnPos = returnPos;
				return StepResult.RUNNING;
			}
		}
		this.enterAfterVillagerTp(config);
		return StepResult.RUNNING;
	}

	private void enterAfterVillagerTp(TradeMasterConfig config) {
		this.phase = config.tpToItem ? Phase.PICKUP : Phase.PLACE;
		this.phaseTicks = 0;
		this.look.reset();
		if (!config.tpToItem) this.delayCounter = config.placeDelay;
	}

	/**
	 * Collect the broken lectern's item drop(s): teleport to the lectern drop
	 * nearest to the player among those within 3 blocks of the lectern spot,
	 * one at a time, until none are left — otherwise the drop can be lost.
	 */
	private StepResult tickPickup(Minecraft mc, RunSession session) {
		TradeMasterConfig config = TradeMasterConfig.INSTANCE;
		LocalPlayer player = mc.player;
		BlockPos lecternPos = session.lecternPos;
		Vec3 center = Vec3.atCenterOf(lecternPos);

		List<ItemEntity> drops = mc.level.getEntitiesOfClass(ItemEntity.class,
				AABB.ofSize(center, 9, 9, 9),
				e -> RigTarget.workItem() != null && e.getItem().is(RigTarget.workItem())
						&& e.position().distanceTo(center) <= 4);
		if (!drops.isEmpty()) this.seenDrop = true;
		// an unpickable drop (clipped into a block) must not stall or fail the
		// run: give up after 3s and continue placing. An empty read right after
		// the break is a race (the drop-entity packet trails block removal), so
		// only treat empty as done once a drop was seen or ~1s grace elapsed
		if ((drops.isEmpty() && (this.seenDrop || this.phaseTicks > 20))
				|| this.phaseTicks > 60) {
			this.phase = Phase.PLACE;
			this.phaseTicks = 0;
			this.look.reset();
			this.delayCounter = config.placeDelay;
			return StepResult.RUNNING;
		}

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
				return StepResult.RUNNING;
			}
			if (nearest == this.lastPickupTarget) {
				// arrived but the drop is still out of reach (it rolled/fell meanwhile):
				// ask for a fresh teleport instead of standing next to it until the timeout
				if (!SafeTeleport.isActive()
						&& player.position().distanceToSqr(nearest.position()) > 1.2 * 1.2) {
					this.lastPickupTarget = null;
					this.pickupRetryCooldown = 10;
				}
				return StepResult.RUNNING;
			}
			Vec3 target = nearest.position();
			Vec3 returnPos = this.tpReturnPos == null ? player.position() : null;
			boolean started = config.safeTp
					? SafeTeleport.start(target, session.movementGuard, null)
					: SafeTeleport.instant(target, session.movementGuard)
							|| SafeTeleport.start(target, session.movementGuard, null);
			if (started) {
				this.lastPickupTarget = nearest;
				if (returnPos != null) this.tpReturnPos = returnPos;
			} else {
				// keep the attempt open: a transient failure must not abandon the drop
				this.pickupRetryCooldown = 5;
			}
		}
		// fresh drops have a short pickup delay; standing on them is enough, the
		// phase timeout (or no remaining drops) ends the loop
		return StepResult.RUNNING;
	}

	private StepResult tickPlace(Minecraft mc, RunSession session) {
		TradeMasterConfig config = TradeMasterConfig.INSTANCE;
		LocalPlayer player = mc.player;
		BlockPos lecternPos = session.lecternPos;

		if (lecternPos.getY() >= McLevel.maxY(mc.level)) {
			return StepResult.failed(McText.translatable("trademaster.message.out_of_bounds"));
		}

		// Teleport back immediately, like LTF does at the start of PLACE.
		if (this.tpReturnPos != null && mc.getConnection() != null) {
			Vec3 returnPos = this.tpReturnPos;
			if (player.position().distanceToSqr(returnPos) < 1.0E-4) {
				this.tpReturnPos = null;
			} else if (config.safeTp) {
				if (SafeTeleport.start(returnPos, session.movementGuard, () -> this.tpReturnPos = null)) {
					return StepResult.RUNNING;
				}
				if (SafeTeleport.isActive()) return StepResult.RUNNING;
				// blocked safe path: retry next tick instead of a raw jump the server rejects
				return StepResult.RUNNING;
			} else if (SafeTeleport.instant(returnPos, session.movementGuard)) {
				this.tpReturnPos = null;
			} else if (SafeTeleport.start(returnPos, session.movementGuard, () -> this.tpReturnPos = null)) {
				return StepResult.RUNNING;
			} else if (SafeTeleport.isActive()) {
				return StepResult.RUNNING;
			} else {
				return StepResult.RUNNING;
			}
		}

		// Done only when the lectern is verified present — a blind click can be
		// rejected by the server while the client happily predicts success.
		if (LecternRestock.isWorkBlockAt(mc.level, lecternPos)) {
			return StepResult.DONE;
		}

		Vec3 aimAt = new Vec3(lecternPos.getX() + 0.5, lecternPos.getY(), lecternPos.getZ() + 0.5);
		if (!this.look.tick(player, aimAt)) return StepResult.RUNNING;

		// the villager often leans into the lectern block; the server rejects
		// placements that collide with an entity, so wait for the spot to clear
		// instead of burning all place attempts on it (noCollision alone is
		// blind to villagers — lecternSpotClear also scans living entities)
		if (!LecternRestock.lecternSpotClear(mc.level, lecternPos, player)) return StepResult.RUNNING;

		if (config.slowMode && this.delayCounter > 0) {
			this.delayCounter--;
			return StepResult.RUNNING;
		}

		// Click only with a lectern really in the offhand: restock() sends raw
		// packets that take effect next tick, so clicking immediately would be an
		// empty-hand click that places nothing.
		// also run while a raw batch is still settling: a partially-applied batch can
		// leave the displaced item on the cursor even though the lectern is already in
		// the offhand, and the recovery lives inside restock()
		if (!LecternRestock.offhandHasWorkItem(player) || LecternRestock.hasPendingBatch()) {
			boolean restocked = LecternRestock.restock(player);
			if (this.restockWait.tick(player, restocked) == LecternRestock.RestockWait.Result.FAIL) {
				return StepResult.failed(McText.translatable("trademaster.message.lectern_lost"));
			}
			return StepResult.RUNNING;
		}

		// Space the attempts out: a rejected placement needs a tick or two for the
		// server correction to arrive, spamming predictions causes ghost blocks.
		if (this.placeCooldown > 0) {
			this.placeCooldown--;
			return StepResult.RUNNING;
		}
		if (this.placeAttempts >= LecternRestock.MAX_PLACE_ATTEMPTS) {
			// most often the villager keeps occupying the spot: recoverable by
			// dispatching it, like the guardian ENSURE path does
			this.placementBlocked = true;
			return StepResult.failed(McText.translatable("trademaster.message.place_failed"));
		}

		LecternRestock.placeLectern(mc, player, lecternPos);
		this.placeAttempts++;
		this.placeCooldown = LecternRestock.PLACE_COOLDOWN_TICKS;
		return StepResult.RUNNING;
	}

	@Override
	public void abort() {
		// interrupted mid-teleport (BREAK tp'd to the villager, PICKUP tp'd to a
		// drop): bring the player back to the rig, otherwise they are stranded at
		// the last teleport target — the normal path only tp's back in tickPlace
		SafeTeleport.abort();
		if (this.tpReturnPos != null) {
			Minecraft mc = Minecraft.getInstance();
			if (mc.getConnection() != null && this.session != null) {
				if (!SafeTeleport.instant(this.tpReturnPos, this.session.movementGuard)) {
					SafeTeleport.force(this.tpReturnPos, this.session.movementGuard);
				}
			}
			this.tpReturnPos = null;
		}
		this.session = null;
		this.look.reset();
		SmoothRotation.reset();
	}
}
