package dev.trademaster.config;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.trademaster.testutil.McTest;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The config file round-trip. Combines several sections in one document, because the
 * interesting failures (a section reader clearing a sibling's state, a hand-written key
 * being dropped on save) only appear when features share the file.
 */
class ConfigRoundTripTest {

	private JsonObject snapshot;

	@BeforeAll
	static void boot() {
		McTest.boot();
	}

	@BeforeEach
	void snap() {
		snapshot = ConfigTest.snapshot();
	}

	@AfterEach
	void restore() {
		ConfigTest.restore(snapshot);
	}

	private TradeMasterConfig c() {
		return TradeMasterConfig.INSTANCE;
	}

	private JsonObject parse(String json) {
		return JsonParser.parseString(json).getAsJsonObject();
	}

	@Test
	void compatibleWithVisibleTradersDefaultsOnAndRoundTrips() {
		assertTrue(TradeMasterConfig.defaults().compatibleWithVisibleTraders);

		c().compatibleWithVisibleTraders = false;
		JsonObject root = ConfigTest.write(c());
		assertFalse(root.getAsJsonObject("mechanism").get("compatibleWithVisibleTraders").getAsBoolean());

		c().compatibleWithVisibleTraders = true;
		ConfigTest.read(c(), root);
		assertFalse(c().compatibleWithVisibleTraders);

		// an absent key keeps the CURRENT value (the loader's fallback convention)
		c().compatibleWithVisibleTraders = true;
		ConfigTest.read(c(), parse("{\"mechanism\":{}}"));
		assertTrue(c().compatibleWithVisibleTraders);
		c().compatibleWithVisibleTraders = false;
		ConfigTest.read(c(), parse("{\"mechanism\":{}}"));
		assertFalse(c().compatibleWithVisibleTraders);
	}

	@Test
	void discountedPriceAsSalePriceRoundTripsAndDefaultsOff() {
		assertFalse(TradeMasterConfig.defaults().discountedPriceAsSalePrice);

		c().discountedPriceAsSalePrice = true;
		JsonObject root = ConfigTest.write(c());
		assertEquals(3, root.get("configVersion").getAsInt());
		assertTrue(root.getAsJsonObject("mechanism").get("discountedPriceAsSalePrice").getAsBoolean());
		// downgrade compatibility mirror: older builds read the INVERSE key
		assertFalse(root.getAsJsonObject("mechanism").get("basePriceAsSalePrice").getAsBoolean());

		// the mirror in the other direction too
		c().discountedPriceAsSalePrice = false;
		JsonObject baseRoot = ConfigTest.write(c());
		assertFalse(baseRoot.getAsJsonObject("mechanism").get("discountedPriceAsSalePrice").getAsBoolean());
		assertTrue(baseRoot.getAsJsonObject("mechanism").get("basePriceAsSalePrice").getAsBoolean());

		// absent keys keep the CURRENT value (the loader's fallback convention); the
		// model default itself is false
		c().discountedPriceAsSalePrice = true;
		ConfigTest.read(c(), parse("{\"mechanism\":{}}"));
		assertTrue(c().discountedPriceAsSalePrice);

		ConfigTest.read(c(), root);
		assertTrue(c().discountedPriceAsSalePrice);

		// migration from the old "base price as sale" option
		c().discountedPriceAsSalePrice = true;
		ConfigTest.read(c(), parse("{\"mechanism\":{\"basePriceAsSalePrice\":true}}"));
		assertFalse(c().discountedPriceAsSalePrice);
		c().discountedPriceAsSalePrice = false;
		ConfigTest.read(c(), parse("{\"mechanism\":{\"basePriceAsSalePrice\":false}}"));
		assertTrue(c().discountedPriceAsSalePrice);

		// a pre-v2 file with disagreeing keys: the old key (last written by a
		// downgraded build) wins
		c().discountedPriceAsSalePrice = true;
		ConfigTest.read(c(), parse("{\"configVersion\":1,\"mechanism\":{"
				+ "\"discountedPriceAsSalePrice\":false,\"basePriceAsSalePrice\":true}}"));
		assertFalse(c().discountedPriceAsSalePrice);
		// v2: the new key wins
		c().discountedPriceAsSalePrice = false;
		ConfigTest.read(c(), parse("{\"configVersion\":2,\"mechanism\":{"
				+ "\"discountedPriceAsSalePrice\":true,\"basePriceAsSalePrice\":true}}"));
		assertTrue(c().discountedPriceAsSalePrice);
		// a malformed new key falls back to the old key
		c().discountedPriceAsSalePrice = false;
		ConfigTest.read(c(), parse("{\"configVersion\":2,\"mechanism\":{"
				+ "\"discountedPriceAsSalePrice\":null,\"basePriceAsSalePrice\":false}}"));
		assertTrue(c().discountedPriceAsSalePrice);
		// a flat root (no mechanism section) still migrates the old key
		c().discountedPriceAsSalePrice = false;
		ConfigTest.read(c(), parse("{\"configVersion\":1,\"basePriceAsSalePrice\":false}"));
		assertTrue(c().discountedPriceAsSalePrice);
		// a v2 file carrying ONLY the old key still migrates (downgrade/upgrade mix)
		c().discountedPriceAsSalePrice = false;
		ConfigTest.read(c(), parse("{\"configVersion\":2,\"mechanism\":{\"basePriceAsSalePrice\":false}}"));
		assertTrue(c().discountedPriceAsSalePrice);
		// a v1 file carrying ONLY the new key still reads it
		c().discountedPriceAsSalePrice = false;
		ConfigTest.read(c(), parse("{\"configVersion\":1,\"mechanism\":{\"discountedPriceAsSalePrice\":true}}"));
		assertTrue(c().discountedPriceAsSalePrice);
		// a malformed old key must not override a valid new one
		c().discountedPriceAsSalePrice = false;
		ConfigTest.read(c(), parse("{\"configVersion\":2,\"mechanism\":{"
				+ "\"discountedPriceAsSalePrice\":true,\"basePriceAsSalePrice\":\"yes\"}}"));
		assertTrue(c().discountedPriceAsSalePrice);
		// string booleans are readable too (readBool accepts "true"/"false")
		c().discountedPriceAsSalePrice = false;
		ConfigTest.read(c(), parse("{\"configVersion\":1,\"mechanism\":{\"basePriceAsSalePrice\":\"false\"}}"));
		assertTrue(c().discountedPriceAsSalePrice);
		c().discountedPriceAsSalePrice = false;
		ConfigTest.read(c(), parse("{\"configVersion\":2,\"mechanism\":{"
				+ "\"discountedPriceAsSalePrice\":\"true\",\"basePriceAsSalePrice\":true}}"));
		assertTrue(c().discountedPriceAsSalePrice);
	}

