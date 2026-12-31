package dev.trademaster.exec;

import dev.trademaster.anticheat.LookStep;
import dev.trademaster.anticheat.SmoothRotation;
import dev.trademaster.config.TradeMasterConfig;
import dev.trademaster.core.Interactions;
import dev.trademaster.core.Preconditions;
import dev.trademaster.strategy.RerollStrategy.StepResult;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.HashedStack;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundSwingPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Map;

/**
 * Deposits enchanted books into the bound chests, in order, when the
 * inventory is full. One book moved per tick (anti-cheat). A chest that
 * accepts nothing is treated as full and skipped; when every chest is
 * full the run stops.
 */
public class ChestDepositor implements BookDisposal {

	private enum State {
		SEEK, AWAIT_OPEN, DEPOSIT, EVALUATE,
		DROP_STAGE, DROP_STAGE_WAIT, DROP_AIM, DROP_WAIT, DROP_UNSTAGE, DROP_UNSTAGE_WAIT
	}

	private record BookScan(@Nullable Slot firstSlot, int count) {}

	private final List<BlockPos> chests;
	private final LookStep look = new LookStep();
	private int index = 0;
	private State state = State.SEEK;
	private int ticks = 0;
	private int openWait = 0;
	private int openRetries = 0;
	private int delay;
	private int lastBookCount = -1;
	private int noProgressTicks = 0;
	private boolean switchedSlot = false;
	private boolean offhandSwapped = false;
	/** True once the raw staging swap is observed landing in the staged hotbar slot.
	 * The offhand slot is not part of an open container menu, so it does not sync
	 * while the chest is open; treating its stale client value as truth made every
	 * offhand book wait out the whole swap timeout. */
	private boolean offhandStageLanded = false;
	/** Hotbar slot an offhand staging swap sent the book into, or -1. The swap also
	 * displaces that slot's item into the offhand, so it is undone once the book is
	 * gone — otherwise the item stays in the offhand after the deposit ends. Survives
	 * advance() (the displacement outlives a single chest). */
	private int stagedHotbarSlot = -1;
	/** Item that staging swap pushed into the offhand (a copy), so the undo can prove
	 * the offhand still holds exactly that and not something the player put there. */
	private ItemStack stagedDisplaced = ItemStack.EMPTY;
	/** The book/good the staging swap moved into the hotbar slot (a copy). The undo runs
	 * once that slot is empty (the item was deposited/dropped) OR still holds exactly
	 * this — either way the displaced item is returned to where it came from. */
	private ItemStack stagedBook = ItemStack.EMPTY;
	/** Ticks spent waiting for the server's offhand-swap slot sync to arrive;
	 * -1 while not waiting. */
	private int swapWaitTicks = -1;
	/** containerId of the chest menu AWAIT_OPEN bound: a REPLACEMENT ChestMenu must
	 * never receive the deposit clicks. */
	private int chestContainerId = -1;
	/** Offhand-swap retries spent on the current chest (R32-04). */
	private int swapAttempts = 0;
	/** Ticks spent waiting for a late sync before giving up on the offhand-stage undo. */
	private int undoGraceTicks = 0;
	/** Consecutive ticks the open chest has scanned empty. A QUICK_MOVE is applied
	 * LOCALLY first, so an empty scan can still be a prediction; holding the chest
	 * open for a short server grace lets a rejected click's full-content sync bring
	 * the book back before the pass is declared over. */
	private int emptyConfirmTicks = 0;
	/** A rejected swap scheduled for resend after a short delay. */
	private boolean swapRetryPending = false;
	private int swapRetryDelay = 0;
	/** Hotbar slot selected before this depositor switched away; restored when the
	 * deposit ends so the player keeps their original hand. */
	private int originalSlot = -1;
	/** Drop flow (used when every chest refuses a good and the disposal option is
	 * "drop"): the selected slot holding the item to drop, plus its send/wait state. */
	private int dropSlot = -1;
	private int dropWaitTicks = 0;
	private int dropAimTicks = 0;
	private boolean dropSent = false;
	private boolean dropResent = false;
	/** Menu slot the book was SWAPped out of when the drop was staged, or -1 when the
	 * droppable item already sat in the selected hotbar slot. */
	private int dropSourceSlot = -1;
	/** At staging time: the stack being staged (a copy) and the item the swap will push
	 * into the source slot (the destination's occupant, EMPTY when it was empty). A
	 * container SWAP click is applied LOCALLY first, so the drop may only proceed once
	 * the whole exchange is observed after a round trip — a rejected click restores both
	 * slots. "Source slot empty" alone is wrong: into an OCCUPIED destination the swap
	 * is a true exchange and the source ends up holding the occupant. */
	private ItemStack dropStagedBook = ItemStack.EMPTY;
	private ItemStack dropDisplaced = ItemStack.EMPTY;
	/** Ticks spent returning the occupant of an occupied drop destination. */
	private int dropUnstageTicks = 0;

	/** The start-of-run counts of every good's result item. The allowance is DERIVED
	 * from these every tick (count now minus baseline) and never booked per move: a
	 * click the server refuses is corrected back and must not spend the allowance. */
	private final Map<Item, Integer> goodsBaseline;
	/** Live: how many of each item this pass may still take because THIS RUN produced
	 * it. Recomputed from the inventory in {@link #refreshAllowance}. */
	private final Map<Item, Integer> allowance = new java.util.HashMap<>();
	/** Every distinct stack a locked trade has yielded, per result item: a good may only be
	 * taken when the stack IS one of that output (item AND components), never a
	 * component-distinct copy the player already carried (the allowance above is a
	 * per-item total). A list because the same good can be locked more than once. */
	private final Map<Item, List<ItemStack>> expectedResults;
	/** When true the pass takes only those produced goods: used in grindstone mode,
	 * where the books are still the recycler's business. */
	private final boolean goodsOnly;
	/** Disposal-definition snapshot used while a FINISHING run deposits. */
	private final boolean snapshotDefinition;
	private final dev.trademaster.config.NonBookDisposal snapshotNonBookDisposal;
	private final @Nullable Float snapshotDropYaw;
	private final @Nullable Float snapshotDropPitch;

