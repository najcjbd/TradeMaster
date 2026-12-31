package dev.trademaster.exec;

import dev.trademaster.compat.McFood;
import dev.trademaster.config.TradeMasterConfig;
import dev.trademaster.core.Interactions;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.ItemStack;

/**
 * Auto-eat manager. While the pipeline is running (between actions, never mid-lock or
 * mid-teleport) and hunger drops to the configured threshold, it picks the food that
 * restores the highest saturation from the inventory, eats one, then restores the
 * original hotbar selection and item layout before the pipeline continues.
 */
public final class AutoEat {

	private enum Stage { IDLE, SWAP_IN, START_USE, EATING, SETTLE, SWAP_OUT, RESTORE_SLOT }

	private static final int SETTLE_TICKS = 10;
	private static final int EAT_TIMEOUT_TICKS = 220;
	private static final int SYNC_GRACE_TICKS = 20;
	private static final int MAX_EAT_ATTEMPTS = 2;

	private static Stage stage = Stage.IDLE;
	private static int originalSlot = -1;
	private static int foodSlot = -1;
	private static ItemStack originalStack = ItemStack.EMPTY;
	private static ItemStack foodStack = ItemStack.EMPTY;
	private static int ticks = 0;
	private static int retries = 0;
	private static boolean swapped = false;
	private static int foodBefore = -1;
	private static int eatAttempts = 0;
	private static boolean stoppedUsing = false;
	private static boolean useKeyHeld = false;
	private static boolean swapInSent = false;
	private static boolean swapOutSent = false;

	private AutoEat() {}

	public static boolean isActive() {
		return stage != Stage.IDLE;
	}

	public static void reset() {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc == null ? null : mc.player;
		if (useKeyHeld) {
			releaseUseKey(mc);
			if (player != null && player.isUsingItem()) player.stopUsingItem();
		}
		stage = Stage.IDLE;
		originalSlot = -1;
		foodSlot = -1;
		originalStack = ItemStack.EMPTY;
		foodStack = ItemStack.EMPTY;
		ticks = 0;
		retries = 0;
		swapped = false;
		foodBefore = -1;
		eatAttempts = 0;
		stoppedUsing = false;
		swapInSent = false;
		swapOutSent = false;
	}

	/** Keeps vanilla from releasing the item between ticks while auto-eat holds use. */
	public static void onClientTickStart(Minecraft mc) {
		if (!useKeyHeld) return;
		LocalPlayer player = mc == null ? null : mc.player;
		if (stage != Stage.EATING || player == null || !player.isUsingItem()) {
			releaseUseKey(mc);
			return;
		}
		if (mc.options != null) mc.options.keyUse.setDown(true);
	}

	private static void holdUseKey(Minecraft mc) {
		if (mc == null || mc.options == null) return;
		mc.options.keyUse.setDown(true);
		useKeyHeld = true;
	}

	private static void releaseUseKey(Minecraft mc) {
		if (!useKeyHeld) return;
		useKeyHeld = false;
		if (mc != null && mc.options != null) mc.options.keyUse.setDown(false);
	}

