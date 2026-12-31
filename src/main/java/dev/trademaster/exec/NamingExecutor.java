package dev.trademaster.exec;

import dev.trademaster.compat.McPlayer;
import dev.trademaster.anticheat.LookStep;
import dev.trademaster.anticheat.SmoothRotation;
import dev.trademaster.config.GoodSpec;
import dev.trademaster.config.TradeMasterConfig;
import dev.trademaster.core.Interactions;
import dev.trademaster.core.RunSession;
import dev.trademaster.matching.TradeMatcher;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.Holder;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundRenameItemPacket;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.StringUtil;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.inventory.AnvilMenu;
import dev.trademaster.compat.McClicks;
import dev.trademaster.compat.McItem;
import dev.trademaster.compat.McRegistry;
import dev.trademaster.compat.McText;
import dev.trademaster.compat.McBuiltIn;
import dev.trademaster.compat.McInteract;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.level.block.AnvilBlock;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Names the matched villager with an anvil + name tag, then applies it.
 * Chain (ported conceptually from LPCTools, LGPLv3): open anvil -> insert
 * name tag -> rename -> take result -> equip -> interact with villager.
 * Any failure (no anvil, no XP, full inventory...) degrades gracefully:
 * the controller skips naming and sends the villager away. Every failure
 * records a machine-readable reason via {@link #failReason()} so the chat
 * message says which stage broke.
 */
public class NamingExecutor {

	public enum Result { RUNNING, DONE, FAILED }

	private enum Stage { FIND_ANVIL, OPEN_ANVIL, INSERT_TAG, RENAME, TAKE, CLOSE, EQUIP, APPLY, VERIFY, RESTORE }

	private final RunSession session;
	/** Composed name tag text, or null when it exceeds the anvil limit / is unsafe:
	 * the first tick then fails fast with the recorded failReason. */
	private final @Nullable String name;
	/** One record per matched enchantment in the composed name (display name
	 * resolved at construction time, no roman level); recorded into nameHistory so
	 * deductNamedVillagers can resolve them even after language/custom-name changes. */
	public record NameRecord(String displayName, ResourceLocation id) {}
	private final List<NameRecord> nameRecords;
	private Stage stage = Stage.FIND_ANVIL;
	private int stageTicks = 0;
	private @Nullable BlockPos anvilPos = null;
	/** containerId of the anvil menu THIS executor opened; a menu that was already
	 * open before our interact (the player's own anvil) is never driven. */
	private int openedContainerId = -1;
	/** The use packet for the current open attempt has been sent, so the next
	 * AnvilMenu answers it. */
	private boolean openSent = false;
	private int tagInvSlot = -1;
	private int resultInvSlot = -1;
	/** Inventory slot swapped against the selected hotbar slot during EQUIP, if any. */
	private int equipSwapSlot = -1;
	/** Hotbar slot the EQUIP swap moved the tag INTO. The RESTORE swap must use the
	 * same button even if the player changes the selection meanwhile. */
	private int equipDestSlot = -1;
	/** The stack the EQUIP swap moved OUT of {@code equipDestSlot} (copy), so the
	 * RESTORE can prove the swap-back actually landed. */
	private ItemStack equipDisplaced = ItemStack.EMPTY;
	/** One retry spent on the RESTORE swap-back. */
	private int restoreAttempts = 0;
	/** Hotbar slot selected before EQUIP switched to a hotbar name tag; restored afterwards. */
	private int equipOriginalSlot = -1;
	/** Whether the RESTORE swap-back click has been sent. */
	private boolean restoreSwapped = false;
	/** Failure reason held while RESTORE runs before reporting FAILED. */
	private @Nullable String pendingFail = null;
	/** True once the APPLY interact has been SENT. The villager may carry the name
	 * even when a later stage fails (e.g. verify-timeout), so the controller records
	 * the nameHistory entry on failure only when this is set. */
	private boolean tagSent = false;
	/** Legit-rotation handshake for the anvil and the villager: in legit+slow mode
	 * this waits for the smooth turn to land before the interact goes out. The old
	 * call here was {@link SmoothRotation#snapLookAt}, which is the INSTANT variant
	 * (documented for non-legit mode) — the interact then raced the turn. */
	private final LookStep look = new LookStep();
	/** The naming interact has been sent (tickApply runs its own stage counter). */
	private boolean applied = false;
	private int applyTicks = 0;
	/** slow-mode pacing for the two world contacts (anvil open, naming interact). */
	private int slowInteractDelay = 0;
	private int insertAttempts = 0;
	private String failReason = "unknown";

	public NamingExecutor(RunSession session, TradeMatcher.MatchedTrade trade) {
		this.session = session;
		TradeMasterConfig config = TradeMasterConfig.INSTANCE;
		List<NameRecord> records = new ArrayList<>();
		StringBuilder composed = new StringBuilder();
		// one segment per qualifying book: its matched enchantments joined by "+",
		// then a space and the book's price; books separated by spaces, listed in
		// trade-list order (the match sorts by price, the name follows the menu)
		List<TradeMatcher.MatchedBook> namedBooks = new ArrayList<>(trade.books());
		namedBooks.sort(Comparator.comparingInt(TradeMatcher.MatchedBook::offerIndex));
		for (TradeMatcher.MatchedBook book : namedBooks) {
			// an unconfigured emergency book has no qualifying part to name: emitting
			// only its price would produce a detached token that corrupts the parser
			if (book.parts().isEmpty()) continue;
			if (!composed.isEmpty()) composed.append(' ');
			boolean firstPart = true;
			for (TradeMatcher.MatchPart part : book.parts()) {
				// a custom good's part is an ITEM, not an enchantment: its name is the
				// item's own (sanitized like every other name) and it has no level
				String displayName = part.level() <= 0
						? EnchantmentNamer.sanitizeAlias(itemDisplayName(part.id()))
						: EnchantmentNamer.displayName(part.id(),
								"enchantment." + part.id().getNamespace() + "." + part.id().getPath());
				if (records.stream().noneMatch(r -> r.id().equals(part.id()))) {
					records.add(new NameRecord(displayName, part.id()));
				}
				if (!firstPart) composed.append('+');
				composed.append(displayName);
				if (part.level() > 0) {
					composed.append(' ').append(EnchantmentNamer.nameLevel(part.level()));
				}
				firstPart = false;
			}
			composed.append(' ').append(config.forceNamePriceOne ? 1 : book.price());
		}
		this.nameRecords = List.copyOf(records);
		// the anvil caps names at 50 chars: a long multi-book combo cannot be named,
		// skip naming instead of wedging on a result slot that never fills
		if (composed.length() > 50) {
			this.name = null;
			this.failReason = "name-too-long";
		} else if (!isAnvilSafeName(composed.toString())) {
			// not merely too long: filterText stripped it (format codes) or it is empty
			this.name = null;
			this.failReason = "invalid-name";
		} else {
			this.name = composed.toString();
		}
	}

	/** The matched enchantments named onto the tag (see field javadoc). */
	public List<NameRecord> nameRecords() {
		return this.nameRecords;
	}

	public Result tick() {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		if (player == null || mc.level == null || mc.gameMode == null) return failed("player-null");
		// null only when construction rejected the name (anvil length cap): fail fast
		// instead of waiting 40 ticks on a never-filling result slot
		if (this.name == null) return failed(this.failReason);
		// the anvil rejects (or silently strips) names the server does not accept
		// verbatim: fail fast instead of waiting 40 ticks on a never-filling result
		// slot and reporting a misleading "rename-cost"
		if (!isAnvilSafeName(this.name)) return failed("invalid-name");
		this.stageTicks++;
		// RESTORE is exempt from the generic stage cap: it runs AFTER a failure and its
		// only job is the already-sent swap-back, so cutting it at 200 ticks would strand
		// the displaced item. It bounds itself (see tickRestore).
		if (TradeMasterConfig.INSTANCE.phaseTimeoutsEnabled && this.stageTicks > 200
				&& this.stage != Stage.RESTORE) {
			return failed("timeout:" + this.stage.name());
		}

		return switch (this.stage) {
			case FIND_ANVIL -> tickFindAnvil(mc, player);
			case OPEN_ANVIL -> tickOpenAnvil(mc, player);
			case INSERT_TAG -> tickInsertTag(mc, player);
			case RENAME -> tickRename(mc, player);
			case TAKE -> tickTake(mc, player);
			case CLOSE -> tickClose(mc, player);
			case EQUIP -> tickEquip(mc, player);
			case APPLY -> tickApply(mc, player);
			case VERIFY -> tickVerify(player);
			case RESTORE -> tickRestore(mc, player);
		};
	}

	private Result failed(String reason) {
		// once the EQUIP swap packet is out, a moved item (e.g. the axe) sits in
		// the tag's old slot: cover EQUIP too, because equip-hand fails right after
		// that packet on a slow sync — swap it back before reporting failure
		if ((this.equipSwapSlot >= 0 || this.equipOriginalSlot >= 0)
				&& (this.stage == Stage.EQUIP || this.stage == Stage.APPLY || this.stage == Stage.VERIFY)
				&& this.pendingFail == null) {
			this.failReason = reason;
			this.pendingFail = reason;
			next(Stage.RESTORE);
			return Result.RUNNING;
		}
		// while unwinding, report the failure we are unwinding FOR: a RESTORE timeout of its
		// own must not replace the real reason (e.g. "verify-timeout") in the chat message
		if (this.pendingFail != null) {
			this.failReason = this.pendingFail;
			return Result.FAILED;
		}
		this.failReason = reason;
		return Result.FAILED;
	}

	/** A custom good's display name: the item's own hover name. */
	private static String itemDisplayName(ResourceLocation id) {
		GoodSpec good = TradeMasterConfig.INSTANCE.goodFor(id);
		if (good != null) return good.displayName();
		Item item = McRegistry.value(McBuiltIn.items(), id);
		if (item == null) item = Items.AIR;
		return new ItemStack(item).getHoverName().getString();
	}

	/** Machine-readable reason for the last FAILED result (e.g. "tag-insert"). */
	public String failReason() {
		return this.failReason;
	}

	/** Player-facing text for a {@link #failReason()} code: the raw codes are internal
	 * and used to be shown verbatim in chat ("failed: tag-insert"). */
	public static net.minecraft.network.chat.Component describeFailure(String reason) {
		String key;
		if (reason == null) key = "other";
		else if (reason.startsWith("timeout:")) key = "timeout";
		else key = switch (reason) {
			case "anvil-missing", "anvil-open" -> "anvil";
			case "cursor-full" -> "cursor";
			case "tag-none", "tag-insert", "tag-menu" -> "tag";
			case "rename-menu", "rename-cost", "invalid-name", "name-too-long", "xp-cost" -> "rename";
			case "take-menu", "take-tag", "close-tag" -> "take";
			case "equip-menu", "equip-hand" -> "equip";
			case "apply-hand", "apply-villager", "verify-timeout" -> "apply";
			default -> "other";
		};
		return McText.translatable("trademaster.naming_fail." + key);
	}

	/** True while the swap-back runs; the phase timeout must not discard it mid-flight. */
	public boolean isRestoring() {
		return this.stage == Stage.RESTORE;
	}

	/** Whether the naming interact was already sent: a failure after this point may
	 * still have named the villager, so the deduction ledger must record it. */
	public boolean hasSentTag() {
		return this.tagSent;
	}

	/**
	 * Stop-time cleanup: the EQUIP swap already moved an item out of the selected
	 * hotbar slot but RESTORE never got to send the swap-back — fire it now so
	 * the displaced item (e.g. the axe) is not stranded.
	 */
	public void abortCleanly() {
		// naming is the only SmoothRotation producer; a stop-time discard must not
		// leak the stale "rotated" flag into the next phase's LookStep
		SmoothRotation.reset();
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		if (player == null) return;
		if (this.equipOriginalSlot >= 0) {
			Interactions.selectHotbarSlot(player, this.equipOriginalSlot);
			this.equipOriginalSlot = -1;
		}
		if (mc.gameMode == null || this.equipSwapSlot < 0 || this.restoreSwapped) {
			// nothing to swap back, but the anvil may still be open from a failed
			// rename: leaving it open swallows input and wedges every later phase.
			// The helper only closes when the cursor stack can be returned.
			Interactions.closeMenuSafely(player);
			return;
		}
		// the swap needs the inventory menu; the helper closes it only when the
		// cursor stack can be returned (otherwise leave it to the player)
		if (!Interactions.closeMenuSafely(player)) return;
		if (!exactStack(player.getInventory().getItem(this.equipSwapSlot), this.equipDisplaced)) {
			// EQUIP never landed: source still holds the tag, dest still holds the
			// original item; swapping here would move the tag into the hotbar
			this.equipSwapSlot = -1;
			this.equipDestSlot = -1;
			this.equipDisplaced = ItemStack.EMPTY;
			this.restoreAttempts = 0;
			return;
		}
		McClicks.click(mc.gameMode, 0, this.equipSwapSlot,
				this.equipDestSlot >= 0 ? this.equipDestSlot : McPlayer.selectedSlot(player),
				McClicks.Click.SWAP, player);
		// stop-time cleanup may race a second caller (disconnect): never re-send
		this.restoreSwapped = true;
		this.equipSwapSlot = -1;
		this.equipDestSlot = -1;
		this.equipDisplaced = ItemStack.EMPTY;
		this.restoreAttempts = 0;
	}

	private void next(Stage stage) {
		this.stage = stage;
		this.stageTicks = 0;
	}

	private Result tickFindAnvil(Minecraft mc, LocalPlayer player) {
		this.anvilPos = findAnvil(mc, player, player.blockPosition(), player.getEyePosition());
		if (this.anvilPos == null) return failed("anvil-missing");
		this.look.reset();
		next(Stage.OPEN_ANVIL);
		return Result.RUNNING;
	}

	private static @Nullable BlockPos findAnvil(Minecraft mc, LocalPlayer player, BlockPos center, Vec3 eye) {
		BlockPos best = null;
		double bestDistance = Double.MAX_VALUE;
		// ±5 vertically: an anvil up to ~3 blocks ABOVE the eye is still openable
		// (eye sits 1.62 into the player's block), the old ±3 missed those
		for (BlockPos pos : BlockPos.betweenClosed(center.offset(-5, -5, -5), center.offset(5, 5, 5))) {
			if (!(mc.level.getBlockState(pos).getBlock() instanceof AnvilBlock)) continue;
			Vec3 anvilCenter = Vec3.atCenterOf(pos);
			// the server validates the clicked BLOCK with its interaction range plus
			// the +1.0 use-item margin (eye→block AABB, not eye→center), so mirror
			// that exact predicate instead of requiring eye→center within 4.5
			boolean inReach = dev.trademaster.compat.McPlayer.withinBlockInteractionRange(player, pos, 1.0);
			if (!inReach) continue;
			double eyeDistance = eye.distanceToSqr(anvilCenter);
			if (eyeDistance < bestDistance) {
				bestDistance = eyeDistance;
				best = pos.immutable();
			}
		}
		return best;
	}

	private Result tickOpenAnvil(Minecraft mc, LocalPlayer player) {
		TradeMasterConfig config = TradeMasterConfig.INSTANCE;
		// a foreign NON-anvil menu holding a carried stack must not be auto-closed by
		// the server when our anvil opens: resolve it first, or refuse to open. A
		// foreign AnvilMenu is left to the branch below (the player's own anvil is
		// waited out, never adopted or closed by this guard).
		if (!this.openSent && player.containerMenu != player.inventoryMenu
				&& !(player.containerMenu instanceof AnvilMenu)
				&& !player.containerMenu.getCarried().isEmpty()) {
			if (!Interactions.resolveDirtyCursorBeforeMenuOpen(player)) return failed("cursor-full");
			return Result.RUNNING;
		}
		if (player.containerMenu instanceof AnvilMenu menu) {
			if (!this.openSent) {
				// an anvil already open BEFORE our use packet is not ours (the
				// player's own, or another mod's): never rename in it. Bound THIS case
				// so it reports "anvil-open" instead of the generic 200-tick cap.
				if (config.phaseTimeoutsEnabled && this.stageTicks > 40) return failed("anvil-open");
				return Result.RUNNING;
			}
			// OUR menu answering the use packet: adopt it whenever present. (A menu
			// arriving only after the 40-tick no-menu cap below has already failed
			// the stage; that cap is unchanged.)
			this.openedContainerId = menu.containerId;
			this.openSent = false;
			next(Stage.INSERT_TAG);
			return Result.RUNNING;
		}
		if (config.phaseTimeoutsEnabled && this.stageTicks > 40) return failed("anvil-open");
		// one open request is already in flight: a duplicate use packet makes the server
		// close the first AnvilMenu and allocate a new container id, breaking the bind
		if (this.openSent) return Result.RUNNING;
		// slow-mode pacing ticks on EVERY tick, deliberately before the 5-tick retry
		// gate below: inside that gate it only counted once per 5 ticks, so a large
		// interactDelay starved the retries and the stage died at its 40-tick cap
		if (config.slowMode && this.slowInteractDelay > 0) {
			this.slowInteractDelay--;
			return Result.RUNNING;
		}
		if (this.stageTicks % 5 != 1) return Result.RUNNING;

		BlockPos anvil = this.anvilPos;
		Vec3 aim = Vec3.atCenterOf(anvil);
		// legit+slow: rotate smoothly and only interact once the turn has landed.
		// In legit-only mode this snaps instantly; with legit off it does nothing
		if (!this.look.tick(player, aim)) return Result.RUNNING;
		// a retry send must not auto-close a foreign menu holding a carried stack
		if (player.containerMenu != player.inventoryMenu
				&& !player.containerMenu.getCarried().isEmpty()) {
			if (!Interactions.resolveDirtyCursorBeforeMenuOpen(player)) return failed("cursor-full");
			return Result.RUNNING;
		}
		// arm the slow pacing only when the send actually goes out
		if (config.slowMode) this.slowInteractDelay = config.interactDelay;
		BlockHitResult hit = new BlockHitResult(aim, Direction.UP, anvil, false);
		McInteract.useItemOn(mc.gameMode, player, InteractionHand.MAIN_HAND, hit);
		this.openSent = true;
		return Result.RUNNING;
	}

	private Result tickInsertTag(Minecraft mc, LocalPlayer player) {
		if (!(player.containerMenu instanceof AnvilMenu menu)
				|| menu.containerId != this.openedContainerId) return failed("tag-menu");
		if (this.tagInvSlot < 0) {
			this.tagInvSlot = findNameTag(player);
			if (this.tagInvSlot < 0) return failed("tag-none");
		}
		int menuSlot = containerSlot(3, this.tagInvSlot);
		// Insert exactly one tag (LPCTools-style): right-click picks up half the
		// stack, right-clicking slot 0 deposits a single item, leftovers go back.
		// Container clicks race with the server's state id, so space them three
		// ticks apart and verify generously; retry the whole sequence a few
		// times before giving up.
		if (this.stageTicks == 1) {
			McClicks.click(mc.gameMode, menu.containerId, menuSlot, 1, McClicks.Click.PICKUP, player);
			return Result.RUNNING;
		}
		if (this.stageTicks == 4) {
			McClicks.click(mc.gameMode, menu.containerId, 0, 1, McClicks.Click.PICKUP, player);
			return Result.RUNNING;
		}
		if (this.stageTicks == 7) {
			if (!menu.getCarried().isEmpty()) {
				McClicks.click(mc.gameMode, menu.containerId, menuSlot, 0, McClicks.Click.PICKUP, player);
			}
			return Result.RUNNING;
		}
		if (this.stageTicks < 12) return Result.RUNNING;
		ItemStack inSlot = menu.getSlot(0).getItem();
		if (inSlot.is(Items.NAME_TAG) && inSlot.getCount() == 1 && menu.getCarried().isEmpty()) {
			next(Stage.RENAME);
			return Result.RUNNING;
		}
		if (this.insertAttempts >= 3) return failed("tag-insert");
		this.insertAttempts++;
		this.tagInvSlot = -1;
		// a failed attempt can leave residue behind (state id race): carried tags
		// go back to their inventory slot, a polluted slot 0 gets quick-moved out —
		// otherwise the next attempt stacks onto the residue and the count==1
		// check below fails forever
		if (!menu.getCarried().isEmpty()) {
			McClicks.click(mc.gameMode, menu.containerId, menuSlot, 0, McClicks.Click.PICKUP, player);
		} else if (!menu.getSlot(0).getItem().isEmpty()) {
			McClicks.click(mc.gameMode, menu.containerId, 0, 0, McClicks.Click.QUICK_MOVE, player);
		}
		this.stageTicks = -2; // let the cleanup click settle before the retry starts
		return Result.RUNNING;
	}

	/** {@code mc} is unused (kept for call-site parity) — audited 2026-09-19. */
	private Result tickRename(Minecraft mc, LocalPlayer player) {
		if (!(player.containerMenu instanceof AnvilMenu menu)
				|| menu.containerId != this.openedContainerId) return failed("rename-menu");
		if (this.stageTicks == 1 || this.stageTicks == 20) {
			menu.setItemName(this.name);
			player.connection.send(new ServerboundRenameItemPacket(this.name));
			return Result.RUNNING;
		}
		// Result slot is filled by a server roundtrip; accept it early, but only
		// declare failure (no XP / rename rejected) after a generous wait with a
		// second rename packet sent.
		if (this.stageTicks >= 5 && !menu.getSlot(2).getItem().isEmpty()) {
			next(Stage.TAKE);
			return Result.RUNNING;
		}
		if (this.stageTicks < 40) return Result.RUNNING;
		return failed("rename-cost");
	}

	private Result tickTake(Minecraft mc, LocalPlayer player) {
		if (!(player.containerMenu instanceof AnvilMenu menu)
				|| menu.containerId != this.openedContainerId) return failed("take-menu");
		// the result slot fills even without enough XP, but mayPickup would reject
		// the take on both sides: report the real reason instead of a dead 20-tick
		// wait ending in a misleading "take-tag"
		if (!McPlayer.hasInfiniteMaterials(player) && player.experienceLevel < menu.getCost()) return failed("xp-cost");
		if (this.stageTicks == 1) {
			McClicks.click(mc.gameMode, menu.containerId, 2, 0, McClicks.Click.QUICK_MOVE, player);
			return Result.RUNNING;
		}
		if (this.stageTicks < 4) return Result.RUNNING;
		this.resultInvSlot = findNamedTag(player);
		if (this.resultInvSlot >= 0) {
			next(Stage.CLOSE);
			return Result.RUNNING;
		}
		// the slot sync can lag a few ticks behind the local click
		if (this.stageTicks < 20) return Result.RUNNING;
		return failed("take-tag");
	}

	/** {@code mc} is unused (kept for call-site parity) — audited 2026-09-19. */
	private Result tickClose(Minecraft mc, LocalPlayer player) {
		if (player.containerMenu != player.inventoryMenu) {
			// a close blocked by a cursor stack the inventory cannot take must say so
			// instead of dying as a generic "close-tag" (the tag is still in the menu).
			// The bound honours the phase-timeout switch like every other stage limit.
			boolean closed = Interactions.closeMenuSafely(player);
			if (!closed && TradeMasterConfig.INSTANCE.phaseTimeoutsEnabled && this.stageTicks > 40) {
				return failed("cursor-full");
			}
			return Result.RUNNING;
		}
		this.resultInvSlot = findNamedTag(player);
		if (this.resultInvSlot >= 0) {
			next(Stage.EQUIP);
			return Result.RUNNING;
		}
		if (this.stageTicks < 20) return Result.RUNNING;
		return failed("close-tag");
	}

	private Result tickEquip(Minecraft mc, LocalPlayer player) {
		if (player.containerMenu != player.inventoryMenu) return failed("equip-menu");
		if (this.resultInvSlot < 9) {
			// Already in the hotbar: just select it.
			if (McPlayer.selectedSlot(player) != this.resultInvSlot) {
				this.equipOriginalSlot = McPlayer.selectedSlot(player);
				Interactions.selectHotbarSlot(player, this.resultInvSlot);
			}
			this.equipSwapSlot = -1;
			this.equipDestSlot = -1;
			this.equipDisplaced = ItemStack.EMPTY;
			this.restoreAttempts = 0;
			this.look.reset();
			next(Stage.APPLY);
			return Result.RUNNING;
		}
		if (this.stageTicks == 1) {
			// SWAP the renamed tag straight into the selected hotbar slot so it
			// ends up in the main hand. Unlike the old PICKUP approach this works
			// with a full hotbar and never leaves the tag stuck on the cursor;
			// the previous item lands in the tag's old slot and is swapped back
			// after naming. Remember the destination: RESTORE must use the SAME
			// hotbar button even if the player changes the selection meanwhile.
			this.equipSwapSlot = this.resultInvSlot;
			this.equipDestSlot = McPlayer.selectedSlot(player);
			this.equipDisplaced = player.getInventory().getItem(this.equipDestSlot).copy();
			this.restoreAttempts = 0;
			McClicks.click(mc.gameMode, 0, this.resultInvSlot,
					this.equipDestSlot, McClicks.Click.SWAP, player);
			return Result.RUNNING;
		}
		if (this.stageTicks < 4) return Result.RUNNING;
		if (!player.getMainHandItem().is(Items.NAME_TAG)) return failed("equip-hand");
		this.look.reset();
		next(Stage.APPLY);
		return Result.RUNNING;
	}

	private Result tickApply(Minecraft mc, LocalPlayer player) {
		if (this.session.villager == null || !this.session.villager.isAlive()) return failed("apply-villager");
		// legit+slow: turn smoothly and wait for it to land first (snapLookAt is the
		// instant variant and must not be used here); needs the villager alive
		if (!this.look.tick(player, this.session.villager.getEyePosition())) return Result.RUNNING;
		if (!this.applied) {
			if (!player.getMainHandItem().is(Items.NAME_TAG)) return failed("apply-hand");
			if (TradeMasterConfig.INSTANCE.slowMode) {
				if (this.slowInteractDelay > 0) {
					this.slowInteractDelay--;
					return Result.RUNNING;
				}
				this.slowInteractDelay = TradeMasterConfig.INSTANCE.interactDelay;
			}
			// mark BEFORE the send: from here on the server may have named the
			// villager, and a later failure must still be recorded in nameHistory
			this.applied = true;
			this.applyTicks = 0;
			this.tagSent = true;
			Interactions.interactEntity(mc, player, this.session.villager);
			return Result.RUNNING;
		}
		// The interact consumes the tag server-side; once the inventory sync lands
		// the main hand is no longer a name tag. That is success, not failure —
		// VERIFY confirms via the villager's custom name. The counter is relative to
		// the SEND, not the stage: the smooth turn above can take several ticks first
		if (!player.getMainHandItem().is(Items.NAME_TAG) || ++this.applyTicks >= 5) {
			next(Stage.VERIFY);
		}
		return Result.RUNNING;
	}

	private Result tickVerify(LocalPlayer player) {
		// strict on purpose: only the matching custom name proves the interact
		// landed. A name tag missing from the main hand has other explanations
		// (slot switch, desync) and must not count as success.
		if (this.session.villager != null && this.session.villager.getCustomName() != null
				&& this.name.equals(this.session.villager.getCustomName().getString())) {
			next(Stage.RESTORE);
			return Result.RUNNING;
		}
		// honours the phase-timeout switch like every other stage limit: with the
		// switch OFF the user asked for exactly this — a rejected interact waits here
		// indefinitely instead of being cut short
		if (TradeMasterConfig.INSTANCE.phaseTimeoutsEnabled && this.stageTicks > 40) {
			return failed("verify-timeout");
		}
		return Result.RUNNING;
	}

	private Result tickRestore(Minecraft mc, LocalPlayer player) {
		if (this.equipSwapSlot < 0) {
			this.equipDestSlot = -1;
			if (this.equipOriginalSlot >= 0) {
				Interactions.selectHotbarSlot(player, this.equipOriginalSlot);
				this.equipOriginalSlot = -1;
			}
			return this.pendingFail != null ? Result.FAILED : Result.DONE;
		}
		// a leftover open menu would reject the swap click; close it first so the
		// previously swapped item always makes it back to the selected hotbar slot.
		// Bounded: a dirty cursor the inventory cannot take makes the close unsafe, and
		// the displaced item is safe in its slot, so report the original failure then.
		if (player.containerMenu != player.inventoryMenu) {
			boolean closed = Interactions.closeMenuSafely(player);
			if (!closed && TradeMasterConfig.INSTANCE.phaseTimeoutsEnabled && this.stageTicks > 40) {
				return failed("cursor-full");
			}
			return Result.RUNNING;
		}
		int restoreDest = this.equipDestSlot >= 0
				? this.equipDestSlot : McPlayer.selectedSlot(player);
		if (!exactStack(player.getInventory().getItem(this.equipSwapSlot), this.equipDisplaced)) {
			// EQUIP never landed (swap rejected/corrected): nothing to swap back, and
					// sending SWAP now would move the tag into the selected hotbar slot
			this.equipSwapSlot = -1;
			this.equipDestSlot = -1;
			this.equipDisplaced = ItemStack.EMPTY;
			this.restoreAttempts = 0;
			if (this.equipOriginalSlot >= 0) {
				Interactions.selectHotbarSlot(player, this.equipOriginalSlot);
				this.equipOriginalSlot = -1;
			}
			return this.pendingFail != null ? Result.FAILED : Result.DONE;
		}
		if (!this.restoreSwapped) {
			this.restoreSwapped = true;
			// the tag was consumed by the naming interact; swap the previous
			// item (e.g. the axe) back into the slot the EQUIP swap used, not
			// whatever happens to be selected now
			int dest = this.equipDestSlot >= 0
					? this.equipDestSlot : McPlayer.selectedSlot(player);
			McClicks.click(mc.gameMode, 0, this.equipSwapSlot,
					dest, McClicks.Click.SWAP, player);
			return Result.RUNNING;
		}
		if (this.stageTicks < 4) return Result.RUNNING;
		// prove the swap-back landed: a rejected click leaves the displaced item in
		// the source slot and the destination empty (the item is safe, but the hand
		// would stay empty until the next tool fetch)
		int dest = this.equipDestSlot >= 0 ? this.equipDestSlot : McPlayer.selectedSlot(player);
		ItemStack destNow = player.getInventory().getItem(dest);
		boolean landed = this.equipDisplaced.isEmpty()
				|| (McItem.sameItemSameComponents(destNow, this.equipDisplaced)
						&& destNow.getCount() == this.equipDisplaced.getCount());
		if (!landed && this.restoreAttempts < 1
				&& McItem.sameItemSameComponents(
						player.getInventory().getItem(this.equipSwapSlot), this.equipDisplaced)) {
			this.restoreAttempts++;
			McClicks.click(mc.gameMode, 0, this.equipSwapSlot, dest, McClicks.Click.SWAP, player);
			this.stageTicks = 0;
			return Result.RUNNING;
		}
		this.equipSwapSlot = -1;
		this.equipDestSlot = -1;
		this.equipDisplaced = ItemStack.EMPTY;
		this.restoreAttempts = 0;
		return this.pendingFail != null ? Result.FAILED : Result.DONE;
	}

	// ---- helpers -------------------------------------------------------------

	private static boolean exactStack(ItemStack a, ItemStack b) {
		if (b.isEmpty()) return a.isEmpty();
		return !a.isEmpty() && McItem.sameItemSameComponents(a, b) && a.getCount() == b.getCount();
	}

	/** Maps an inventory slot to a container slot given the container's own slot count. */
	private static int containerSlot(int containerSlots, int invSlot) {
		return containerSlots + (invSlot < 9 ? 27 + invSlot : invSlot - 9);
	}

	private static int findNameTag(LocalPlayer player) {
		for (int i = 0; i < 36; i++) {
			ItemStack stack = player.getInventory().getItem(i);
			// skip tags that already carry a name: renaming a renamed tag accrues
			// anvil penalty and the cost climbs with every failed cycle
			if (stack.is(Items.NAME_TAG) && McItem.customName(stack) == null) return i;
		}
		return -1;
	}

	/**
	 * Match by exact expected name: leftovers from a failed earlier cycle stay in
	 * the inventory with their old name, and grabbing "the first named tag" would
	 * equip the stale one and crown the villager with the wrong enchantment.
	 */
	private int findNamedTag(LocalPlayer player) {
		for (int i = 0; i < 36; i++) {
			ItemStack stack = player.getInventory().getItem(i);
			if (stack.is(Items.NAME_TAG) && McItem.customName(stack) != null
					&& this.name.equals(McItem.customName(stack).getString())) return i;
		}
		return -1;
	}

	/** Mirrors vanilla AnvilMenu.validateName: filterText strips format codes, 50 char cap. */
	private static boolean isAnvilSafeName(String name) {
		String filtered = McText.filterText(name);
		return !filtered.isEmpty() && filtered.length() <= 50 && filtered.equals(name);
	}
}
