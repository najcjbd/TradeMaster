package dev.trademaster.anticheat;

import dev.trademaster.config.TradeMasterConfig;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

/**
 * "Stop when the player moves" guard. Own teleports issued by tpToVillager /
 * tpToItem (and their returns) are exempted through {@link #permitTp} and
 * {@link #finishTp} so the teleport path, the landing settle, gravity and the
 * server's position sync never trigger a false "player moved" stop.
 */
public class MovementGuard {

	private static final double TOLERANCE_SQR = 0.01;
	/** Ceiling while a teleport is still stepping (refreshed by each step). */
	private static final int TP_EXEMPT_TICKS = 30;
	/** Grace after the final settle tick for gravity / server position sync. */
	private static final int TP_SETTLE_TICKS = 10;

	private @Nullable Vec3 baseline = null;
	private int exemptTicks = 0;

	public void start(Vec3 position) {
		this.baseline = position;
		this.exemptTicks = 0;
	}

	/** Called for every own-teleport step (and forced restore). */
	public void permitTp(Vec3 target) {
		this.baseline = target;
		this.exemptTicks = TP_EXEMPT_TICKS;
	}

	/** Called once the teleport has fully settled; keeps a short grace so landing
	 * physics and the server position sync cannot look like user movement. */
	public void finishTp(Vec3 position) {
		this.baseline = position;
		this.exemptTicks = TP_SETTLE_TICKS;
	}

	public boolean hasMoved(LocalPlayer player) {
		return hasMoved(player.position());
	}

	/** Position-only core, shared by the live player and unit tests. */
	public boolean hasMoved(Vec3 position) {
		if (this.exemptTicks > 0) {
			this.exemptTicks--;
			this.baseline = position;
			return false;
		}
		if (!TradeMasterConfig.INSTANCE.stopOnPlayerMove) {
			// keep the baseline current so re-enabling the option does not stop on
			// movement that happened while it was off
			this.baseline = position;
			return false;
		}
		if (this.baseline == null) {
			this.baseline = position;
			return false;
		}
		return position.distanceToSqr(this.baseline) > TOLERANCE_SQR;
	}
}