	/** Starts eating when hunger is at/below the threshold and a suitable food exists. */
	public static boolean maybeStart(Minecraft mc) {
		if (stage != Stage.IDLE) return true;
		TradeMasterConfig config = TradeMasterConfig.INSTANCE;
		if (!config.autoEat) return false;
		LocalPlayer player = mc.player;
		if (player == null || mc.level == null || mc.gameMode == null || player.connection == null) return false;
		if (mc.isPaused() || mc.gui.screen() != null) return false;
		int threshold = Math.max(1, Math.min(19, config.autoEatThreshold));
		if (player.getFoodData().getFoodLevel() > threshold) return false;
		if (player.isUsingItem() || mc.options.keyUse.isDown()) return false;
		if (player.containerMenu != player.inventoryMenu) return false;
		if (!player.containerMenu.getCarried().isEmpty()) return false;

		int bestSlot = -1;
		McFood.FoodValue best = null;
		for (int i = 0; i < 36; i++) {
			ItemStack stack = player.getInventory().getItem(i);
			McFood.FoodValue value = McFood.value(stack);
			if (value == null || value.nutrition() <= 0) continue;
			if (!player.canEat(value.canAlwaysEat())) continue;
			if (best == null
					|| value.saturation() > best.saturation() + 1.0E-4f
					|| (Math.abs(value.saturation() - best.saturation()) <= 1.0E-4f
							&& value.nutrition() > best.nutrition())) {
				best = value;
				bestSlot = i;
			}
		}
		if (bestSlot < 0 || best == null) return false;

		originalSlot = player.getInventory().getSelectedSlot();
		foodSlot = bestSlot;
		foodStack = player.getInventory().getItem(bestSlot).copy();
		originalStack = ItemStack.EMPTY;
		swapped = bestSlot >= 9;
		ticks = 0;
		retries = 0;
		foodBefore = player.getFoodData().getFoodLevel();
		eatAttempts = 0;
		stoppedUsing = false;
		if (swapped) {
			originalStack = player.getInventory().getItem(originalSlot).copy();
			swapInSent = false;
			stage = Stage.SWAP_IN;
			return true;
		}
		if (bestSlot != originalSlot) Interactions.selectHotbarSlot(player, bestSlot);
		stage = Stage.START_USE;
		return true;
	}

	/** Drives an in-progress auto-eat; true while the pipeline must wait. */
	public static boolean tickActive(Minecraft mc) {
		if (stage == Stage.IDLE) return false;
		LocalPlayer player = mc.player;
		if (player == null || mc.level == null || mc.gameMode == null || player.connection == null
				|| player.isDeadOrDying()) {
			stopUsing(mc, player);
			reset();
			return false;
		}
		if (mc.isPaused()) return true;
		ticks++;
		switch (stage) {
			case SWAP_IN -> tickSwapIn(mc, player);
			case START_USE -> tickStartUse(mc, player);
			case EATING -> tickEating(mc, player);
			case SETTLE -> tickSettle(player);
			case SWAP_OUT -> tickSwapOut(mc, player);
			case RESTORE_SLOT -> tickRestoreSlot(player);
			case IDLE -> {}
		}
		return stage != Stage.IDLE;
	}

	private static void tickSwapIn(Minecraft mc, LocalPlayer player) {
		if (player.containerMenu != player.inventoryMenu
				|| !player.containerMenu.getCarried().isEmpty()) {
			ticks = 0;
			return;
		}
		if (ticks == 1 && !swapInSent) {
			swapInSent = true;
			mc.gameMode.handleContainerInput(0, foodSlot, originalSlot,
					net.minecraft.world.inventory.ContainerInput.SWAP, player);
			return;
		}
		if (ticks < 4) return;
		boolean landed = sameStack(player.getInventory().getItem(originalSlot), foodStack)
				&& sameStack(player.getInventory().getItem(foodSlot), originalStack);
		if (landed) {
			stage = Stage.START_USE;
			ticks = 0;
			return;
		}
		if (retries < 2) {
			retries++;
			ticks = 0;
			swapInSent = false;
			return;
		}
		reset();
	}

	private static void tickStartUse(Minecraft mc, LocalPlayer player) {
		if (player.containerMenu != player.inventoryMenu || mc.gui.screen() != null) return;
		ItemStack held = player.getInventory().getItem(player.getInventory().getSelectedSlot());
		if (!ItemStack.isSameItemSameComponents(held, foodStack)) {
			beginRestore(player);
			return;
		}
		InteractionResult result = mc.gameMode.useItem(player, InteractionHand.MAIN_HAND);
		boolean using = player.isUsingItem();
		if (!using && (result == null || !result.consumesAction())) {
			beginRestore(player);
			return;
		}
		eatAttempts++;
		stoppedUsing = false;
		if (using) holdUseKey(mc);
		stage = Stage.EATING;
		ticks = 0;
	}