	@Test
	void villagersSectionIsWrittenAndRead() {
		c().workBlockId = "minecraft:composter";
		c().professionId = "minecraft:farmer";

		JsonObject root = ConfigTest.write(c());
		JsonObject villagers = root.getAsJsonObject("villagers");
		assertEquals("minecraft:composter", villagers.get("workBlock").getAsString());
		assertEquals("minecraft:farmer", villagers.get("profession").getAsString());

		// wipe, then read it back
		c().workBlockId = "minecraft:lectern";
		c().professionId = "minecraft:librarian";
		ConfigTest.read(c(), root);
		assertEquals("minecraft:composter", c().workBlockId);
		assertEquals("minecraft:farmer", c().professionId);
	}

	@Test
	void villagersIdsAreNormalisedOnRead() {
		ConfigTest.read(c(), parse("{\"villagers\":{\"workBlock\":\"COMPOSTER\",\"profession\":\"Farmer\"}}"));
		assertEquals("minecraft:composter", c().workBlockId);
		assertEquals("minecraft:farmer", c().professionId);
	}

	@Test
	void blankVillagerIdKeepsCurrentValue() {
		c().workBlockId = "minecraft:barrel";
		ConfigTest.read(c(), parse("{\"villagers\":{\"workBlock\":\"  \",\"profession\":\"\"}}"));
		assertEquals("minecraft:barrel", c().workBlockId);
		assertEquals("minecraft:librarian", c().professionId);
	}

	@Test
	void positionsIncludingDispenserRoundTrip() {
		c().enterWorldScope("sp:rig", Identifier.withDefaultNamespace("overworld"));
		c().lecternPos = new BlockPos(14, -60, 8);
		c().summonButtonPos = new BlockPos(17, -58, 8);
		c().sendAwayButtonPos = new BlockPos(15, -60, 8);
		c().dispenserPos = new BlockPos(17, -58, 7);
		c().grindstonePos = new BlockPos(18, -58, 8);
		c().chestPositions.clear();
		c().addChest(new BlockPos(14, -60, 11));

		JsonObject root = ConfigTest.write(c());
		JsonArray profiles = root.getAsJsonArray("worldProfiles");
		assertEquals(1, profiles.size());
		JsonObject profile = profiles.get(0).getAsJsonObject();
		assertEquals("sp:rig", profile.get("world").getAsString());
		assertEquals("minecraft:overworld", profile.get("dimension").getAsString());
		JsonObject positions = profile.getAsJsonObject("positions");
		assertEquals(3, positions.getAsJsonArray("dispenser").size());
		assertEquals(7, positions.getAsJsonArray("dispenser").get(2).getAsInt());
		assertEquals(-58, profile.getAsJsonArray("grindstonePos").get(1).getAsInt());

		c().lecternPos = null;
		c().dispenserPos = null;
		c().grindstonePos = null;
		c().chestPositions.clear();
		ConfigTest.read(c(), root);
		assertFalse(c().hasActiveWorldScope());
		assertNull(c().lecternPos);
		assertEquals(1, c().worldProfiles.size());
		c().enterWorldScope("sp:rig", Identifier.withDefaultNamespace("overworld"));
		assertEquals(new BlockPos(14, -60, 8), c().lecternPos);
		assertEquals(new BlockPos(17, -58, 7), c().dispenserPos);
		assertEquals(new BlockPos(18, -58, 8), c().grindstonePos);
		assertEquals(List.of(new BlockPos(14, -60, 11)), c().chestPositions);
	}

	@Test
	void nullDispenserRoundTripsAsNull() {
		c().enterWorldScope("sp:rig", Identifier.withDefaultNamespace("overworld"));
		c().lecternPos = new BlockPos(1, 2, 3);
		c().dispenserPos = null;
		JsonObject root = ConfigTest.write(c());
		JsonObject profile = root.getAsJsonArray("worldProfiles").get(0).getAsJsonObject();
		assertTrue(profile.getAsJsonObject("positions").get("dispenser").isJsonNull());
		ConfigTest.read(c(), root);
		c().enterWorldScope("sp:rig", Identifier.withDefaultNamespace("overworld"));
		assertNull(c().dispenserPos);
	}

	@Test
	void anOverCappedAirListIsTruncatedToTheCapWithTheSentinel() {
		StringBuilder json = new StringBuilder("{\"offers\":{\"airItems\":[");
		for (int i = 0; i < TradeMasterConfig.MAX_AIR_ITEMS; i++) {
			if (i > 0) json.append(',');
			json.append("\"mod:item").append(i).append('"');
		}
		json.append("]}}");
		ConfigTest.read(c(), parse(json.toString()));
		assertEquals(TradeMasterConfig.MAX_AIR_ITEMS, c().airItems.size());
		assertTrue(c().airItems.contains("minecraft:air"));
	}

	@Test
	void airItemsAreNormalisedAndDeduped() {
		ConfigTest.read(c(), parse("{\"offers\":{\"airItems\":[\"AIR\",\"minecraft:air\",\"\",\"  \",\"minecraft:void_air\"]}}"));
		assertEquals(List.of("minecraft:air", "minecraft:void_air"), c().airItems);
	}

