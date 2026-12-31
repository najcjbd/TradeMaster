package dev.trademaster.exec;

import dev.trademaster.anticheat.LookStep;
import dev.trademaster.config.TradeMasterConfig;
import dev.trademaster.core.Interactions;
import dev.trademaster.core.Preconditions;
import dev.trademaster.strategy.RerollStrategy.StepResult;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.HashedStack;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundSwingPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.EnchantmentTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.GrindstoneMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/**
 * Grindstone recycling: disenchants enchanted books one at a time on the
 * configured grindstone instead of storing them in chests. Every step is
 * verified against the server's slot sync before the next one starts — a
 * laggy connection must never grind, move or drop the wrong item:
 *
 * - one book per cycle: QUICK_MOVE into the input, wait for the input sync,
 *   wait for the result (a plain book), QUICK_MOVE it out, then verify the
 *   totals shifted by exactly enchanted-1 / plain+1;
 * - books carrying a curse (vanilla curse tag or a configured mod id) can
 *   never enter the grindstone (it keeps curses): they go to the bound
 *   chests first, and when no chest can take them they are dropped while
 *   facing the configured yaw/pitch — each drop is confirmed by the slot
 *   actually emptying;
 * - leftovers inside the grindstone are returned to the player first, so an
 *   interrupted run cannot double-grind or strand items.
 */
public class GrindstoneRecycler implements BookDisposal {

	/** Every value must have a matching {@code case}: the tick() switch ends in a
	 * guarded default, so a state that is wired up but never handled fails loudly
	 * instead of spinning forever on the trailing RUNNING return. */
	private enum State {
		SEEK, AWAIT_OPEN, RECOVER, SCAN, PLACE, RESULT, TAKE,
		OFFHAND_WAIT,
		CHEST_SEEK, CHEST_AWAIT, CHEST_MOVE,
		DROP_STAGE, DROP_STAGE_WAIT, DROP_AIM, DROP_WAIT, DROP_UNSTAGE, DROP_UNSTAGE_WAIT
	}

	private final @Nullable BlockPos grindstone;
	private final List<BlockPos> chests;
	/** Drop direction: live for a normal deposit pass, or the run's start-of-run
	 * snapshot while a FINISHING run deposits (snapshotDefinition). */
	private final @Nullable Float snapshotDropYaw;
	private final @Nullable Float snapshotDropPitch;
	private final boolean snapshotDefinition;
	private final LookStep look = new LookStep();
	private State state = State.SEEK;
	private int ticks = 0;
	private int openWait = 0;
	private int openRetries = 0;
	/** containerId of the grindstone menu THIS recycler opened: a replaced or
	 * player-opened GrindstoneMenu must never be driven (its inputs are not ours). */
	private int openedContainerId = -1;
	/** The use packet for the CURRENT open attempt has been sent, so the next
	 * GrindstoneMenu is ours. Reset when the menu is bound or abandoned. */
	private boolean openSent = false;
	/** Generic per-operation sync wait counter. */
	private int waitTicks = 0;
	/** Ticks the one-book TAKE result has held: a QUICK_MOVE is predicted locally,
	 * so a server rejection must not advance the cycle before the correction lands. */
	private int takeConfirmTicks = 0;
	private int delay;
	/** Menu slot of the book currently being ground. */
	private int placeSlot = -1;
	private int preEnchanted = 0;
	private int prePlain = 0;
	/** Stacked books need one split into the input: QUICK_MOVE moves the whole stack and
	 * the grindstone refuses any input slot whose count is > 1. */
	private boolean splitPlace = false;
	private int splitOriginalCount = 0;
	private int splitAttempts = 0;
	private int splitTick = 0;
	private ItemStack splitBook = ItemStack.EMPTY;
	/** Menu slot of the book currently being pushed into a chest; -1 = not started. */
	private int stashSlot = -1;
	/** containerId of the chest menu stashSlot belongs to; another menu must never
	 * receive the QUICK_MOVE with the same index. */
	private int stashContainerId = -1;
	/** Ticks the stashed slot has read empty after the predicted QUICK_MOVE. */
	private int stashConfirmTicks = 0;
	/** Chest list index currently tried for a stash. */
	private int chestIndex = 0;
	/** Hotbar slot the staged curse book sits in for the directional drop. */
	private int dropSlot = -1;
	/** The exact stack the drop may take: DROP_ALL_ITEMS names no slot, so the selected
	 * slot is re-verified against this right before every send. */
	private ItemStack dropStagedBook = ItemStack.EMPTY;
	private boolean dropSent = false;
	private boolean dropResent = false;
	/** One staging resend for the cursed-book drop: reset at the start of every
	 * staging attempt (both sources), spent once. */
	private boolean dropStageResent = false;
	/** Which staging action the current drop used — the resend must replay the
	 * same one: the raw offhand swap, or the inventory SWAP click. */
	private boolean dropStageOffhand = false;
	/** This staging was a RAW inventory SWAP (no client prediction) into an occupied
	 * selected slot: only the server-observed exchange is accepted. */
	private boolean dropStageRaw = false;
	/** Occupant of an occupied staging destination (a copy). */
	private ItemStack dropStageDisplaced = ItemStack.EMPTY;
	/** Ticks spent returning that occupant after the drop. */
	private int dropUnstageTicks = 0;
	/** Inventory slot (0-35) the SWAP-clicked curse book came from; the staging
	 * resend re-clicks it only while this slot still holds the book, so an
	 * already-landed click cannot be swapped back. */
	private int dropStageSource = -1;
	/** One safe resend spent on the offhand staging swap. */
	private boolean offhandResent = false;
	/** Hotbar slot selected before this recycler switched away; restored at the end. */
	private int originalSlot = -1;
	/** Enchantment registry resolved ONCE per tick: the curse check used to look it
	 * up again for every book, and SCAN used to walk every slot twice per cycle. */
	private @Nullable Registry<Enchantment> curseRegistry = null;

	/** Hotbar slot the last offhand staging swap sent a book into, or -1. That swap
	 * also displaced the slot's own item into the offhand; it is swapped back once the
	 * book is gone, so the item does not stay in the offhand after the run. */
	private int stagedHotbarSlot = -1;
	/** True once the raw staging swap is observed landing in the staged hotbar slot
	 * (the offhand slot does not sync while the grindstone menu is open). */
	private boolean offhandStageLanded = false;
	/** Item that staging swap pushed into the offhand (a copy), so the undo can prove
	 * the offhand still holds exactly that and not something the player put there. */
	private ItemStack stagedDisplaced = ItemStack.EMPTY;
	/** The book the staging swap moved into the hotbar slot (a copy): lets the undo
	 * recognise a LANDED staging swap and reverse it. */
	private ItemStack stagedBook = ItemStack.EMPTY;

	public GrindstoneRecycler() {
		this(TradeMasterConfig.INSTANCE.grindstonePos,
				TradeMasterConfig.INSTANCE.curseDropYaw,
				TradeMasterConfig.INSTANCE.curseDropPitch,
				TradeMasterConfig.INSTANCE.chestPositions, false);
	}