	public ChestDepositor(List<BlockPos> chests) {
		this(chests, Map.of(), Map.of(), false);
	}

	public ChestDepositor(List<BlockPos> chests, Map<Item, Integer> goodsBaseline,
			Map<Item, List<ItemStack>> expectedResults, boolean goodsOnly) {
		this(chests, goodsBaseline, expectedResults, goodsOnly,
				TradeMasterConfig.INSTANCE.nonBookDisposal,
				TradeMasterConfig.INSTANCE.curseDropYaw,
				TradeMasterConfig.INSTANCE.curseDropPitch, false);
	}

	public ChestDepositor(List<BlockPos> chests, Map<Item, Integer> goodsBaseline,
			Map<Item, List<ItemStack>> expectedResults, boolean goodsOnly,
			dev.trademaster.config.NonBookDisposal nonBookDisposal,
			@Nullable Float dropYaw, @Nullable Float dropPitch, boolean snapshotDefinition) {
		this.chests = List.copyOf(chests);
		this.goodsBaseline = Map.copyOf(goodsBaseline);
		this.expectedResults = Map.copyOf(expectedResults);
		this.goodsOnly = goodsOnly;
		this.snapshotDefinition = snapshotDefinition;
		this.snapshotNonBookDisposal = nonBookDisposal;
		this.snapshotDropYaw = dropYaw;
		this.snapshotDropPitch = dropPitch;
		this.delay = TradeMasterConfig.INSTANCE.interactDelay;
	}

	private dev.trademaster.config.NonBookDisposal nonBookDisposal() {
		return this.snapshotDefinition ? this.snapshotNonBookDisposal
				: TradeMasterConfig.INSTANCE.nonBookDisposal;
	}

	private @Nullable Float dropYaw() {
		return this.snapshotDefinition ? this.snapshotDropYaw : TradeMasterConfig.INSTANCE.curseDropYaw;
	}

	private @Nullable Float dropPitch() {
		return this.snapshotDefinition ? this.snapshotDropPitch : TradeMasterConfig.INSTANCE.curseDropPitch;
	}