	@Test
	void safeTpDefaultsOnAndRoundTrips() {
		assertTrue(TradeMasterConfig.defaults().safeTp);
		c().safeTp = false;
		JsonObject root = ConfigTest.write(c());
		assertFalse(root.getAsJsonObject("antiCheat").get("safeTp").getAsBoolean());
		c().safeTp = true;
		ConfigTest.read(c(), root);
		assertFalse(c().safeTp);
	}

	@Test
	void autoEatDefaultsOnAndRoundTrips() {
		assertTrue(TradeMasterConfig.defaults().autoEat);
		assertEquals(14, TradeMasterConfig.defaults().autoEatThreshold);

		c().autoEat = false;
		c().autoEatThreshold = 7;
		JsonObject root = ConfigTest.write(c());
		assertFalse(root.getAsJsonObject("antiCheat").get("autoEat").getAsBoolean());
		assertEquals(7, root.getAsJsonObject("antiCheat").get("autoEatThreshold").getAsInt());

		c().autoEat = true;
		c().autoEatThreshold = 14;
		ConfigTest.read(c(), root);
		assertFalse(c().autoEat);
		assertEquals(7, c().autoEatThreshold);

		c().autoEatThreshold = 7;
		ConfigTest.read(c(), parse("{\"antiCheat\":{\"autoEatThreshold\":99}}"));
		assertEquals(19, c().autoEatThreshold);
	}

	@Test
	void worldProfilesStayIsolatedAcrossWorldsAndDimensions() {
		c().enterWorldScope("sp:world_a", Identifier.withDefaultNamespace("overworld"));
		c().lecternPos = new BlockPos(1, 2, 3);
		c().dispenserPos = new BlockPos(4, 5, 6);
		c().addChest(new BlockPos(7, 8, 9));
		c().villagerSphereRadius = 12;

		c().enterWorldScope("sp:world_b", Identifier.withDefaultNamespace("overworld"));
		assertNull(c().lecternPos);
		assertNull(c().dispenserPos);
		assertTrue(c().chestPositions.isEmpty());
		assertEquals(8, c().villagerSphereRadius);
		c().lecternPos = new BlockPos(20, 30, 40);

		c().enterWorldScope("sp:world_a", Identifier.withDefaultNamespace("the_nether"));
		assertNull(c().lecternPos);
		assertNull(c().dispenserPos);

		c().enterWorldScope("sp:world_a", Identifier.withDefaultNamespace("overworld"));
		assertEquals(new BlockPos(1, 2, 3), c().lecternPos);
		assertEquals(new BlockPos(4, 5, 6), c().dispenserPos);
		assertEquals(List.of(new BlockPos(7, 8, 9)), c().chestPositions);
		assertEquals(12, c().villagerSphereRadius);

		JsonObject root = ConfigTest.write(c());
		assertEquals(2, root.getAsJsonArray("worldProfiles").size());
		ConfigTest.read(c(), root);
		assertEquals(2, c().worldProfiles.size());
		c().enterWorldScope("sp:world_b", Identifier.withDefaultNamespace("overworld"));
		assertEquals(new BlockPos(20, 30, 40), c().lecternPos);
		c().enterWorldScope("sp:world_a", Identifier.withDefaultNamespace("the_nether"));
		assertNull(c().lecternPos);
	}

	@Test
	void legacyPositionsWaitForAssignmentAndSurviveReload() {
		JsonObject legacy = parse("""
				{"configVersion":2,
				 "positions":{"lectern":[14,-60,8],"dispenser":[17,-58,7],"chests":[[14,-60,11]],
				   "villagerSphereRadius":10},
				 "grindstone":{"pos":[18,-58,8]}}""");
		ConfigTest.read(c(), legacy);
		assertTrue(c().hasLegacyPending());
		assertNull(c().lecternPos);
		assertEquals(new BlockPos(14, -60, 8), c().legacyPendingProfile.lecternPos);
		assertEquals(new BlockPos(18, -58, 8), c().legacyPendingProfile.grindstonePos);

		// pending survives a save/reload before the player decides
		JsonObject saved = ConfigTest.write(c());
		assertTrue(saved.has("legacyPendingPositions"));
		assertTrue(saved.getAsJsonArray("worldProfiles").isEmpty());
		ConfigTest.read(c(), saved);
		assertTrue(c().hasLegacyPending());
		assertEquals(new BlockPos(17, -58, 7), c().legacyPendingProfile.dispenserPos);

		// assigning binds them only to the current world; a new world stays blank
		c().enterWorldScope("sp:world_a", Identifier.withDefaultNamespace("overworld"));
		assertTrue(c().assignLegacyPendingToActiveWorld());
		assertFalse(c().hasLegacyPending());
		assertEquals(new BlockPos(14, -60, 8), c().lecternPos);
		assertEquals(List.of(new BlockPos(14, -60, 11)), c().chestPositions);
		c().enterWorldScope("sp:world_b", Identifier.withDefaultNamespace("overworld"));
		assertNull(c().lecternPos);
		assertNull(c().dispenserPos);
		assertNull(c().grindstonePos);

		// discard clears pending and writes no legacy block
		JsonObject root = ConfigTest.write(c());
		assertFalse(root.has("legacyPendingPositions"));
	}

	@Test
	void profileUnknownKeysSurviveASaveAndLegacyMirrorFallsBack() {
		JsonObject root = parse("""
				{"configVersion":3,
				 "worldProfiles":[{"world":"sp:rig","dimension":"minecraft:overworld","note":"keep",
				   "positions":{"lectern":[1,2,3],"future":7}}],
				 "legacyPendingPositions":{"extra":"p",
				   "positions":{"lectern":[4,5,6],"pendingExtra":9}}}""");
		ConfigTest.read(c(), root);
		assertTrue(c().hasLegacyPending());
		ConfigTest.writeInto(c(), root);
		JsonObject profile = root.getAsJsonArray("worldProfiles").get(0).getAsJsonObject();
		assertEquals("keep", profile.get("note").getAsString());
		assertEquals(7, profile.getAsJsonObject("positions").get("future").getAsInt());
		JsonObject pending = root.getAsJsonObject("legacyPendingPositions");
		assertEquals("p", pending.get("extra").getAsString());
		assertEquals(9, pending.getAsJsonObject("positions").get("pendingExtra").getAsInt());

		// joining a fresh world must not replace the legacy mirror with blank fields
		c().enterWorldScope("sp:fresh", Identifier.withDefaultNamespace("overworld"));
		JsonObject saved = ConfigTest.write(c());
		assertEquals(4, saved.getAsJsonObject("positions").getAsJsonArray("lectern").get(0).getAsInt());
	}

