package dev.trademaster.exec;

import dev.trademaster.compat.PreviewCompat;
import dev.trademaster.compat.VisibleTradersCompat;
import dev.trademaster.matching.OfferCosts;
import dev.trademaster.matching.TradeMatcher;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.game.ServerboundSelectTradePacket;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.MerchantMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.jetbrains.annotations.Nullable;

/**
 * Performs the one-time trade that locks the villager's profession.
 * Tick-driven: select trade -> pick up result -> close container.
 *
 * Every stage re-verifies the expected offer fingerprint (enchantment id,
 * level, price) recorded at match time: the merchant menu is client-side
 * state, and an unlocked villager's profession can auto-reroll while the
 * packets of this purchase are in flight — the server would then apply the
 * clicks to regenerated offers and sell a different book at a different
 * price. A fingerprint mismatch fails the executor as a DRIFT, which the
 * controller routes to a free reroll instead of the server-rejection retry.
 */
public class LockTradeExecutor {

	public enum Result { RUNNING, DONE, FAILED }

	private final MerchantMenu menu;
	private final int slot;
	private final TradeMatcher.@Nullable MatchedTrade expected;
	/** Books matching the purchased fingerprint carried before the click: measured the
	 * same way as the confirmation, so an unrelated book picked up or dropped during
	 * the wait cannot flip the verdict. */
	private final int preBookCount;
	private int stage = 0;
	private static final int PICKUP_WAIT_TICKS = 60;
	private int pickupWaitTicks = 0;
	private int confirmTicks = 0;
	private boolean drifted = false;
	private boolean uncertain = false;
	/** The pre-click cursor check found a carried item: no click was sent. */
	private boolean refused = false;
	/** The slot previews a still-locked future trade (nothing can be bought there). */
	private boolean preview = false;
	/** Nearby matching drops before the clicks (see {@link #droppedMatches}). */
	private int droppedBaseline = -1;

	public LockTradeExecutor(MerchantMenu menu, int slot, TradeMatcher.@Nullable MatchedTrade expected) {
		this.menu = menu;
		this.slot = slot;
		this.expected = expected;
		Minecraft mc = Minecraft.getInstance();
		this.preBookCount = mc.player == null ? 0 : matchingBookCount(mc.player);
	}

	/** Books in the inventory matching the purchased fingerprint (every enchanted book
	 * when there is no fingerprint, i.e. EVENT-mode detections). */
	private int matchingBookCount(LocalPlayer player) {
		int count = 0;
		for (int i = 0; i < 36; i++) {
			count += matchingCount(player.getInventory().getItem(i));
		}
		count += matchingCount(player.getOffhandItem());
		return count;
	}

	private int matchingCount(ItemStack stack) {
		if (this.expected == null) return stack.is(Items.ENCHANTED_BOOK) ? stack.getCount() : 0;
		// a GOOD (a non-book result): count stacks that are component-identical to the
		// purchase, so an unrelated copy of the same item in the player's inventory can
		// never satisfy the delivery proof. Unlike resultMatches this does not apply the
		// good's minimum amount: the stage-3 proof compares TOTALS, and that gate would
		// under-report when the delivered amount spills across a stack boundary, so the
		// proof could never fire and a legitimate purchase would be re-bought later.
		if (!this.expected.purchase().result().is(Items.ENCHANTED_BOOK)) {
			return ItemStack.isSameItemSameComponents(stack, this.expected.purchase().result())
					? stack.getCount() : 0;
		}
		return resultMatches(this.expected, stack) ? stack.getCount() : 0;
	}

	/** Copies of the purchase lying on the ground near the player: when the trade's slots do
	 * not take the whole delivery the server drops the rest at the player's feet, which is
	 * server-authoritative evidence (a full inventory cannot pick it up).
	 *
	 * <p>Strict: apart from {@code resultMatches} (which checks the full enchantment set for a
	 * book and item + amount for a good) the stack must be component-identical to the purchase.
	 * A good's {@code resultMatches} alone is item identity, which would let an unrelated —
	 * or component-distinct — drop of the same item pass as our purchase. */
	private int droppedMatches(Minecraft client) {
		if (client.level == null || client.player == null) return 0;
		int count = 0;
		for (net.minecraft.world.entity.item.ItemEntity drop
				: client.level.getEntitiesOfClass(net.minecraft.world.entity.item.ItemEntity.class,
						net.minecraft.world.phys.AABB.ofSize(client.player.position(), 10, 10, 10))) {
			ItemStack stack = drop.getItem();
			if (this.expected == null) {
				if (stack.is(Items.ENCHANTED_BOOK)) count += stack.getCount();
			} else if (this.expected.purchase().result().is(Items.ENCHANTED_BOOK)) {
				if (resultMatches(this.expected, stack)
						&& ItemStack.isSameItemSameComponents(stack, this.expected.purchase().result())) {
					count += stack.getCount();
				}
			} else if (ItemStack.isSameItemSameComponents(stack, this.expected.purchase().result())) {
				// a good: same rule as the inventory proof — component identity, count
				// ignored, so a delivery spilled across several ground stacks still counts
				count += stack.getCount();
			}
		}
		return count;
	}

