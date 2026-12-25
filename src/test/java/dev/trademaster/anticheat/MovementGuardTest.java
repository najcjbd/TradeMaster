package dev.trademaster.anticheat;

import dev.trademaster.config.TradeMasterConfig;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MovementGuardTest {

	@Test
	void ownTeleportAndLandingSettleNeverTriggerMoveStop() {
		boolean previous = TradeMasterConfig.INSTANCE.stopOnPlayerMove;
		TradeMasterConfig.INSTANCE.stopOnPlayerMove = true;
		try {
			MovementGuard guard = new MovementGuard();
			Vec3 start = new Vec3(0, 0, 0);
			guard.start(start);
			assertFalse(guard.hasMoved(start));

			// own-teleport steps (even before the first setPos) are exempt
			guard.permitTp(start);
			assertFalse(guard.hasMoved(new Vec3(0.2, 0, 0)));
			Vec3 step2 = new Vec3(0.4, 0, 0);
			guard.permitTp(step2);
			assertFalse(guard.hasMoved(step2));

			// arrival + gravity / server position sync settling must not stop
			Vec3 landed = new Vec3(5, 0, 0);
			guard.permitTp(landed);
			assertFalse(guard.hasMoved(landed));
			guard.finishTp(landed);
			Vec3 settled = new Vec3(5.02, -0.04, 0);
			for (int i = 0; i < 10; i++) {
				assertFalse(guard.hasMoved(settled), "settle grace tick " + i);
			}
			// after the settle grace, real player movement is detected again
			assertTrue(guard.hasMoved(new Vec3(5.2, -0.04, 0)));
		} finally {
			TradeMasterConfig.INSTANCE.stopOnPlayerMove = previous;
		}
	}

	@Test
	void reenablingStopOnPlayerMoveDoesNotUseStaleBaseline() {
		boolean previous = TradeMasterConfig.INSTANCE.stopOnPlayerMove;
		try {
			MovementGuard guard = new MovementGuard();
			Vec3 start = new Vec3(0, 0, 0);
			guard.start(start);
			TradeMasterConfig.INSTANCE.stopOnPlayerMove = false;
			assertFalse(guard.hasMoved(new Vec3(10, 0, 0)));
			TradeMasterConfig.INSTANCE.stopOnPlayerMove = true;
			assertFalse(guard.hasMoved(new Vec3(10, 0, 0)));
			assertTrue(guard.hasMoved(new Vec3(10.2, 0, 0)));
		} finally {
			TradeMasterConfig.INSTANCE.stopOnPlayerMove = previous;
		}
	}
}
