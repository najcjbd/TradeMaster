package dev.trademaster.core;

import dev.trademaster.compat.McRegistry;
import dev.trademaster.compat.McTools;
import dev.trademaster.compat.McNbt;
import dev.trademaster.compat.McBuiltIn;
import dev.trademaster.compat.McText;
import dev.trademaster.config.EnchantmentTarget;
import dev.trademaster.config.GoodSpec;
import dev.trademaster.config.TradeMasterConfig;
import dev.trademaster.config.TradeOfferSpec;
import dev.trademaster.matching.OfferCosts;
import dev.trademaster.matching.TradeMatcher;
import dev.trademaster.strategy.LecternRestock;
import dev.trademaster.strategy.RigTarget;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.trading.MerchantOffer;
import net.minecraft.world.level.block.state.BlockState;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Startup and per-loop precondition checks. */
public final class Preconditions {

	private Preconditions() {}

	/** @return failure reason, or null when all preconditions are met. */
	public static @Nullable Component check() {
		// the positions the RUN is judged against, not the live edits: see
		// RerollController.runningLecternPos / runningSummonButtonPos / runningSendAwayButtonPos
		return check(RerollController.runningLecternPos(),
				RerollController.runningSummonButtonPos(),
				RerollController.runningSendAwayButtonPos());
	}

	/**
	 * Runtime variant: judges the lectern at the position the run actually
	 * started with. The config can be edited while a run is going (the settings
	 * rows commit per keystroke), and comparing those live edits against the
	 * running rig reported a bogus lectern_lost and stopped healthy runs.
	 *
	 * @param lectern the run's lectern position, or null when it was never set
	 */
	public static @Nullable Component check(@Nullable BlockPos lectern) {
		return check(lectern, TradeMasterConfig.INSTANCE.summonButtonPos,
				TradeMasterConfig.INSTANCE.sendAwayButtonPos);
	}

	public static @Nullable Component check(@Nullable RunSession session) {
		if (session == null) return check();
		return check(session.lecternPos, session.summonButtonPos, session.sendAwayButtonPos, session);
	}

	public static @Nullable Component check(@Nullable BlockPos lectern,
			@Nullable BlockPos summonButton, @Nullable BlockPos sendAwayButton) {
		return check(lectern, summonButton, sendAwayButton, null);
	}

