package dev.trademaster.exec;

import dev.trademaster.compat.McIds;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class AliasChoicesTest {

	private static final ResourceLocation GOOD = McIds.mc("test_good");

	@Test
	void rawAndAliasFormsResolveToTheChosenOwner() {
		Map<String, ResourceLocation> raw = Map.of("Fire 5", GOOD);
		Map<String, ResourceLocation> canonical = AliasChoices.canonical(raw);
		assertEquals(GOOD, canonical.get("Fire 5"));
		String aliasForm = EnchantmentNamer.sanitizeAlias("Fire 5");
		assertNotEquals("Fire 5", aliasForm);
		assertEquals(GOOD, canonical.get(EnchantmentNamer.canonical(aliasForm)));
		assertEquals(GOOD, AliasChoices.resolve("Fire 5", raw));
		assertEquals(GOOD, AliasChoices.resolve(aliasForm, raw));
	}

	@Test
	void duplicateCanonicalNamesWithDifferentOwnersAreAmbiguous() {
		java.util.Map<String, ResourceLocation> raw = new java.util.LinkedHashMap<>();
		raw.put("Diamond  Sword", GOOD);
		raw.put("Diamond Sword", McIds.mc("other_good"));
		assertNull(AliasChoices.resolve("Diamond Sword", raw));
		assertNull(AliasChoices.resolve("Diamond  Sword", raw));
	}

	@Test
	void unknownNamesAndStaleEntriesAreIgnored() {
		assertNull(AliasChoices.resolve("missing", Map.of("other", GOOD)));
		assertNull(AliasChoices.resolve(null, Map.of("other", GOOD)));
		assertNull(AliasChoices.resolve("other", Map.of()));
	}

	@Test
	void rawAndSanitizedSpellingCollisionLeavesBothUnresolved() {
		java.util.Map<String, ResourceLocation> raw = new java.util.LinkedHashMap<>();
		raw.put("Fire 5", McIds.mc("owner_a"));
		raw.put("Fire ⁵", McIds.mc("owner_b"));
		assertNull(AliasChoices.resolve("Fire 5", raw));
		assertNull(AliasChoices.resolve("Fire ⁵", raw));
		assertEquals(0, AliasChoices.canonical(raw).size());
		java.util.Map<String, ResourceLocation> reversed = new java.util.LinkedHashMap<>();
		reversed.put("Fire ⁵", McIds.mc("owner_b"));
		reversed.put("Fire 5", McIds.mc("owner_a"));
		assertNull(AliasChoices.resolve("Fire 5", reversed));
		assertNull(AliasChoices.resolve("Fire ⁵", reversed));
		assertEquals(0, AliasChoices.canonical(reversed).size());
	}
}
