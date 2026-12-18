package dev.trademaster.strategy;

import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import dev.trademaster.config.TradeMasterConfig;
import dev.trademaster.core.Interactions;
import dev.trademaster.core.Preconditions;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.HashedStack;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundSwingPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.AxeItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Ensures the player holds a lectern in the offhand (ported from
 * LibrarianTradeFinder's PLACE state, GPL-3.0, Greenman999).
 */
public final class LecternRestock {

	private LecternRestock() {}

	/** Placement attempts are spaced out and capped; shared by all placement paths. */
	public static final int MAX_PLACE_ATTEMPTS = 5;
	public static final int PLACE_COOLDOWN_TICKS = 10;

	/** Ticks the in-flight restock batch has been waiting, or -1 when none is pending. A
	 * batch is RAW clicks (no client prediction): the client's slots only update when the
	 * server broadcast arrives, so a second batch before that would click a STALE slot —
	 * e.g. PICKUP the offhand and strand the lectern on the cursor. */
	private static int restockInFlightTicks = -1;
	/** Container slot the in-flight batch took the lectern FROM (to observe the move
	 * landing), or -1 for the hotbar-swap / close-container batches. */
	private static int restockFromSlot = -1;
	/** Bound on the wait, so a REJECTED batch is retried instead of stalling forever.
	 * Kept well under the callers' phase budgets (strategies 200, guardian 400 ticks):
	 * one rejected batch must not eat a large part of a phase. */
	private static final int RESTOCK_INFLIGHT_MAX_TICKS = 30;
	/** Ticks a dirty cursor has blocked the raw-PICKUP batch, and its bound: past it we
	 * report "no lectern" so the caller stops cleanly instead of waiting forever. */
	private static int restockCarriedWaitTicks = 0;
	private static final int RESTOCK_CARRIED_MAX_TICKS = 40;
	/** The same bound for the two equip paths' foreign-menu close (shared: only one
	 * of them runs per bringToolToHand call). */
	private static int equipCarriedWaitTicks = 0;
	/** Ticks spent returning a stack a partially-applied restock batch left on the
	 * cursor, and its bound: past it the state is unknown, so stop without closing
	 * anything (the stack stays with the player) instead of dropping it. */
	private static int restockRecoverTicks = 0;
	private static final int RESTOCK_RECOVER_MAX_TICKS = 40;
	/** The offhand stack the in-flight batch displaced (a copy, EMPTY when the offhand
	 * was empty). The cursor-recovery may only deposit a stack that IS this one. */
	private static ItemStack restockDisplaced = ItemStack.EMPTY;
	/** Predicted restock batch step: 1 = source pickup already sent, 2 = next is the
	 * offhand click, 3 = settling after all clicks; -1 = no predicted step sequence. */
	private static int restockStep = -1;
	private static int restockStepTicks = 0;
	/** InventoryMenu slot the predicted batch takes the lectern from. */
	private static int restockSourceMenuSlot = -1;
	private static final int RESTOCK_STEP_GAP = 3;
	private static final int RESTOCK_SETTLE_TICKS = 5;

	/** Whether a raw batch is still waiting for its server broadcast: the callers must
	 * keep calling {@link #restock} then, even when the offhand already holds the work
	 * item, or a partially-applied batch's cursor stack is never resolved. */
	public static boolean hasPendingBatch() {
		return restockInFlightTicks >= 0;
	}

	/** Marks a batch as in flight from {@code fromContainerSlot} (-1 when the effect is
	 * only visible on the offhand / in the menu state). */
	private static void markRestockInFlight(int fromContainerSlot) {
		restockInFlightTicks = 0;
		restockFromSlot = fromContainerSlot;
		restockRecoverTicks = 0;
	}

	public static boolean isWorkBlockAt(BlockGetter level, BlockPos pos) {
		return RigTarget.isWorkBlockAt(level, pos);
	}

	/** How many consecutive absent readings prove a break landed on the server. */
	private static final int BREAK_CONFIRM_TICKS = 10;

	/** Per-break-action server-confirmation gate. A client-predicted break is NOT proof
	 * the server accepted it: {@code continueDestroyBlock} removes the block locally at
	 * once, and a rejected break restores it within a round trip. The lectern must read
	 * ABSENT for {@link #BREAK_CONFIRM_TICKS} consecutive ticks before it counts as gone.
	 * One instance PER BREAKER (so two breakers never share the counter) and {@link #observe}
	 * must be called EVERY tick for the target position: a present reading resets it — a
	 * re-appearing lectern must reset, not merely pause, or ten absent ticks spread over
	 * several rejected breaks would still confirm. */
	public static final class BreakGate {
		private BlockPos absentPos = null;
		private int absentTicks = 0;

		public boolean observe(BlockGetter level, BlockPos pos) {
			if (LecternRestock.isWorkBlockAt(level, pos)) {
				this.absentPos = null;
				this.absentTicks = 0;
				return false;
			}
			if (this.absentPos == null || !this.absentPos.equals(pos)) {
				this.absentPos = pos.immutable();
				this.absentTicks = 0;
			}
			return ++this.absentTicks >= BREAK_CONFIRM_TICKS;
		}

		public void reset() {
			this.absentPos = null;
			this.absentTicks = 0;
		}
	}

	/** Clears restock batch/wait state but keeps the tool lock/hotbar selection. Used
	 * when a guardian retries a batch in the SAME run; resetting the tool lock there
	 * would make the hotbar restorer lose the slot it captured at run start. */
	public static void resetRestockState() {
		boolean inFlight = restockInFlightTicks >= 0;
		if (inFlight) {
			// a batch may have been applied only partially (or not yet synced): keep the
			// source slot and displaced snapshot so the retry can return a cursor stack.
			// Testing the client cursor here looked safer but cleared the snapshot before
			// the broadcast arrived, stranding exactly that stack.
			restockInFlightTicks = 0;
			restockRecoverTicks = 0;
		} else {
			restockInFlightTicks = -1;
			restockFromSlot = -1;
			restockDisplaced = ItemStack.EMPTY;
		}
		restockStep = -1;
		restockSourceMenuSlot = -1;
		restockStepTicks = 0;
		restockCarriedWaitTicks = 0;
		equipCarriedWaitTicks = 0;
	}

	/** Call at session start so a stale gate from a previous run doesn't delay restocking. */
	public static void resetRestock() {
		resetRestockState();
		// a stale tool lock from a previous run may point at an item that is gone, and
		// the configured block may have changed
		RigTarget.clearToolLock();
		// a run that ended without stop() (disconnect / crash / world change) would otherwise
		// leak the remembered hotbar slot into the next run's restoreOriginalSelection
		originalSelected = -1;
	}
	/** Whether the offhand already holds the configured work block's item. */
	public static boolean offhandHasWorkItem(LocalPlayer player) {
		Item item = RigTarget.workItem();
		return item != null && player.getOffhandItem().getItem() == item;
	}

	/**
	 * Places the lectern from the offhand by sending the use-item packet
	 * directly, bypassing {@code gameMode.useItemOn} and its client-side block
	 * prediction. With prediction, a placement the server rejects still shows a
	 * lectern client-side (ghost block) and block-state "verification" passes;
	 * this way the lectern only appears once the server confirms it with a
	 * block update.
	 */
	public static void placeLectern(Minecraft mc, LocalPlayer player, BlockPos lecternPos) {
		// the hit point must lie on the top face of the support block (the block below);
		// the target block's own centre is 0.5 above that face and sits on the server's
		// "location too far from hit block" boundary
		BlockHitResult hit = new BlockHitResult(
				new Vec3(lecternPos.getX() + 0.5, lecternPos.getY(), lecternPos.getZ() + 0.5),
				Direction.UP, lecternPos.below(), false);
		int sequence = mc.level.getBlockStatePredictionHandler().currentSequence();
		player.connection.send(new ServerboundUseItemOnPacket(InteractionHand.OFF_HAND, hit, sequence));
		player.swing(InteractionHand.OFF_HAND, true);
		player.connection.send(new ServerboundSwingPacket(InteractionHand.OFF_HAND));
	}

	/** Marks a close-container batch: its effect is only visible once the menu is gone. */
	private static final int RESTOCK_FROM_CLOSE = -2;

	/** Moves the whole work-block stack into the offhand via packets. Returns false when none is available. */
	public static boolean restock(LocalPlayer player) {
		// the offhand shortcut is only valid with a CLEAN cursor: a partially applied
		// batch can leave the displaced item on the cursor while the lectern already
		// sits in the offhand, and returning early would carry that cursor into the
		// placement path (a later menu open would drop it)
		if (restockInFlightTicks < 0 && offhandHasWorkItem(player)
				&& player.containerMenu.getCarried().isEmpty()) {
			// the batch landed: retire the in-flight state HERE, or the stale slot would
			// make the NEXT restock wait out the whole bound before sending anything
			restockInFlightTicks = -1;
			restockFromSlot = -1;
			restockRecoverTicks = 0;
			restockDisplaced = ItemStack.EMPTY;
			return true;
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc.gameMode == null) return false;
		// the configured work block's item (null when the block has none): with nothing to
		// stock there is nothing to restock
		Item work = RigTarget.workItem();
		if (work == null) return false;
		// a batch is in flight: wait until its effect is visible (the server broadcast),
		// bounded so a REJECTED batch is retried instead of stalling forever
		if (restockInFlightTicks >= 0) {
			if (restockStep >= 0) return driveRestockStep(player, work);
			// A state-id race can apply only PART of the raw batch: the pickup landed but
			// the deposit into the offhand (or the displaced item's return to its source
			// slot) was rejected, leaving a stack on the cursor. Resolve it BEFORE the
			// landing test — "source slot empty" alone would read as success and carry the
			// dirty cursor forward, while falling through to the carried-wait below would
			// report "lectern lost" with the lectern still on the cursor.
			if (player.containerMenu == player.inventoryMenu
					&& !player.containerMenu.getCarried().isEmpty()) {
				if (++restockRecoverTicks > RESTOCK_RECOVER_MAX_TICKS) {
					// bounded: stop without closing anything or dropping the stack
					restockRecoverTicks = 0;
					clearRestockInFlight();
					return false;
				}
				// one raw click every few ticks, always with the freshest state id
				if (restockRecoverTicks % 5 == 1) depositCarriedAfterBatch(player, work);
				return true;
			}
			restockRecoverTicks = 0;
			boolean landed = (restockFromSlot == RESTOCK_FROM_CLOSE
							&& player.containerMenu == player.inventoryMenu)
					|| (restockFromSlot >= 0
							&& player.getInventory().getItem(restockFromSlot).getItem() != work);
			if (!landed && ++restockInFlightTicks < RESTOCK_INFLIGHT_MAX_TICKS) return true;
			clearRestockInFlight();
			// a batch that LANDED has put the lectern in the offhand: return now instead
			// of scanning the inventory again and swapping a second work stack in circles
			if (offhandHasWorkItem(player)) return true;
		}

		if (player.inventoryMenu == player.containerMenu) {
			// the raw PICKUP batch must not run with a dirty cursor: our clicks would
			// interleave with whatever is on it, and a leftover cursor is a state we do not
			// understand. Bounded — if it stays dirty, report "no lectern" so the caller
			// stops cleanly instead of waiting forever.
			if (!player.containerMenu.getCarried().isEmpty()) {
				if (++restockCarriedWaitTicks < RESTOCK_CARRIED_MAX_TICKS) return true;
				restockCarriedWaitTicks = 0;
				return false;
			}
			restockCarriedWaitTicks = 0;
			for (int i = 9; i < 45; i++) {
				if (player.getInventory().getItem(i >= 36 ? i - 36 : i).getItem() != work) continue;
				boolean itemInOffhand = !player.getOffhandItem().isEmpty();
				var container = player.containerMenu;

				// predicted clicks (one per step, spaced out) so the cursor/slot packets
				// carry the real predicted state: raw EMPTY-carried packets leave a ghost
				// cursor on 1.21.4+ where cursor updates don't bump the menu state id
				restockDisplaced = itemInOffhand ? player.getOffhandItem().copy() : ItemStack.EMPTY;
				restockSourceMenuSlot = i;
				restockStepTicks = 0;
				markRestockInFlight(i >= 36 ? i - 36 : i);
				restockStep = 1;
				clickPickup(player, i);
				return true;
			}
		} else {
			// a raw offhand swap while a foreign menu is open moves the lectern
			// server-side, but that menu's slots do NOT include the offhand, so the
			// client never sees it: the next call would find neither an offhand item
			// nor any inventory lectern and report "lectern lost". Close the menu
			// first; the next call takes the normal (menu-closed) path, where every
			// change is synced and the swap is observed.
			//
			// The close must not happen with a stack on the cursor: the server
			// returns/drops it (possibly on the ground when the inventory is full).
			// Wait bounded for it to clear, then give up instead of risking the item.
			if (!player.containerMenu.getCarried().isEmpty()) {
				if (++restockCarriedWaitTicks < RESTOCK_CARRIED_MAX_TICKS) return true;
				restockCarriedWaitTicks = 0;
				// a free slot lets the server return the cursor stack safely on close;
				// with a full inventory closing would drop it, so stop instead
				if (!Preconditions.hasFreeSlot(player)) return false;
			}
			restockCarriedWaitTicks = 0;
			for (int i = 0; i < 36; i++) {
				if (player.getInventory().getItem(i).getItem() == work) {
					player.closeContainer();
					markRestockInFlight(RESTOCK_FROM_CLOSE);
					return true;
				}
			}
		}
		return false;
	}

	private static void clickPickup(LocalPlayer player, int menuSlot) {
		Minecraft mc = Minecraft.getInstance();
		if (mc.gameMode == null) return;
		mc.gameMode.handleContainerInput(player.containerMenu.containerId, menuSlot, 0,
				ContainerInput.PICKUP, player);
	}

	private static void clearRestockInFlight() {
		restockInFlightTicks = -1;
		restockFromSlot = -1;
		restockDisplaced = ItemStack.EMPTY;
		restockStep = -1;
		restockSourceMenuSlot = -1;
		restockStepTicks = 0;
		restockRecoverTicks = 0;
	}

	/** Advances a predicted restock batch after its spacing/settling wait; keeps the
	 * client and server cursor in sync because every click is predicted and sent with
	 * the real changed-slot/carried data. */
	private static boolean driveRestockStep(LocalPlayer player, Item work) {
		restockStepTicks++;
		if (restockStep == 1) {
			if (restockStepTicks < RESTOCK_STEP_GAP) return true;
			if (player.containerMenu != player.inventoryMenu
					|| player.containerMenu.getCarried().getItem() != work
					|| player.getInventory().getItem(restockFromSlot).getItem() == work) {
				restockStep = -1;
				return true;
			}
			clickPickup(player, 45);
			restockStep = restockDisplaced.isEmpty() ? 3 : 2;
			restockStepTicks = 0;
			return true;
		}
		if (restockStep == 2) {
			if (restockStepTicks < RESTOCK_STEP_GAP) return true;
			ItemStack carried = player.containerMenu.getCarried();
			if (player.containerMenu != player.inventoryMenu
					|| player.getOffhandItem().getItem() != work
					|| restockDisplaced.isEmpty()
					|| !ItemStack.isSameItemSameComponents(carried, restockDisplaced)
					|| carried.getCount() != restockDisplaced.getCount()) {
				restockStep = -1;
				return true;
			}
			clickPickup(player, restockSourceMenuSlot);
			restockStep = 3;
			restockStepTicks = 0;
			return true;
		}
		if (restockStep == 3 && restockStepTicks >= RESTOCK_SETTLE_TICKS) {
			if (player.containerMenu == player.inventoryMenu
					&& offhandHasWorkItem(player)
					&& player.containerMenu.getCarried().isEmpty()
					&& (restockFromSlot < 0
							|| player.getInventory().getItem(restockFromSlot).getItem() != work)) {
				clearRestockInFlight();
			} else {
				restockStep = -1;
			}
		}
		return true;
	}

	/**
	 * Returns a stack a partially-applied restock batch left on the cursor: the work
	 * item goes into the offhand, the item the batch displaced goes back to the source
	 * slot it came from. Predicted click, retried by the caller until the state clears.
	 */
	private static void depositCarriedAfterBatch(LocalPlayer player, Item work) {
		var container = player.containerMenu;
		ItemStack carried = container.getCarried();
		int target;
		if (carried.getItem() == work && player.getOffhandItem().getItem() != work) {
			// the deposit click was rejected: put the lectern into the offhand (slot 45
			// of InventoryMenu); with another item there this swaps it onto the cursor
			target = 45;
		} else if (restockFromSlot >= 0 && player.getInventory().getItem(restockFromSlot).isEmpty()
				&& !restockDisplaced.isEmpty()
				&& ItemStack.isSameItemSameComponents(carried, restockDisplaced)
				&& carried.getCount() == restockDisplaced.getCount()) {
			// the third click (returning the displaced offhand item to its source slot)
			// was rejected: the slot is empty again, so put THAT item back there
			target = restockFromSlot < 9 ? restockFromSlot + 36 : restockFromSlot;
		} else {
			// not a state this batch can explain: leave the stack with the player
			return;
		}
		clickPickup(player, target);
	}

	public enum ToolState { READY, WORKING, NONE }

	/**
	 * Makes the main hand hold the tool that breaks the CONFIGURED work block: its best
	 * tool among the player's items (see {@link RigTarget}, which also LOCKS the choice so
	 * equal tools are not swapped every tick). A hotbar item is selected directly, an
	 * inventory item is SWAPped into the selected slot, an offhand item is swapped in.
	 * WORKING means "try again next tick" (swap in flight or menu not open). With
	 * preventAxeBreaking on, nearly-broken tools are skipped in favour of healthy ones (a
	 * broken one is used last so the caller's durability guard still fires).
	 *
	 * <p>When the block has NO better-than-hand tool the LEGACY behaviour is kept: an axe
	 * is required (what a lectern rig has always used).
	 */
	public static ToolState bringToolToHand(Minecraft mc, LocalPlayer player, BlockState state) {
		Item tool = RigTarget.chooseTool(state, player);
		if (tool != null) return equipChosenTool(mc, player, tool);
		// a block that only drops for a tool the player does NOT carry must not be broken:
		// the legacy axe would destroy the work block without a drop and stall the run.
		// NONE makes the caller fail with RigTarget.toolRequiredKey's dedicated wording.
		if (RigTarget.cannotHarvest(state, player)) return ToolState.NONE;
		return bringLegacyAxeToHand(mc, player);
	}

	/** Equips the derived tool (by item identity), preferring a healthy copy. */
	private static ToolState equipChosenTool(Minecraft mc, LocalPlayer player, Item tool) {
		var inventory = player.getInventory();
		boolean guardDurability = TradeMasterConfig.INSTANCE.preventAxeBreaking;
		ItemStack held = inventory.getSelectedItem();
		// a nearly-broken copy already in hand must not short-circuit: the skip loop
		// below still has to run so a healthy spare can replace it
		if (held.getItem() == tool && (!guardDurability || !toolNearlyBroken(held))) {
			return ToolState.READY;
		}
		int brokenFallback = -1;
		for (int i = 0; i < 36; i++) {
			ItemStack stack = inventory.getItem(i);
			if (stack.getItem() != tool) continue;
			if (guardDurability && toolNearlyBroken(stack)) {
				if (brokenFallback < 0) brokenFallback = i;
				continue;
			}
			return equipTool(mc, player, i);
		}
		if (player.getOffhandItem().getItem() == tool
				&& (!guardDurability || !toolNearlyBroken(player.getOffhandItem()) || brokenFallback < 0)) {
			return equipOffhandTool(mc, player);
		}
		return brokenFallback >= 0 ? equipTool(mc, player, brokenFallback) : ToolState.NONE;
	}

	/** The legacy path: the block has no better-than-hand tool, so an axe is required. */
	private static ToolState bringLegacyAxeToHand(Minecraft mc, LocalPlayer player) {
		var inventory = player.getInventory();
		boolean guardDurability = TradeMasterConfig.INSTANCE.preventAxeBreaking;
		ItemStack held = inventory.getSelectedItem();
		if (held.getItem() instanceof AxeItem && (!guardDurability || !toolNearlyBroken(held))) {
			return ToolState.READY;
		}
		int brokenFallback = -1;
		for (int i = 0; i < 36; i++) {
			ItemStack stack = inventory.getItem(i);
			if (!(stack.getItem() instanceof AxeItem)) continue;
			if (guardDurability && toolNearlyBroken(stack)) {
				if (brokenFallback < 0) brokenFallback = i;
				continue;
			}
			return equipTool(mc, player, i);
		}
		ItemStack offhand = player.getOffhandItem();
		if (offhand.getItem() instanceof AxeItem
				&& (!guardDurability || !toolNearlyBroken(offhand) || brokenFallback < 0)) {
			return equipOffhandTool(mc, player);
		}
		return brokenFallback >= 0 ? equipTool(mc, player, brokenFallback) : ToolState.NONE;
	}

	/** Swaps the offhand item into the main hand. Menu slot 45 is the offhand in
	 * InventoryMenu (0 result, 1-4 craft, 5-8 armor, 9-35 main, 36-44 hotbar) — slot 40
	 * is hotbar slot 4! The predicted SWAP applies client-side immediately, so the next
	 * tick sees the result instead of resending a raw toggle packet. A broken offhand tool
	 * is swapped in only as last resort, so the caller's durability guard still fires. */
	private static ToolState equipOffhandTool(Minecraft mc, LocalPlayer player) {
		if (mc.gameMode == null) return ToolState.WORKING;
		if (player.containerMenu != player.inventoryMenu) {
			// the swap below needs the inventory menu: with a foreign menu open it never
			// runs and the caller loops until its phase timeout. Close it (like restock's
			// close branch) so the next tick takes the normal path. Never close with a
			// stack on the cursor: the server would return/drop it.
			if (!player.containerMenu.getCarried().isEmpty()) {
				if (++equipCarriedWaitTicks < RESTOCK_CARRIED_MAX_TICKS) return ToolState.WORKING;
				equipCarriedWaitTicks = 0;
				// a free slot lets the server return the cursor stack safely on close;
				// with a full inventory closing would drop it, so stop instead
				if (!Preconditions.hasFreeSlot(player)) return ToolState.NONE;
			} else {
				equipCarriedWaitTicks = 0;
			}
			player.closeContainer();
			return ToolState.WORKING;
		}
		equipCarriedWaitTicks = 0;
		rememberSelection(player);
		mc.gameMode.handleContainerInput(0, 45, player.getInventory().getSelectedSlot(),
				ContainerInput.SWAP, player);
		return ToolState.WORKING;
	}

	/** The hotbar slot selected before this run started moving items around; -1 when
	 * nothing was moved. Restored by stop() so an interrupted run does not leave the
	 * player's hand on the axe / lectern slot. */
	private static int originalSelected = -1;

	private static void rememberSelection(LocalPlayer player) {
		if (originalSelected < 0) originalSelected = player.getInventory().getSelectedSlot();
	}

	/** Puts the hand back on the slot it was on before the run started moving items.
	 * Only the SELECTION is restored: an inventory/offhand SWAP that already went
	 * out is not undone (swapping back needs the original pair and races the
	 * server's own slot sync; the moved item simply ends up in a hotbar slot, which
	 * is visible and harmless). */
	public static void restoreOriginalSelection() {
		int slot = originalSelected;
		originalSelected = -1;
		if (slot < 0) return;
		LocalPlayer player = Minecraft.getInstance().player;
		if (player == null) return;
		if (player.getInventory().getSelectedSlot() != slot) {
			Interactions.selectHotbarSlot(player, slot);
		}
	}

	private static ToolState equipTool(Minecraft mc, LocalPlayer player, int slot) {
		rememberSelection(player);
		if (slot < 9) {
			Interactions.selectHotbarSlot(player, slot);
			return ToolState.READY;
		}
		if (mc.gameMode == null) return ToolState.WORKING;
		if (player.containerMenu != player.inventoryMenu) {
			// the swap below needs the inventory menu: with a foreign menu open it never runs
			// and the caller loops until its phase timeout. Close it, like the offhand path.
			// Never close with a stack on the cursor: the server would return/drop it.
			if (!player.containerMenu.getCarried().isEmpty()) {
				if (++equipCarriedWaitTicks < RESTOCK_CARRIED_MAX_TICKS) return ToolState.WORKING;
				equipCarriedWaitTicks = 0;
				if (!Preconditions.hasFreeSlot(player)) return ToolState.NONE;
			} else {
				equipCarriedWaitTicks = 0;
			}
			player.closeContainer();
			return ToolState.WORKING;
		}
		equipCarriedWaitTicks = 0;
		// InventoryMenu maps main-inventory slots 9-35 onto themselves
		mc.gameMode.handleContainerInput(0, slot, player.getInventory().getSelectedSlot(),
				ContainerInput.SWAP, player);
		return ToolState.WORKING;
	}

	/** Whether the given TOOL stack is at or below the preventAxeBreaking durability
	 * threshold (5, as before). Non-damageable stacks are never "nearly broken". */
	public static boolean toolNearlyBroken(ItemStack stack) {
		return RigTarget.isNearlyBroken(stack);
	}

	/** Whether the held tool is at or below the preventAxeBreaking durability threshold. */
	public static boolean toolNearlyBroken(LocalPlayer player) {
		return toolNearlyBroken(player.getInventory().getSelectedItem());
	}

	/**
	 * Placement-clear gate: blocks plus living entities intersecting the lectern
	 * block. Level.noCollision(AABB) alone is blind to villagers — it only tests
	 * entities with canBeCollidedWith() true, which villagers are not — yet the
	 * server still rejects placements that collide with them. The local player is
	 * excluded: it never moves during a run (raw tp packets don't move the client
	 * position), so waiting on it would stall forever.
	 */
	public static boolean lecternSpotClear(Level level, BlockPos pos, LocalPlayer player) {
		AABB box = new AABB(pos);
		if (!level.noCollision(box)) return false;
		return level.getEntitiesOfClass(LivingEntity.class, box,
				e -> e != player && e.isAlive()).isEmpty();
	}

	/** Shared "restock reported failure" gate. The raw batch updates slots only when the
	 * server broadcast arrives, so a first false reading right after a stop/start (or a
	 * server hitch) is not proof the stock is gone — the same race the guardian already
	 * waits out. After 60 ticks the batch state is reset once and the wait repeats; a
	 * player with no work item left still fails immediately. */
	public static final class RestockWait {
		private int ticks = 0;
		private boolean resetTried = false;

		public enum Result { WAIT, WAIT_AFTER_RESET, FAIL }

		/** Per-try budget, deliberately below the strategies' 200-tick phase timeout:
		 * 60+60 (one reset) leaves room for the look/placement lead-in, so this gate
		 * reports the failure instead of the timeout turning it into a
		 * placementBlocked "send the villagers away" stop. */
		private static final int TICKS_PER_TRY = 60;

		public Result tick(LocalPlayer player, boolean restocked) {
			var work = RigTarget.workItem();
			boolean carried = work != null && Preconditions.countItem(player, work) > 0;
			// a pending batch can still have to return the displaced item from the
			// cursor: only a fully settled offhand resets the failure budget
			return tick(restocked,
					offhandHasWorkItem(player) && !hasPendingBatch(), carried);
		}

		/** Pure state machine, so the budgets can be tested without a client. */
		Result tick(boolean restocked, boolean offhand, boolean carried) {
			// only a FULLY SETTLED batch is progress: restock() also returns true while
			// it is merely waiting (dirty cursor / in-flight batch); resetting on that
			// made the failure budget unreachable before the 200-tick phase timeout
			if (restocked && offhand) {
				this.ticks = 0;
				this.resetTried = false;
				return Result.WAIT;
			}
			// a batch in flight may have the lectern on the CURSOR, which countItem does
			// not see: never report "lost" while restock() still reports progress
			if (!restocked && !carried) return Result.FAIL;
			if (this.ticks++ < TICKS_PER_TRY) return Result.WAIT;
			if (!this.resetTried) {
				this.resetTried = true;
				this.ticks = 0;
				resetRestockState();
				return Result.WAIT_AFTER_RESET;
			}
			return Result.FAIL;
		}
	}

	/** One main-hand breaking tick on the block, swinging visibly and server-side. */
	public static void breakBlock(Minecraft mc, LocalPlayer player, BlockPos pos) {
		player.swing(InteractionHand.MAIN_HAND, true);
		mc.gameMode.continueDestroyBlock(pos, Direction.UP);
		player.connection.send(new ServerboundSwingPacket(InteractionHand.MAIN_HAND));
	}
}