	private static @Nullable Component check(@Nullable BlockPos lectern,
			@Nullable BlockPos summonButton, @Nullable BlockPos sendAwayButton,
			@Nullable RunSession session) {
		TradeMasterConfig config = TradeMasterConfig.INSTANCE;
		Minecraft client = Minecraft.getInstance();
		LocalPlayer player = client.player;
		if (player == null || client.level == null) {
			return McText.literal("not in game");
		}
		if (player.isPassenger()) return McText.translatable("trademaster.message.player_riding");

		if (lectern == null) return missing("trademaster.settings.lecternPos");
		if (summonButton == null) return missing("trademaster.settings.summonButtonPos");
		if (sendAwayButton == null) return missing("trademaster.settings.sendAwayButtonPos");

		// Requirements follow the matcher's LIVE needs when a run session exists: a row
		// covered by a named villager, a locked target, or a hunt-reduced budget must
		// not keep demanding its full configured items/price. Without a session (legacy
		// callers) fall back to every matchable configured target/good.
		Map<ResourceLocation, Integer> liveBudgets = session == null ? null : session.matcher.needBudgets();
		List<TradeOfferSpec> demandSpecs = new ArrayList<>();
		List<Integer> demandPrices = new ArrayList<>();
		if (liveBudgets != null) {
			for (Map.Entry<ResourceLocation, Integer> need : liveBudgets.entrySet()) {
				ResourceLocation id = need.getKey();
				int price = need.getValue() == null ? 0 : need.getValue();
				if (price <= 0) continue;
				EnchantmentTarget target = config.enchantments.get(id);
				GoodSpec good = target == null ? config.goodFor(id) : null;
				if (target != null) {
					if (!target.enabled() || !TradeMatcher.targetMatchable(target)) continue;
					demandSpecs.add(config.specFor(id));
					demandPrices.add(price);
				} else if (good != null) {
					if (!good.enabled() || !TradeMatcher.goodMatchable(good)) continue;
					demandSpecs.add(good.spec());
					demandPrices.add(price);
				}
			}
		} else {
			for (EnchantmentTarget target : config.enabledTargets()) {
				if (!TradeMatcher.targetMatchable(target)) continue;
				demandSpecs.add(config.specFor(target.id()));
				demandPrices.add(target.maxPrice());
			}
			for (GoodSpec good : config.enabledGoods()) {
				if (!TradeMatcher.goodMatchable(good)) continue;
				demandSpecs.add(good.spec());
				demandPrices.add(good.maxPrice());
			}
			if (demandSpecs.isEmpty()) {
				return McText.translatable("trademaster.message.no_enchantments");
			}
		}

		// What the specs declare: for each demand, the SUM of that demand's slots per
		// item (an "unlimited" slot asks for at least one), then the largest such total
		// across demands. The price slot uses the live budget (hunt mark-1 included);
		// an air item means the slot is free.
		Map<Item, Integer> required = new LinkedHashMap<>();
		boolean emeraldPrice = false;
		int emeraldCap = 0;
		for (int d = 0; d < demandSpecs.size(); d++) {
			TradeOfferSpec spec = demandSpecs.get(d);
			int price = demandPrices.get(d);
			List<TradeOfferSpec.TradeCost> costs = spec.costs();
			Map<Item, Integer> perTarget = new LinkedHashMap<>();
			for (int slot = 0; slot < costs.size(); slot++) {
				TradeOfferSpec.TradeCost cost = costs.get(slot);
				if (cost == null || cost.item() == null || config.isAirItem(cost.item())) continue;
				// a positive count is a CAP on what the offer may charge (it may charge
				// less or nothing); only the price slot uses the price, and any non-zero
				// declared slot asks for at least one payable item
				int needed = slot == 0 ? price : (cost.count() == 0 ? 0 : 1);
				if (needed <= 0) continue;
				Item item = McRegistry.value(McBuiltIn.items(), cost.item());
				if (item == null) continue;
				// only the PRICE slot's item uses the price cap as its needed amount;
				// a later unbounded emerald slot only demands the declared minimum (1)
				if (slot == 0 && cost.item().equals(TradeOfferSpec.EMERALD)) {
					emeraldPrice = true;
					emeraldCap = Math.max(emeraldCap, price);
				}
				perTarget.merge(item, needed, Integer::sum);
			}
			for (Map.Entry<Item, Integer> entry : perTarget.entrySet()) {
				required.merge(entry.getKey(), entry.getValue(), Math::max);
			}
		}
		if (emeraldPrice) {
			required.merge(Items.EMERALD, emeraldFloor(emeraldCap, session == null), Math::max);
		}

		// one inventory pass for every item requirement
		Map<Item, Integer> carried = new LinkedHashMap<>();
		int workBlocks = 0;
		boolean toolCarried = false;
		boolean toolNearlyBroken = false;
		// every mechanism breaks the WORK BLOCK at some point (task chain's break step,
		// guardian heal/break paths) — check its tool up front for all of them. The tool is
		// DERIVED from the block's state with the same function the runtime uses (no RNG),
		// falling back to an axe when the block has no better-than-hand tool.
		BlockState workState = RigTarget.stateAt(client.level, lectern);
		// a block that only drops for a tool the player does not carry must be refused up
		// front: breaking it would destroy the work block without a replacement
		boolean cannotHarvest = RigTarget.cannotHarvest(workState, player);
		Item needItem = cannotHarvest ? null : RigTarget.bestToolItem(workState, player);
		boolean needAxe = !cannotHarvest && needItem == null;
		Item workItem = RigTarget.workItem();
		var inventory = player.getInventory();
		for (int i = 0; i < 37; i++) {
			ItemStack stack = i < 36 ? inventory.getItem(i) : player.getOffhandItem();
			if (stack.isEmpty()) continue;
			Item item = stack.getItem();
			// trades can only pay from the main inventory: count emeralds/books
			// there exclusively so precheck matches checkLockMaterials' view
			// (the work block still counts the offhand — the rig places from it)
			if (i < 36 && required.containsKey(item)) carried.merge(item, stack.getCount(), Integer::sum);
			if (workItem != null && item == workItem) workBlocks += stack.getCount();
			// with preventAxeBreaking on, nearly-broken tools are unusable (the strategies
			// refuse them): don't count them, fail up front instead of mid-run at the first
			// break
			if (!toolCarried && (needAxe ? McTools.isAxe(stack) : item == needItem)) {
				if (!config.preventAxeBreaking || !LecternRestock.toolNearlyBroken(stack)) toolCarried = true;
				else toolNearlyBroken = true;
			}
		}

		// name the missing material and the amount: "not enough materials" left the
		// player guessing whether to restock emeralds, books, the work block or a tag
		for (Map.Entry<Item, Integer> entry : required.entrySet()) {
			int have = carried.getOrDefault(entry.getKey(), 0);
			if (have < entry.getValue()) {
				return McText.translatable("trademaster.message.material_short_item",
						itemName(entry.getKey()), entry.getValue(), have);
			}
		}

		// The aggregate counts above do not know vanilla's payment-slot auto-fill:
		// one stack can be swallowed whole by slot 0, leaving slot 1 empty (or a
		// component variant cannot merge). Simulate each live demand's real slots.
		for (int d = 0; d < demandSpecs.size(); d++) {
			List<OfferCosts.CostSlot> synthetic = syntheticCostSlots(demandSpecs.get(d), demandPrices.get(d), config);
			Component lack = shortfallSlots(player, synthetic);
			if (lack != null) return lack;
		}

		if (workBlocks < 1 && !RigTarget.isWorkBlockAt(client.level, lectern)) {
			// the default lectern keeps its established wording
			return McText.translatable(RigTarget.workBlock() == net.minecraft.world.level.block.Blocks.LECTERN
					? "trademaster.message.lectern_lost"
					: "trademaster.message.workblock_lost");
		}

		if (!toolCarried) {
			// "a tool is present but the durability guard rejects it" vs "no tool at all":
			// report the same wording the runtime strategies use (R20-7)
			return McText.translatable(toolNearlyBroken
					? RigTarget.toolBreakingKey(workState, player)
					: RigTarget.toolRequiredKey(workState, player));
		}

		return null;
	}

