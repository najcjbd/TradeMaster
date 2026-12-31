package dev.trademaster.core;

import dev.trademaster.config.TradeMasterConfig;
import dev.trademaster.exec.AutoEat;
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest;
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext;
import net.fabricmc.fabric.api.client.gametest.v1.context.TestSingleplayerContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.game.ClientboundSetHealthPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.util.Map;

/**
 * Real-client auto-eat checks: with hunger low, the manager must choose the highest-saturation
 * food in the inventory (golden carrot over bread), eat one, and restore the original hotbar
 * selection and item layout. Covers main-inventory swap, another hotbar slot, and the selected
 * slot itself.
 */
@SuppressWarnings("UnstableApiUsage")
public class AutoEatClientGameTest implements FabricClientGameTest {

	@Override
	public void runTest(ClientGameTestContext context) {
		try (TestSingleplayerContext world = context.worldBuilder().create()) {
			world.getClientLevel().waitForChunksRender();
			boolean previousAuto = context.computeOnClient(mc -> TradeMasterConfig.INSTANCE.autoEat);
			int previousThreshold = context.computeOnClient(mc -> TradeMasterConfig.INSTANCE.autoEatThreshold);
			try {
				context.runOnClient(mc -> {
					TradeMasterConfig.INSTANCE.autoEat = true;
					TradeMasterConfig.INSTANCE.autoEatThreshold = 9;
				});

				// 1. Best food in the main inventory is swapped into the selected hotbar slot.
				Map<Integer, ItemStack> mainInventory = Map.of(
						0, new ItemStack(Items.STICK, 5),
						9, new ItemStack(Items.GOLDEN_CARROT, 2),
						10, new ItemStack(Items.BREAD, 3));
				prepareWorld(context, world, mainInventory, 0, 9, Items.GOLDEN_CARROT);
				runAutoEat(context);
				assertClientState(context, 0, Map.of(
						0, new ItemStack(Items.STICK, 5),
						9, new ItemStack(Items.GOLDEN_CARROT, 1),
						10, new ItemStack(Items.BREAD, 3)));
				assertServerState(world, 0, Map.of(
						0, new ItemStack(Items.STICK, 5),
						9, new ItemStack(Items.GOLDEN_CARROT, 1),
						10, new ItemStack(Items.BREAD, 3)));

				// 2. Best food in another hotbar slot: select it, eat, restore the original slot.
				Map<Integer, ItemStack> hotbar = Map.of(
						0, new ItemStack(Items.STICK, 5),
						4, new ItemStack(Items.GOLDEN_CARROT, 2),
						5, new ItemStack(Items.BREAD, 3));
				prepareWorld(context, world, hotbar, 0, 4, Items.GOLDEN_CARROT);
				runAutoEat(context);
				assertClientState(context, 0, Map.of(
						0, new ItemStack(Items.STICK, 5),
						4, new ItemStack(Items.GOLDEN_CARROT, 1),
						5, new ItemStack(Items.BREAD, 3)));
				assertServerState(world, 0, Map.of(
						0, new ItemStack(Items.STICK, 5),
						4, new ItemStack(Items.GOLDEN_CARROT, 1),
						5, new ItemStack(Items.BREAD, 3)));

				// 3. Best food already in the selected slot: no slot change at all.
				Map<Integer, ItemStack> selected = Map.of(
						0, new ItemStack(Items.GOLDEN_CARROT, 2),
						8, new ItemStack(Items.STICK, 5));
				prepareWorld(context, world, selected, 0, 0, Items.GOLDEN_CARROT);
				runAutoEat(context);
				assertClientState(context, 0, Map.of(
						0, new ItemStack(Items.GOLDEN_CARROT, 1),
						8, new ItemStack(Items.STICK, 5)));
				assertServerState(world, 0, Map.of(
						0, new ItemStack(Items.GOLDEN_CARROT, 1),
						8, new ItemStack(Items.STICK, 5)));

				// 4. A non-zero original selection is restored after a main-inventory swap.
				Map<Integer, ItemStack> offSlot = Map.of(
						2, new ItemStack(Items.STICK, 5),
						9, new ItemStack(Items.GOLDEN_CARROT, 2));
				prepareWorld(context, world, offSlot, 2, 9, Items.GOLDEN_CARROT);
				runAutoEat(context);
				assertClientState(context, 2, Map.of(
						2, new ItemStack(Items.STICK, 5),
						9, new ItemStack(Items.GOLDEN_CARROT, 1)));
				assertServerState(world, 2, Map.of(
						2, new ItemStack(Items.STICK, 5),
						9, new ItemStack(Items.GOLDEN_CARROT, 1)));

				// 5. A non-zero original selection is restored after eating from another hotbar slot.
				Map<Integer, ItemStack> offHotbar = Map.of(
						2, new ItemStack(Items.STICK, 5),
						6, new ItemStack(Items.GOLDEN_CARROT, 2));
				prepareWorld(context, world, offHotbar, 2, 6, Items.GOLDEN_CARROT);
				runAutoEat(context);
				assertClientState(context, 2, Map.of(
						2, new ItemStack(Items.STICK, 5),
						6, new ItemStack(Items.GOLDEN_CARROT, 1)));
				assertServerState(world, 2, Map.of(
						2, new ItemStack(Items.STICK, 5),
						6, new ItemStack(Items.GOLDEN_CARROT, 1)));

				// 6. A screen opened before use waits without eating, then finishes after it closes.
				Map<Integer, ItemStack> screenInventory = Map.of(
						0, new ItemStack(Items.STICK, 5),
						9, new ItemStack(Items.GOLDEN_CARROT, 2));
				prepareWorld(context, world, screenInventory, 0, 9, Items.GOLDEN_CARROT);
				context.runOnClient(mc -> {
					if (!AutoEat.maybeStart(mc)) throw new AssertionError("screen-wait auto-eat did not start");
					mc.gui.setScreen(new InventoryScreen(mc.player));
				});
				context.waitTicks(20);
				context.runOnClient(mc -> {
					if (!AutoEat.isActive()) throw new AssertionError("auto-eat finished while screen open");
					if (mc.player.getFoodData().getFoodLevel() > 4) {
						throw new AssertionError("auto-eat ate while screen open");
					}
					mc.gui.setScreen(null);
				});
				context.waitFor(mc -> !AutoEat.isActive(), 300);
				context.waitTicks(10);
				assertClientState(context, 0, Map.of(
						0, new ItemStack(Items.STICK, 5),
						9, new ItemStack(Items.GOLDEN_CARROT, 1)));
				assertServerState(world, 0, Map.of(
						0, new ItemStack(Items.STICK, 5),
						9, new ItemStack(Items.GOLDEN_CARROT, 1)));

		// 7. Resetting (death/disconnect/stop) while a main-inventory swap is active
				// must still restore the layout through the deferred undo.
				Map<Integer, ItemStack> interrupted = Map.of(
						0, new ItemStack(Items.STICK, 5),
						9, new ItemStack(Items.GOLDEN_CARROT, 2));
				prepareWorld(context, world, interrupted, 0, 9, Items.GOLDEN_CARROT);
				context.runOnClient(mc -> {
					if (!AutoEat.maybeStart(mc)) throw new AssertionError("interrupted auto-eat did not start");
				});
				context.waitFor(mc -> mc.player != null
						&& mc.player.getInventory().getItem(0).is(Items.GOLDEN_CARROT)
						&& mc.player.getInventory().getItem(9).is(Items.STICK), 200);
				context.runOnClient(mc -> AutoEat.reset());
				context.waitFor(mc -> {
					LocalPlayer p = mc.player;
					if (p == null) return false;
					ItemStack s0 = p.getInventory().getItem(0);
					ItemStack s9 = p.getInventory().getItem(9);
					return s0.is(Items.STICK) && s0.getCount() == 5
							&& s9.is(Items.GOLDEN_CARROT)
							&& s9.getCount() >= 1 && s9.getCount() <= 2;
				}, 200);
				context.waitTicks(10);
				context.runOnClient(mc -> {
					LocalPlayer p = mc.player;
					if (p == null) throw new AssertionError("player gone after reset undo");
					if (p.getInventory().getSelectedSlot() != 0) {
						throw new AssertionError("selection not restored after reset");
					}
					if (p.isUsingItem() || mc.options.keyUse.isDown()) {
						throw new AssertionError("reset left use active");
					}
				});
				world.getServer().computeOnServer(server -> {
					ServerPlayer p = server.getPlayerList().getPlayers().get(0);
					ItemStack s0 = p.getInventory().getItem(0);
					ItemStack s9 = p.getInventory().getItem(9);
					if (!s0.is(Items.STICK) || s0.getCount() != 5
							|| !s9.is(Items.GOLDEN_CARROT)
							|| s9.getCount() < 1 || s9.getCount() > 2) {
						throw new AssertionError("server layout not restored after reset: "
								+ s0 + " / " + s9);
					}
					return true;
				});
				System.out.println("[TM-GAMETEST] auto-eat reset restores layout ok");

				System.out.println("[TM-GAMETEST] auto-eat selects best food and restores hotbar ok");
			} finally {
				context.runOnClient(mc -> {
					AutoEat.reset();
					TradeMasterConfig.INSTANCE.autoEat = previousAuto;
					TradeMasterConfig.INSTANCE.autoEatThreshold = previousThreshold;
				});
			}
		}
	}