	public MerchantMenu menu() {
		return this.menu;
	}

	/** The trade this executor was built to buy. Usually the matched trade, but for an
	 * emergency buy (the matched book was unaffordable) it is the DIFFERENT affordable
	 * book actually purchased — the controller needs it to voucher that book too. */
	public TradeMatcher.@Nullable MatchedTrade expected() {
		return this.expected;
	}

	/** True once the purchase click has been sent and the server-side lock is underway. */
	public boolean purchaseSent() {
		return this.stage >= 2;
	}

	/** True once we closed the container ourselves (stage 3 onwards). The controller
	 * must not read the resulting menu mismatch as "the server closed it". */
	public boolean closing() {
		return this.stage >= 3;
	}

	/** True when the click was sent but the confirmation never arrived: the trade may
	 * or may not have happened. Retrying the purchase would buy a SECOND book (the
	 * offer still has uses left), so the caller must not treat this as a rejection. */
	public boolean uncertain() {
		return this.uncertain;
	}

	public boolean refused() {
		return this.refused;
	}

	public boolean preview() {
		return this.preview;
	}

	/** The failure was an offer drift (reroll in flight), not a server rejection:
	 * the villager is still unlocked, so the right recovery is a free reroll,
	 * not another purchase attempt at the same slot. */
	public boolean drifted() {
		return this.drifted;
	}

	public Result tick() {
		Minecraft client = Minecraft.getInstance();
		if (client.player == null || client.gameMode == null) {
			// a purchase already sent may still land; never let the caller retry it
			if (purchaseSent()) this.uncertain = true;
			return Result.FAILED;
		}
		// snapshot the nearby drops BEFORE any click: with a full inventory the purchase is
		// delivered as a ground drop, and that count rising is the proof it happened
		if (this.droppedBaseline < 0) this.droppedBaseline = droppedMatches(client);
		switch (this.stage) {
			case 0 -> {
				if (!slotStillMatches()) {
					this.drifted = true;
					return Result.FAILED;
				}
				this.menu.setSelectionHint(this.slot);
				this.menu.tryMoveItems(this.slot);
				client.player.connection.send(new ServerboundSelectTradePacket(this.slot));
				this.stage = 1;
			}
			case 1 -> {
				// SELECT_TRADE alone costs nothing: if the offers regenerated since
				// it went out (the resync packet can land between stages), abort
				// before the PICKUP click so the server never deducts a drifted price
				if (client.player.containerMenu != this.menu) {
					// the menu vanished before the purchase click: nothing was sent, so
					// this must stay a clean rejection (never set purchaseSent / voucher)
					return Result.FAILED;
				}
				if (!slotStillMatches()) {
					this.drifted = true;
					return Result.FAILED;
				}
				if (!this.menu.getCarried().isEmpty()) {
					this.refused = true;
					return Result.FAILED;
				}
				sendPickupClick(client.player);
				this.pickupWaitTicks = 0;
				this.stage = 2;
			}
			case 2 -> {
				if (client.player.containerMenu != this.menu) {
					this.uncertain = true;
					return Result.FAILED;
				}
				// The pickup click is sent RAW (no local prediction): a successful server
				// click syncs the result onto the cursor, a drift sends a different stack.
				// Wait for that server state before trusting carriedMatches/closing.
				ItemStack carried = this.menu.getCarried();
				if (carried.isEmpty()) {
					if (++this.pickupWaitTicks > PICKUP_WAIT_TICKS) {
						// The pickup click is already on the wire: a lagging server may still
						// apply it, so an empty cursor is NOT proof of refusal. Stay unknown
						// instead of retrying the slot and buying a SECOND copy.
						this.uncertain = true;
						return Result.FAILED;
					}
					return Result.RUNNING;
				}
				// the purchase went through but the book is not the matched one:
				// the server applied the clicks to regenerated offers. Nothing can
				// be un-bought — fail as a drift so the controller re-evaluates
				// instead of locking/naming under the stale target
				if (!carriedMatches()) {
					this.drifted = true;
					return Result.FAILED;
				}
				// only close OUR menu: by now the server may already have closed or replaced
				// it, and closeContainer() closes whatever is open (the server ignores the
				// id), which would tear down an unrelated container the player opened
				if (client.player.containerMenu == this.menu) {
					client.player.closeContainer();
				}
				this.confirmTicks = 0;
				this.stage = 3;
			}
			case 3 -> {
				// Server-authoritative confirmation: closing the container makes the
				// SERVER put the held book into the inventory (dropOrPlaceInInventory);
				// the client's own prediction never does. The matching-book count must rise
				// by at least the trade's result AMOUNT — a stricter bar than "rose at all",
				// so an unrelated identical book picked up during the wait cannot pass as
				// our purchase. Residual: an identical book acquired in the window and the
				// server refusing the click would still satisfy this proof.
				int need = this.expected == null ? 1
						: Math.max(1, this.expected.purchase().result().getCount());
				// the delivery can be SPLIT: the slots the trade freed take what fits and the
				// server DROPS the rest at the player's feet. Both deltas count, together.
				int gained = client.player == null ? 0
						: matchingBookCount(client.player) - this.preBookCount;
				// the ground side only counts when the inventory had nowhere to put the
				// delivery (the server then drops it at the player): summing unconditionally
				// could count one unit twice while a pickup is in flight
				boolean droppedDelivery = client.player != null
						&& !dev.trademaster.core.Preconditions.hasFreeSlot(client.player);
				int dropped = droppedDelivery
						? Math.max(0, droppedMatches(client) - this.droppedBaseline) : 0;
				if (gained + dropped >= need) {
					return Result.DONE;
				}
				// A ground drop is what the server produced when a slot was missing, so it is
				// server-authoritative evidence — unlike the client's own prediction. The
				// leftover stays on the ground until a slot frees (a full inventory cannot
				// pick it up) and the player then collects it on their own.
				// Nothing observed yet means the outcome stays UNKNOWN (the timeout below).
				// 60 ticks (about 3s at 20 tps; longer if the client itself stalls,
				// since this counter rides the client tick), in line with the other
				// slot-sync waits. Timing out means the outcome is UNKNOWN, not that
				// the trade failed: the caller must not re-click, or a slow-but-
				// successful server gets a second purchase
				if (++this.confirmTicks > 60) {
					this.uncertain = true;
					return Result.FAILED;
				}
				return Result.RUNNING;
			}
		}
		return Result.RUNNING;
	}