	private static List<OfferCosts.CostSlot> syntheticCostSlots(TradeOfferSpec spec, int price,
			TradeMasterConfig config) {
		List<OfferCosts.CostSlot> slots = new ArrayList<>();
		List<TradeOfferSpec.TradeCost> costs = spec.costs();
		for (int slot = 0; slot < costs.size(); slot++) {
			TradeOfferSpec.TradeCost cost = costs.get(slot);
			if (cost == null || cost.item() == null || config.isAirItem(cost.item())) {
				slots.add(new OfferCosts.CostSlot(ItemStack.EMPTY, null));
				continue;
			}
			int needed = slot == 0 ? price : (cost.count() == 0 ? 0 : 1);
			Item item = needed <= 0 ? null
					: McRegistry.value(McBuiltIn.items(), cost.item());
			if (item == null) {
				slots.add(new OfferCosts.CostSlot(ItemStack.EMPTY, null));
				continue;
			}
			ItemStack stack = new ItemStack(item);
			stack.setCount(needed);
			slots.add(new OfferCosts.CostSlot(stack, null));
		}
		return slots;
	}

	/** The item's display name (an ItemStack is needed to resolve it, and this only
	 * runs on the failure path). */
	private static Component itemName(Item item) {
		return new ItemStack(item).getHoverName();
	}

	private static Component missing(String positionKey) {
		return McText.translatable("trademaster.message.precheck_failed",
				McText.translatable(positionKey));
	}

	/** Emerald requirement: the configured floor, raised by the largest outstanding
	 * hunt budget when hunt-cheaper is on — a hunt can demand more than any
	 * configured maxPrice (budget = marked-1), and the run must be able to pay. */
	private static int emeraldFloor(int emeraldCap, boolean includeHuntFloor) {
		TradeMasterConfig config = TradeMasterConfig.INSTANCE;
		int floor = Math.max(emeraldCap, config.minLockEmeralds);
		if (includeHuntFloor && config.huntCheaper) {
			// legacy/no-session callers have no live need budgets to encode the hunt
			floor = Math.max(floor, RerollController.maxHuntBudget());
		}
		if (config.multiEnchantProtection) {
			// modified librarian professions can put several enchantments on one
			// book: 64 is the hard price cap, so this keeps any roll payable
			floor = Math.max(floor, 64);
		}
		return floor;
	}