	private static void prepareWorld(ClientGameTestContext context, TestSingleplayerContext world,
			Map<Integer, ItemStack> items, int selectedSlot, int foodSlot, Item foodItem) {
		world.getServer().computeOnServer(server -> {
			ServerPlayer p = server.getPlayerList().getPlayers().get(0);
			for (int i = 0; i < 36; i++) p.getInventory().setItem(i, ItemStack.EMPTY);
			for (var entry : items.entrySet()) {
				p.getInventory().setItem(entry.getKey(), entry.getValue().copy());
			}
			p.getInventory().setSelectedSlot(selectedSlot);
			p.getFoodData().setFoodLevel(4);
			p.getFoodData().setSaturation(0.0f);
			p.connection.send(new ClientboundSetHealthPacket(p.getHealth(), 4, 0.0f));
			p.containerMenu.broadcastChanges();
			return true;
		});
		context.runOnClient(mc -> {
			LocalPlayer p = mc.player;
			if (p == null) return;
			p.getInventory().setSelectedSlot(selectedSlot);
			p.getFoodData().setFoodLevel(4);
			p.getFoodData().setSaturation(0.0f);
		});
		context.waitFor(mc -> {
			LocalPlayer p = mc.player;
			if (p == null || p.getInventory().getSelectedSlot() != selectedSlot) return false;
			if (p.getFoodData().getFoodLevel() > 4
					|| !p.getInventory().getItem(foodSlot).is(foodItem)) return false;
			for (int i = 0; i < 36; i++) {
				ItemStack expected = items.get(i);
				ItemStack stack = p.getInventory().getItem(i);
				if (expected == null) {
					if (!stack.isEmpty()) return false;
				} else if (!ItemStack.isSameItemSameComponents(stack, expected)
						|| stack.getCount() != expected.getCount()) {
					return false;
				}
			}
			return true;
		}, 200);
	}