	/** The offer at the locked slot must still be exactly the matched one:
	 * same enchanted book, level and emerald price. EVENT-mode detections run
	 * without a matched trade (expected == null) and skip the check. */
	private boolean slotStillMatches() {
		// Defensive, unreachable today (audited 2026-09-19): LOCK always supplies a
		// fingerprint (RerollController:1156), so expected is never null here.
		if (this.expected == null) return true;
		var offers = VisibleTradersCompat.menuOffers(this.menu);
		if (this.slot < 0 || this.slot >= offers.size()) return false;
		var offer = offers.get(this.slot);
		// a preview of a still-locked future trade (maxUses=0, or level-gated by a
		// server-side preview mod) is never purchasable: report it separately from a
		// drift so the controller rerolls instead of re-checking the same villager
		if (PreviewCompat.isPreview(offer, this.slot, this.menu.containerId, this.menu.getTraderLevel())) {
			this.preview = true;
			return false;
		}
		if (offer.isOutOfStock()) return false;
		// the whole cost shape AND the result: a custom spec may pay in another item or
		// need no second slot, and a custom good's result is not a book at all
		if (!this.expected.purchase().costsMatch(OfferCosts.slots(offer))) return false;
		// the charged price can change without touching the base slots (cure/demand)
		if (dev.trademaster.config.TradeMasterConfig.INSTANCE.discountedPriceAsSalePrice
				&& dev.trademaster.matching.TradeMatcher.offerPrice(offer) != this.expected.purchase().price()) {
			return false;
		}
		return resultMatches(this.expected, offer.getResult())
				&& offer.getResult().getCount() >= this.expected.purchase().result().getCount();
	}

	/** Sends the result-slot pickup as a raw container click, without local prediction, so
	 * the server's sync is the only evidence and drift/rejection can be observed. */
	private void sendPickupClick(LocalPlayer player) {
		it.unimi.dsi.fastutil.ints.Int2ObjectMap<net.minecraft.network.HashedStack> changed =
				new it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap<>();
		player.connection.send(new net.minecraft.network.protocol.game.ServerboundContainerClickPacket(
				this.menu.containerId, this.menu.getStateId(), (short) 2, (byte) 0,
				ContainerInput.PICKUP, changed, net.minecraft.network.HashedStack.EMPTY));
	}

	private boolean carriedMatches() {
		// Defensive, unreachable today (audited 2026-09-19): see slotStillMatches.
		if (this.expected == null) return true;
		ItemStack carried = this.menu.getCarried();
		return resultMatches(this.expected, carried)
				&& carried.getCount() >= this.expected.purchase().result().getCount();
	}

	/** Verify the book IS the matched book: its full enchantment set must equal the
	 * set recorded at match time (purchase().bookEnchantments()), ids and levels alike.
	 * Datapack/mod offers can put several enchantments on one book, so the whole set
	 * is the fingerprint — a regenerated offer would differ in at least one entry. */
	/** The price paid must still buy the same thing: the matched result's shape (item
	 * and amount for a good, the full enchantment set for a book) is compared by
	 * {@link TradeMatcher.MatchedBook#resultMatches}. */
	private static boolean resultMatches(TradeMatcher.MatchedTrade expected, ItemStack stack) {
		return expected.purchase().resultMatches(stack);
	}
}