	@Test
	void downgradedRootEditsAreReconciledOnUpgrade() {
		JsonObject same = parse("""
				{"configVersion":2,
				 "worldProfiles":[{"world":"sp:rig","dimension":"minecraft:overworld",
				   "positions":{"lectern":[1,2,3]}}],
				 "positions":{"lectern":[1,2,3]}}""");
		ConfigTest.read(c(), same);
		assertEquals(1, c().worldProfiles.size());
		assertFalse(c().hasLegacyPending());

		JsonObject edited = parse("""
				{"configVersion":2,
				 "worldProfiles":[{"world":"sp:rig","dimension":"minecraft:overworld",
				   "positions":{"lectern":[1,2,3]}}],
				 "positions":{"lectern":[9,9,9]}}""");
		ConfigTest.read(c(), edited);
		assertTrue(c().hasLegacyPending());
		assertEquals(new BlockPos(9, 9, 9), c().legacyPendingProfile.lecternPos);
		assertEquals(1, c().worldProfiles.size());
	}

	@Test
	void legacyPositionsCanBeDiscarded() {
		JsonObject legacy = parse("{\"positions\":{\"lectern\":[1,2,3]}}");
		ConfigTest.read(c(), legacy);
		assertTrue(c().hasLegacyPending());
		c().enterWorldScope("sp:world_a", Identifier.withDefaultNamespace("overworld"));
		assertTrue(c().discardLegacyPending());
		assertFalse(c().hasLegacyPending());
		assertNull(c().lecternPos);
		assertTrue(c().worldProfiles.isEmpty());
		assertFalse(ConfigTest.write(c()).has("legacyPendingPositions"));
	}

	@Test
	void pendingUnprovenRoundTripsAndClears() {
		c().pendingUnproven.clear();
		TradeMasterConfig.PendingUnproven first = c().pendingUnprovenEntry("sp:rig", Identifier.withDefaultNamespace("overworld"));
		first.targets.add(Identifier.withDefaultNamespace("sharpness"));
		first.targets.add(Identifier.withDefaultNamespace("mending"));
		JsonObject root = ConfigTest.write(c());
		JsonObject pending = root.getAsJsonObject("pendingUnproven");
		assertEquals("sp:rig", pending.get("world").getAsString());
		assertEquals("minecraft:overworld", pending.get("dimension").getAsString());
		assertTrue(pending.getAsJsonArray("targets").toString().contains("minecraft:sharpness"));

		c().pendingUnproven.clear();
		ConfigTest.read(c(), root);
		assertEquals(1, c().pendingUnproven.size());
		TradeMasterConfig.PendingUnproven read = c().pendingUnproven.get(0);
		assertEquals(2, read.targets.size());
		assertEquals(Identifier.withDefaultNamespace("overworld"), read.dimension);
		assertEquals("sp:rig", read.world);

		// a second world/dimension gets its own entry; neither may retarget the other
		TradeMasterConfig.PendingUnproven second = c().pendingUnprovenEntry("sp:other", Identifier.withDefaultNamespace("the_nether"));
		second.targets.add(Identifier.withDefaultNamespace("unbreaking"));
		root = ConfigTest.write(c());
		JsonObject wrapper = root.getAsJsonObject("pendingUnproven");
		assertEquals(2, wrapper.getAsJsonArray("entries").size());
		c().pendingUnproven.clear();
		ConfigTest.read(c(), root);
		assertEquals(2, c().pendingUnproven.size());
		TradeMasterConfig.PendingUnproven loadedFirst = c().pendingUnproven.get(0);
		TradeMasterConfig.PendingUnproven loadedSecond = c().pendingUnproven.get(1);
		assertTrue(TradeMasterConfig.pendingUnprovenAppliesHere(loadedFirst, "sp:rig", Identifier.withDefaultNamespace("overworld")));
		assertFalse(TradeMasterConfig.pendingUnprovenAppliesHere(loadedFirst, "sp:rig", Identifier.withDefaultNamespace("the_nether")));
		assertFalse(TradeMasterConfig.pendingUnprovenAppliesHere(loadedSecond, "sp:rig", Identifier.withDefaultNamespace("overworld")));
		assertTrue(TradeMasterConfig.pendingUnprovenAppliesHere(loadedSecond, "sp:other", Identifier.withDefaultNamespace("the_nether")));
		assertTrue(TradeMasterConfig.pendingUnprovenAppliesHere(loadedFirst, null, Identifier.withDefaultNamespace("overworld")));

		// legacy single-object shape is still accepted
		JsonObject legacyRoot = new JsonObject();
		JsonObject legacy = new JsonObject();
		legacy.addProperty("world", "sp:old");
		legacy.addProperty("dimension", "minecraft:overworld");
		JsonArray legacyTargets = new JsonArray();
		legacyTargets.add("minecraft:protection");
		legacy.add("targets", legacyTargets);
		legacyRoot.add("pendingUnproven", legacy);
		c().pendingUnproven.clear();
		ConfigTest.read(c(), legacyRoot);
		assertEquals(1, c().pendingUnproven.size());
		assertTrue(c().pendingUnproven.get(0).targets.contains(Identifier.withDefaultNamespace("protection")));

		c().pendingUnproven.clear();
		assertFalse(ConfigTest.write(c()).has("pendingUnproven"));
	}