	private static void runAutoEat(ClientGameTestContext context) {
		context.runOnClient(mc -> {
			if (!AutoEat.maybeStart(mc)) throw new AssertionError("auto-eat did not start");
		});
		context.waitFor(mc -> !AutoEat.isActive(), 300);
		context.waitTicks(10);
	}

	private static void assertClientState(ClientGameTestContext context, int selectedSlot,
			Map<Integer, ItemStack> expected) {
		context.runOnClient(mc -> {
			LocalPlayer p = mc.player;
			if (p == null) throw new AssertionError("player gone");
			if (mc.options.keyUse.isDown()) {
				throw new AssertionError("auto-eat left the use key pressed");
			}
			if (p.isUsingItem()) throw new AssertionError("auto-eat left the player using an item");
			if (p.getInventory().getSelectedSlot() != selectedSlot) {
				throw new AssertionError("hotbar selection was not restored: "
						+ p.getInventory().getSelectedSlot());
			}
			for (var entry : expected.entrySet()) {
				ItemStack actual = p.getInventory().getItem(entry.getKey());
				if (!ItemStack.isSameItemSameComponents(actual, entry.getValue())
						|| actual.getCount() != entry.getValue().getCount()) {
					throw new AssertionError("client slot " + entry.getKey() + " wrong: "
							+ actual + ", expected " + entry.getValue());
				}
			}
			if (p.getFoodData().getFoodLevel() != 10) {
				throw new AssertionError("player food not restored/eaten: "
						+ p.getFoodData().getFoodLevel());
			}
		});
	}

	private static void assertServerState(TestSingleplayerContext world, int selectedSlot,
			Map<Integer, ItemStack> expected) {
		world.getServer().computeOnServer(server -> {
			ServerPlayer p = server.getPlayerList().getPlayers().get(0);
			if (p.getInventory().getSelectedSlot() != selectedSlot) {
				throw new AssertionError("server hotbar selection wrong: "
						+ p.getInventory().getSelectedSlot());
			}
			for (var entry : expected.entrySet()) {
				ItemStack actual = p.getInventory().getItem(entry.getKey());
				if (!ItemStack.isSameItemSameComponents(actual, entry.getValue())
						|| actual.getCount() != entry.getValue().getCount()) {
					throw new AssertionError("server slot " + entry.getKey() + " wrong: "
							+ actual + ", expected " + entry.getValue());
				}
			}
			if (p.getFoodData().getFoodLevel() != 10) {
				throw new AssertionError("server food wrong: " + p.getFoodData().getFoodLevel());
			}
			if (p.isUsingItem()) throw new AssertionError("server player still using item");
			return true;
		});
	}
}
