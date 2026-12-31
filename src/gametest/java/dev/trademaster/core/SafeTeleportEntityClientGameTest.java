package dev.trademaster.core;

import dev.trademaster.anticheat.MovementGuard;
import dev.trademaster.anticheat.SafeTeleport;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.client.Minecraft;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.vehicle.minecart.Minecart;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * Real-client safe-teleport checks for entity handling: block-only TP through a villager
 * and minecart must not leave either entity displaced, and TP-to-item with entity
 * avoidance must choose a stand position clear of the villager.
 */
@SuppressWarnings("UnstableApiUsage")
public class SafeTeleportEntityClientGameTest implements FabricClientGameTest {

	private static final Vec3 START_POS = new Vec3(6.5, 100.0, 0.5);
	private static final Vec3 VILLAGER_POS = new Vec3(3.5, 100.0, 0.5);
	private static final Vec3 CART_POS = new Vec3(2.5, 100.0, 0.5);
	private static final Vec3 DEST_POS = new Vec3(0.5, 100.0, 0.5);

	@Override
	public void runTest(ClientGameTestContext context) {
		try (TestSingleplayerContext world = context.worldBuilder().create()) {
			world.getClientLevel().waitForChunksRender();
			world.getServer().runCommand("fill -5 99 -3 9 99 3 minecraft:stone");
			world.getServer().runCommand("tp @p 6.5 100 0.5");
			world.getServer().runCommand("summon minecraft:villager 3.5 100 0.5 {NoAI:1b,Invulnerable:1b}");
			world.getServer().runCommand("summon minecraft:minecart 2.5 100 0.5 {NoGravity:1b}");
			context.waitFor((Minecraft mc) -> mc.player != null
					&& mc.player.position().distanceTo(START_POS) < 0.3
					&& !mc.level.getEntitiesOfClass(Villager.class, AABB.ofSize(VILLAGER_POS, 2, 2, 2)).isEmpty()
					&& !mc.level.getEntitiesOfClass(Minecart.class, AABB.ofSize(CART_POS, 2, 2, 2)).isEmpty(), 200);
			context.waitTicks(5);
			int villagerId = world.getServer().computeOnServer(server -> server.overworld()
					.getEntitiesOfClass(Villager.class, AABB.ofSize(VILLAGER_POS, 2, 2, 2)).get(0).getId());
			int cartId = world.getServer().computeOnServer(server -> server.overworld()
					.getEntitiesOfClass(Minecart.class, AABB.ofSize(CART_POS, 2, 2, 2)).get(0).getId());
			Vec3 originalVillager = serverPosition(world, villagerId, VILLAGER_POS);
			Vec3 originalCart = serverPosition(world, cartId, CART_POS);
			try {
				// 1. Block-only TP straight through the villager and minecart to a free spot.
				MovementGuard blockGuard = new MovementGuard();
				context.runOnClient((Minecraft mc) -> {
					blockGuard.start(mc.player.position());
					if (!SafeTeleport.start(DEST_POS, blockGuard, null, false)) {
						throw new AssertionError("block-only safe tp did not start");
					}
				});
				finishTeleport(context);
				context.waitTicks(5);
				assertEntityNear(context, world, villagerId, originalVillager, "villager after block-only TP");
				assertEntityNear(context, world, cartId, originalCart, "minecart after block-only TP");
				context.runOnClient((Minecraft mc) -> {
					if (mc.player == null || mc.player.position().distanceTo(DEST_POS) > 0.6) {
						throw new AssertionError("block-only TP did not arrive at the destination: "
								+ (mc.player == null ? "null" : mc.player.position()));
					}
				});
				System.out.println("[TM-GAMETEST] block-only safe tp restores pushed villager/minecart ok");

				// 2. TP-to-item with entity avoidance next to a villager: land clear of it.
				world.getServer().runCommand("tp @p 6.5 100 0.5");
				context.waitFor((Minecraft mc) -> mc.player != null
						&& mc.player.position().distanceTo(START_POS) < 0.3, 100);
				world.getServer().computeOnServer(server -> {
					ServerLevel level = server.overworld();
					ItemEntity item = new ItemEntity(level, 3.5, 100.0, 0.5,
							new ItemStack(Items.EMERALD));
					item.setNoGravity(true);
					item.setDeltaMovement(Vec3.ZERO);
					level.addFreshEntity(item);
					return true;
				});
				context.runOnClient((Minecraft mc) -> {
					MovementGuard itemGuard = new MovementGuard();
					itemGuard.start(mc.player.position());
					if (!SafeTeleport.start(new Vec3(3.5, 100.0, 0.5), itemGuard, null, true)) {
						throw new AssertionError("TP-to-item safe tp did not start");
					}
				});
				finishTeleport(context);
				context.waitTicks(5);
				assertEntityNear(context, world, villagerId, originalVillager, "villager after TP-to-item");
				assertEntityNear(context, world, cartId, originalCart, "minecart after TP-to-item");
				context.runOnClient((Minecraft mc) -> {
					Entity villager = mc.level.getEntity(villagerId);
					if (mc.player == null || villager == null) throw new AssertionError("player/villager missing");
					double dx = mc.player.getX() - villager.getX();
					double dz = mc.player.getZ() - villager.getZ();
					if (dx * dx + dz * dz < 0.7 * 0.7) {
						throw new AssertionError("TP-to-item landed overlapping the villager: "
								+ mc.player.position());
					}
					if (mc.player.position().distanceTo(new Vec3(3.5, 100.0, 0.5)) > 1.05) {
						throw new AssertionError("TP-to-item landed out of pickup range: "
								+ mc.player.position());
					}
				});
				System.out.println("[TM-GAMETEST] TP-to-item avoids villager ok");

				// 3. Entity-preferred routing (used automatically on remote servers): the
				// path goes around/over both entities without ever pushing them.
				world.getServer().runCommand("tp @p 6.5 100 0.5");
				context.waitFor((Minecraft mc) -> mc.player != null
						&& mc.player.position().distanceTo(START_POS) < 0.3, 100);
				context.runOnClient((Minecraft mc) -> {
					MovementGuard avoidGuard = new MovementGuard();
					avoidGuard.start(mc.player.position());
					if (!SafeTeleport.start(DEST_POS, avoidGuard, null, true)) {
						throw new AssertionError("entity-preferred safe tp did not start");
					}
				});
				boolean arrived = false;
				for (int i = 0; i < 200; i++) {
					context.waitTick();
					assertEntityNear(context, world, villagerId, originalVillager, "villager during avoid TP");
					assertEntityNear(context, world, cartId, originalCart, "minecart during avoid TP");
					arrived = context.computeOnClient((Minecraft mc) -> {
						if (!SafeTeleport.isActive()) return true;
						return SafeTeleport.tick();
					});
					if (arrived) break;
				}
				if (!arrived) throw new AssertionError("entity-preferred safe tp did not finish");
				context.waitTicks(5);
				context.runOnClient((Minecraft mc) -> {
					if (mc.player == null || mc.player.position().distanceTo(DEST_POS) > 0.6) {
						throw new AssertionError("entity-preferred TP did not arrive: "
								+ (mc.player == null ? "null" : mc.player.position()));
					}
				});
				System.out.println("[TM-GAMETEST] entity-preferred safe tp avoids touching entities ok");

				// 4. An entity spawned into the path after the teleport was planned must be
				// snapshotted dynamically and restored (rather than silently pushed).
				Vec3 lateStart = new Vec3(6.5, 100.0, -2.5);
				Vec3 lateDest = new Vec3(0.5, 100.0, -2.5);
				Vec3 latePos = new Vec3(3.5, 100.0, -2.5);
				world.getServer().runCommand("tp @p 6.5 100 -2.5");
				context.waitFor((Minecraft mc) -> mc.player != null
						&& mc.player.position().distanceTo(lateStart) < 0.3, 100);
				context.runOnClient((Minecraft mc) -> {
					MovementGuard lateGuard = new MovementGuard();
					lateGuard.start(mc.player.position());
					if (!SafeTeleport.start(lateDest, lateGuard, null, false)) {
						throw new AssertionError("late-entity safe tp did not start");
					}
				});
				world.getServer().runCommand("summon minecraft:villager 3.5 100 -2.5 {Invulnerable:1b}");
				int lateId = world.getServer().computeOnServer(server -> {
					var list = server.overworld().getEntitiesOfClass(Villager.class,
							AABB.ofSize(latePos, 3, 3, 3));
					if (list.isEmpty()) return -1;
					Villager v = list.get(0);
					var attr = v.getAttribute(Attributes.MOVEMENT_SPEED);
					if (attr != null) attr.setBaseValue(0.0);
					return v.getId();
				});
				if (lateId < 0) throw new AssertionError("late villager did not spawn");
				boolean lateDone = false;
				for (int i = 0; i < 200; i++) {
					context.waitTick();
					lateDone = context.computeOnClient((Minecraft mc) -> {
						if (!SafeTeleport.isActive()) return true;
						return SafeTeleport.tick();
					});
					if (lateDone) break;
				}
				if (!lateDone) throw new AssertionError("late-entity safe tp did not finish");
				context.waitTicks(5);
				assertEntityNear(context, world, lateId, latePos, "villager spawned into path");
				System.out.println("[TM-GAMETEST] dynamically captured late villager ok");

				// 5. A long descent must not deal server-side fall damage (the server resets
				// its fall distance only on a positive-dy move packet; client fallDistance=0
				// is not transmitted).
				world.getServer().runCommand("fill 6 103 2 7 103 3 minecraft:stone");
				Vec3 highStart = new Vec3(6.5, 104.0, 2.5);
				Vec3 lowDest = new Vec3(2.5, 100.0, 2.5);
				world.getServer().runCommand("tp @p 6.5 104 2.5");
				context.waitFor((Minecraft mc) -> mc.player != null
						&& mc.player.position().distanceTo(highStart) < 0.3, 100);
				context.waitTicks(5);
				float healthBefore = context.computeOnClient((Minecraft mc) -> mc.player.getHealth());
				context.runOnClient((Minecraft mc) -> {
					MovementGuard fallGuard = new MovementGuard();
					fallGuard.start(mc.player.position());
					if (!SafeTeleport.start(lowDest, fallGuard, null, false)) {
						throw new AssertionError("descent safe tp did not start");
					}
				});
				finishTeleport(context);
				context.waitTicks(15);
				context.runOnClient((Minecraft mc) -> {
					if (mc.player == null || mc.player.position().distanceTo(lowDest) > 0.6) {
						throw new AssertionError("descent TP did not arrive: "
								+ (mc.player == null ? "null" : mc.player.position()));
					}
					if (mc.player.getHealth() < healthBefore - 0.01f) {
						throw new AssertionError("descent safe tp caused fall damage: health "
								+ mc.player.getHealth() + " < " + healthBefore);
					}
				});
				world.getServer().computeOnServer(server -> {
					ServerPlayer sp = server.getPlayerList().getPlayers().get(0);
					if (sp.getHealth() < healthBefore - 0.01f) {
						throw new AssertionError("descent safe tp caused server fall damage: health "
								+ sp.getHealth() + " < " + healthBefore);
					}
					return true;
				});
				System.out.println("[TM-GAMETEST] descent safe tp avoids fall damage ok");

				// 6. Emergency force() over a long drop must also reset server fall distance.
				world.getServer().runCommand("tp @p 6.5 104 2.5");
				context.waitFor((Minecraft mc) -> mc.player != null
						&& mc.player.position().distanceTo(highStart) < 0.3, 100);
				context.waitTicks(5);
				float forceHealthBefore = context.computeOnClient((Minecraft mc) -> mc.player.getHealth());
				context.runOnClient((Minecraft mc) -> {
					MovementGuard forceGuard = new MovementGuard();
					forceGuard.start(mc.player.position());
					if (!SafeTeleport.force(lowDest, forceGuard)) {
						throw new AssertionError("force descent did not run");
					}
				});
				context.waitTicks(15);
				context.runOnClient((Minecraft mc) -> {
					if (mc.player == null || mc.player.position().distanceTo(lowDest) > 0.6) {
						throw new AssertionError("force descent did not arrive: "
								+ (mc.player == null ? "null" : mc.player.position()));
					}
					if (mc.player.getHealth() < forceHealthBefore - 0.01f) {
						throw new AssertionError("force descent caused fall damage: health "
								+ mc.player.getHealth() + " < " + forceHealthBefore);
					}
				});
				world.getServer().computeOnServer(server -> {
					ServerPlayer sp = server.getPlayerList().getPlayers().get(0);
					if (sp.getHealth() < forceHealthBefore - 0.01f) {
						throw new AssertionError("force descent caused server fall damage: health "
								+ sp.getHealth() + " < " + forceHealthBefore);
					}
					return true;
				});
				System.out.println("[TM-GAMETEST] force descent avoids fall damage ok");
			} finally {
				context.runOnClient((Minecraft mc) -> SafeTeleport.abort());
			}
		}
	}