	private static void tickEating(Minecraft mc, LocalPlayer player) {
		if (player.isUsingItem()) {
			stoppedUsing = false;
			if (useKeyHeld) holdUseKey(mc);
			if (ticks > EAT_TIMEOUT_TICKS) {
				stopUsing(mc, player);
				if (ateSomething(player)) {
					stage = Stage.SETTLE;
				} else if (eatAttempts < MAX_EAT_ATTEMPTS) {
					stage = Stage.START_USE;
				} else {
					stage = Stage.SETTLE;
				}
				ticks = 0;
			}
			return;
		}
		releaseUseKey(mc);
		if (!stoppedUsing) {
			stoppedUsing = true;
			ticks = 0;
		}
		if (ateSomething(player)) {
			stage = Stage.SETTLE;
			ticks = 0;
			return;
		}
		if (ticks < SYNC_GRACE_TICKS) return;
		if (eatAttempts < MAX_EAT_ATTEMPTS) {
			stage = Stage.START_USE;
			stoppedUsing = false;
			ticks = 0;
			return;
		}
		stage = Stage.SETTLE;
		ticks = 0;
	}

	private static void stopUsing(Minecraft mc, LocalPlayer player) {
		releaseUseKey(mc);
		if (player != null && player.isUsingItem()) {
			if (mc != null && mc.gameMode != null) mc.gameMode.releaseUsingItem(player);
			else player.stopUsingItem();
		}
	}

	private static boolean ateSomething(LocalPlayer player) {
		if (foodBefore >= 0 && player.getFoodData().getFoodLevel() > foodBefore) return true;
		ItemStack held = player.getInventory().getItem(swapped ? originalSlot : foodSlot);
		if (foodStack.isEmpty()) return false;
		return held.isEmpty() || held.getCount() < foodStack.getCount()
				|| !ItemStack.isSameItemSameComponents(held, foodStack);
	}

	private static void tickSettle(LocalPlayer player) {
		if (ticks < SETTLE_TICKS) return;
		beginRestore(player);
	}

	private static void beginRestore(LocalPlayer player) {
		if (swapped) {
			stage = Stage.SWAP_OUT;
			ticks = 0;
			retries = 0;
			swapOutSent = false;
		} else if (foodSlot != originalSlot) {
			stage = Stage.RESTORE_SLOT;
			ticks = 0;
			retries = 0;
		} else {
			reset();
		}
	}

	private static void tickSwapOut(Minecraft mc, LocalPlayer player) {
		if (player.containerMenu != player.inventoryMenu
				|| !player.containerMenu.getCarried().isEmpty()) {
			// Wait for the player to close a manually opened screen/container: resetting
			// here would abandon the food in the hotbar slot and lose the original item.
			ticks = 0;
			return;
		}
		if (!swapOutSent && isSwapOutAlreadyRestored(player)) {
			finishSwapOut(player);
			return;
		}
		if (ticks == 1 && !swapOutSent) {
			swapOutSent = true;
			mc.gameMode.handleContainerInput(0, foodSlot, originalSlot,
					net.minecraft.world.inventory.ContainerInput.SWAP, player);
			return;
		}
		if (ticks < 5) return;
		boolean restored = sameStack(player.getInventory().getItem(originalSlot), originalStack);
		if (restored) {
			finishSwapOut(player);
			return;
		}
		if (retries < 3) {
			retries++;
			ticks = 0;
			swapOutSent = false;
			return;
		}
		reset();
	}

	/** True when the selected hotbar slot already holds its original stack again (for
	 * example after the server rolled a rejected swap-in back). */
	private static boolean isSwapOutAlreadyRestored(LocalPlayer player) {
		return sameStack(player.getInventory().getItem(originalSlot), originalStack);
	}

	private static void finishSwapOut(LocalPlayer player) {
		if (player.getInventory().getSelectedSlot() != originalSlot) {
			Interactions.selectHotbarSlot(player, originalSlot);
		}
		reset();
	}

	private static void tickRestoreSlot(LocalPlayer player) {
		if (ticks == 1) {
			Interactions.selectHotbarSlot(player, originalSlot);
			return;
		}
		if (ticks < 3) return;
		if (player.getInventory().getSelectedSlot() == originalSlot || retries >= 2) {
			reset();
			return;
		}
		retries++;
		ticks = 0;
	}

	private static boolean sameStack(ItemStack a, ItemStack b) {
		if (b.isEmpty()) return a.isEmpty();
		if (a.isEmpty()) return false;
		return ItemStack.isSameItemSameComponents(a, b) && a.getCount() == b.getCount();
	}
}