	public GrindstoneRecycler(@Nullable BlockPos grindstone, @Nullable Float dropYaw,
			@Nullable Float dropPitch, List<BlockPos> chests, boolean snapshotDefinition) {
		this.grindstone = grindstone;
		this.snapshotDropYaw = dropYaw;
		this.snapshotDropPitch = dropPitch;
		this.snapshotDefinition = snapshotDefinition;
		this.chests = List.copyOf(chests);
		this.delay = TradeMasterConfig.INSTANCE.interactDelay;
	}

	private @Nullable Float dropYaw() {
		return this.snapshotDefinition ? this.snapshotDropYaw : TradeMasterConfig.INSTANCE.curseDropYaw;
	}

	private @Nullable Float dropPitch() {
		return this.snapshotDefinition ? this.snapshotDropPitch : TradeMasterConfig.INSTANCE.curseDropPitch;
	}

	@Override
	public StepResult tick() {
		Minecraft mc = Minecraft.getInstance();
		var player = mc.player;
		if (player == null || mc.level == null || mc.gameMode == null) {
			// abortCleanly() restores selection after undoOffhandStage
			return StepResult.failed(Component.literal("TradeMaster: player/level unavailable"));
		}
		if (this.grindstone == null) {
			// the configured position vanished before this disposer was built; fail
			// cleanly instead of calling getBlockState(null)
			return fail(player, "trademaster.message.grindstone_missing");
		}
		this.ticks++;
		if (TradeMasterConfig.INSTANCE.phaseTimeoutsEnabled && this.ticks > 20 * 180) {
			return StepResult.failed(Component.translatable("trademaster.error.grindstone-timeout"));
		}
		this.curseRegistry = mc.level.registryAccess().lookupOrThrow(Registries.ENCHANTMENT);

		switch (this.state) {
			case SEEK -> {
				if (!mc.level.getBlockState(this.grindstone).is(Blocks.GRINDSTONE)) {
					return fail(player, "trademaster.message.grindstone_missing");
				}
				if (player.containerMenu != player.inventoryMenu) {
					if (!Interactions.resolveDirtyCursorBeforeMenuOpen(player)) {
						return StepResult.failed(Component.translatable("trademaster.message.cursor_full"));
					}
					Interactions.closeMenuSafely(player);
					return StepResult.RUNNING;
				}
				if (!this.look.tick(player, Vec3.atCenterOf(this.grindstone))) {
					return StepResult.RUNNING;
				}
				TradeMasterConfig config = TradeMasterConfig.INSTANCE;
				if (config.slowMode && this.delay > 0) {
					this.delay--;
					return StepResult.RUNNING;
				}
				BlockHitResult hit = new BlockHitResult(Vec3.atCenterOf(this.grindstone), Direction.UP, this.grindstone, false);
				mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit);
				player.swing(InteractionHand.MAIN_HAND, true);
				player.connection.send(new ServerboundSwingPacket(InteractionHand.MAIN_HAND));
				this.openSent = true;
				this.openWait = 0;
				this.state = State.AWAIT_OPEN;
			}
			case AWAIT_OPEN -> {
				if (player.containerMenu instanceof GrindstoneMenu menu) {
					// only a menu that answers OUR use packet may be driven; SEEK
					// closes everything else first, and openSent proves we sent one
					if (!this.openSent) {
						Interactions.closeMenuSafely(player);
						this.state = State.SEEK;
						return StepResult.RUNNING;
					}
					this.openedContainerId = menu.containerId;
					this.openSent = false;
					this.openRetries = 0;
					if (grindstoneHasItems(player)) {
						// leftovers from an interrupted run (or the user): return
						// them to the player before any grinding starts
						this.waitTicks = 0;
						this.state = State.RECOVER;
					} else {
						this.state = State.SCAN;
					}
				} else if (player.containerMenu != player.inventoryMenu) {
					Interactions.closeMenuSafely(player);
					this.state = State.SEEK;
				} else if (++this.openWait > 60) {
					int maxRetries = TradeMasterConfig.INSTANCE.grindstoneOpenRetries;
					if (maxRetries < 0 || this.openRetries < maxRetries) {
						// opening moves no items, so retrying (even forever on a
						// laggy server) is always safe
						this.openRetries++;
						this.state = State.SEEK;
					} else {
						return fail(player, "trademaster.message.grindstone_open_failed");
					}
				}
			}
			case RECOVER -> {
				if (!ownsGrindstone(player)) {
					this.state = State.SEEK;
					return StepResult.RUNNING;
				}
				if (!grindstoneHasItems(player)) {
					this.state = State.SCAN;
					return StepResult.RUNNING;
				}
				if (++this.waitTicks > 60) {
					return fail(player, "trademaster.message.grindstone_dirty");
				}
				if (this.waitTicks == 1 || this.waitTicks == 21 || this.waitTicks == 41) {
					for (int i = 0; i < 3; i++) {
						if (!player.containerMenu.slots.get(i).getItem().isEmpty()) {
							mc.gameMode.handleContainerInput(player.containerMenu.containerId,
									i, 0, ContainerInput.QUICK_MOVE, player);
							break;
						}
					}
				}
			}
			case SCAN -> {
				if (!ownsGrindstone(player)) {
					this.state = State.SEEK;
					return StepResult.RUNNING;
				}
				// counted once and reused: this branch runs every grind cycle tick
				int enchantedBooks = this.countVisibleEnchantedBooks(player);
				if (enchantedBooks == 0) {
					Interactions.closeMenuSafely(player);
					if (!undoOffhandStage(player)) deferStagedUndo(player);
					restoreHotbarSelection(player);
					return StepResult.DONE;
				}
				// cursed books first: they permanently leave the inventory (chest/drop),
				// freeing slots for the grind loop, and their riskier path fails fast
				// before a long grind cycle starts
				BookSlots books = scanBookSlots(player);
				if (books.cursed() != null) {
					// cursed books cannot be ground: chest first, drop as the fallback
					if (!this.chests.isEmpty()) {
						return beginChestStash(player);
					}
					return beginDrop(player);
				}
				Slot grindable = books.grindable();
				if (grindable != null) {
					// no free-slot bootstrap needed: moving the book into the
					// grindstone input empties its inventory slot, which is where
					// the ground result lands
					this.placeSlot = grindable.index;
					this.preEnchanted = enchantedBooks;
					this.prePlain = Preconditions.countItem(player, Items.BOOK);
					this.splitBook = grindable.getItem().copy();
					this.splitOriginalCount = grindable.getItem().getCount();
					this.splitPlace = this.splitOriginalCount > 1;
					this.splitAttempts = 0;
					this.splitTick = 0;
					if (!this.splitPlace) {
						mc.gameMode.handleContainerInput(player.containerMenu.containerId,
								grindable.index, 0, ContainerInput.QUICK_MOVE, player);
					} else if (!player.containerMenu.getCarried().isEmpty()) {
						// splitting uses right-click pickup/place: a carried stack would
						// merge into (or swap with) the book slot
						return fail(player, "trademaster.message.cursor_full");
					}
					this.waitTicks = 0;
					this.state = State.PLACE;
					return StepResult.RUNNING;
				}
				if (!this.offhandStageLanded && player.getOffhandItem().is(Items.ENCHANTED_BOOK)) {
					// the offhand is not part of the grindstone menu: stage it into
					// a non-book hotbar slot via the raw swap packet (no client-side
					// prediction — the sync decides whether it landed)
					int swapSlot = findNonBookHotbarSlot(player);
					// Defensive, unreachable today (audited 2026-09-19): the book was
					// found in the menu's player slots, so the hotbar cannot be all books.
					if (swapSlot < 0) {
						return fail(player, "trademaster.message.curse_stage_failed");
					}
					if (player.getInventory().getSelectedSlot() != swapSlot) {
						if (this.originalSlot < 0) this.originalSlot = player.getInventory().getSelectedSlot();
						Interactions.selectHotbarSlot(player, swapSlot);
					}
					this.stagedHotbarSlot = swapSlot;
					this.stagedDisplaced = player.getInventory().getItem(swapSlot).copy();
					this.stagedBook = player.getOffhandItem().copy();
					this.offhandStageLanded = false;
					player.connection.send(new ServerboundPlayerActionPacket(
							ServerboundPlayerActionPacket.Action.SWAP_ITEM_WITH_OFFHAND,
							BlockPos.ZERO, Direction.DOWN));
					this.waitTicks = 0;
					this.offhandResent = false;
					this.state = State.OFFHAND_WAIT;
					return StepResult.RUNNING;
				}
				// counted books but found nothing to work on: counts and menu
				// disagree — stop instead of guessing
				return fail(player, "trademaster.message.grind_verify_failed");
			}
			case OFFHAND_WAIT -> {
				if (!ownsGrindstone(player)) {
					this.state = State.SEEK;
					return StepResult.RUNNING;
				}
				if (this.offhandSwapLanded(player)) {
					this.offhandStageLanded = true;
					this.state = State.SCAN;
				} else if (++this.waitTicks > 40) {
					// never resend the raw offhand swap: a landed-but-unsynced swap
					// would be reversed (or exchange a different hotbar slot). Fail
					// with the book still in hand instead.
					return fail(player, "trademaster.message.curse_stage_failed");
				}
			}
			case PLACE -> {
				if (!ownsGrindstone(player)) {
					return toGrindstone(player);
				}
				if (this.splitPlace) {
					return tickSplitPlace(mc, player);
				}
				boolean placed = false;
				for (int i = 0; i < 2; i++) {
					if (player.containerMenu.slots.get(i).getItem().is(Items.ENCHANTED_BOOK)) {
						placed = true;
						break;
					}
				}
				if (placed && player.containerMenu.slots.get(this.placeSlot).getItem().isEmpty()) {
					this.waitTicks = 0;
					this.state = State.RESULT;
				} else if (++this.waitTicks > 60) {
					return fail(player, "trademaster.message.grind_place_failed");
				} else if (this.waitTicks == 20 || this.waitTicks == 40) {
					// lag resend — idempotent: once the first click landed the source
					// slot is empty server-side and a second click moves nothing
					if (!player.containerMenu.slots.get(this.placeSlot).getItem().isEmpty()) {
						mc.gameMode.handleContainerInput(player.containerMenu.containerId,
								this.placeSlot, 0, ContainerInput.QUICK_MOVE, player);
					}
				}
			}
			case RESULT -> {
				if (!ownsGrindstone(player)) {
					return toGrindstone(player);
				}
				ItemStack result = player.containerMenu.slots.get(2).getItem();
				if (result.is(Items.BOOK)) {
					mc.gameMode.handleContainerInput(player.containerMenu.containerId,
							2, 0, ContainerInput.QUICK_MOVE, player);
					this.waitTicks = 0;
					this.takeConfirmTicks = 0;
					this.state = State.TAKE;
				} else if (result.is(Items.ENCHANTED_BOOK)) {
					// the grindstone keeps curses: an enchanted result means a curse
					// slipped past detection — never take it back as "ground"
					return fail(player, "trademaster.message.grind_result_cursed");
				} else if (++this.waitTicks > 60) {
					return fail(player, "trademaster.message.grind_result_failed");
				}
			}
			case TAKE -> {
				if (!ownsGrindstone(player)) {
					return toGrindstone(player);
				}
				if (player.containerMenu.slots.get(2).getItem().isEmpty()) {
					int enchanted = this.countVisibleEnchantedBooks(player);
					int plain = Preconditions.countItem(player, Items.BOOK);
					if (enchanted == this.preEnchanted - 1 && plain == this.prePlain + 1) {
						// the QUICK_MOVE is predicted locally: hold the state for a
						// round trip so a rejected click's correction can break it
						// instead of advancing the cycle on a prediction
						if (++this.takeConfirmTicks < 20) return StepResult.RUNNING;
						this.state = State.SCAN;
					} else {
						this.takeConfirmTicks = 0;
						// the item counts disagree with the expected one-book swap:
						// something moved outside this pipeline — stop before the
						// next cycle can build on a corrupted state
						return fail(player, "trademaster.message.grind_verify_failed");
					}
				} else {
					this.takeConfirmTicks = 0;
					if (++this.waitTicks > 60) {
						return fail(player, "trademaster.message.grind_take_failed");
					}
					if (this.waitTicks == 20 || this.waitTicks == 40) {
						// lag resend — idempotent: an already-emptied result slot ignores it
						mc.gameMode.handleContainerInput(player.containerMenu.containerId,
								2, 0, ContainerInput.QUICK_MOVE, player);
					}
				}
			}
			case CHEST_SEEK -> {
				if (player.containerMenu != player.inventoryMenu) {
					if (!Interactions.resolveDirtyCursorBeforeMenuOpen(player)) {
						return StepResult.failed(Component.translatable("trademaster.message.cursor_full"));
					}
					Interactions.closeMenuSafely(player);
					return StepResult.RUNNING;
				}
				if (this.chestIndex >= this.chests.size()) {
					// every chest refused the curse book: directional drop
					return beginDrop(player);
				}
				BlockPos chest = this.chests.get(this.chestIndex);
				if (!(mc.level.getBlockState(chest).getBlock() instanceof ChestBlock)) {
					this.chestIndex++;
					return StepResult.RUNNING;
				}
				if (!this.look.tick(player, Vec3.atCenterOf(chest))) {
					return StepResult.RUNNING;
				}
				TradeMasterConfig config = TradeMasterConfig.INSTANCE;
				if (config.slowMode && this.delay > 0) {
					this.delay--;
					return StepResult.RUNNING;
				}
				BlockHitResult hit = new BlockHitResult(Vec3.atCenterOf(chest), Direction.UP, chest, false);
				mc.gameMode.useItemOn(player, InteractionHand.MAIN_HAND, hit);
				player.swing(InteractionHand.MAIN_HAND, true);
				player.connection.send(new ServerboundSwingPacket(InteractionHand.MAIN_HAND));
				this.openWait = 0;
				this.state = State.CHEST_AWAIT;
			}
			case CHEST_AWAIT -> {
				if (player.containerMenu instanceof ChestMenu) {
					this.stashSlot = -1;
					this.stashContainerId = player.containerMenu.containerId;
					this.waitTicks = 0;
					this.stashConfirmTicks = 0;
					this.state = State.CHEST_MOVE;
				} else if (player.containerMenu != player.inventoryMenu) {
					Interactions.closeMenuSafely(player);
					this.state = State.CHEST_SEEK;
				} else if (++this.openWait > 60) {
					// never opened: treat the chest as unusable and try the next
					this.chestIndex++;
					this.look.reset();
					this.state = State.CHEST_SEEK;
				}
			}
			case CHEST_MOVE -> {
				if (!(player.containerMenu instanceof ChestMenu)) {
					this.state = State.CHEST_SEEK;
					return StepResult.RUNNING;
				}
				// the index belongs to the chest WE opened, never to a replacement menu
				if (player.containerMenu.containerId != this.stashContainerId) {
					this.stashSlot = -1;
					Interactions.closeMenuSafely(player);
					this.look.reset();
					this.state = State.CHEST_SEEK;
					return StepResult.RUNNING;
				}
				// the open menu can be swapped for a SMALLER one while we wait (the
				// player right-clicks another chest): the recorded slot index would
				// then be out of range — treat it as a menu change, don't crash on get()
				if (this.stashSlot >= player.containerMenu.slots.size()) {
					this.stashSlot = -1;
					Interactions.closeMenuSafely(player);
					this.look.reset();
					this.state = State.CHEST_SEEK;
					return StepResult.RUNNING;
				}
				if (this.stashSlot < 0) {
					Slot target = findBookSlot(player, true);
					if (target == null) {
						// nothing left to stash (the book moved between menus)
						return toGrindstone(player);
					}
					this.stashSlot = target.index;
					mc.gameMode.handleContainerInput(player.containerMenu.containerId,
							target.index, 0, ContainerInput.QUICK_MOVE, player);
					this.waitTicks = 0;
					// every NEW stash needs its own 20-tick server confirm; without
					// this reset the counter from the previous stash makes the next
					// one "landed" on its first predicted tick (rejected stash loops)
					this.stashConfirmTicks = 0;
					return StepResult.RUNNING;
				}
				// a QUICK_MOVE is applied locally: give the server a short grace to
				// reject/correct it before treating the stash as done
				if (player.containerMenu.slots.get(this.stashSlot).getItem().isEmpty()) {
					if (++this.stashConfirmTicks >= 20) return toGrindstone(player);
					return StepResult.RUNNING;
				}
				this.stashConfirmTicks = 0;
				if (++this.waitTicks > 60) {
					// the book never left the slot: chest full or rejecting
					Interactions.closeMenuSafely(player);
					this.chestIndex++;
					this.look.reset();
					this.state = State.CHEST_SEEK;
				} else if (this.waitTicks == 20 || this.waitTicks == 40) {
					// lag resend — idempotent, and only while the book is still there
					if (player.containerMenu.slots.get(this.stashSlot).getItem().is(Items.ENCHANTED_BOOK)) {
						mc.gameMode.handleContainerInput(player.containerMenu.containerId,
								this.stashSlot, 0, ContainerInput.QUICK_MOVE, player);
					}
				}
			}
			case DROP_STAGE -> {
				if (player.containerMenu != player.inventoryMenu) {
					Interactions.closeMenuSafely(player);
					return StepResult.RUNNING;
				}
				int invSlot = -1;
				for (int i = 0; i < 36; i++) {
					if (isCursed(player.getInventory().getItem(i))) {
						invSlot = i;
						break;
					}
				}
				if (invSlot < 0 && !isCursed(player.getOffhandItem())) {
					// no curse book left anywhere: resume grinding
					return toGrindstone(player);
				}
				if (invSlot < 0) {
					// offhand: the raw swap packet has no client-side prediction, so
					// the book only counts as staged once the server sync shows it
					this.dropSlot = player.getInventory().getSelectedSlot();
					this.dropStageOffhand = true;
					this.dropStageRaw = false;
					this.dropStageDisplaced = ItemStack.EMPTY;
					this.dropStageSource = -1;
					this.dropStageResent = false;
					this.stagedHotbarSlot = this.dropSlot;
					this.stagedDisplaced = player.getInventory().getItem(this.dropSlot).copy();
					this.stagedBook = player.getOffhandItem().copy();
					player.connection.send(new ServerboundPlayerActionPacket(
							ServerboundPlayerActionPacket.Action.SWAP_ITEM_WITH_OFFHAND,
							BlockPos.ZERO, Direction.DOWN));
				} else if (invSlot < 9) {
					this.dropSlot = invSlot;
					this.dropStageRaw = false;
					this.dropStageOffhand = false;
					this.dropStageSource = -1;
					this.dropStageResent = false;
					this.dropStageDisplaced = ItemStack.EMPTY;
					if (player.getInventory().getSelectedSlot() != invSlot) {
						if (this.originalSlot < 0) this.originalSlot = player.getInventory().getSelectedSlot();
						Interactions.selectHotbarSlot(player, invSlot);
					}
					// already in the hotbar: straight to aiming (the SET_CARRIED_ITEM
					// packet precedes the drop packet on the wire — order guaranteed)
					this.waitTicks = 0;
					this.dropStagedBook = player.getInventory().getItem(this.dropSlot).copy();
					this.state = State.DROP_AIM;
					return StepResult.RUNNING;
				} else {
					// storage slot: swap it into a hotbar slot through the inventory
					// container. An EMPTY destination is a plain move; with a FULL hotbar
					// the selected slot is used and the swap is a TRUE EXCHANGE, so it is
					// sent RAW and only the server-observed exchange is accepted below —
					// a stale prediction can never drop the occupant.
					int target = findEmptyHotbarSlot(player);
					boolean occupiedDestination = target < 0;
					if (occupiedDestination) target = player.getInventory().getSelectedSlot();
					if (player.getInventory().getSelectedSlot() != target) {
						if (this.originalSlot < 0) this.originalSlot = player.getInventory().getSelectedSlot();
						Interactions.selectHotbarSlot(player, target);
					}
					this.dropSlot = target;
					this.dropStageOffhand = false;
					this.dropStageSource = invSlot;
					this.dropStageResent = false;
					this.dropStageRaw = occupiedDestination;
					this.dropStageDisplaced = occupiedDestination
							? player.getInventory().getItem(target).copy() : ItemStack.EMPTY;
					if (occupiedDestination) {
						this.dropStagedBook = player.getInventory().getItem(invSlot).copy();
						Int2ObjectMap<HashedStack> changed = new Int2ObjectOpenHashMap<>();
						player.connection.send(new ServerboundContainerClickPacket(
								player.containerMenu.containerId, player.containerMenu.getStateId(),
								(short) inventoryMenuSlot(invSlot), (byte) target,
								ContainerInput.SWAP, changed, HashedStack.EMPTY));
					} else {
						// the destination is EMPTY, so the SWAP is a plain move
						mc.gameMode.handleContainerInput(player.containerMenu.containerId,
								inventoryMenuSlot(invSlot), target, ContainerInput.SWAP, player);
					}
				}
				this.waitTicks = 0;
				this.state = State.DROP_STAGE_WAIT;
			}
			case DROP_STAGE_WAIT -> {
				// an inventory SWAP click IS applied locally first, so the target slot
				// already shows the book even when the server REJECTS the click: wait a
				// round trip (waitTicks >= 10) and confirm the WHOLE move — the target holds
				// the book AND the source slot is now empty. The predicted empty-destination
				// click is applied locally, so its contents are only a prediction until the
				// fixed grace below has passed; the occupied and offhand branches send RAW
				// swaps, which have no prediction, so their exchange check waits for the server.
				boolean staged;
				int neededTicks;
				if (this.dropStageRaw && this.dropStageSource >= 0) {
					// RAW swap into an OCCUPIED slot: the client still shows the pre-swap
					// state until the server answers, so require the full exchange.
					staged = false;
					if (player.containerMenu == player.inventoryMenu) {
						ItemStack dest = player.getInventory().getItem(this.dropSlot);
						ItemStack source = player.containerMenu.slots
								.get(inventoryMenuSlot(this.dropStageSource)).getItem();
						staged = isCursed(dest)
								&& ItemStack.isSameItemSameComponents(dest, this.dropStagedBook)
								&& dest.getCount() == this.dropStagedBook.getCount()
								&& !source.isEmpty()
								&& ItemStack.isSameItemSameComponents(source, this.dropStageDisplaced)
								&& source.getCount() == this.dropStageDisplaced.getCount();
					}
					neededTicks = 0;
				} else {
					staged = isCursed(player.getInventory().getItem(this.dropSlot))
							&& (this.dropStageSource < 0
									|| (player.containerMenu == player.inventoryMenu
											&& player.getInventory().getItem(this.dropStageSource).isEmpty()));
					// an inventory SWAP click applies its result locally and an ACCEPTED
					// predicted click is not echoed back (the server adopts the predicted
					// slots); give it a fixed 2s grace. The offhand raw swap has no prediction.
					neededTicks = this.dropStageSource < 0 ? 10 : 40;
				}
				if (this.waitTicks >= neededTicks && staged) {
					this.waitTicks = 0;
					this.dropStagedBook = player.getInventory().getItem(this.dropSlot).copy();
					this.state = State.DROP_AIM;
				} else if (++this.waitTicks > (this.dropStageOffhand ? 100 : 60)) {
					// replay the SAME staging action, and only while it provably never
					// landed: an offhand swap while the book is still in the offhand,
					// an inventory SWAP click while the book is still in its source
					// slot. Replaying one that did land would swap the book straight back
					if (this.dropStageRaw) {
						// never resend a raw swap: a landed-but-unsynced one would be
						// reversed and the following DROP_ALL would act on the occupant
						return fail(player, "trademaster.message.curse_stage_failed");
					}
					if (!this.dropStageResent) {
						if (this.dropStageOffhand) {
							// never resend the raw offhand swap: a landed-but-unsynced
							// swap would be reversed and the following DROP_ALL would act
							// on the displaced stack. Fail with the book still in hand.
							return fail(player, "trademaster.message.curse_stage_failed");
						}
						if (!this.dropStageOffhand && this.dropStageSource >= 0
								&& isCursed(player.getInventory().getItem(this.dropStageSource))) {
							if (player.containerMenu != player.inventoryMenu) {
								// a container opened during the wait: the SWAP click would
								// carry that menu's id and land in the wrong slots. Close
								// it and resend on the next tick (the one-shot flag stays
								// unspent, so the retry is not lost)
								Interactions.closeMenuSafely(player);
								return StepResult.RUNNING;
							}
							this.dropStageResent = true;
							this.waitTicks = 0;
							mc.gameMode.handleContainerInput(player.containerMenu.containerId,
									inventoryMenuSlot(this.dropStageSource), this.dropSlot, ContainerInput.SWAP, player);
							return StepResult.RUNNING;
						}
					}
					return fail(player, "trademaster.message.curse_stage_failed");
				}
			}
			case DROP_AIM -> {
				TradeMasterConfig config = TradeMasterConfig.INSTANCE;
				Float dropYaw = this.dropYaw();
				Float dropPitch = this.dropPitch();
				if (dropYaw == null || dropPitch == null) {
					// the direction vanished mid-run: dropping blind is never allowed
					return fail(player, "trademaster.message.curse_drop_failed");
				}
				// aim by looking at a far point along the configured direction:
				// LookStep covers both legit modes, the explicit set covers the rest
				Vec3 target = player.getEyePosition().add(
						Vec3.directionFromRotation(dropPitch, dropYaw).scale(100.0));
				if (!this.look.tick(player, target)) {
					return StepResult.RUNNING;
				}
				if (!config.legitMode) {
					player.setYRot(dropYaw);
					player.setXRot(dropPitch);
				}
				// give the rotation a few ticks to reach the server before the drop
				// packet, or the book flies in the old direction
				if (++this.waitTicks >= 3) {
					this.waitTicks = 0;
					this.dropSent = false;
					this.state = State.DROP_WAIT;
				}
			}
			case DROP_WAIT -> {
				if (player.getInventory().getItem(this.dropSlot).isEmpty()) {
					// server sync confirms the drop — never move on before this
					this.dropStagedBook = ItemStack.EMPTY;
					this.dropResent = false;
					if (this.dropStageRaw && this.dropStageSource >= 0
							&& !this.dropStageDisplaced.isEmpty()) {
						// the destination was OCCUPIED: the player's item is now in the
						// curse book's old inventory slot. Put it back into the (now
						// empty) hotbar slot with a raw swap.
						this.dropUnstageTicks = 0;
						this.state = State.DROP_UNSTAGE;
						return StepResult.RUNNING;
					}
					this.dropSlot = -1;
					clearDropStage();
					return toGrindstone(player);
				}
				if (!this.dropSent) {
					// the packet names no slot: the server drops the SELECTED one. A 1-9/
					// wheel change during the aim would otherwise drop a foreign stack,
					// and the resend after a timeout would do it again.
					if (player.getInventory().getSelectedSlot() != this.dropSlot
							|| !ItemStack.isSameItemSameComponents(
									player.getInventory().getItem(this.dropSlot), this.dropStagedBook)
							|| player.getInventory().getItem(this.dropSlot).getCount()
									!= this.dropStagedBook.getCount()) {
						if (player.getInventory().getSelectedSlot() != this.dropSlot
								&& ItemStack.isSameItemSameComponents(
										player.getInventory().getItem(this.dropSlot), this.dropStagedBook)
								&& player.getInventory().getItem(this.dropSlot).getCount()
										== this.dropStagedBook.getCount()) {
							// only the selection moved: re-select the staged slot and send
							// on the next tick (SET_CARRIED_ITEM precedes the action packet)
							Interactions.selectHotbarSlot(player, this.dropSlot);
							return StepResult.RUNNING;
						}
						// the staged book is gone or its slot now holds something else:
						// dropping blind is never allowed
						return fail(player, "trademaster.message.curse_drop_failed");
					}
					player.connection.send(new ServerboundPlayerActionPacket(
							ServerboundPlayerActionPacket.Action.DROP_ALL_ITEMS,
							BlockPos.ZERO, Direction.DOWN));
					this.dropSent = true;
					this.waitTicks = 0;
				} else if (++this.waitTicks > 60) {
					if (!this.dropResent) {
						// one retry: re-aim first (the player may have turned during the
						// wait) and let DROP_WAIT re-verify the selected slot/stack
						this.dropResent = true;
						this.dropSent = false;
						this.waitTicks = 0;
						this.look.reset();
						this.state = State.DROP_AIM;
						return StepResult.RUNNING;
					} else {
						return fail(player, "trademaster.message.curse_drop_failed");
					}
				}
			}
			case DROP_UNSTAGE -> {
				if (player.containerMenu != player.inventoryMenu) {
					clearDropStage();
					return toGrindstone(player);
				}
				ItemStack sourceNow = player.containerMenu.slots
						.get(inventoryMenuSlot(this.dropStageSource)).getItem();
				ItemStack destNow = player.getInventory().getItem(this.dropSlot);
				if (sourceNow.isEmpty()
						|| !ItemStack.isSameItemSameComponents(sourceNow, this.dropStageDisplaced)
						|| sourceNow.getCount() != this.dropStageDisplaced.getCount()
						|| !destNow.isEmpty()) {
					clearDropStage();
					return toGrindstone(player);
				}
				Int2ObjectMap<HashedStack> changed = new Int2ObjectOpenHashMap<>();
				player.connection.send(new ServerboundContainerClickPacket(
						player.containerMenu.containerId, player.containerMenu.getStateId(),
						(short) inventoryMenuSlot(this.dropStageSource), (byte) this.dropSlot,
						ContainerInput.SWAP, changed, HashedStack.EMPTY));
				this.dropUnstageTicks = 0;
				this.state = State.DROP_UNSTAGE_WAIT;
			}
			case DROP_UNSTAGE_WAIT -> {
				if (++this.dropUnstageTicks > 60
						|| player.containerMenu != player.inventoryMenu) {
					clearDropStage();
					return toGrindstone(player);
				}
				ItemStack destNow = player.getInventory().getItem(this.dropSlot);
				ItemStack sourceNow = player.containerMenu.slots
						.get(inventoryMenuSlot(this.dropStageSource)).getItem();
				if (sourceNow.isEmpty()
						&& !destNow.isEmpty()
						&& ItemStack.isSameItemSameComponents(destNow, this.dropStageDisplaced)
						&& destNow.getCount() == this.dropStageDisplaced.getCount()) {
					clearDropStage();
					return toGrindstone(player);
				}
			}
			default -> {
				// a state without a case would otherwise fall through to the trailing
				// RUNNING return and spin forever without doing anything
				return fail(player, "trademaster.message.grind_state_invalid");
			}
		}
		return StepResult.RUNNING;
	}

	/** Best-effort reverse of an occupied-destination staging before a failure/stop:
	 * only exact states this staging can explain are touched — the post-drop state
	 * (source holds the occupant, destination empty), or a pre-drop staged state while
	 * no DROP packet has been sent yet (destination holds the staged book, source holds
	 * the displaced occupant). A swap while a drop is in flight could make the server
	 * drop the player's own item. */
	private void tryUnstageOnExit(net.minecraft.client.player.LocalPlayer player) {
		// only a reverse swap already SENT (WAIT state) must not be sent twice; in
		// DROP_UNSTAGE the click has not gone out yet, so an abort must still send it
		if (this.state == State.DROP_UNSTAGE_WAIT) return;
		if (!this.dropStageRaw || this.dropStageSource < 0 || this.dropStageDisplaced.isEmpty()) return;
		if (player.containerMenu != player.inventoryMenu) return;
		ItemStack sourceNow = player.containerMenu.slots
				.get(inventoryMenuSlot(this.dropStageSource)).getItem();
		ItemStack destNow = player.getInventory().getItem(this.dropSlot);
		boolean postDrop = destNow.isEmpty()
				&& ItemStack.isSameItemSameComponents(sourceNow, this.dropStageDisplaced)
				&& sourceNow.getCount() == this.dropStageDisplaced.getCount();
		boolean staged = !this.dropSent
				&& !destNow.isEmpty()
				&& ItemStack.isSameItemSameComponents(destNow, this.dropStagedBook)
				&& destNow.getCount() == this.dropStagedBook.getCount()
				&& ItemStack.isSameItemSameComponents(sourceNow, this.dropStageDisplaced)
				&& sourceNow.getCount() == this.dropStageDisplaced.getCount();
		if (!postDrop && !staged) return;
		Int2ObjectMap<HashedStack> changed = new Int2ObjectOpenHashMap<>();
		player.connection.send(new ServerboundContainerClickPacket(
				player.containerMenu.containerId, player.containerMenu.getStateId(),
				(short) inventoryMenuSlot(this.dropStageSource), (byte) this.dropSlot,
				ContainerInput.SWAP, changed, HashedStack.EMPTY));
		clearDropStage();
	}

	/** Forgets the drop staging (the stack itself is where the server put it). */
	private void clearDropStage() {
		this.dropSlot = -1;
		this.dropStagedBook = ItemStack.EMPTY;
		this.dropStageSource = -1;
		this.dropStageDisplaced = ItemStack.EMPTY;
		this.dropStageRaw = false;
		this.dropUnstageTicks = 0;
	}

	@Override
	public void abortCleanly() {
		Minecraft mc = Minecraft.getInstance();
		var player = mc.player;
		if (player == null) return;
		// best effort: return the occupant of an occupied drop destination while the
		// inventory menu is still open, before closing it
		tryUnstageOnExit(player);
		// the helper closes only when the server can return the cursor stack; with a
		// full inventory the menu is left for the player instead of dropping the item
		Interactions.closeMenuSafely(player);
		if (!undoOffhandStage(player)) deferStagedUndo(player);
		restoreHotbarSelection(player);
	}

	/** Returns the item an offhand staging swap displaced into the offhand. Runs only
	 * when the exact post-swap state is still observed: no book in the offhand AND the
	 * staged slot empty (the book was ground or dropped). Any other state means the
	 * world moved on — leave it alone. */
	/** The raw swap lands in the staged HOTBAR slot, which is part of the open
	 * grindstone menu and therefore server-synced; the client offhand slot stays
	 * stale until the menu closes. */
	private boolean offhandSwapLanded(net.minecraft.client.player.LocalPlayer player) {
		int slot = this.stagedHotbarSlot;
		if (slot < 0 || this.stagedBook.isEmpty()) return false;
		ItemStack now = player.getInventory().getItem(slot);
		return ItemStack.isSameItemSameComponents(now, this.stagedBook) && now.getCount() == this.stagedBook.getCount();
	}

	private boolean undoOffhandStage(net.minecraft.client.player.LocalPlayer player) {
		int slot = this.stagedHotbarSlot;
		ItemStack displaced = this.stagedDisplaced;
		ItemStack book = this.stagedBook;
		if (slot < 0) {
			this.stagedHotbarSlot = -1;
			this.stagedDisplaced = ItemStack.EMPTY;
			this.stagedBook = ItemStack.EMPTY;
			this.offhandStageLanded = false;
			return true;
		}
		ItemStack inSlot = player.getInventory().getItem(slot);
		boolean stagedBookLanded = !book.isEmpty()
				&& ItemStack.isSameItemSameComponents(inSlot, book)
				&& inSlot.getCount() <= book.getCount();
		boolean plainResult = inSlot.is(Items.BOOK);
		if (!inSlot.isEmpty() && !plainResult && !stagedBookLanded) return false;
		ItemStack off = player.getOffhandItem();
		if (displaced.isEmpty()) {
			if (!off.isEmpty()) return false;
			if (!stagedBookLanded) {
				// empty slot or the ground plain book: nothing to move back to offhand
				this.stagedHotbarSlot = -1;
				this.stagedDisplaced = ItemStack.EMPTY;
				this.stagedBook = ItemStack.EMPTY;
				this.offhandStageLanded = false;
				return true;
			}
		} else if (!ItemStack.isSameItemSameComponents(off, displaced)
				|| off.getCount() != displaced.getCount()) {
			return false;
		}
		if (plainResult && !displaced.isEmpty() && !OffhandStageUndo.relocatePlainResult(player, slot)) {
			return false; // let deferStagedUndo wait for a free slot instead of moving the result to offhand
		}
		this.stagedHotbarSlot = -1;
		this.stagedDisplaced = ItemStack.EMPTY;
		this.stagedBook = ItemStack.EMPTY;
		this.offhandStageLanded = false;
		if (player.getInventory().getSelectedSlot() != slot) {
			Interactions.selectHotbarSlot(player, slot);
		}
		player.connection.send(new ServerboundPlayerActionPacket(
				ServerboundPlayerActionPacket.Action.SWAP_ITEM_WITH_OFFHAND,
				BlockPos.ZERO, Direction.DOWN));
		return true;
	}

	private void deferStagedUndo(net.minecraft.client.player.LocalPlayer player) {
		if (this.stagedHotbarSlot < 0 || this.stagedBook.isEmpty()) return;
		OffhandStageUndo.defer(player, this.stagedHotbarSlot, this.stagedBook, this.stagedDisplaced, true);
		this.stagedHotbarSlot = -1;
		this.stagedDisplaced = ItemStack.EMPTY;
		this.stagedBook = ItemStack.EMPTY;
		this.offhandStageLanded = false;
	}

	private StepResult beginChestStash(net.minecraft.client.player.LocalPlayer player) {
		if (player.containerMenu != player.inventoryMenu) Interactions.closeMenuSafely(player);
		this.chestIndex = 0;
		this.stashSlot = -1;
		this.state = State.CHEST_SEEK;
		this.look.reset();
		this.delay = TradeMasterConfig.INSTANCE.interactDelay;
		return StepResult.RUNNING;
	}

	private StepResult beginDrop(net.minecraft.client.player.LocalPlayer player) {
		if (player.containerMenu != player.inventoryMenu) Interactions.closeMenuSafely(player);
		this.dropSlot = -1;
		this.dropSent = false;
		this.dropResent = false;
		this.dropStageResent = false;
		this.dropStageOffhand = false;
		this.dropStageSource = -1;
		this.state = State.DROP_STAGE;
		this.look.reset();
		return StepResult.RUNNING;
	}

	/** Back to the grindstone after a chest/drop detour. */
	private StepResult toGrindstone(net.minecraft.client.player.LocalPlayer player) {
		if (player.containerMenu != player.inventoryMenu) Interactions.closeMenuSafely(player);
		// the next SEEK opens (and binds) the grindstone again
		this.openedContainerId = -1;
		this.openSent = false;
		this.state = State.SEEK;
		this.look.reset();
		this.openRetries = 0;
		this.delay = TradeMasterConfig.INSTANCE.interactDelay;
		return StepResult.RUNNING;
	}

	/** Splits exactly one enchanted book from a stacked source slot into the input:
	 * right-click pickup half, right-click place one in the empty input, then return
	 * the carried remainder to the source slot. Each click is spaced out to let the
	 * container state id survive a server round trip (same pattern as the namer). */
	private StepResult tickSplitPlace(Minecraft mc, net.minecraft.client.player.LocalPlayer player) {
		if (!(player.containerMenu instanceof GrindstoneMenu menu)) {
			return toGrindstone(player);
		}
		this.splitTick++;
		if (this.splitTick == 1) {
			pick(mc, player, this.placeSlot, 1);
		} else if (this.splitTick == 4) {
			if (menu.getCarried().is(Items.ENCHANTED_BOOK)
					&& menu.slots.get(0).getItem().isEmpty()
					&& menu.slots.get(1).getItem().isEmpty()) {
				pick(mc, player, 0, 1);
			}
		} else if (this.splitTick == 7) {
			ItemStack carried = menu.getCarried();
			if (!carried.isEmpty()) {
				if (!ItemStack.isSameItemSameComponents(carried, this.splitBook)) {
					return fail(player, "trademaster.message.grind_place_failed");
				}
				pick(mc, player, this.placeSlot, 0);
			}
		} else if (this.splitTick >= 12) {
			if (splitPlaced(menu)) {
				this.splitPlace = false;
				this.waitTicks = 0;
				this.state = State.RESULT;
				return StepResult.RUNNING;
			}
			if (splitStateClean(menu) && this.splitAttempts < 2) {
				this.splitAttempts++;
				this.splitTick = -2; // give the correction a couple of ticks before retrying
				return StepResult.RUNNING;
			}
			return fail(player, "trademaster.message.grind_place_failed");
		}
		return StepResult.RUNNING;
	}

	/** One split book sits in the input and the source lost exactly one book. */
	private boolean splitPlaced(GrindstoneMenu menu) {
		ItemStack in0 = menu.slots.get(0).getItem();
		ItemStack in1 = menu.slots.get(1).getItem();
		if (!in0.is(Items.ENCHANTED_BOOK) || in0.getCount() != 1 || !in1.isEmpty()) return false;
		if (!menu.getCarried().isEmpty()) return false;
		int remaining = this.splitOriginalCount - 1;
		ItemStack source = menu.slots.get(this.placeSlot).getItem();
		if (remaining <= 0) return source.isEmpty();
		return source.getCount() == remaining && ItemStack.isSameItemSameComponents(source, this.splitBook);
	}

	/** The split had no visible effect: a clean retry cannot duplicate or lose a book. */
	private boolean splitStateClean(GrindstoneMenu menu) {
		if (!menu.getCarried().isEmpty()) return false;
		if (!menu.slots.get(0).getItem().isEmpty() || !menu.slots.get(1).getItem().isEmpty()) return false;
		ItemStack source = menu.slots.get(this.placeSlot).getItem();
		return source.getCount() == this.splitOriginalCount && ItemStack.isSameItemSameComponents(source, this.splitBook);
	}

	private static void pick(Minecraft mc, net.minecraft.client.player.LocalPlayer player, int slot, int button) {
		mc.gameMode.handleContainerInput(player.containerMenu.containerId, slot, button,
				ContainerInput.PICKUP, player);
	}

	private StepResult fail(net.minecraft.client.player.LocalPlayer player, String key) {
		// best effort: return the occupant of an occupied drop destination while the
		// inventory menu is still open
		tryUnstageOnExit(player);
		if (player.containerMenu != player.inventoryMenu) Interactions.closeMenuSafely(player);
		// best effort: if the staging swap's sync has arrived, put the displaced item
		// back before the run stops; a swap still in flight is finished by the deferred
		// undo once the server answers
		if (!undoOffhandStage(player)) deferStagedUndo(player);
		restoreHotbarSelection(player);
		return StepResult.failed(Component.translatable(key));
	}


	/** Whether the open menu is the grindstone THIS recycler opened; a replaced or
	 * player-opened GrindstoneMenu has a different containerId and is never driven. */
	private boolean ownsGrindstone(net.minecraft.client.player.LocalPlayer player) {
		return this.openedContainerId >= 0
				&& player.containerMenu instanceof GrindstoneMenu
				&& player.containerMenu.containerId == this.openedContainerId;
	}

	private void restoreHotbarSelection(net.minecraft.client.player.LocalPlayer player) {
		if (this.originalSlot >= 0 && player.getInventory().getSelectedSlot() != this.originalSlot) {
			Interactions.selectHotbarSlot(player, this.originalSlot);
		}
		this.originalSlot = -1;
	}

	private static boolean grindstoneHasItems(net.minecraft.client.player.LocalPlayer player) {
		for (int i = 0; i < 3; i++) {
			if (!player.containerMenu.slots.get(i).getItem().isEmpty()) return true;
		}
		return false;
	}

	/** First enchanted book in the open menu's player slots; cursed=true filters
	 * for curse books, cursed=false for grindable ones. */
	private @Nullable Slot findBookSlot(net.minecraft.client.player.LocalPlayer player, boolean cursed) {
		for (Slot slot : player.containerMenu.slots) {
			if (slot.container == player.getInventory()
					&& slot.getItem().is(Items.ENCHANTED_BOOK)
					&& isCursed(slot.getItem()) == cursed) {
				return slot;
			}
		}
		return null;
	}

	/** First cursed and first grindable book in ONE pass over the open menu's player
	 * slots. SCAN needs both answers and used to walk every slot (re-reading every
	 * book's enchantments) twice per cycle. */
	private record BookSlots(@Nullable Slot cursed, @Nullable Slot grindable) {}

	/** Enchanted books the client can see, excluding the stale offhand copy left behind
	 * after an offhand stage: the grindstone menu has no offhand slot, so that client slot
	 * keeps showing the book we already swapped into the hotbar until the menu closes. */
	private int countVisibleEnchantedBooks(net.minecraft.client.player.LocalPlayer player) {
		int count = Preconditions.countItem(player, Items.ENCHANTED_BOOK);
		if (this.offhandStageLanded) {
			ItemStack off = player.getOffhandItem();
			if (off.is(Items.ENCHANTED_BOOK)
					&& ItemStack.isSameItemSameComponents(off, this.stagedBook)
					&& off.getCount() <= this.stagedBook.getCount()) {
				count -= off.getCount();
			}
		}
		return count;
	}

	private BookSlots scanBookSlots(net.minecraft.client.player.LocalPlayer player) {
		Slot cursed = null;
		Slot grindable = null;
		for (Slot slot : player.containerMenu.slots) {
			if (slot.container != player.getInventory()
					|| !slot.getItem().is(Items.ENCHANTED_BOOK)) {
				continue;
			}
			if (isCursed(slot.getItem())) {
				if (cursed == null) cursed = slot;
			} else if (grindable == null) {
				grindable = slot;
			}
			if (cursed != null && grindable != null) break;
		}
		return new BookSlots(cursed, grindable);
	}

	/** Curse check: vanilla curse tag or a user-configured mod curse id. */
	/** Whether an enchanted book carries a curse (the vanilla curse tag or a configured
	 * curse id): such a book can never be ground, so it is junk exactly like a good.
	 * Shared with the depositor's disposal rule; the instance path below keeps the
	 * per-tick registry cache for the recycle scan. */
	public static boolean isCurseBook(ItemStack stack) {
		Minecraft mc = Minecraft.getInstance();
		return isCurseBook(stack, mc.level == null ? null
				: mc.level.registryAccess().lookupOrThrow(Registries.ENCHANTMENT));
	}

	public static boolean isCurseBook(ItemStack stack, @Nullable Registry<Enchantment> registry) {
		if (!stack.is(Items.ENCHANTED_BOOK)) return false;
		ItemEnchantments enchantments = EnchantmentHelper.getEnchantmentsForCrafting(stack);
		if (enchantments.isEmpty()) return false;
		TradeMasterConfig config = TradeMasterConfig.INSTANCE;
		for (Holder<Enchantment> holder : enchantments.keySet()) {
			if (holder.is(EnchantmentTags.CURSE)) return true;
			if (registry != null && !config.customCurseEnchantments.isEmpty()) {
				Identifier id = registry.getKey(holder.value());
				if (id != null && config.customCurseEnchantments.contains(id.toString())) return true;
			}
		}
		return false;
	}

	private boolean isCursed(ItemStack stack) {
		// resolved once per tick in tick(); null only before the first tick
		return isCurseBook(stack, this.curseRegistry);
	}

	/** Inventory slot (0-35) to inventoryMenu slot index: storage maps 1:1
	 * (9-35), the hotbar sits at 36-44 (matches LecternRestock's offhand=45). */
	private static int inventoryMenuSlot(int invSlot) {
		return invSlot < 9 ? 36 + invSlot : invSlot;
	}

	private static int findNonBookHotbarSlot(net.minecraft.client.player.LocalPlayer player) {
		for (int i = 0; i < 9; i++) {
			if (!player.getInventory().getItem(i).is(Items.ENCHANTED_BOOK)) return i;
		}
		return -1;
	}

	private static int findEmptyHotbarSlot(net.minecraft.client.player.LocalPlayer player) {
		for (int i = 0; i < 9; i++) {
			if (player.getInventory().getItem(i).isEmpty()) return i;
		}
		return -1;
	}
}