	public static int countItem(LocalPlayer player, Item item) {
		int count = 0;
		for (int i = 0; i < 36; i++) {
			ItemStack stack = player.getInventory().getItem(i);
			if (stack.is(item)) count += stack.getCount();
		}
		ItemStack offhand = player.getOffhandItem();
		if (offhand.is(item)) count += offhand.getCount();
		return count;
	}

	/** Whether the main inventory (slots 0-35) has an empty slot for a trade result. */
	public static boolean hasFreeSlot(LocalPlayer player) {
		for (int i = 0; i < 36; i++) {
			if (player.getInventory().getItem(i).isEmpty()) return true;
		}
		return false;
	}

	/** Re-checks lock materials right before executing the lock trade: every slot the
	 * LIVE offer charges must be payable (empty slots cost nothing, and an "air" item
	 * is a datapack's way of saying the same). */
	/** Whether the inventory can take the lock result once the merchant's payment
	 * auto-fill and close-time returns are simulated: on a full inventory the cost stacks
	 * moved into the payment slots can free room, and the leftover cost + result must all
	 * fit without any server drop. */
	public static boolean hasRoomForLock(LocalPlayer player, MerchantOffer offer) {
		if (hasFreeSlot(player)) return true;
		return tradeFitsFullInventory(player, OfferCosts.chargedCostSlots(offer), offer.getResult());
	}

	public static boolean hasRoomForLock(LocalPlayer player, List<OfferCosts.CostSlot> costs,
			@Nullable ItemStack result) {
		if (hasFreeSlot(player)) return true;
		return tradeFitsFullInventory(player, costs, result);
	}

	private static boolean tradeFitsFullInventory(LocalPlayer player,
			List<OfferCosts.CostSlot> costs, @Nullable ItemStack result) {
		if (result == null || result.isEmpty()) return true;
		List<ItemStack> inv = copyMainInventory(player);
		ItemStack[] payments = fillPaymentSlots(inv, costs);
		TradeMasterConfig config = TradeMasterConfig.INSTANCE;
		// Vanilla MerchantResultSlot.take tries (slot0,slot1) first and falls back to
		// the swapped pair, and updateSellItem re-checks the recipe the same way.
		boolean swapped = false;
		if (!paymentsSatisfy(config, costs, payments, false)) {
			if (!paymentsSatisfy(config, costs, payments, true)) return false;
			swapped = true;
		}
		// taking the result consumes each cost from its assigned payment slot
		for (int slot = 0; slot < costs.size() && slot < payments.length; slot++) {
			OfferCosts.CostSlot cost = costs.get(slot);
			if (costAbsent(config, cost)) continue;
			int payIndex = swapped && slot < 2 && costs.size() >= 2 ? 1 - slot : slot;
			ItemStack payment = payments[payIndex];
			int need = cost.stack().getCount();
			if (payment.isEmpty() || payment.getCount() < need) return false;
			payment.shrink(need);
			if (payment.isEmpty()) payments[payIndex] = ItemStack.EMPTY;
		}
		// close-time order: carried result first, then leftovers returned from the
		// payment slots; any drop means the full inventory is not actually safe. The
		// offhand can absorb a partial matching stack (Inventory.getSlotWithRemainingSpace
		// checks selected hotbar, then offhand, before the main slots), even though an
		// EMPTY offhand is never used for returns (getFreeSlot scans the 36 main slots).
		ItemStack offhand = player.getOffhandItem().copy();
		if (!placeIntoInventory(inv, offhand, result.copy())) return false;
		for (ItemStack leftover : payments) {
			if (!leftover.isEmpty() && !placeIntoInventory(inv, offhand, leftover.copy())) return false;
		}
		return true;
	}