	public StepResult tick() {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		if (player == null || mc.level == null || mc.gameMode == null) {
			// abortCleanly() (called by the controller's stop) restores the
			// selection after undoOffhandStage; restoring it here would clear
			// originalSlot too early and leave the hand on the staged slot.
			return StepResult.failed(Component.literal("TradeMaster: player/level unavailable"));
		}
		this.ticks++;
		refreshAllowance(player);
		if (TradeMasterConfig.INSTANCE.phaseTimeoutsEnabled && this.ticks > 20 * 120) {
			return StepResult.failed(Component.translatable("trademaster.error.deposit-timeout"));
		}

		// Every chest has been tried (or there are none at all): either drop what is
		// left over — when the option says so — or report the chests as full. Once the
		// drop flow has started it must be allowed to run: re-deciding here every tick
		// would re-enter startDropOrFail forever and the DROP_* states would never run.
		if (this.index >= this.chests.size() && !inDropFlow()) {
			return startDropOrFail(player);
		}

		switch (this.state) {
			case SEEK -> {
				if (!(mc.level.getBlockState(this.chests.get(this.index)).getBlock() instanceof ChestBlock)) {
					// stale position: no chest there anymore, try the next one
					return advance(mc, player);
				}
				if (player.containerMenu != player.inventoryMenu) {
					// a leftover menu of unknown origin — even an open chest, since we
					// cannot know WHICH chest it is: close it and open the bound one
					// ourselves, or the QUICK_MOVE clicks could land in the wrong
					// container (a non-chest menu would swallow books into its own
					// slots, e.g. the merchant screen's payment slots).
					// A dirty cursor whose stack the inventory cannot take must NOT
					// open a new menu: the server would auto-close this one and drop it.
					if (!Interactions.resolveDirtyCursorBeforeMenuOpen(player)) {
						return StepResult.failed(Component.translatable("trademaster.message.cursor_full"));
					}
					Interactions.closeMenuSafely(player);
					return StepResult.RUNNING;
				}
				if (!this.look.tick(player, Vec3.atCenterOf(this.chests.get(this.index)))) {
					return StepResult.RUNNING;
				}
				if (!this.switchedSlot) {
					this.switchedSlot = true;
					if (this.originalSlot < 0) {
						this.originalSlot = player.getInventory().getSelectedSlot();
					}
					selectEmptyHotbarSlot(player);
					return StepResult.RUNNING;
				}
				TradeMasterConfig config = TradeMasterConfig.INSTANCE;
				if (config.slowMode && this.delay > 0) {
					this.delay--;
					return StepResult.RUNNING;
				}
				BlockPos chest = this.chests.get(this.index);
				BlockHitResult hit = new BlockHitResult(Vec3.atCenterOf(chest), Direction.UP, chest, false);
				mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit);
				player.swing(InteractionHand.MAIN_HAND, true);
				player.connection.send(new ServerboundSwingPacket(InteractionHand.MAIN_HAND));
				this.openWait = 0;
				this.state = State.AWAIT_OPEN;
			}
			case AWAIT_OPEN -> {
				if (player.containerMenu instanceof ChestMenu) {
					this.chestContainerId = player.containerMenu.containerId;
					this.state = State.DEPOSIT;
				} else if (player.containerMenu != player.inventoryMenu) {
					// something else opened instead of the chest: close it and retry
					Interactions.closeMenuSafely(player);
					this.state = State.SEEK;
				} else if (++this.openWait > 60) {
					if (this.openRetries < 1) {
						// one retry on the same chest: a laggy server or a single
						// rejected click should not burn a chest that still has space
						this.openRetries++;
						this.state = State.SEEK;
					} else {
						return advance(mc, player);
					}
				}
			}
			case DEPOSIT -> {
				if (this.swapRetryPending) {
					// the swap timed out with no visible sync. NEVER resend the raw swap:
					// if the first one landed but its sync is merely slow, a resend swaps
					// the book straight back and the following deposit acts on the
					// displaced stack. Reopen the same chest instead: the fresh menu is a
					// full server sync, so the next DEPOSIT pass either deposits the
					// staged book or re-stages from the offhand (offhandSwapped cleared).
					if (this.swapRetryDelay > 0) {
						this.swapRetryDelay--;
						return StepResult.RUNNING;
					}
					this.swapRetryPending = false;
					this.offhandSwapped = false;
					this.swapWaitTicks = -1;
					this.lastBookCount = -1;
					this.noProgressTicks = 0;
					this.emptyConfirmTicks = 0;
					this.switchedSlot = false;
					if (player.containerMenu != player.inventoryMenu) Interactions.closeMenuSafely(player);
					this.state = State.SEEK;
					return StepResult.RUNNING;
				}
				if (this.swapWaitTicks >= 0) {
					// the raw SWAP packet has no client-side prediction: wait for
					// the server's slot sync (offhand no longer holds the book)
					// before ANYTHING reads the inventory — including the
					// menu-closed bounce below, which would otherwise skip the
					// wait and let EVALUATE see the stale offhand book on a laggy
					// dedicated server. A rejected swap times out into the retry
					// decision below
					if (this.offhandSwapLanded(player)) {
						this.swapWaitTicks = -1;
						this.offhandStageLanded = true;
					} else if (++this.swapWaitTicks > 60) {
						// a raw swap has no prediction; wait 3s so a delayed sync of a
						// LANDED swap can arrive before a resend reverses it
						this.swapWaitTicks = -1;
						if (chestHasSpace(player)) {
							// the packet was rejected/dropped but this chest can still
							// take the book: retry a configurable number of times
							// (-1 = forever) instead of marching on and mis-reporting
							// "chests full" at the last one
							int max = TradeMasterConfig.INSTANCE.offhandSwapRetries;
							if (max < 0 || this.swapAttempts < max) {
								this.swapAttempts++;
								this.swapRetryPending = true;
								this.swapRetryDelay = Math.max(5, TradeMasterConfig.INSTANCE.interactDelay);
								return StepResult.RUNNING;
							}
							// attempts exhausted: stop through the normal failure flow
							// (stop() tears the depositor down via abortCleanly)
							return StepResult.failed(Component.translatable("trademaster.message.swap_rejected"));
						}
						// chest has no space: advance to the NEXT chest. Clearing
						// offhandSwapped lets it restage an offhand book (or deposit
						// the staged one if the swap landed). EVALUATE cannot see the
						// offhand, so it must not be used here.
						this.offhandSwapped = false;
						if (player.containerMenu != player.inventoryMenu) Interactions.closeMenuSafely(player);
						return advance(mc, player);
					} else {
						return StepResult.RUNNING;
					}
				}
				if (!(player.containerMenu instanceof ChestMenu)
						|| player.containerMenu.containerId != this.chestContainerId) {
					// a REPLACEMENT ChestMenu (different containerId) must not receive the
					// deposit clicks: close and let EVALUATE/advance re-decide
					if (player.containerMenu != player.inventoryMenu) Interactions.closeMenuSafely(player);
					this.state = State.EVALUATE;
					return StepResult.RUNNING;
				}
				// deposit every visible book first; the offhand is not part of the
				// chest menu and can only be staged via a hotbar slot — doing that
				// before the hotbar books are deposited fails when all nine hotbar
				// slots hold books, so it happens here, once slots have freed up
				BookScan scan = scanBooks(player);
				if (scan.firstSlot() == null) {
					this.lastBookCount = 0;
					if (!this.offhandStageLanded && this.offhandSwapLanded(player)) {
						this.offhandStageLanded = true;
					}
					if (disposable(player.getOffhandItem()) && !this.offhandSwapped
							&& !this.offhandStageLanded) {
						int swapSlot = findNonBookHotbarSlot(player);
						// Defensive, unreachable today (audited 2026-09-19): reaching here
					// means no book sits in any of the 36 inventory slots, so the nine
					// hotbar slots cannot all be books and the search always finds one.
					if (swapSlot >= 0) {
							this.offhandSwapped = true;
							this.offhandStageLanded = false;
							this.undoGraceTicks = 0;
							this.stagedHotbarSlot = swapSlot;
							this.stagedBook = player.getOffhandItem().copy();
							this.stagedDisplaced = player.getInventory().getItem(swapSlot).copy();
							if (player.getInventory().getSelectedSlot() != swapSlot) {
								Interactions.selectHotbarSlot(player, swapSlot);
							}
							player.connection.send(new ServerboundPlayerActionPacket(
									ServerboundPlayerActionPacket.Action.SWAP_ITEM_WITH_OFFHAND,
									BlockPos.ZERO, Direction.DOWN));
							this.swapWaitTicks = 0;
							return StepResult.RUNNING;
						}
						// unreachable in practice (an all-books hotbar would have
						// shown up in the scan); fall through and let EVALUATE decide
						this.offhandSwapped = true;
					}
					// the empty scan is a PREDICTION: handleContainerInput applies the
					// click locally before the server can reject it. Keep the chest open
					// for a short grace (the same 20 ticks the grindstone stash uses) so
					// a rejected final click is corrected by the menu's full-content sync;
					// closing earlier would strand that correction and leave hasFreeSlot
					// reading a slot the server never freed.
					if (++this.emptyConfirmTicks < 20) return StepResult.RUNNING;
					Interactions.closeMenuSafely(player);
					this.state = State.EVALUATE;
					return StepResult.RUNNING;
				}
				this.emptyConfirmTicks = 0;
				if (scan.count() == this.lastBookCount) {
					// Nothing moved since the last click. That can mean the chest
					// accepts no more books, but on a laggy server the move can also
					// take several ticks to show up: re-click and wait a bit before
					// declaring this chest full.
					if (++this.noProgressTicks > 10) {
						return advance(mc, player);
					}
				} else {
					this.noProgressTicks = 0;
					this.lastBookCount = scan.count();
				}
				// the allowance is NOT booked from this click: handleContainerInput applies
				// the move locally first, so a booking would count a click the server may
				// refuse. It is re-derived from the inventory every tick instead.
				mc.gameMode.handleContainerInput(player.containerMenu.containerId,
						scan.firstSlot().index, 0, ContainerInput.QUICK_MOVE, player);
			}
			case EVALUATE -> {
				if (player.containerMenu != player.inventoryMenu) {
					Interactions.closeMenuSafely(player);
					return StepResult.RUNNING;
				}
				if (countDisposables(player) == 0) {
					// a landed-but-unsynced staging swap may still be in flight: give
					// the sync a short grace before giving up on the undo
					boolean lateSyncPossible = ItemStack.isSameItemSameComponents(
							player.getOffhandItem(), this.stagedBook);
					if (!undoOffhandStage(player)) {
						if (lateSyncPossible && this.undoGraceTicks++ < 20) {
							return StepResult.RUNNING;
						}
						deferStagedUndo(player);
					}
					restoreHotbarSelection(player);
					return StepResult.DONE;
				}
				return advance(mc, player);
			}
			case DROP_STAGE -> {
				if (player.containerMenu != player.inventoryMenu) {
					Interactions.closeMenuSafely(player);
					return StepResult.RUNNING;
				}
				// a fresh stack attempt: dropSent/Displaced/source belong to the PREVIOUS
				// drop (a stale dropSent would disable pre-drop unstage on abort)
				this.dropSent = false;
				this.dropResent = false;
				this.dropSourceSlot = -1;
				this.dropStagedBook = ItemStack.EMPTY;
				this.dropDisplaced = ItemStack.EMPTY;
				Slot slot = findDroppableSlot(player);
				if (slot == null) {
					// nothing left to drop: the offhand is deliberately not a drop
					// target (it has no selected slot to drop from), so finishing here
					// is correct — aiming at a stale slot used to loop until the timeout
					if (!undoOffhandStage(player)) deferStagedUndo(player);
					restoreHotbarSelection(player);
					return StepResult.DONE;
				}
				int selected = player.getInventory().getSelectedSlot();
				// the drop packet drops the SELECTED slot. If the droppable already sits in
				// a hotbar slot, select THAT one: no swap is needed, so there is no staging
				// prediction to get wrong (this is also the full-inventory case, where no
				// hotbar slot is free)
				if (slot.index >= 36 && slot.index <= 44 && slot.index - 36 != selected) {
					if (this.originalSlot < 0) this.originalSlot = selected;
					Interactions.selectHotbarSlot(player, slot.index - 36);
					selected = slot.index - 36;
				}
				boolean alreadyHeld = slot.index == 36 + selected;
				if (!alreadyHeld && !player.getInventory().getItem(selected).isEmpty()) {
					// prefer an EMPTY destination: there the exchange is a plain move, so
					// the final state is easy to prove
					int empty = findEmptyHotbarSlot(player);
					if (empty >= 0) {
						if (this.originalSlot < 0) this.originalSlot = selected;
						Interactions.selectHotbarSlot(player, empty);
						selected = empty;
					}
					// no empty hotbar slot: stage into the SELECTED occupied one. The SWAP
					// below is sent RAW (no client prediction), so the server's own slot
					// sync is the only evidence DROP_STAGE_WAIT accepts; a rejected click
					// leaves both slots unchanged and times out without dropping anything.
				}
				this.dropSlot = selected;
				this.dropWaitTicks = 0;
				if (alreadyHeld) {
					// no swap, so nothing to confirm — but record the stack, since the drop
					// packet only names the SELECTED slot and DROP_WAIT re-verifies it
					this.dropSourceSlot = -1;
					this.dropStagedBook = slot.getItem().copy();
					this.look.reset();
					this.state = State.DROP_AIM;
					this.dropAimTicks = 0;
					return StepResult.RUNNING;
				}
				// SWAP the stack into the selected hotbar slot as a RAW click: the client
				// keeps the pre-swap state until the server broadcast lands, so the proof
				// below can never be a stale prediction (which could make DROP_WAIT throw
				// the occupant of an occupied destination).
				this.dropSourceSlot = slot.index;
				this.dropStagedBook = slot.getItem().copy();
				this.dropDisplaced = player.getInventory().getItem(selected).copy();
				Int2ObjectMap<HashedStack> changedSlots = new Int2ObjectOpenHashMap<>();
				player.connection.send(new ServerboundContainerClickPacket(
						player.containerMenu.containerId, player.containerMenu.getStateId(),
						(short) slot.index, (byte) selected, ContainerInput.SWAP,
						changedSlots, HashedStack.EMPTY));
				this.state = State.DROP_STAGE_WAIT;
			}
			case DROP_STAGE_WAIT -> {
				// The SWAP was sent RAW, so both slots still show the PRE-swap state until
				// the server answers. Accept only the full server-observed exchange: the
				// selected slot holds exactly the staged stack AND the source slot holds
				// exactly the displaced stack (EMPTY when the destination was empty). A
				// rejected click leaves the state unchanged and fails here — nothing is
				// ever dropped on a prediction.
				if (++this.dropWaitTicks > 60) {
					return StepResult.failed(Component.translatable("trademaster.message.curse_drop_failed"));
				}
				if (player.containerMenu != player.inventoryMenu) return StepResult.RUNNING;
				ItemStack stagedNow = player.getInventory().getItem(this.dropSlot);
				ItemStack sourceNow = player.containerMenu.slots.get(this.dropSourceSlot).getItem();
				boolean stagedLanded = ItemStack.isSameItemSameComponents(stagedNow, this.dropStagedBook)
						&& stagedNow.getCount() == this.dropStagedBook.getCount();
				boolean displacedLanded = this.dropDisplaced.isEmpty()
						? sourceNow.isEmpty()
						: !sourceNow.isEmpty()
								&& ItemStack.isSameItemSameComponents(sourceNow, this.dropDisplaced)
								&& sourceNow.getCount() == this.dropDisplaced.getCount();
				if (stagedLanded && displacedLanded) {
					this.look.reset();
					this.state = State.DROP_AIM;
					this.dropAimTicks = 0;
				}
			}
			case DROP_AIM -> {
				TradeMasterConfig config = TradeMasterConfig.INSTANCE;
				Float dropYaw = this.dropYaw();
				Float dropPitch = this.dropPitch();
				if (dropYaw == null || dropPitch == null) {
					// dropping blind is never allowed
					return StepResult.failed(Component.translatable("trademaster.message.curse_drop_failed"));
				}
				Vec3 target = player.getEyePosition().add(
						Vec3.directionFromRotation(dropPitch, dropYaw).scale(100.0));
				if (!this.look.tick(player, target)) return StepResult.RUNNING;
				// LookStep does nothing outside legit mode: without this the item is
				// dropped facing wherever the player happened to look, not the configured
				// direction (the recycler sets it explicitly for the same reason)
				if (!config.legitMode) {
					player.setYRot(dropYaw);
					player.setXRot(dropPitch);
				}
				// give the rotation a few ticks to reach the server before the drop
				if (++this.dropAimTicks >= 3) {
					this.dropSent = false;
					// do NOT clear dropResent here: a re-aim retry returns to this state
					// with the flag set, and clearing it would allow unlimited resends
					this.dropWaitTicks = 0;
					this.state = State.DROP_WAIT;
				}
			}
			case DROP_WAIT -> {
				if (!droppable(player.getInventory().getItem(this.dropSlot))) {
					// the drop landed: the allowance shrinks on its own next tick, and
					// the NEXT stack gets its own one-shot retry budget
					this.dropResent = false;
					if (!this.dropDisplaced.isEmpty() && this.dropSourceSlot >= 0) {
						// the destination was OCCUPIED: the player's item is now in the
						// book's old inventory slot. Put it back into the (now empty)
						// hotbar slot with a raw swap so the staging is invisible.
						this.dropUnstageTicks = 0;
						this.state = State.DROP_UNSTAGE;
					} else {
						this.state = State.DROP_STAGE;
					}
					return StepResult.RUNNING;
				}
				if (!this.dropSent) {
					// the packet names no slot: the server drops the SELECTED one. Re-verify
					// it right before sending — a 1-9/wheel hotbar change since the staging
					// would otherwise drop whatever else is selected (the player's item)
					if (player.getInventory().getSelectedSlot() != this.dropSlot
							|| !ItemStack.isSameItemSameComponents(
									player.getInventory().getItem(this.dropSlot), this.dropStagedBook)
							|| player.getInventory().getItem(this.dropSlot).getCount()
									!= this.dropStagedBook.getCount()) {
						// re-staging means a NEW stack attempt: give it its own retry
						this.dropResent = false;
						this.state = State.DROP_STAGE;
						return StepResult.RUNNING;
					}
					player.connection.send(new ServerboundPlayerActionPacket(
							ServerboundPlayerActionPacket.Action.DROP_ALL_ITEMS,
							BlockPos.ZERO, Direction.DOWN));
					this.dropSent = true;
					this.dropWaitTicks = 0;
				} else if (++this.dropWaitTicks > 60) {
					if (!this.dropResent) {
						// one retry: re-aim first — the player may have turned since the
						// first attempt, and the drop must follow the configured direction
						this.dropResent = true;
						this.dropSent = false;
						this.dropWaitTicks = 0;
						this.dropAimTicks = 0;
						this.look.reset();
						this.state = State.DROP_AIM;
						return StepResult.RUNNING;
					} else {
						return StepResult.failed(Component.translatable("trademaster.message.curse_drop_failed"));
					}
				}
			}
			case DROP_UNSTAGE -> {
				if (player.containerMenu != player.inventoryMenu) {
					clearDropStaging();
					this.state = State.DROP_STAGE;
					return StepResult.RUNNING;
				}
				ItemStack sourceNow = player.containerMenu.slots.get(this.dropSourceSlot).getItem();
				ItemStack destNow = player.getInventory().getItem(this.dropSlot);
				if (sourceNow.isEmpty()
						|| !ItemStack.isSameItemSameComponents(sourceNow, this.dropDisplaced)
						|| sourceNow.getCount() != this.dropDisplaced.getCount()
						|| !destNow.isEmpty()) {
					// the world moved on (the player took/moved the item, or the hotbar
					// slot is occupied again): leave it alone
					clearDropStaging();
					this.state = State.DROP_STAGE;
					return StepResult.RUNNING;
				}
				// raw reverse swap: source menu slot back to the destination hotbar slot
				Int2ObjectMap<HashedStack> changed = new Int2ObjectOpenHashMap<>();
				player.connection.send(new ServerboundContainerClickPacket(
						player.containerMenu.containerId, player.containerMenu.getStateId(),
						(short) this.dropSourceSlot, (byte) this.dropSlot, ContainerInput.SWAP,
						changed, HashedStack.EMPTY));
				this.dropUnstageTicks = 0;
				this.state = State.DROP_UNSTAGE_WAIT;
			}
			case DROP_UNSTAGE_WAIT -> {
				if (++this.dropUnstageTicks > 60) {
					// cosmetic only: the item is safe in the source slot
					clearDropStaging();
					this.state = State.DROP_STAGE;
					return StepResult.RUNNING;
				}
				if (player.containerMenu != player.inventoryMenu) {
					clearDropStaging();
					this.state = State.DROP_STAGE;
					return StepResult.RUNNING;
				}
				ItemStack destNow = player.getInventory().getItem(this.dropSlot);
				ItemStack sourceNow = player.containerMenu.slots.get(this.dropSourceSlot).getItem();
				if (sourceNow.isEmpty()
						&& !destNow.isEmpty()
						&& ItemStack.isSameItemSameComponents(destNow, this.dropDisplaced)
						&& destNow.getCount() == this.dropDisplaced.getCount()) {
					clearDropStaging();
					this.state = State.DROP_STAGE;
				}
			}
			default -> {
				// a state that is wired up but has no case would otherwise spin here
				return StepResult.failed(Component.translatable("trademaster.message.deposit_state_invalid"));
			}
		}
		return StepResult.RUNNING;
	}

	/** {@code mc} is unused (kept for call-site parity) — audited 2026-09-19. */
	private StepResult advance(Minecraft mc, LocalPlayer player) {
		if (player.containerMenu != player.inventoryMenu) {
			Interactions.closeMenuSafely(player);
		}
		this.index++;
		if (this.index >= this.chests.size()) {
			return startDropOrFail(player);
		}
		this.state = State.SEEK;
		this.look.reset();
		SmoothRotation.reset();
		this.openRetries = 0;
		this.switchedSlot = false;
		this.offhandSwapped = false;
		this.undoGraceTicks = 0;
		this.swapWaitTicks = -1;
		this.swapAttempts = 0;
		this.swapRetryPending = false;
		this.swapRetryDelay = 0;
		this.lastBookCount = -1;
		this.noProgressTicks = 0;
		this.emptyConfirmTicks = 0;
		this.delay = TradeMasterConfig.INSTANCE.interactDelay;
		return StepResult.RUNNING;
	}

	/** Stop-time discard: close any chest still open and put the hand back where
	 * it was before the deposit started — a bare {@code depositor = null} would
	 * strand the selection on the temporary empty hotbar slot. */
	/** Best-effort reverse of an occupied-destination drop staging before a failure/stop.
	 * Only touches the exact states this staging can explain: the post-drop state (the
	 * displaced item is back in the source slot and the hotbar slot is empty), or a
	 * pre-drop staged state while no DROP packet has been sent yet. A swap sent while a
	 * drop is already in flight could make the server drop the displaced player item. */
	private void tryUnstageOnExit(LocalPlayer player) {
		// a reverse swap already sent by DROP_UNSTAGE must not be sent twice while its
		// server sync is still in flight
		if (this.state == State.DROP_UNSTAGE_WAIT) return;
		if (this.dropSlot < 0 || this.dropSourceSlot < 0
				|| player.containerMenu != player.inventoryMenu
				|| this.dropSourceSlot >= player.containerMenu.slots.size()
				|| this.dropStagedBook.isEmpty()) return;
		ItemStack sourceNow = player.containerMenu.slots.get(this.dropSourceSlot).getItem();
		ItemStack destNow = player.getInventory().getItem(this.dropSlot);
		boolean postDrop = !this.dropDisplaced.isEmpty()
				&& destNow.isEmpty()
				&& ItemStack.isSameItemSameComponents(sourceNow, this.dropDisplaced)
				&& sourceNow.getCount() == this.dropDisplaced.getCount();
		boolean staged = !this.dropSent
				&& ItemStack.isSameItemSameComponents(destNow, this.dropStagedBook)
				&& destNow.getCount() == this.dropStagedBook.getCount()
				&& (this.dropDisplaced.isEmpty() ? sourceNow.isEmpty()
						: ItemStack.isSameItemSameComponents(sourceNow, this.dropDisplaced)
								&& sourceNow.getCount() == this.dropDisplaced.getCount());
		if (!postDrop && !staged) return;
		Int2ObjectMap<HashedStack> changed = new Int2ObjectOpenHashMap<>();
		player.connection.send(new ServerboundContainerClickPacket(
				player.containerMenu.containerId, player.containerMenu.getStateId(),
				(short) this.dropSourceSlot, (byte) this.dropSlot, ContainerInput.SWAP,
				changed, HashedStack.EMPTY));
		clearDropStaging();
	}

	public void abortCleanly() {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		if (player == null) return;
		// the helper closes only when the server can return the cursor stack; with a
		// full inventory the menu is left for the player instead of dropping the item.
		// Close FIRST: tryUnstageOnExit needs the inventory menu open, and a menu that
		// was open during the failure previously made it skip the restore forever.
		if (Interactions.closeMenuSafely(player)) tryUnstageOnExit(player);
		if (!undoOffhandStage(player)) deferStagedUndo(player);
		restoreHotbarSelection(player);
	}

	/** Returns the item an offhand staging swap displaced into the offhand. Runs at the
	 * END of a deposit (or on abort) only when the exact post-swap state is still
	 * observed: the staged slot is empty (the book left) OR still holds exactly the book
	 * that was staged (all chests refused it — the swap-back restores the original
	 * state), AND the offhand still holds a non-book. Anything else means the world moved
	 * on — leave it alone. */
	/** The raw swap lands in the staged HOTBAR slot, which IS synced through the open
	 * chest menu; the offhand client value stays stale until the menu closes. */
	private boolean offhandSwapLanded(LocalPlayer player) {
		int slot = this.stagedHotbarSlot;
		if (slot < 0 || this.stagedBook.isEmpty()) return false;
		ItemStack now = player.getInventory().getItem(slot);
		return ItemStack.isSameItemSameComponents(now, this.stagedBook) && now.getCount() == this.stagedBook.getCount();
	}

	private boolean undoOffhandStage(LocalPlayer player) {
		int slot = this.stagedHotbarSlot;
		ItemStack displaced = this.stagedDisplaced;
		ItemStack book = this.stagedBook;
		// NOT gated on offhandSwapped: advance() resets that per chest, while the
		// displacement it describes outlives the chest it was made for
		if (slot < 0) {
			this.stagedHotbarSlot = -1;
			this.stagedDisplaced = ItemStack.EMPTY;
			this.stagedBook = ItemStack.EMPTY;
			this.offhandStageLanded = false;
			return true;
		}
		ItemStack inSlot = player.getInventory().getItem(slot);
		// keep the record when the guards fail: a late sync may still make the undo
		// valid on the next attempt (EVALUATE gives it a short grace). Counts matter
		// too: a PARTIAL QUICK_MOVE can leave FEWER books than were staged (that is
		// still the mod's stack, so restore it), but a LARGER stack means the player
		// merged extra books in and must not be swapped out wholesale.
		if (!inSlot.isEmpty() && (!ItemStack.isSameItemSameComponents(inSlot, book)
				|| inSlot.getCount() > book.getCount())) return false;
		if (!ItemStack.isSameItemSameComponents(player.getOffhandItem(), displaced)
				|| player.getOffhandItem().getCount() != displaced.getCount()) return false;
		this.stagedHotbarSlot = -1;
		this.stagedDisplaced = ItemStack.EMPTY;
		this.stagedBook = ItemStack.EMPTY;
		this.offhandStageLanded = false;
		if (displaced.isEmpty() && inSlot.isEmpty()) {
			// nothing to restore and no book to move back: skip the pointless swap
			return true;
		}
		if (player.getInventory().getSelectedSlot() != slot) {
			Interactions.selectHotbarSlot(player, slot);
		}
		player.connection.send(new ServerboundPlayerActionPacket(
				ServerboundPlayerActionPacket.Action.SWAP_ITEM_WITH_OFFHAND,
				BlockPos.ZERO, Direction.DOWN));
		return true;
	}

	/** Hands an un-reversible staging record to the tick-driven deferred undo: the raw
	 * swap may still be in flight, so its sync can arrive after this object is dropped. */
	private void deferStagedUndo(LocalPlayer player) {
		if (this.stagedHotbarSlot < 0 || this.stagedBook.isEmpty()) return;
		OffhandStageUndo.defer(player, this.stagedHotbarSlot, this.stagedBook, this.stagedDisplaced, false);
		this.stagedHotbarSlot = -1;
		this.stagedDisplaced = ItemStack.EMPTY;
		this.stagedBook = ItemStack.EMPTY;
		this.offhandStageLanded = false;
	}

	/** Forgets the drop staging (the stack itself is where the server put it). */
	private void clearDropStaging() {
		this.dropSourceSlot = -1;
		this.dropStagedBook = ItemStack.EMPTY;
		this.dropDisplaced = ItemStack.EMPTY;
		this.dropUnstageTicks = 0;
	}

	/** Puts the player's hand back where it was before the deposit started
	 * (hotbar selection and offhand swaps both go through hotbar slots). */
	private void restoreHotbarSelection(LocalPlayer player) {
		if (this.originalSlot >= 0 && player.getInventory().getSelectedSlot() != this.originalSlot) {
			Interactions.selectHotbarSlot(player, this.originalSlot);
		}
		this.originalSlot = -1;
	}

	/** Whether the open container still has an empty slot of its own: a rejected
	 * offhand swap against a chest with space is worth retrying (R32-04); against
	 * a full one the old "advance to the next chest" path is correct. */
	private static boolean chestHasSpace(LocalPlayer player) {
		// only meaningful while a chest menu is actually open: with the inventory
		// menu open, its crafting result/grid slots belong to another container and
		// are empty, so the scan below would always answer "has space" and turn a
		// closed menu into pointless swap retries (and then a swap_rejected stop)
		if (!(player.containerMenu instanceof ChestMenu)) return false;
		for (Slot slot : player.containerMenu.slots) {
			if (slot.container != player.getInventory() && slot.getItem().isEmpty()) return true;
		}
		return false;
	}

	/** A menu slot holding a stack the player CARRIES (main inventory or hotbar). The menu
	 * SHAPE matters: InventoryMenu has crafting 0-4, WORN ARMOR 5-8, main 9-35, hotbar
	 * 36-44 and the offhand at 45, while any container menu lists only the 36 carried
	 * slots (no armor, no offhand). Filtering by a raw menu index would therefore either
	 * count worn armor (InventoryMenu) or drop every carried slot (a chest menu puts the
	 * player's rows at >= 27, past the offhand's index). */
	private static boolean isMainInventorySlot(LocalPlayer player, Slot slot) {
		if (slot.container != player.getInventory()) return false;
		if (player.containerMenu instanceof net.minecraft.world.inventory.InventoryMenu) {
			return slot.index >= 9 && slot.index <= 44;
		}
		return true;
	}

	/** One pass over the open container's player slots: first disposable slot + total. */
	private BookScan scanBooks(LocalPlayer player) {
		Slot firstBook = null;
		Slot bestGood = null;
		int bestGoodCount = -1;
		int count = 0;
		for (Slot slot : player.containerMenu.slots) {
			ItemStack stack = slot.getItem();
			if (!isMainInventorySlot(player, slot) || !disposable(stack)) continue;
			count++;
			// books are always disposable when this pass handles books, so take them
			// first; for allowance-limited goods prefer the largest stack so a small
			// player-owned stack cannot eat the allowance and strand a larger produced one
			if (!this.goodsOnly && stack.is(Items.ENCHANTED_BOOK)) {
				if (firstBook == null) firstBook = slot;
			} else if (stack.getCount() > bestGoodCount) {
				bestGood = slot;
				bestGoodCount = stack.getCount();
			}
		}
		return new BookScan(firstBook != null ? firstBook : bestGood, count);
	}

	/** What this pass may take out of the inventory: enchanted books (unless this pass
	 * is goods-only) and the produced goods it still has an allowance for. */
	private boolean disposable(ItemStack stack) {
		if (stack.isEmpty()) return false;
		if (!this.goodsOnly && stack.is(Items.ENCHANTED_BOOK)) return true;
		return droppable(stack);
	}

	/** Re-derives the produced-goods allowance from the live inventory: count now minus
	 * the start-of-run baseline. A click the server refuses never changes the count, so
	 * it can never spend the allowance — the whole reason this is derived, not booked. */
	private void refreshAllowance(LocalPlayer player) {
		this.allowance.clear();
		for (Map.Entry<Item, Integer> entry : this.goodsBaseline.entrySet()) {
			int excess = Preconditions.countItem(player, entry.getKey()) - entry.getValue();
			if (excess > 0) this.allowance.put(entry.getKey(), excess);
		}
	}

	private int countDisposables(LocalPlayer player) {
		int count = 0;
		for (Slot slot : player.containerMenu.slots) {
			if (isMainInventorySlot(player, slot) && disposable(slot.getItem())) count++;
		}
		return count;
	}

	/** True while the drop flow owns the tick: the top-of-tick "all chests tried"
	 * decision must not fire again, or startDropOrFail would loop instead of letting
	 * the DROP_* states actually drop anything. */
	private boolean inDropFlow() {
		return this.state == State.DROP_STAGE || this.state == State.DROP_STAGE_WAIT
				|| this.state == State.DROP_AIM || this.state == State.DROP_WAIT
				|| this.state == State.DROP_UNSTAGE || this.state == State.DROP_UNSTAGE_WAIT;
	}

	/** Every chest refused (or there are none): drop the leftover PRODUCED goods when
	 * the disposal option says so, otherwise report the chests as full — books are never
	 * dropped, only stored, so the option cannot throw a player's books away. */
	private StepResult startDropOrFail(LocalPlayer player) {
		if (this.nonBookDisposal()
						== dev.trademaster.config.NonBookDisposal.CHEST_THEN_DROP
				&& countDroppables(player) > 0) {
			this.state = State.DROP_STAGE;
			this.look.reset();
			this.dropSlot = -1;
			this.dropSourceSlot = -1;
			this.dropStagedBook = ItemStack.EMPTY;
			this.dropDisplaced = ItemStack.EMPTY;
			this.dropWaitTicks = 0;
			this.dropAimTicks = 0;
			this.dropSent = false;
			this.dropResent = false;
			return StepResult.RUNNING;
		}
		// FAILED_FULL is always followed by abortCleanly(), which restores the
		// hotbar selection AFTER undoing any offhand staging swap. Restoring it
		// here would clear originalSlot first and leave the selection on the
		// staged slot after that undo selects it.
		return StepResult.failedFull(Component.translatable("trademaster.message.chests_full"));
	}

	/** Things this pass may DROP when no chest takes them: the goods this run produced,
	 * plus cursed books (which can never be ground — in grindstone mode the recycler
	 * owns those, so this pass leaves them alone). A normal book is only ever stored. */
	private boolean droppable(ItemStack stack) {
		if (stack.isEmpty()) return false;
		if (!stack.is(Items.ENCHANTED_BOOK)) {
			// only a stack that IS one of a locked trade's outputs may be taken: the
			// allowance is a per-item TOTAL, so without this component check a
			// component-distinct copy of the player's own item could satisfy it
			List<ItemStack> expected = this.expectedResults.get(stack.getItem());
			// no recorded output for this item means it is not one of this run's products,
			// whatever the per-item allowance says: never store or drop the player's own
			// items (the allowance is only derived from the goods baseline)
			if (expected == null) return false;
			boolean produced = false;
			for (ItemStack candidate : expected) {
				if (ItemStack.isSameItemSameComponents(stack, candidate)) {
					produced = true;
					break;
				}
			}
			if (!produced) return false;
			// only a stack that is ENTIRELY produced may be taken: QUICK_MOVE and
			// DROP_ALL_ITEMS move the whole stack, so a stack merged with the player's
			// own items would take theirs too. A mixed stack is left alone — nothing of
			// the player's is ever stored or dropped.
			return this.allowance.getOrDefault(stack.getItem(), 0) >= stack.getCount();
		}
		return !this.goodsOnly && GrindstoneRecycler.isCurseBook(stack);
	}

	private int countDroppables(LocalPlayer player) {
		int count = 0;
		for (Slot slot : player.containerMenu.slots) {
			if (isMainInventorySlot(player, slot) && droppable(slot.getItem())) count++;
		}
		return count;
	}

	/** First inventory (not offhand) slot holding something this pass may drop, preferring
	 * a HOTBAR slot: the drop packet drops the SELECTED slot, and a droppable that already
	 * sits in the hotbar needs no staging swap at all (so there is no prediction to get
	 * wrong). The offhand (menu 45) is skipped: it has no selected slot to drop from. */
	private @Nullable Slot findDroppableSlot(LocalPlayer player) {
		// prefer the largest droppable stack (so it fits the remaining allowance before a
		// smaller player-owned stack spends it); ties go to the hotbar (no staging swap)
		Slot best = null;
		int bestCount = -1;
		boolean bestHotbar = false;
		for (Slot slot : player.containerMenu.slots) {
			if (!isMainInventorySlot(player, slot)) continue;
			ItemStack stack = slot.getItem();
			if (!droppable(stack)) continue;
			int count = stack.getCount();
			boolean hotbar = slot.index >= 36 && slot.index <= 44;
			if (best == null || count > bestCount || (count == bestCount && hotbar && !bestHotbar)) {
				best = slot;
				bestCount = count;
				bestHotbar = hotbar;
			}
		}
		return best;
	}

	private static void selectEmptyHotbarSlot(LocalPlayer player) {
		for (int i = 0; i < 9; i++) {
			if (player.getInventory().getItem(i).isEmpty() && i != player.getInventory().getSelectedSlot()) {
				Interactions.selectHotbarSlot(player, i);
				return;
			}
		}
	}

	/** First empty hotbar slot, or -1 when all nine are occupied (the drop staging needs
	 * an empty destination so a stale prediction cannot drop the player's own item). */
	private static int findEmptyHotbarSlot(LocalPlayer player) {
		for (int i = 0; i < 9; i++) {
			if (player.getInventory().getItem(i).isEmpty()) return i;
		}
		return -1;
	}

	/** First hotbar slot not holding a book (the selected one first: no extra
	 * switch needed), or -1 when every hotbar slot is a book. */
	private int findNonBookHotbarSlot(LocalPlayer player) {
		int selected = player.getInventory().getSelectedSlot();
		if (!disposable(player.getInventory().getItem(selected))) return selected;
		for (int i = 0; i < 9; i++) {
			if (!disposable(player.getInventory().getItem(i))) return i;
		}
		return -1;
	}
}
