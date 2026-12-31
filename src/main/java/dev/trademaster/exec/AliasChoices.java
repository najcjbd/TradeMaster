package dev.trademaster.exec;

import net.minecraft.resources.ResourceLocation;
import org.jetbrains.annotations.Nullable;

import java.util.HashMap;
import java.util.Map;

/**
 * Resolves the manual "who owns this ambiguous deduction name" choices from
 * {@code naming.aliasChoices}. The deduction index keys aliases/display names after
 * {@link EnchantmentNamer#sanitizeAlias} + {@link EnchantmentNamer#canonical}, while
 * registry paths and recorded history names use the canonical raw text; both forms
 * are accepted here so a hand-written choice matches either source.
 */
public final class AliasChoices {

	public static Map<String, ResourceLocation> canonical(Map<String, ResourceLocation> raw) {
		Map<String, ResourceLocation> out = new HashMap<>();
		if (raw == null) return out;
		Map<String, ResourceLocation> classOwner = new HashMap<>();
		java.util.Set<String> ambiguous = new java.util.HashSet<>();
		for (Map.Entry<String, ResourceLocation> entry : raw.entrySet()) {
			String key = entry.getKey();
			ResourceLocation id = entry.getValue();
			if (key == null || key.isBlank() || id == null) continue;
			String rawKey = EnchantmentNamer.canonical(key);
			String aliasKey = EnchantmentNamer.canonical(EnchantmentNamer.sanitizeAlias(key));
			String rep = EnchantmentNamer.canonical(EnchantmentNamer.sanitizeAlias(rawKey));
			if (ambiguous.contains(rep)) continue;
			ResourceLocation existing = classOwner.get(rep);
			if (existing != null && !existing.equals(id)) {
				// two hand-written keys normalize to the same name with different owners:
				// the WHOLE raw/sanitized equivalence class is ambiguous, so remove every
				// stored spelling (not just the colliding one) and keep it unset
				ambiguous.add(rep);
				classOwner.remove(rep);
				out.entrySet().removeIf(e -> EnchantmentNamer.canonical(
						EnchantmentNamer.sanitizeAlias(e.getKey())).equals(rep));
				continue;
			}
			classOwner.put(rep, id);
			out.put(rawKey, id);
			out.put(aliasKey, id);
		}
		return out;
	}

	/** The chosen owner for a raw display/history name, or null when unset. */
	public static @Nullable ResourceLocation resolve(String name, Map<String, ResourceLocation> raw) {
		if (name == null || raw == null || raw.isEmpty()) return null;
		Map<String, ResourceLocation> canonical = canonical(raw);
		ResourceLocation id = canonical.get(EnchantmentNamer.canonical(name));
		return id != null ? id : canonical.get(
				EnchantmentNamer.canonical(EnchantmentNamer.sanitizeAlias(name)));
	}

	private AliasChoices() {}
}