	/** Copies the 36-slot main inventory that the merchant menu's payment auto-fill scans
	 * (menu slots 3..38: main 9..35 then hotbar 0..8). */
	private static List<ItemStack> copyMainInventory(LocalPlayer player) {
		List<ItemStack> inv = new ArrayList<>(36);
		for (int i = 0; i < 36; i++) inv.add(player.getInventory().getItem(i).copy());
		return inv;
	}

	/** Empty/air cost slots are not charged. */
	private static boolean costAbsent(TradeMasterConfig config, OfferCosts.@Nullable CostSlot cost) {
		if (cost == null || cost.stack() == null || cost.stack().isEmpty()) return true;
		ResourceLocation id = McBuiltIn.items().getKey(cost.stack().getItem());
		return id == null || config.isAirItem(id);
	}

	private static boolean paymentSatisfies(TradeMasterConfig config,
			OfferCosts.@Nullable CostSlot cost, ItemStack payment) {
		if (costAbsent(config, cost)) return true;
		int need = cost.stack().getCount();
		return !payment.isEmpty() && payment.getCount() >= need && cost.accepts(payment);
	}

	/** Whether the filled payment slots satisfy the costs, in normal order or with the
	 * two vanilla payment slots swapped (MerchantOffer.satisfiedBy / take behavior). */
	private static boolean paymentsSatisfy(TradeMasterConfig config, List<OfferCosts.CostSlot> costs,
			ItemStack[] payments, boolean swapped) {
		int twoSlot = Math.min(2, costs.size());
		for (int i = 0; i < twoSlot; i++) {
			int payIndex = swapped && costs.size() >= 2 ? 1 - i : i;
			if (payIndex >= payments.length
					|| !paymentSatisfies(config, costs.get(i), payments[payIndex])) return false;
		}
		for (int i = 2; i < costs.size(); i++) {
			if (i >= payments.length
					|| !paymentSatisfies(config, costs.get(i), payments[i])) return false;
		}
		return true;
	}

	/** Simulates vanilla MerchantMenu.moveFromInventoryToPaymentSlot for each cost slot:
	 * whole stacks move, accepted by the live ItemCost predicate, until the payment slot
	 * reaches that stack's max size. The inventory copy is mutated so later slots see
	 * what earlier fills left behind. */
	private static ItemStack[] fillPaymentSlots(List<ItemStack> inv, List<OfferCosts.CostSlot> costs) {
		TradeMasterConfig config = TradeMasterConfig.INSTANCE;
		int count = Math.max(2, costs.size());
		ItemStack[] payments = new ItemStack[count];
		java.util.Arrays.fill(payments, ItemStack.EMPTY);
		for (int slot = 0; slot < costs.size(); slot++) {
			OfferCosts.CostSlot cost = costs.get(slot);
			if (cost == null || cost.stack() == null || cost.stack().isEmpty()) continue;
			ResourceLocation id = McBuiltIn.items().getKey(cost.stack().getItem());
			if (config.isAirItem(id)) continue;
			ItemStack payment = ItemStack.EMPTY;
			Scan:
			for (int pass = 0; pass < 2; pass++) {
				int from = pass == 0 ? 9 : 0;
				int to = pass == 0 ? 36 : 9;
				for (int i = from; i < to; i++) {
					ItemStack carried = inv.get(i);
					if (carried.isEmpty() || !cost.accepts(carried)) continue;
					if (!payment.isEmpty() && !sameKind(payment, carried)) continue;
					int max = carried.getMaxStackSize();
					int room = max - (payment.isEmpty() ? 0 : payment.getCount());
					if (room <= 0) break Scan;
					int move = Math.min(room, carried.getCount());
					if (payment.isEmpty()) {
						payment = carried.copy();
						payment.setCount(move);
					} else {
						payment.grow(move);
					}
					carried.shrink(move);
					if (carried.isEmpty()) inv.set(i, ItemStack.EMPTY);
					if (payment.getCount() >= max) break Scan;
				}
			}
			payments[slot] = payment;
		}
		return payments;
	}

