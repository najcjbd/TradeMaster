package dev.trademaster.compat;

import net.minecraft.client.Minecraft;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.RegistryOps;
import net.minecraft.world.item.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Raw item-data helpers for the custom-goods filter.
 *
 * <p>The filter is a subset: every configured field must be present on the live
 * item (with the same value), while extra fields are allowed. The raw form is the
 * item's component map (keys are component ids). The structured name/enchantment
 * filters do not depend on this raw form.
 */
public final class McNbt {

	private static final int CACHE_LIMIT = 256;
	private static final Map<String, CompoundTag> PARSE_CACHE =
			new LinkedHashMap<>(CACHE_LIMIT, 0.75f, true) {
				@Override
				protected boolean removeEldestEntry(Map.Entry<String, CompoundTag> eldest) {
					return size() > CACHE_LIMIT;
				}
			};

	public static @Nullable CompoundTag parse(String text) {
		if (text == null || text.isBlank()) return null;
		String key = text.trim();
		synchronized (PARSE_CACHE) {
			if (PARSE_CACHE.containsKey(key)) return PARSE_CACHE.get(key);
			CompoundTag parsed;
			try {
				parsed = net.minecraft.nbt.TagParser.parseCompoundFully(key);
			} catch (Exception e) {
				parsed = null;
			}
			PARSE_CACHE.put(key, parsed);
			return parsed;
		}
	}

	public static boolean valid(String text) {
		return text == null || text.isBlank() || parse(text) != null;
	}

