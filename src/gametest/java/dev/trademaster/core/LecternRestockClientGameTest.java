package dev.trademaster.core;

import dev.trademaster.config.TradeMasterConfig;
import dev.trademaster.strategy.LecternRestock;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.item.Items;

/**
 * Real-client restock check: moving the work-block stack into the offhand must finish
 * with the server-synced cursor empty and a displaced offhand item returned to the
 * inventory. This is the path that used to leave a ghost cursor on 1.21.4+ (raw clicks
 * with EMPTY carried data and separate cursor packets).
 */
@SuppressWarnings("UnstableApiUsage")
public class LecternRestockClientGameTest implements FabricClientGameTest {

	@Override
	public void runTest(ClientGameTestContext context) {
		try (TestSingleplayerContext world = context.worldBuilder().create()) {
			world.getClientLevel().waitForChunksRender();
			String previousBlock = context.computeOnClient(mc -> TradeMasterConfig.INSTANCE.workBlockId);
			try {
				context.runOnClient(mc -> TradeMasterConfig.INSTANCE.workBlockId = "minecraft:lectern");

				// case 1: offhand occupied — the displaced item must come back to the source slot
				world.getServer().runCommand("clear @p");
				world.getServer().runCommand("item replace entity @p weapon.offhand with minecraft:stone 1");
				world.getServer().runCommand("give @p minecraft:lectern 4");
				context.waitFor((Minecraft mc) -> mc.player != null
						&& mc.player.getOffhandItem().is(Items.STONE)
						&& Preconditions.countItem(mc.player, Items.LECTERN) == 4);
				context.runOnClient(mc -> LecternRestock.resetRestock());
				if (!settleRestock(context)) throw new AssertionError("restock did not settle (occupied offhand)");
				context.runOnClient(mc -> {
					LocalPlayer p = mc.player;
					if (p == null) throw new AssertionError("no player");
					if (!p.getOffhandItem().is(Items.LECTERN)) {
						throw new AssertionError("lectern was not moved to the offhand");
					}
					if (!p.containerMenu.getCarried().isEmpty()) {
						throw new AssertionError("ghost cursor left after restock: " + p.containerMenu.getCarried());
					}
					if (Preconditions.countItem(p, Items.LECTERN) != 4
							|| Preconditions.countItem(p, Items.STONE) != 1) {
						throw new AssertionError("items were lost/duplicated during restock");
					}
				});
				System.out.println("[TM-GAMETEST] restock occupied offhand ok");

				// case 2: empty offhand
				world.getServer().runCommand("clear @p");
				world.getServer().runCommand("item replace entity @p weapon.offhand with minecraft:air");
				world.getServer().runCommand("give @p minecraft:lectern 3");
				context.waitFor((Minecraft mc) -> mc.player != null
						&& mc.player.getOffhandItem().isEmpty()
						&& Preconditions.countItem(mc.player, Items.LECTERN) == 3);
				context.runOnClient(mc -> LecternRestock.resetRestock());
				if (!settleRestock(context)) throw new AssertionError("restock did not settle (empty offhand)");
				context.runOnClient(mc -> {
					LocalPlayer p = mc.player;
					if (p == null) throw new AssertionError("no player");
					if (!p.getOffhandItem().is(Items.LECTERN)) {
						throw new AssertionError("lectern was not moved to the offhand");
					}
					if (!p.containerMenu.getCarried().isEmpty()) {
						throw new AssertionError("ghost cursor left after restock: " + p.containerMenu.getCarried());
					}
					if (Preconditions.countItem(p, Items.LECTERN) != 3) {
						throw new AssertionError("lecterns were lost/duplicated during restock");
					}
				});
				System.out.println("[TM-GAMETEST] restock empty offhand ok");
			} finally {
				context.runOnClient(mc -> TradeMasterConfig.INSTANCE.workBlockId = previousBlock);
			}
		}
	}

	private static boolean settleRestock(ClientGameTestContext context) {
		for (int i = 0; i < 100; i++) {
			context.waitTick();
			boolean done = context.computeOnClient(mc -> {
				LocalPlayer p = mc.player;
				if (p == null) return false;
				if (LecternRestock.hasPendingBatch()) {
					LecternRestock.restock(p);
					return false;
				}
				if (LecternRestock.offhandHasWorkItem(p)
						&& p.containerMenu.getCarried().isEmpty()) {
					return true;
				}
				if (!LecternRestock.restock(p)) return false;
				return false;
			});
			if (done) return true;
		}
		return false;
	}
}