	private static boolean placeIntoInventory(List<ItemStack> inv, ItemStack offhand, ItemStack stack) {
		ItemStack remaining = stack;
		for (int i = 0; i < inv.size() && !remaining.isEmpty(); i++) {
			ItemStack slot = inv.get(i);
			if (slot.isEmpty() || !sameKind(slot, remaining)) continue;
			int room = slot.getMaxStackSize() - slot.getCount();
			if (room <= 0) continue;
			int move = Math.min(room, remaining.getCount());
			slot.grow(move);
			remaining.shrink(move);
		}
		if (!remaining.isEmpty() && offhand != null && !offhand.isEmpty()
				&& sameKind(offhand, remaining)) {
			int room = offhand.getMaxStackSize() - offhand.getCount();
			if (room > 0) {
				int move = Math.min(room, remaining.getCount());
				offhand.grow(move);
				remaining.shrink(move);
			}
		}
		for (int i = 0; i < inv.size() && !remaining.isEmpty(); i++) {
			ItemStack slot = inv.get(i);
			if (!slot.isEmpty()) continue;
			int move = Math.min(remaining.getMaxStackSize(), remaining.getCount());
			ItemStack placed = remaining.copy();
			placed.setCount(move);
			inv.set(i, placed);
			remaining.shrink(move);
		}
		return remaining.isEmpty();
	}

	private static boolean sameKind(ItemStack a, ItemStack b) {
		return dev.trademaster.compat.McItem.sameItemSameComponents(a, b);
	}

	public static boolean checkLockMaterials(LocalPlayer player, ItemStack costA, ItemStack costB) {
		return checkLockMaterials(player, List.of(costA, costB));
	}

	public static boolean checkLockMaterials(LocalPlayer player, MerchantOffer offer) {
		return shortfall(player, offer) == null;
	}

	public static boolean checkLockMaterials(LocalPlayer player, List<ItemStack> costs) {
		return shortfall(player, costs) == null;
	}

	public static @Nullable Component shortfall(LocalPlayer player, MerchantOffer offer) {
		return shortfallSlots(player, OfferCosts.chargedCostSlots(offer));
	}

	/** What the player cannot pay, as a message naming the item and the amount, or
	 * null when every cost slot is covered. */
	public static @Nullable Component shortfall(LocalPlayer player, List<ItemStack> costs) {
		List<OfferCosts.CostSlot> slots = new ArrayList<>(costs.size());
		for (ItemStack cost : costs) slots.add(new OfferCosts.CostSlot(cost, null));
		return shortfallSlots(player, slots);
	}

	private static @Nullable Component shortfallSlots(LocalPlayer player, List<OfferCosts.CostSlot> costs) {
		TradeMasterConfig config = TradeMasterConfig.INSTANCE;
		boolean any = false;
		for (OfferCosts.CostSlot cost : costs) {
			if (cost == null || cost.stack() == null || cost.stack().isEmpty()) continue;
			ResourceLocation id = McBuiltIn.items().getKey(cost.stack().getItem());
			if (config.isAirItem(id)) continue;
			any = true;
			break;
		}
		if (!any) return null;
		// Simulate the merchant's payment auto-fill: the server fills payment slot 0 from
		// whole stacks before looking at slot 1, only merges component-identical stacks,
		// and caps each slot at the stack's max size. Aggregate inventory matching would
		// pass trades the server can never satisfy (same-item dual-slot costs, renamed
		// variants in one slot, a >max count split across stacks).
		List<ItemStack> inv = copyMainInventory(player);
		ItemStack[] payments = fillPaymentSlots(inv, costs);
		if (paymentsSatisfy(config, costs, payments, false)
				|| paymentsSatisfy(config, costs, payments, true)) return null;
		for (int slot = 0; slot < costs.size(); slot++) {
			OfferCosts.CostSlot cost = costs.get(slot);
			if (cost == null || cost.stack() == null || cost.stack().isEmpty()) continue;
			ItemStack wanted = cost.stack();
			ResourceLocation id = McBuiltIn.items().getKey(wanted.getItem());
			if (config.isAirItem(id)) continue;
			int need = wanted.getCount();
			int have = slot < payments.length ? payments[slot].getCount() : 0;
			if (have < need) {
				return McText.translatable("trademaster.message.material_short_item",
						itemName(wanted.getItem()), need, have);
			}
		}
		return null;
	}
}