	public static CompoundTag itemData(ItemStack stack) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.level == null) return new CompoundTag();
		var ops = RegistryOps.create(NbtOps.INSTANCE, mc.level.registryAccess());
		var encoded = DataComponentMap.CODEC.encodeStart(ops, stack.getComponents());
		Tag tag = encoded.result().orElse(null);
		return tag instanceof CompoundTag compound ? compound : new CompoundTag();
	}

	/** Whether a carried stack satisfies a trade cost stack the way vanilla's ItemCost
	 * predicate does: same item and every required component present with the same value
	 * (extra components on the carried stack are allowed). */
	@SuppressWarnings({"unchecked", "rawtypes"})
	public static boolean matchesCost(ItemStack stack, ItemStack cost) {
		if (stack == null || stack.isEmpty() || cost == null || cost.isEmpty()) return false;
		if (stack.getItem() != cost.getItem()) return false;
		for (Map.Entry<net.minecraft.core.component.DataComponentType<?>, java.util.Optional<?>> entry
				: cost.getComponentsPatch().entrySet()) {
			Object actual = stack.getComponents().get(
					(net.minecraft.core.component.DataComponentType) entry.getKey());
			if (!entry.getValue().equals(java.util.Optional.ofNullable(actual))) return false;
		}
		return true;
	}

	public static boolean contains(ItemStack stack, CompoundTag filter) {
		if (filter == null || filter.isEmpty()) return true;
		CompoundTag data = itemData(stack);
		if (contains(data, filter)) return true;
		// 1.20.5-1.21.4 wrap enchantments as {levels:{id:level}}; 1.21.5+ store the
		// flat map. Expose both shapes so a raw filter written on one node still
		// matches on the other.
		for (CompoundTag shape : enchantmentShapes(data)) {
			if (contains(shape, filter)) return true;
		}
		if (contains(legacyView(stack), filter)) return true;
		// the native component map omits a zero damage value; this view exposes it so
		// {"minecraft:damage":0} can require an undamaged item
		CompoundTag component = componentView(stack);
		if (contains(component, filter)) return true;
		// a filter written on 1.20.5-1.21.4 wraps the map in levels
		for (CompoundTag shape : enchantmentShapes(component)) {
			if (contains(shape, filter)) return true;
		}
		return false;
	}

	/** A synthesized component-map view: enchantments (flat), damage (including 0) and
	 * unbreakable, matching what a filter written on a component-era item expects. */
	private static CompoundTag componentView(ItemStack stack) {
		CompoundTag view = new CompoundTag();
		CompoundTag enchantments = new CompoundTag();
		for (var entry : net.minecraft.world.item.enchantment.EnchantmentHelper
				.getEnchantmentsForCrafting(stack).entrySet()) {
			var id = entry.getKey().unwrapKey().map(k -> k.identifier()).orElse(null);
			if (id != null) enchantments.putInt(id.toString(), entry.getIntValue());
		}
		if (!enchantments.isEmpty()) {
			view.put(stack.is(net.minecraft.world.item.Items.ENCHANTED_BOOK)
					? "minecraft:stored_enchantments" : "minecraft:enchantments", enchantments);
		}
		if (stack.isDamageableItem()) view.putInt("minecraft:damage", stack.getDamageValue());
		if (stack.get(net.minecraft.core.component.DataComponents.UNBREAKABLE) != null) {
			view.put("minecraft:unbreakable", new CompoundTag());
		}
		return view;
	}

	/** The component map with {@code minecraft:enchantments} /
	 * {@code minecraft:stored_enchantments} rewritten into the other era's shape.
	 * Empty when neither key is present. */
	static java.util.List<CompoundTag> enchantmentShapes(CompoundTag data) {
		CompoundTag flat = null;
		CompoundTag wrapped = null;
		for (String key : ENCHANTMENT_COMPONENTS) {
			Tag value = data.get(key);
			if (!(value instanceof CompoundTag compound)) continue;
			Tag levels = compound.get("levels");
			if (levels instanceof CompoundTag levelMap) {
				if (flat == null) flat = data.copy();
				flat.put(key, levelMap.copy());
			} else {
				if (wrapped == null) wrapped = data.copy();
				CompoundTag holder = new CompoundTag();
				holder.put("levels", compound.copy());
				wrapped.put(key, holder);
			}
		}
		java.util.List<CompoundTag> shapes = new java.util.ArrayList<>(2);
		if (flat != null) shapes.add(flat);
		if (wrapped != null) shapes.add(wrapped);
		return shapes;
	}

	private static final String[] ENCHANTMENT_COMPONENTS = {
			"minecraft:enchantments", "minecraft:stored_enchantments"};

	/** A legacy-tag view for filters written for pre-1.20.5 items. Common fields
	 * (enchantments/damage/unbreakable) are exposed; arbitrary components stay native. */
	private static CompoundTag legacyView(ItemStack stack) {
		CompoundTag legacy = new CompoundTag();
		ListTag enchantments = new ListTag();
		var live = net.minecraft.world.item.enchantment.EnchantmentHelper
				.getEnchantmentsForCrafting(stack);
		for (var entry : live.entrySet()) {
			var id = entry.getKey().unwrapKey().map(k -> k.identifier()).orElse(null);
			if (id == null) continue;
			CompoundTag enchantment = new CompoundTag();
			enchantment.putString("id", id.toString());
			enchantment.putInt("lvl", entry.getIntValue());
			enchantments.add(enchantment);
		}
		if (!enchantments.isEmpty()) {
			// books keep their enchantments in StoredEnchantments in the legacy format
			legacy.put(stack.is(net.minecraft.world.item.Items.ENCHANTED_BOOK)
					? "StoredEnchantments" : "Enchantments", enchantments);
		}
		// include 0: {Damage:0} is the only way to require an UNDAMAGED item, and the
		// native component map omits a zero value
		if (stack.isDamageableItem()) legacy.putInt("Damage", stack.getDamageValue());
		if (stack.get(net.minecraft.core.component.DataComponents.UNBREAKABLE) != null) {
			legacy.putByte("Unbreakable", (byte) 1);
		}
		return legacy;
	}

	public static boolean contains(Tag live, Tag filter) {
		if (filter == null) return true;
		if (filter instanceof CompoundTag filterCompound) {
			if (!(live instanceof CompoundTag liveCompound)) return false;
			for (String key : filterCompound.keySet()) {
				if (!liveCompound.contains(key)) return false;
				if (!contains(liveCompound.get(key), filterCompound.get(key))) return false;
			}
			return true;
		}
		if (filter instanceof ListTag filterList) {
			if (!(live instanceof ListTag liveList)) return false;
			// unordered subset, but every filter element consumes a DISTINCT live element:
			// [x,x] cannot match a one-element live list
			boolean[] used = new boolean[liveList.size()];
			for (int i = 0; i < filterList.size(); i++) {
				Tag wanted = filterList.get(i);
				boolean found = false;
				for (int j = 0; j < liveList.size(); j++) {
					if (!used[j] && contains(liveList.get(j), wanted)) {
						used[j] = true;
						found = true;
						break;
					}
				}
				if (!found) return false;
			}
			return true;
		}
		return sameValue(live, filter);
	}

	private static boolean sameValue(Tag live, Tag filter) {
		if (live instanceof net.minecraft.nbt.NumericTag a
				&& filter instanceof net.minecraft.nbt.NumericTag b) {
			boolean ai = isIntegral(a);
			boolean bi = isIntegral(b);
			if (ai && bi) return a.longValue() == b.longValue();
			double da = a.doubleValue();
			double db = b.doubleValue();
			if (da == 0.0) da = 0.0;
			if (db == 0.0) db = 0.0;
			return Double.compare(da, db) == 0;
		}
		return filter.equals(live);
	}

	private static boolean isIntegral(net.minecraft.nbt.NumericTag tag) {
		return tag instanceof net.minecraft.nbt.ByteTag
				|| tag instanceof net.minecraft.nbt.ShortTag
				|| tag instanceof net.minecraft.nbt.IntTag
				|| tag instanceof net.minecraft.nbt.LongTag;
	}

	private McNbt() {}
}
