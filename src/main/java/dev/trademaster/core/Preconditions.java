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
				int needed = slot == 0 ? price : (cost.count() < 0 ? 1 : cost.count());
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

	public static boolean hasRoomForLock(LocalPlayer player, List<ItemStack> costStacks,
			@Nullable ItemStack result) {
		if (hasFreeSlot(player)) return true;
		List<OfferCosts.CostSlot> slots = new ArrayList<>(costStacks.size());
		for (ItemStack cost : costStacks) slots.add(new OfferCosts.CostSlot(cost, null));
		return tradeFitsFullInventory(player, slots, result);
	}

	private static boolean tradeFitsFullInventory(LocalPlayer player,
			List<OfferCosts.CostSlot> costs, @Nullable ItemStack result) {
		if (result == null || result.isEmpty()) return true;
		TradeMasterConfig config = TradeMasterConfig.INSTANCE;
		List<ItemStack> inv = new ArrayList<>(36);
		for (int i = 0; i < 36; i++) inv.add(player.getInventory().getItem(i).copy());
		ItemStack[] payments = new ItemStack[]{ItemStack.EMPTY, ItemStack.EMPTY};
		// MerchantMenu.moveFromInventoryToPaymentSlot scans menu slots 3..38: main
		// inventory (inventory 9..35) first, then hotbar (0..8), emptying whole stacks
		// until the payment slot is full or no matching stack remains
		for (int slot = 0; slot < 2; slot++) {
			if (slot >= costs.size()) break;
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
		// taking the result consumes each payment slot's required amount
		for (int slot = 0; slot < 2; slot++) {
			if (slot >= costs.size()) continue;
			ItemStack costStack = costs.get(slot).stack();
			if (costStack == null || costStack.isEmpty()) continue;
			ResourceLocation id = McBuiltIn.items().getKey(costStack.getItem());
			if (config.isAirItem(id)) continue;
			ItemStack payment = payments[slot];
			int need = costStack.getCount();
			if (payment.isEmpty() || payment.getCount() < need) return false;
			payment.shrink(need);
			if (payment.isEmpty()) payments[slot] = ItemStack.EMPTY;
		}
		// close-time order: carried result first, then leftovers returned from the two
		// payment slots; any drop means the full inventory is not actually safe
		if (!placeIntoInventory(inv, result.copy())) return false;
		for (ItemStack leftover : payments) {
			if (!leftover.isEmpty() && !placeIntoInventory(inv, leftover.copy())) return false;
		}
		return true;
	}

	private static boolean placeIntoInventory(List<ItemStack> inv, ItemStack stack) {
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
		List<OfferCosts.CostSlot> pending = new ArrayList<>();
		for (OfferCosts.CostSlot cost : costs) {
			if (cost == null || cost.stack() == null || cost.stack().isEmpty()) continue;
			ResourceLocation id = McBuiltIn.items().getKey(cost.stack().getItem());
			if (config.isAirItem(id)) continue;
			pending.add(cost);
		}
		if (pending.isEmpty()) return null;
		int[] need = new int[pending.size()];
		for (int slot = 0; slot < pending.size(); slot++) need[slot] = pending.get(slot).stack().getCount();
		// a stack may satisfy only as much as it holds: without tracking what is left,
		// one stack would cover several cost slots and the check would pass on items the
		// player does not have (the server then rejects the purchase)
		int[] remaining = new int[36];
		for (int i = 0; i < 36; i++) {
			ItemStack stack = player.getInventory().getItem(i);
			remaining[i] = stack.isEmpty() ? 0 : stack.getCount();
		}
		for (int i = 0; i < 36; i++) {
			ItemStack stack = player.getInventory().getItem(i);
			if (stack.isEmpty()) continue;
			for (int slot = 0; slot < pending.size(); slot++) {
				if (need[slot] <= 0 || remaining[i] <= 0) continue;
				if (pending.get(slot).accepts(stack)) {
					int take = Math.min(need[slot], remaining[i]);
					need[slot] -= take;
					remaining[i] -= take;
				}
			}
		}
		for (int slot = 0; slot < pending.size(); slot++) {
			if (need[slot] > 0) {
				ItemStack wanted = pending.get(slot).stack();
				return McText.translatable("trademaster.message.material_short_item",
						itemName(wanted.getItem()), wanted.getCount(),
						wanted.getCount() - need[slot]);
			}
		}
		return null;
	}
}