	@Test
	void aliasChoicesRoundTrip() {
		c().aliasChoices.clear();
		c().aliasChoices.put("diamond sword", Identifier.withDefaultNamespace("trade_good"));
		JsonObject root = ConfigTest.write(c());
		assertEquals("minecraft:trade_good", root.getAsJsonObject("naming")
				.getAsJsonObject("aliasChoices").get("diamond sword").getAsString());
		c().aliasChoices.clear();
		ConfigTest.read(c(), root);
		assertEquals(Identifier.withDefaultNamespace("trade_good"),
				c().aliasChoices.get("diamond sword"));
	}

	@Test
	void rawInvalidEnchantFilterSurvivesALegacyResultEdit() {
		JsonObject root = parse("""
				{"offers":{"goods":[{"result":"minecraft:diamond_sword",
				  "enchantments":["minecraft:sharpness:3..1"]}]}}
				""");
		ConfigTest.read(c(), root);
		GoodSpec edited = c().goods.get(0)
				.withResult(Identifier.withDefaultNamespace("barrel"));
		c().goods.set(0, edited);
		ConfigTest.writeInto(c(), root);
		JsonObject written = root.getAsJsonObject("offers")
				.getAsJsonArray("goods").get(0).getAsJsonObject();
		assertEquals("minecraft:barrel", written.get("result").getAsString());
		assertTrue(written.getAsJsonArray("enchantments").toString().contains("sharpness:3..1"));

		c().goods.clear();
		ConfigTest.read(c(), root);
		assertEquals(Identifier.withDefaultNamespace("barrel"), c().goods.get(0).result());
		assertTrue(c().goods.get(0).filterInvalid());
		assertFalse(c().goods.get(0).filterValid());
	}

	@Test
	void invalidGoodEnchantmentTokenMarksTheWholeFilterUnusableAndIsPreserved() {
		JsonObject root = parse("""
				{"offers":{"goods":[{"id":"trademaster:bad","result":"minecraft:diamond_sword",
				  "enchantments":["minecraft:sharpness:3..1","minecraft:mending"],
				  "excludeEnchantments":["minecraft:fire_aspect"]}]}}
				""");
		ConfigTest.read(c(), root);
		assertEquals(1, c().goods.size());
		GoodSpec bad = c().goods.get(0);
		assertEquals("trademaster:bad", bad.id().toString());
		assertFalse(bad.filterValid());
		assertTrue(bad.filterInvalid());

		ConfigTest.writeInto(c(), root);
		JsonObject written = root.getAsJsonObject("offers")
				.getAsJsonArray("goods").get(0).getAsJsonObject();
		assertTrue(written.getAsJsonArray("enchantments").toString().contains("sharpness:3..1"));
		assertTrue(written.getAsJsonArray("excludeEnchantments").toString().contains("fire_aspect"));
	}

	@Test
	void objectEnchantmentFormsHonourAtLeastAndExplicitRanges() {
		JsonObject root = parse("""
				{"offers":{"goods":[{"result":"minecraft:diamond_sword","enchantments":[
				  {"id":"minecraft:sharpness","level":5,"atLeast":true},
				  {"id":"minecraft:mending","minLevel":1,"maxLevel":2},
				  {"id":"minecraft:unbreaking","level":0}]}]}}
				""");
		ConfigTest.read(c(), root);
		assertEquals(1, c().goods.size());
		GoodSpec good = c().goods.get(0);
		assertTrue(good.filterValid());
		assertEquals(List.of(5, 1, 0), good.filterEnchantments().stream()
				.map(GoodSpec.GoodEnchant::minLevel).toList());
		assertEquals(List.of(0, 2, 0), good.filterEnchantments().stream()
				.map(GoodSpec.GoodEnchant::maxLevel).toList());
		assertTrue(good.filterEnchantments().get(2).absent());
	}

	@Test
	void wrongTypedNestedLevelFieldsMarkTheFilterInvalid() {
		for (String entry : java.util.List.of(
				"{\"id\":\"minecraft:mending\",\"level\":\"high\"}",
				"{\"id\":\"minecraft:sharpness\",\"minLevel\":\"x\"}",
				"{\"id\":\"minecraft:sharpness\",\"atLeast\":\"yes\"}",
				"{\"id\":\"minecraft:sharpness\",\"level\":true}")) {
			ConfigTest.read(c(), parse("{\"offers\":{\"goods\":[{\"result\":\"minecraft:diamond_sword\","
					+ "\"enchantments\":[" + entry + "]}]}}"));
			assertFalse(c().goods.get(0).filterValid(), entry);
			assertTrue(c().goods.get(0).filterInvalid(), entry);
		}
	}

	@Test
	void wrongTypedEnchantmentFieldMarksTheGoodUnusable() {
		JsonObject root = parse("""
				{"offers":{"goods":[{"result":"minecraft:diamond_sword",
				  "enchantments":"minecraft:mending"}]}}
				""");
		ConfigTest.read(c(), root);
		assertFalse(c().goods.get(0).filterValid());
		assertTrue(c().goods.get(0).filterInvalid());
		ConfigTest.writeInto(c(), root);
		c().goods.clear();
		ConfigTest.read(c(), root);
		assertFalse(c().goods.get(0).filterValid());
		assertTrue(c().goods.get(0).filterInvalid());

		root = parse("""
				{"offers":{"goods":[{"result":"minecraft:diamond_sword",
				  "enchantments":["minecraft:mending",5]}]}}
				""");
		ConfigTest.read(c(), root);
		assertFalse(c().goods.get(0).filterValid());
		assertTrue(c().goods.get(0).filterInvalid());
		ConfigTest.writeInto(c(), root);
		c().goods.clear();
		ConfigTest.read(c(), root);
		assertFalse(c().goods.get(0).filterValid());
	}

	@Test
	void aReversedObjectRangeMarksTheFilterInvalid() {
		JsonObject root = parse("""
				{"offers":{"goods":[{"result":"minecraft:diamond_sword","enchantments":[
				  {"id":"minecraft:sharpness","minLevel":5,"maxLevel":2}]}]}}
				""");
		ConfigTest.read(c(), root);
		GoodSpec good = c().goods.get(0);
		assertFalse(good.filterValid());
	}

