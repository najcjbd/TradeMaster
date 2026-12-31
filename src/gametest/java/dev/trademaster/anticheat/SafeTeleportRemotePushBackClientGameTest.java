package dev.trademaster.anticheat;

import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.vehicle.minecart.Minecart;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * Exercises the remote-server push-back path on the integrated authoritative server:
 * force the block-only fallback through a villager (simulating an unavoidable touch on a
 * remote server), then verify the closed-loop push-back returns the villager near its
 * original position and the player returns to the teleport destination.
 */
@SuppressWarnings("UnstableApiUsage")
public class SafeTeleportRemotePushBackClientGameTest implements FabricClientGameTest {

	private static final Vec3 START = new Vec3(6.5, 100.0, 0.5);
	private static final Vec3 DEST = new Vec3(0.5, 100.0, 0.5);
	private static final Vec3 VILLAGER = new Vec3(3.5, 100.0, 0.5);

	@Override
	public void runTest(ClientGameTestContext context) {
		boolean oldRemote = SafeTeleport.forceRemoteForTest;
		boolean oldFallback = SafeTeleport.forceFallbackForTest;
		SafeTeleport.forceRemoteForTest = true;
		SafeTeleport.forceFallbackForTest = true;
		try (TestSingleplayerContext world = context.worldBuilder().create()) {
			world.getClientLevel().waitForChunksRender();
			world.getServer().runCommand("fill -5 99 -3 9 99 3 minecraft:stone");
			world.getServer().runCommand("tp @p 6.5 100 0.5");
			world.getServer().runCommand("summon minecraft:villager 3.5 100 0.5 {Invulnerable:1b}");
			world.getServer().runCommand("attribute @e[type=minecraft:villager,sort=nearest,limit=1] minecraft:movement_speed base set 0");
			context.waitFor((Minecraft mc) -> mc.player != null && mc.level != null
					&& mc.player.position().distanceTo(START) < 0.3
					&& !mc.level.getEntitiesOfClass(Villager.class, AABB.ofSize(VILLAGER, 3, 3, 3)).isEmpty(), 200);
			context.waitTicks(5);
			int id = world.getServer().computeOnServer(server -> server.overworld()
					.getEntitiesOfClass(Villager.class, AABB.ofSize(VILLAGER, 3, 3, 3)).get(0).getId());
			Vec3 original = world.getServer().computeOnServer(server -> server.overworld().getEntity(id).position());
			try {
				context.runOnClient((Minecraft mc) -> {
					MovementGuard guard = new MovementGuard();
					guard.start(mc.player.position());
					if (!SafeTeleport.start(DEST, guard, null, false)) {
						throw new AssertionError("forced-fallback teleport did not start");
					}
				});
				boolean done = false;
				for (int i = 0; i < 900; i++) {
					context.waitTick();
					done = context.computeOnClient((Minecraft mc) -> {
						if (!SafeTeleport.isActive()) return true;
						return SafeTeleport.tick();
					});
					if (done) break;
				}
				if (!done) throw new AssertionError("remote push-back teleport did not finish");
				context.waitTicks(10);
				Vec3 clientPos = context.computeOnClient((Minecraft mc) -> {
					Entity e = mc.level.getEntity(id);
					return e == null ? null : e.position();
				});
				Vec3 serverPos = world.getServer().computeOnServer(server -> {
					Entity e = server.overworld().getEntity(id);
					return e == null ? null : e.position();
				});
				System.out.println("[TM-GAMETEST] remote push-back orig=" + original
						+ " server=" + serverPos + " client=" + clientPos
						+ " player=" + context.computeOnClient(mc -> mc.player.position()));
				if (serverPos == null || clientPos == null) throw new AssertionError("villager missing");
				if (horizontal(serverPos, original) > 0.35 || horizontal(clientPos, original) > 0.35) {
					throw new AssertionError("villager was not pushed back: server=" + serverPos
							+ " client=" + clientPos + " original=" + original);
				}
				context.runOnClient((Minecraft mc) -> {
					if (mc.player == null || horizontal(mc.player.position(), DEST) > 0.6) {
						throw new AssertionError("player did not return to destination: "
								+ (mc.player == null ? "null" : mc.player.position()));
					}
				});
				System.out.println("[TM-GAMETEST] remote push-back restores villager ok");

				// Minecart variant on a separate strip, so the previous villager is irrelevant.
				Vec3 start2 = new Vec3(6.5, 100.0, 10.5);
				Vec3 dest2 = new Vec3(0.5, 100.0, 10.5);
				Vec3 cartPos = new Vec3(3.5, 100.0, 10.5);
				world.getServer().runCommand("fill -20 99 8 9 99 12 minecraft:stone");
				world.getServer().runCommand("tp @p 6.5 100 10.5");
				world.getServer().runCommand("summon minecraft:minecart 3.5 100 10.5");
				context.waitFor((Minecraft mc) -> mc.player != null && mc.player.position().distanceTo(start2) < 0.3
						&& !mc.level.getEntitiesOfClass(Minecart.class, AABB.ofSize(cartPos, 3, 3, 3)).isEmpty(), 200);
				context.waitTicks(5);
				int cartId = world.getServer().computeOnServer(server -> server.overworld()
						.getEntitiesOfClass(Minecart.class, AABB.ofSize(cartPos, 3, 3, 3)).get(0).getId());
				Vec3 originalCart = world.getServer().computeOnServer(server -> server.overworld().getEntity(cartId).position());
				context.runOnClient((Minecraft mc) -> {
					MovementGuard guard = new MovementGuard();
					guard.start(mc.player.position());
					if (!SafeTeleport.start(dest2, guard, null, false)) {
						throw new AssertionError("forced-fallback minecart teleport did not start");
					}
				});
				boolean cartDone = false;
				for (int i = 0; i < 900; i++) {
					context.waitTick();
					cartDone = context.computeOnClient((Minecraft mc) -> {
						if (!SafeTeleport.isActive()) return true;
						return SafeTeleport.tick();
					});
					if (cartDone) break;
				}
				if (!cartDone) throw new AssertionError("remote minecart push-back teleport did not finish");
				context.waitTicks(10);
				Vec3 clientCart = context.computeOnClient((Minecraft mc) -> {
					Entity e = mc.level.getEntity(cartId);
					return e == null ? null : e.position();
				});
				Vec3 serverCart = world.getServer().computeOnServer(server -> {
					Entity e = server.overworld().getEntity(cartId);
					return e == null ? null : e.position();
				});
				System.out.println("[TM-GAMETEST] remote push-back minecart orig=" + originalCart
						+ " server=" + serverCart + " client=" + clientCart
						+ " player=" + context.computeOnClient(mc -> mc.player.position()));
				if (serverCart == null || clientCart == null) throw new AssertionError("minecart missing");
				if (horizontal(serverCart, originalCart) > 0.35 || horizontal(clientCart, originalCart) > 0.35) {
					throw new AssertionError("minecart was not pushed back: server=" + serverCart
							+ " client=" + clientCart + " original=" + originalCart);
				}
				context.runOnClient((Minecraft mc) -> {
					if (mc.player == null || horizontal(mc.player.position(), dest2) > 0.6) {
						throw new AssertionError("player did not return to destination after minecart: "
								+ (mc.player == null ? "null" : mc.player.position()));
					}
				});
				System.out.println("[TM-GAMETEST] remote push-back restores minecart ok");

				// Grazing variant: only a few centimetres of overlap produces a small push
				// (between tolerance and the early-stop margin), exercising the small-drift fix.
				Vec3 start3 = new Vec3(6.5, 100.0, 21.05);
				Vec3 dest3 = new Vec3(0.5, 100.0, 21.05);
				Vec3 villager3 = new Vec3(3.5, 100.0, 20.5);
				world.getServer().runCommand("fill -5 99 19 9 99 23 minecraft:stone");
				world.getServer().runCommand("tp @p 6.5 100 21.05");
				world.getServer().runCommand("summon minecraft:villager 3.5 100 20.5 {Invulnerable:1b}");
				world.getServer().runCommand("attribute @e[type=minecraft:villager,sort=nearest,limit=1] minecraft:movement_speed base set 0");
				context.waitFor((Minecraft mc) -> mc.player != null && mc.player.position().distanceTo(start3) < 0.3
						&& !mc.level.getEntitiesOfClass(Villager.class, AABB.ofSize(villager3, 3, 3, 3)).isEmpty(), 200);
				context.waitTicks(5);
				int grazeId = world.getServer().computeOnServer(server -> server.overworld()
						.getEntitiesOfClass(Villager.class, AABB.ofSize(villager3, 3, 3, 3)).get(0).getId());
				Vec3 grazeOrig = world.getServer().computeOnServer(server -> {
					Entity e = server.overworld().getEntity(grazeId);
					if (e instanceof Villager v) {
						var attr = v.getAttribute(Attributes.MOVEMENT_SPEED);
						if (attr != null) attr.setBaseValue(0.0);
					}
					return e.position();
				});
				context.runOnClient((Minecraft mc) -> {
					MovementGuard guard = new MovementGuard();
					guard.start(mc.player.position());
					if (!SafeTeleport.start(dest3, guard, null, false)) {
						throw new AssertionError("forced-fallback grazing teleport did not start");
					}
				});
				boolean grazeDone = false;
				for (int i = 0; i < 900; i++) {
					context.waitTick();
					grazeDone = context.computeOnClient((Minecraft mc) -> {
						if (!SafeTeleport.isActive()) return true;
						return SafeTeleport.tick();
					});
					if (grazeDone) break;
				}
				if (!grazeDone) throw new AssertionError("grazing push-back teleport did not finish");
				context.waitTicks(10);
				Vec3 grazeClient = context.computeOnClient((Minecraft mc) -> {
					Entity e = mc.level.getEntity(grazeId);
					return e == null ? null : e.position();
				});
				Vec3 grazeServer = world.getServer().computeOnServer(server -> {
					Entity e = server.overworld().getEntity(grazeId);
					return e == null ? null : e.position();
				});
				System.out.println("[TM-GAMETEST] remote push-back grazing orig=" + grazeOrig
						+ " server=" + grazeServer + " client=" + grazeClient
						+ " player=" + context.computeOnClient(mc -> mc.player.position()));
				if (grazeServer == null || grazeClient == null) throw new AssertionError("grazed villager missing");
				if (horizontal(grazeServer, grazeOrig) > 0.35 || horizontal(grazeClient, grazeOrig) > 0.35) {
					throw new AssertionError("grazed villager was not pushed back: server=" + grazeServer
							+ " client=" + grazeClient + " original=" + grazeOrig);
				}
				context.runOnClient((Minecraft mc) -> {
					if (mc.player == null || horizontal(mc.player.position(), dest3) > 0.6) {
						throw new AssertionError("player did not return to destination after grazing: "
								+ (mc.player == null ? "null" : mc.player.position()));
					}
				});
				System.out.println("[TM-GAMETEST] remote push-back restores grazed villager ok");
			} finally {
				context.runOnClient((Minecraft mc) -> SafeTeleport.abort());
			}
		} finally {
			SafeTeleport.forceRemoteForTest = oldRemote;
			SafeTeleport.forceFallbackForTest = oldFallback;
		}
	}

	private static double horizontal(Vec3 a, Vec3 b) {
		double dx = a.x - b.x;
		double dz = a.z - b.z;
		return Math.sqrt(dx * dx + dz * dz);
	}
}