	private static void finishTeleport(ClientGameTestContext context) {
		boolean done = false;
		for (int i = 0; i < 200; i++) {
			context.waitTick();
			done = context.computeOnClient((Minecraft mc) -> {
				if (!SafeTeleport.isActive()) return true;
				return SafeTeleport.tick();
			});
			if (done) break;
		}
		if (!done) throw new AssertionError("safe tp did not finish");
	}

	private static Vec3 serverPosition(TestSingleplayerContext world, int id, Vec3 fallback) {
		return world.getServer().computeOnServer(server -> {
			Entity entity = server.overworld().getEntity(id);
			return entity == null ? fallback : entity.position();
		});
	}

	private static void assertEntityNear(ClientGameTestContext context, TestSingleplayerContext world,
			int id, Vec3 expected, String what) {
		Vec3 serverPos = serverPosition(world, id, null);
		if (serverPos == null || serverPos.distanceTo(expected) > 0.05) {
			throw new AssertionError(what + " server position moved: " + serverPos + " vs " + expected);
		}
		context.runOnClient((Minecraft mc) -> {
			Entity entity = mc.level.getEntity(id);
			if (entity == null || entity.position().distanceTo(expected) > 0.05) {
				throw new AssertionError(what + " client position moved: "
						+ (entity == null ? "null" : entity.position()) + " vs " + expected);
			}
		});
	}
}