	@Test
	void goodsRejectAirAndBookAndAllowSameItemVariants() {
		// air and enchanted-book results are skipped; two entries with the same result
		// are now two variants, each with its own stable key
		ConfigTest.read(c(), parse("""
				{"offers":{"goods":[
				  {"result":"minecraft:air","costs":[]},
				  {"result":"minecraft:enchanted_book","costs":[]},
				  {"result":"minecraft:composter","maxPrice":9,"costs":[]},
				  {"result":"minecraft:composter","maxPrice":1,"costs":[]}
				]}}"""));
		assertEquals(2, c().goods.size());
		GoodSpec good = c().goods.get(0);
		assertEquals(Identifier.withDefaultNamespace("composter"), good.id());
		assertEquals(9, good.maxPrice());
		// a good written with no costs falls back to the "price slot only" default shape
		assertEquals(TradeOfferSpec.EMERALD, good.costs().get(0).item());
		assertEquals(TradeOfferSpec.AIR, good.costs().get(1).item());
		GoodSpec variant = c().goods.get(1);
		assertEquals(Identifier.withDefaultNamespace("composter"), variant.result());
		assertFalse(variant.id().equals(good.id()));
		assertEquals(1, variant.maxPrice());
	}

	@Test
	void goodFilterAndVariantKeyRoundTrip() {
		c().goods.clear();
		Identifier key = Identifier.fromNamespaceAndPath("trademaster", "good_7");
		Identifier result = Identifier.withDefaultNamespace("diamond_sword");
		c().goods.add(new GoodSpec(key, result, 1, true, 30,
				TradeOfferSpec.defaultGoodCosts(), "Excalibur",
				List.of(new GoodSpec.GoodEnchant(Identifier.withDefaultNamespace("sharpness"), 3),
						new GoodSpec.GoodEnchant(Identifier.withDefaultNamespace("mending"), 0),
						GoodSpec.GoodEnchant.present(Identifier.withDefaultNamespace("efficiency"))),
				"{Damage:0}", List.of(GoodSpec.GoodEnchant.present(Identifier.withDefaultNamespace("unbreaking"))), "{Damage:1}"));

		JsonObject root = ConfigTest.write(c());
		JsonObject written = root.getAsJsonObject("offers")
				.getAsJsonArray("goods").get(0).getAsJsonObject();
		assertEquals(key.toString(), written.get("id").getAsString());
		assertEquals("Excalibur", written.get("name").getAsString());
		assertTrue(written.getAsJsonArray("enchantments").toString().contains("sharpness:3"));
		assertTrue(written.getAsJsonArray("enchantments").toString().contains("mending:0"));
		assertTrue(written.getAsJsonArray("enchantments").toString().contains("efficiency"));
		assertEquals("minecraft:unbreaking", written.getAsJsonArray("excludeEnchantments").get(0).getAsString());
		assertEquals("{Damage:0}", written.get("nbt").getAsString());

		c().goods.clear();
		ConfigTest.read(c(), root);
		assertEquals(1, c().goods.size());
		GoodSpec read = c().goods.get(0);
		assertEquals(key, read.id());
		assertEquals(result, read.result());
		assertEquals("Excalibur", read.filterName());
		assertEquals(3, read.filterEnchantments().size());
		assertEquals(3, read.filterEnchantments().get(0).minLevel());
		assertEquals(3, read.filterEnchantments().get(0).maxLevel());
		assertTrue(read.filterEnchantments().get(1).absent());
		assertEquals(1, read.filterEnchantments().get(2).minLevel());
		assertEquals(0, read.filterEnchantments().get(2).maxLevel());
		assertEquals("{Damage:0}", read.filterNbt());
		assertEquals(1, read.excludedEnchantments().size());
		assertEquals("{Damage:1}", read.filterNbtExclude());
		assertTrue(read.filterValid());
	}

	@Test
	void generatedGoodKeysSkipFileTargetsAndSpecs() {
		ConfigTest.read(c(), parse("""
				{"enchantments":{"trademaster:good_1":{"enabled":false,"level":1,"maxPrice":10}},
				 "offers":{"specs":{"trademaster:good_2":{"result":"minecraft:enchanted_book"}},
				   "goods":[{"result":"minecraft:composter"},{"result":"minecraft:composter"},
				     {"result":"minecraft:composter"}]}}"""));
		assertEquals(3, c().goods.size());
		assertEquals(Identifier.withDefaultNamespace("composter"), c().goods.get(0).id());
		assertEquals(Identifier.fromNamespaceAndPath("trademaster", "good_3"), c().goods.get(1).id());
		assertEquals(Identifier.fromNamespaceAndPath("trademaster", "good_4"), c().goods.get(2).id());
	}

	@Test
	void sameResultLegacyGoodsSaveAsDistinctEntries() {
		JsonObject root = parse("""
				{"offers":{"goods":[
				  {"result":"minecraft:composter","maxPrice":9,"costs":[]},
				  {"result":"minecraft:composter","maxPrice":1,"costs":[]}
				]}}""");
		ConfigTest.read(c(), root);
		assertEquals(2, c().goods.size());
		// writeInto merges with the existing root: the claimedLegacy path must not
		// hand the same legacy object to both same-result variants
		ConfigTest.writeInto(c(), root);
		JsonArray saved = root.getAsJsonObject("offers").getAsJsonArray("goods");
		assertEquals(2, saved.size());
		JsonObject first = saved.get(0).getAsJsonObject();
		JsonObject second = saved.get(1).getAsJsonObject();
		assertFalse(first.get("id").getAsString().equals(second.get("id").getAsString()));
		assertEquals(9, first.get("maxPrice").getAsInt());
		assertEquals(1, second.get("maxPrice").getAsInt());
		assertEquals("minecraft:composter", first.get("result").getAsString());
		assertEquals("minecraft:composter", second.get("result").getAsString());
		c().goods.clear();
		ConfigTest.read(c(), root);
		assertEquals(2, c().goods.size());
		assertFalse(c().goods.get(0).id().equals(c().goods.get(1).id()));
		assertEquals(9, c().goods.get(0).maxPrice());
		assertEquals(1, c().goods.get(1).maxPrice());
		assertEquals(Identifier.withDefaultNamespace("composter"), c().goods.get(0).result());
		assertEquals(Identifier.withDefaultNamespace("composter"), c().goods.get(1).result());
	}

	@Test
	void flatRootAliasChoicesIsNotParsedAsAnEnchantmentTarget() {
		c().enchantments.clear();
		c().aliasChoices.clear();
		ConfigTest.read(c(), parse("""
				{"aliasChoices":{"level":"minecraft:sharpness"},
				 "minecraft:sharpness":{"enabled":true,"level":5,"maxPrice":20}}"""));
		assertEquals(1, c().enchantments.size());
		assertTrue(c().enchantments.containsKey(Identifier.withDefaultNamespace("sharpness")));
		assertFalse(c().enchantments.containsKey(Identifier.withDefaultNamespace("aliaschoices")));
		assertEquals(Identifier.withDefaultNamespace("sharpness"), c().aliasChoices.get("level"));
	}

	@Test
	void integerMinValueCannotBypassCoordinateAndDeltaBounds() {
		ConfigTest.read(c(), parse("""
				{"configVersion":3,
				 "worldProfiles":[{"world":"sp:rig","dimension":"minecraft:overworld",
				   "positions":{"lectern":[-2147483648,64,0],"villagerRegionDelta":[-2147483648,0,0]}}]}"""));
		assertEquals(1, c().worldProfiles.size());
		TradeMasterConfig.WorldProfile profile = c().worldProfiles.get(0);
		assertNull(profile.lecternPos);
		assertNull(profile.villagerRegionDelta);

		ConfigTest.read(c(), parse("""
				{"configVersion":3,
				 "worldProfiles":[{"world":"sp:rig","dimension":"minecraft:overworld",
				   "positions":{"villagerRegionDelta":[64,-64,0]}}]}"""));
		assertEquals(new BlockPos(64, -64, 0), c().worldProfiles.get(0).villagerRegionDelta);
	}

	@Test
	void handWrittenUnknownKeysSurviveASave() {
		// a note at the root, a note inside a section, and one nested in a spec entry
		JsonObject root = parse("""
				{
				  "futureTopLevel": {"x": 1},
				  "villagers": {"workBlock":"minecraft:lectern","note":"keep me"},
				  "offers": {"specs": {"minecraft:sharpness": {"enabled":true,"level":5,"maxPrice":20,"futureKey":"keep"}}},
				  "positions": {"lectern":[1,2,3],"futurePos":"keep"}
				}""");
		ConfigTest.read(c(), root);
		ConfigTest.writeInto(c(), root);
		JsonObject written = root;
		assertTrue(written.has("futureTopLevel"));
		assertEquals("keep me", written.getAsJsonObject("villagers").get("note").getAsString());
		assertEquals("keep", written.getAsJsonObject("positions").get("futurePos").getAsString());
		JsonObject spec = written.getAsJsonObject("offers").getAsJsonObject("specs")
				.getAsJsonObject("minecraft:sharpness");
		assertEquals("keep", spec.get("futureKey").getAsString());
	}

	@Test
	void flatRootVillagersObjectIsNotReadAsAnEnchantment() {
		// a pre-sections flat file: "villagers" must be skipped, not parsed as a target id
		ConfigTest.read(c(), parse("""
				{"villagers":{"workBlock":"minecraft:composter"},"minecraft:sharpness":{"enabled":true,"level":5,"maxPrice":20}}"""));
		assertTrue(c().enchantments.containsKey(Identifier.withDefaultNamespace("sharpness")));
		assertFalse(c().enchantments.containsKey(Identifier.withDefaultNamespace("villagers")));
		assertEquals("minecraft:composter", c().workBlockId);
	}

	@Test
	void handEditedValuesAreClampedLikeTheGui() {
		ConfigTest.read(c(), parse("""
				{"mechanism":{"minLockEmeralds":0,"timeoutTicks":"5t","villagerCheckInterval":999999,
				  "lecternHealGrace":"1t","professionHealCap":99},
				 "antiCheat":{"placeDelay":99,"interactDelay":-5},
				 "positions":{"villagerSphereRadius":999}}"""));
		assertEquals(1, c().minLockEmeralds);
		assertEquals(1200, c().timeoutTicks);
		assertEquals(72000, c().villagerCheckInterval);
		assertEquals(20, c().lecternHealGrace);
		assertEquals(20, c().professionHealCap);
		assertEquals(20, c().placeDelay);
		assertEquals(0, c().interactDelay);
		assertTrue(c().hasLegacyPending());
		assertEquals(64, c().legacyPendingProfile.villagerSphereRadius);
	}

	@Test
	void autoDisableWinsOverHuntCheaper() {
		ConfigTest.read(c(), parse("{\"mechanism\":{\"autoDisableAfterLock\":true,\"huntCheaper\":true}}"));
		assertTrue(c().autoDisableAfterLock);
		assertFalse(c().huntCheaper);
	}

	@Test
	void offerSpecRoundTripsWithPositionsPreserved() {
		JsonObject root = parse("""
				{"offers":{"specs":{"minecraft:mending":{"result":"minecraft:enchanted_book",
				  "costs":[{"item":"minecraft:emerald","count":0},{"item":"minecraft:book","count":-1},{"item":"minecraft:diamond","count":3}]}}}}""");
		ConfigTest.read(c(), root);
		TradeOfferSpec spec = c().tradeSpecs.get(Identifier.withDefaultNamespace("mending"));
		assertEquals(3, spec.costs().size());
		assertEquals(3, spec.costs().get(2).count());
		assertEquals(Identifier.withDefaultNamespace("diamond"), spec.costs().get(2).item());

		JsonObject written = ConfigTest.write(c());
		JsonObject costs = written.getAsJsonObject("offers").getAsJsonObject("specs")
				.getAsJsonObject("minecraft:mending");
		assertEquals(3, costs.getAsJsonArray("costs").size());
	}

	@Test
	void specWithNoCostsFallsBackToDefaultShape() {
		ConfigTest.read(c(), parse("{\"offers\":{\"specs\":{\"minecraft:mending\":{\"costs\":[]}}}}"));
		TradeOfferSpec spec = c().tradeSpecs.get(Identifier.withDefaultNamespace("mending"));
		assertEquals(2, spec.costs().size());
		assertEquals(TradeOfferSpec.EMERALD, spec.costs().get(0).item());
		assertEquals(TradeOfferSpec.BOOK, spec.costs().get(1).item());
	}

	@Test
	void nonTradeableProfessionsRoundTrip() {
		c().nonTradeableProfessions.clear();
		c().nonTradeableProfessions.add("minecraft:cleric");
		c().nonTradeableProfessions.add("some_mod:broken_job");

		JsonObject root = ConfigTest.write(c());
		JsonObject villagers = root.getAsJsonObject("villagers");
		assertEquals(2, villagers.getAsJsonArray("nonTradeableProfessions").size());

		c().nonTradeableProfessions.clear();
		ConfigTest.read(c(), root);
		assertEquals(List.of("minecraft:cleric", "some_mod:broken_job"), c().nonTradeableProfessions);
	}

	@Test
	void nonTradeableProfessionsAreNormalisedAndDeduplicatedOnRead() {
		ConfigTest.read(c(),
				parse("{\"villagers\":{\"nonTradeableProfessions\":[\"CLERIC\",\"minecraft:cleric\",\"  \",\"a\"]}}"));
		assertEquals(List.of("minecraft:cleric", "minecraft:a"), c().nonTradeableProfessions);
	}

	@Test
	void anEmptyArrayClearsTheNonTradeableListButAnAbsentOneKeepsIt() {
		c().nonTradeableProfessions.clear();
		c().nonTradeableProfessions.add("minecraft:cleric");
		// a file without the array must keep the list (partial file)
		ConfigTest.read(c(), parse("{\"villagers\":{\"workBlock\":\"minecraft:lectern\"}}"));
		assertEquals(List.of("minecraft:cleric"), c().nonTradeableProfessions);
		// an explicit empty array clears it
		ConfigTest.read(c(), parse("{\"villagers\":{\"nonTradeableProfessions\":[]}}"));
		assertTrue(c().nonTradeableProfessions.isEmpty());
	}

	@Test
	void handWrittenNotesUnderSpecsSurviveASave() {
		JsonObject root = parse("""
				{"offers":{"specs":{"_note":"keep me","minecraft:mending":{"costs":[],"note":"and me"}}}}""");
		ConfigTest.read(c(), root);
		ConfigTest.writeInto(c(), root);
		JsonObject specs = root.getAsJsonObject("offers").getAsJsonObject("specs");
		// the note object (not shaped like an entry) survives
		assertEquals("keep me", specs.get("_note").getAsString());
		// and a note nested inside a real spec entry survives too
		assertEquals("and me", specs.getAsJsonObject("minecraft:mending").get("note").getAsString());
	}

	@Test
	void invalidIncludeFilterDoesNotPolluteExcludeWithMarker() {
		JsonObject root = parse("""
				{"offers":{"goods":[{"result":"minecraft:diamond_sword",
				  "enchantments":"minecraft:mending"}]}}
				""");
		ConfigTest.read(c(), root);
		assertTrue(c().goods.get(0).filterInvalid());
		ConfigTest.writeInto(c(), root);
		JsonObject written = root.getAsJsonObject("offers")
				.getAsJsonArray("goods").get(0).getAsJsonObject();
		assertTrue(written.has("enchantments"));
		assertFalse(written.has("excludeEnchantments"));
		c().goods.clear();
		ConfigTest.read(c(), root);
		assertTrue(c().goods.get(0).filterInvalid());
		assertTrue(c().goods.get(0).excludedEnchantments().isEmpty());
		assertNull(c().goods.get(0).rawExcludeEnchants());
	}

	@Test
	void invalidExcludeFilterDoesNotMarkInclude() {
		JsonObject root = parse("""
				{"offers":{"goods":[{"result":"minecraft:diamond_sword",
				  "excludeEnchantments":"minecraft:mending"}]}}
				""");
		ConfigTest.read(c(), root);
		assertTrue(c().goods.get(0).filterInvalid());
		ConfigTest.writeInto(c(), root);
		JsonObject written = root.getAsJsonObject("offers")
				.getAsJsonArray("goods").get(0).getAsJsonObject();
		assertFalse(written.has("enchantments"));
		assertTrue(written.has("excludeEnchantments"));
		c().goods.clear();
		ConfigTest.read(c(), root);
		assertTrue(c().goods.get(0).filterInvalid());
		assertTrue(c().goods.get(0).filterEnchantments().isEmpty());
		assertNull(c().goods.get(0).rawIncludeEnchants());
	}

	@Test
	void nonFiniteDirectionFloatsAreDroppedOnLoad() {
		c().curseDropYaw = 12.0f;
		c().curseDropPitch = 34.0f;
		ConfigTest.read(c(), parse("{\"grindstone\":{\"curseDropYaw\":\"NaN\",\"curseDropPitch\":\"Infinity\"}}"));
		assertNull(c().curseDropYaw);
		assertNull(c().curseDropPitch);
		// must serialize cleanly (a surviving NaN would make Gson throw)
		ConfigTest.write(c());
	}

	@Test
	void absentDirectionKeysClearStaleValuesOnReload() {
		c().curseDropYaw = 12.0f;
		c().curseDropPitch = 34.0f;
		ConfigTest.read(c(), parse("{\"grindstone\":{}}"));
		assertNull(c().curseDropYaw);
		assertNull(c().curseDropPitch);
	}
}
