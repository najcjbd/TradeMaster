package dev.trademaster.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import dev.trademaster.TradeMaster;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class ConfigPersistence {

	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static final int CONFIG_VERSION = 3;
	/** Version in which discountedPriceAsSalePrice renamed basePriceAsSalePrice; the
	 * migration check must stay pinned to that version, not follow CONFIG_VERSION. */
	private static final int PRICE_BASIS_VERSION = 2;

	/** The top-level section keys this file uses. A file that predates sections stored
	 * the same keys at the top level, so a flat root must never be read as data (an
	 * enchantment id, a chest, ...): without this skip a missing/wrong-typed
	 * "enchantments" section would parse "mechanism", "naming", ... as bogus targets
	 * and replace the whole enchantment table. */
	private static final java.util.Set<String> SECTION_NAMES = java.util.Set.of(
			"mechanism", "naming", "positions", "grindstone", "villagers", "offers",
			"antiCheat", "enchantments", "hotkeys",
			// sub-keys an early flat layout stored at the root
			"specs", "customNames", "aliasChoices", "nameHistory", "airItems");

	private ConfigPersistence() {}

	public static Path configFile() {
		return FabricLoader.getInstance().getConfigDir().resolve("trade-master.json");
	}

	public static void load(TradeMasterConfig config) {
		Path file = configFile();
		if (!Files.isRegularFile(file)) {
			// crash between the temp write and the atomic move leaves the whole
			// config in the .tmp: recover it instead of starting from defaults
			Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
			if (Files.isRegularFile(tmp)) {
				try {
					Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
				} catch (IOException e) {
					TradeMaster.LOGGER.error("Failed to recover trade-master.json.tmp", e);
				}
			}
			if (!Files.isRegularFile(file)) {
				importLibrarianTradeFinder(config);
				return;
			}
		}
		try {
			JsonObject root = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
			// the loader caps a few lists; back the file up BEFORE a later save rewrites
			// the truncated model, so a hand-written overflow is never lost for good
			if (exceedsLoadCaps(root)) backupOverflow(file);
			readInto(config, root);
		} catch (Exception e) {
			TradeMaster.LOGGER.error("Failed to load trade-master.json", e);
			// quarantine the broken file: the next save must not silently
			// overwrite it with defaults while it could still be hand-salvaged.
			// Never clobber an earlier quarantine — pick a unique name instead
			Path quarantine = file.resolveSibling(file.getFileName() + ".corrupt");
			int copies = 1;
			for (int i = 1; Files.exists(quarantine); i++) {
				copies = i + 1;
				quarantine = file.resolveSibling(file.getFileName() + ".corrupt." + i);
			}
			if (copies > 5) {
				// a persistently broken file (e.g. a disk that never saves) must not
				// accumulate unbounded .corrupt.N copies; leave it in place instead
				TradeMaster.LOGGER.error("Too many quarantined trade-master.json copies, leaving the broken file in place");
			} else {
				try {
					Files.move(file, quarantine);
					TradeMaster.LOGGER.error("Quarantined broken config as {}", quarantine.getFileName());
				} catch (IOException io) {
					// the move failed but the file still holds salvageable content:
					// copy it aside so the next save cannot destroy it
					try {
						Files.copy(file, quarantine, StandardCopyOption.REPLACE_EXISTING);
						TradeMaster.LOGGER.error("Copied broken config to {} (move failed)", quarantine.getFileName());
					} catch (IOException copyError) {
						TradeMaster.LOGGER.error("Failed to quarantine broken trade-master.json", copyError);
					}
				}
			}
		}
	}

	/**
	 * First-launch migration: when trade-master.json does not exist yet, pull
	 * the anti-cheat flags and enchantment targets over from a
	 * LibrarianTradeFinder config so upgrading users keep their setup.
	 */
	private static void importLibrarianTradeFinder(TradeMasterConfig c) {
		Path file = FabricLoader.getInstance().getConfigDir().resolve("librarian-trade-finder.json");
		if (!Files.isRegularFile(file)) return;
		try {
			JsonObject root = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
			boolean found = root.has("preventAxeBreaking") || root.has("tpToVillager")
					|| root.has("legitMode") || root.has("slowMode")
					|| root.has("enchantments");
			c.preventAxeBreaking = readBool(root, "preventAxeBreaking", c.preventAxeBreaking);
			c.tpToVillager = readBool(root, "tpToVillager", c.tpToVillager);
			c.safeTp = readBool(root, "safeTp", c.safeTp);
			c.legitMode = readBool(root, "legitMode", c.legitMode);
			c.slowMode = readBool(root, "slowMode", c.slowMode);
			// same coupling as the settings UIs: slow mode requires legit
			if (c.slowMode) c.legitMode = true;
			int imported = 0;
			JsonObject enchantments = getSection(root, "enchantments");
			if (enchantments != null) {
				for (Map.Entry<String, JsonElement> entry : enchantments.entrySet()) {
					Identifier id = TradeMasterConfig.parseId(entry.getKey());
					if (id == null || !entry.getValue().isJsonObject()) continue;
					JsonObject o = entry.getValue().getAsJsonObject();
					c.enchantments.put(id, new EnchantmentTarget(
							id,
							readBool(o, "enabled", false),
							Math.max(1, Math.min(99, readInt(o, "level", 1))),
							Math.max(1, Math.min(64, readInt(o, "maxPrice", 64)))));
					imported++;
				}
			}
			if (!found) {
				// nothing recognisable in it: do not write a config file on its behalf
				TradeMaster.LOGGER.info("librarian-trade-finder.json holds nothing to import, keeping defaults");
				return;
			}
			save(c);
			TradeMaster.LOGGER.info("Imported settings from librarian-trade-finder.json ({} enchantment targets)", imported);
		} catch (Exception e) {
			TradeMaster.LOGGER.error("Failed to import librarian-trade-finder.json", e);
		}
	}

	public static void save(TradeMasterConfig config) {
		Path file = configFile();
		// seed with the file as it is on disk: hand-written keys (and keys written by
		// a NEWER version) must survive a save instead of being silently dropped
		JsonObject root = existingRoot();
		// a file edited over-cap AFTER startup would be truncated by this save too:
		// keep a copy before the model's (capped) lists replace it
		if (root != null && exceedsLoadCaps(root)) backupOverflow(file);
		if (root == null) root = new JsonObject();
		writeFrom(config, root);
		try {
			Path dir = file.getParent();
			if (dir != null && !Files.exists(dir)) {
				Files.createDirectories(dir);
			}
			// atomic replace: a crash mid-write must never truncate the config
			Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
			Files.writeString(tmp, GSON.toJson(root), StandardCharsets.UTF_8);
			try {
				Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
			} catch (AtomicMoveNotSupportedException e) {
				Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
			}
		} catch (IOException e) {
			TradeMaster.LOGGER.error("Failed to save trade-master.json", e);
		}
	}

	/** The config as currently on disk, or null when there is none or it cannot be
	 * parsed (the write must still succeed then). */
	private static @Nullable JsonObject existingRoot() {
		Path file = configFile();
		if (!Files.isRegularFile(file)) return null;
		try {
			JsonElement parsed = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8));
			if (!parsed.isJsonObject()) {
				// valid JSON but not a config (e.g. []): the next save would replace it
				backupUnparsable(file);
				return null;
			}
			return parsed.getAsJsonObject();
		} catch (Exception e) {
			// the save must not destroy a file that could still be hand-salvaged
			backupUnparsable(file);
			return null;
		}
	}

	/** Keeps the FIRST unparsable trade-master.json next to it: the next save writes a
	 * fresh root, and the original (possibly still salvageable) content must survive. */
	private static void backupUnparsable(Path file) {
		Path backup = file.resolveSibling(file.getFileName() + ".unparsable");
		try {
			if (!Files.exists(backup)) {
				Files.copy(file, backup);
				TradeMaster.LOGGER.error("Kept an unparsable trade-master.json as {}", backup.getFileName());
			}
		} catch (IOException | RuntimeException e) {
			// must never turn a healthy load/save into a quarantine or an escape
			TradeMaster.LOGGER.error("Failed to back up an unparsable trade-master.json", e);
		}
	}

	/** Whether the file carries a list larger than the loader's cap. Uses the same
	 * section-or-flat-root lookup as the reader, so a legacy flat file is covered too. */
	private static boolean exceedsLoadCaps(JsonObject root) {
		JsonObject offers = sectionOrRoot(root, "offers");
		// the air list also gets the structural sentinel added on read: exactly MAX
		// entries without it means one entry is dropped, so back the file up too
		if (arraySize(offers, "airItems") >= TradeMasterConfig.MAX_AIR_ITEMS
				|| arraySize(offers, "goods") > TradeMasterConfig.MAX_GOODS) return true;
		JsonObject positions = sectionOrRoot(root, "positions");
		if (arraySize(positions, "chests") > TradeMasterConfig.MAX_CHESTS) return true;
		JsonObject villagers = sectionOrRoot(root, "villagers");
		if (arraySize(villagers, "nonTradeableProfessions") > TradeMasterConfig.MAX_NON_TRADEABLE) return true;
		JsonElement profilesElement = root.get("worldProfiles");
		if (profilesElement != null && profilesElement.isJsonArray()) {
			JsonArray profiles = profilesElement.getAsJsonArray();
			if (profiles.size() > TradeMasterConfig.MAX_WORLD_PROFILES) return true;
			for (JsonElement profile : profiles) {
				if (profile == null || !profile.isJsonObject()) continue;
				if (arraySize(getSection(profile.getAsJsonObject(), "positions"), "chests") > TradeMasterConfig.MAX_CHESTS) {
					return true;
				}
			}
		}
		JsonObject legacyPending = getSection(root, "legacyPendingPositions");
		return legacyPending != null
				&& arraySize(getSection(legacyPending, "positions"), "chests") > TradeMasterConfig.MAX_CHESTS;
	}

	private static int arraySize(@Nullable JsonObject root, String key) {
		if (root == null) return 0;
		JsonElement e = root.get(key);
		return e != null && e.isJsonArray() ? e.getAsJsonArray().size() : 0;
	}

	/** Adds the structural air sentinel without exceeding the load cap: the reader
	 * caps the file's entries and then adds this one, which used to leave MAX+1 in
	 * the model (a list the GUI would then refuse to commit). */
	private static void ensureAirSentinel(java.util.List<String> items, String sentinel) {
		if (items.contains(sentinel)) return;
		while (items.size() >= TradeMasterConfig.MAX_AIR_ITEMS) {
			String dropped = items.remove(items.size() - 1);
			TradeMaster.LOGGER.warn("Dropping air item {} to keep the list at its cap", dropped);
		}
		items.add(sentinel);
	}

	/** Keeps the FIRST over-capped trade-master.json next to it (see {@link #exceedsLoadCaps}). */
	private static void backupOverflow(Path file) {
		Path backup = file.resolveSibling(file.getFileName() + ".overflow-backup");
		try {
			if (!Files.exists(backup)) {
				Files.copy(file, backup);
				TradeMaster.LOGGER.warn("trade-master.json exceeds a load cap; kept a copy as {}",
						backup.getFileName());
			}
		} catch (IOException | RuntimeException e) {
			// must never make a healthy load/save fail or quarantine
			TradeMaster.LOGGER.error("Failed to back up an over-capped trade-master.json", e);
		}
	}

	/** Serialises the model into {@code root} (merging, see {@link #save}). Package-private
	 * so a test can round-trip the model through JSON without a FabricLoader config dir. */
	static void writeFrom(TradeMasterConfig c, JsonObject root) {
		writeFrom(c, root, true);
	}

	/** @param includeHotkeys false skips the maLiLib keybind write, the only part that
	 * needs a live Minecraft/maLiLib and therefore cannot run in a headless test */
	static void writeFrom(TradeMasterConfig c, JsonObject root, boolean includeHotkeys) {
		c.captureActiveProfile();
		root.addProperty("configVersion", CONFIG_VERSION);

		JsonObject mechanism = sectionForWrite(root, "mechanism");
		mechanism.addProperty("reroll", c.rerollMechanism.name());
		mechanism.addProperty("detection", c.detectionMode.name());
		mechanism.addProperty("reserveCheaperTraders", c.reserveCheaperTraders);
		mechanism.addProperty("minLockEmeralds", c.minLockEmeralds);
		mechanism.addProperty("discountedPriceAsSalePrice", c.discountedPriceAsSalePrice);
		// downgrade compatibility: older builds read the inverse key (base as sale)
		mechanism.addProperty("basePriceAsSalePrice", !c.discountedPriceAsSalePrice);
		mechanism.addProperty("compatibleWithVisibleTraders", c.compatibleWithVisibleTraders);
		mechanism.addProperty("timeoutEnabled", c.timeoutEnabled);
		mechanism.addProperty("timeoutTicks", DurationParser.format(c.timeoutTicks));
		mechanism.addProperty("phaseTimeoutsEnabled", c.phaseTimeoutsEnabled);
		mechanism.addProperty("villagerCheckInterval", DurationParser.format(c.villagerCheckInterval));
		mechanism.addProperty("lecternHealGrace", DurationParser.format(c.lecternHealGrace));
		mechanism.addProperty("professionHealCapEnabled", c.professionHealCapEnabled);
		mechanism.addProperty("professionHealCap", c.professionHealCap);
		mechanism.addProperty("autoDisableAfterLock", c.autoDisableAfterLock);
		mechanism.addProperty("huntCheaper", c.huntCheaper);
		mechanism.addProperty("lockMaxRetries", c.lockMaxRetries);
		mechanism.addProperty("postDispatchBreakRetries", c.postDispatchBreakRetries);
		mechanism.addProperty("offhandSwapRetries", c.offhandSwapRetries);
		mechanism.addProperty("multiEnchantProtection", c.multiEnchantProtection);
		mechanism.addProperty("displayRolls", c.displayRolls);
		mechanism.addProperty("debugLog", c.debugLog);
		root.add("mechanism", mechanism);

		JsonObject naming = sectionForWrite(root, "naming");
		naming.addProperty("enabled", c.namingEnabled);
		naming.addProperty("forceNamePriceOne", c.forceNamePriceOne);
		JsonObject customNames = new JsonObject();
		for (Map.Entry<Identifier, String> entry : c.customEnchantNames.entrySet()) {
			customNames.addProperty(entry.getKey().toString(), entry.getValue());
		}
		naming.add("customNames", customNames);
		JsonObject aliasChoices = new JsonObject();
		for (Map.Entry<String, Identifier> entry : c.aliasChoices.entrySet()) {
			if (entry.getKey() == null || entry.getKey().isBlank() || entry.getValue() == null) continue;
			aliasChoices.addProperty(entry.getKey(), entry.getValue().toString());
		}
		naming.add("aliasChoices", aliasChoices);
		JsonObject nameHistory = new JsonObject();
		for (Map.Entry<String, Identifier> entry : c.nameHistory.entrySet()) {
			nameHistory.addProperty(entry.getKey(), entry.getValue().toString());
		}
		naming.add("nameHistory", nameHistory);
		root.add("naming", naming);

		java.util.List<JsonObject> pendingEntries = new ArrayList<>();
		for (TradeMasterConfig.PendingUnproven entry : c.pendingUnproven) {
			if (entry == null || entry.targets.isEmpty()) continue;
			JsonObject pending = new JsonObject();
			if (entry.world != null) pending.addProperty("world", entry.world);
			if (entry.dimension != null) pending.addProperty("dimension", entry.dimension.toString());
			JsonArray targets = new JsonArray();
			for (Identifier id : entry.targets) {
				if (id != null) targets.add(id.toString());
			}
			pending.add("targets", targets);
			pendingEntries.add(pending);
		}
		if (pendingEntries.isEmpty()) {
			root.remove("pendingUnproven");
		} else if (pendingEntries.size() == 1) {
			root.add("pendingUnproven", pendingEntries.get(0));
		} else {
			JsonObject wrapper = new JsonObject();
			JsonArray entries = new JsonArray();
			for (JsonObject entry : pendingEntries) entries.add(entry);
			wrapper.add("entries", entries);
			root.add("pendingUnproven", wrapper);
		}

		JsonArray oldProfiles = root.has("worldProfiles") && root.get("worldProfiles").isJsonArray()
				? root.getAsJsonArray("worldProfiles") : null;
		JsonArray profileArray = new JsonArray();
		for (TradeMasterConfig.WorldProfile profile : c.worldProfiles) {
			if (profile == null || profile.world == null || profile.world.isBlank()
					|| profile.dimension == null) continue;
			if (profileArray.size() >= TradeMasterConfig.MAX_WORLD_PROFILES) break;
			profileArray.add(writeWorldProfile(profile,
					findWorldProfileJson(oldProfiles, profile.world, profile.dimension)));
		}
		root.add("worldProfiles", profileArray);
		TradeMasterConfig.WorldProfile legacyPending = c.hasLegacyPending() ? c.legacyPendingProfile : null;
		if (legacyPending != null) {
			root.add("legacyPendingPositions", writeWorldProfileBody(legacyPending, false,
					getSection(root, "legacyPendingPositions")));
		} else {
			root.remove("legacyPendingPositions");
		}
		TradeMasterConfig.WorldProfile active = c.activeWorldProfile();
		TradeMasterConfig.WorldProfile mirror;
		if (active != null && (active.hasAnyPosition() || legacyPending == null)) {
			mirror = active;
		} else if (legacyPending != null) {
			mirror = legacyPending;
		} else {
			mirror = c.lastMirrorProfile();
		}
		if (mirror != null) {
			JsonObject positions = sectionForWrite(root, "positions");
			positions.add("lectern", writePos(mirror.lecternPos));
			positions.add("summonButton", writePos(mirror.summonButtonPos));
			positions.add("sendAwayButton", writePos(mirror.sendAwayButtonPos));
			positions.add("dispenser", writePos(mirror.dispenserPos));
			positions.add("villagerRegionOrigin", writePos(mirror.villagerRegionOrigin));
			positions.add("villagerRegionDelta", writePos(mirror.villagerRegionDelta));
			positions.addProperty("villagerSphereRadius", mirror.villagerSphereRadius);
			JsonArray chests = new JsonArray();
			for (net.minecraft.core.BlockPos chest : mirror.chestPositions) {
				chests.add(writePos(chest));
			}
			positions.add("chests", chests);
			root.add("positions", positions);
		}

		JsonObject villagers = sectionForWrite(root, "villagers");
		villagers.addProperty("workBlock", c.workBlockId);
		villagers.addProperty("profession", c.professionId);
		JsonArray nonTradeable = new JsonArray();
		for (String id : c.nonTradeableProfessions) {
			if (id != null && !id.isBlank()) nonTradeable.add(id);
		}
		villagers.add("nonTradeableProfessions", nonTradeable);
		root.add("villagers", villagers);

		JsonObject grindstone = sectionForWrite(root, "grindstone");
		grindstone.addProperty("enabled", c.grindstoneEnabled);
		if (mirror != null) grindstone.add("pos", writePos(mirror.grindstonePos));
		grindstone.addProperty("openRetries", c.grindstoneOpenRetries);
		// the section object is REUSED from disk, so a nulled direction must be REMOVED:
		// skipping the write would leave the old key in place and re-emit it forever
		if (c.curseDropYaw != null) grindstone.addProperty("curseDropYaw", c.curseDropYaw);
		else grindstone.remove("curseDropYaw");
		if (c.curseDropPitch != null) grindstone.addProperty("curseDropPitch", c.curseDropPitch);
		else grindstone.remove("curseDropPitch");
		JsonArray customCurses = new JsonArray();
		for (String curse : c.customCurseEnchantments) {
			customCurses.add(curse);
		}
		grindstone.add("customCurses", customCurses);
		root.add("grindstone", grindstone);

		root.add("offers", writeOffers(c, root));

		JsonObject antiCheat = sectionForWrite(root, "antiCheat");
		antiCheat.addProperty("legitMode", c.legitMode);
		antiCheat.addProperty("slowMode", c.slowMode);
		antiCheat.addProperty("tpToVillager", c.tpToVillager);
		antiCheat.addProperty("safeTp", c.safeTp);
		antiCheat.addProperty("tpToItem", c.tpToItem);
		antiCheat.addProperty("preventAxeBreaking", c.preventAxeBreaking);
		antiCheat.addProperty("stopOnPlayerMove", c.stopOnPlayerMove);
		antiCheat.addProperty("autoEat", c.autoEat);
		antiCheat.addProperty("autoEatThreshold", c.autoEatThreshold);
		antiCheat.addProperty("placeDelay", c.placeDelay);
		antiCheat.addProperty("interactDelay", c.interactDelay);
		root.add("antiCheat", antiCheat);

		// reuse the on-disk section so a key a hand-writer put directly under it survives,
		// but drop stale TARGET entries (an id-parseable key the model no longer has would
		// be re-read as a bogus target). "Target entry" = the value carries one of the
		// entry keys; a note object WITHOUT them is left alone.
		JsonObject enchantments = sectionForWrite(root, "enchantments");
		List<String> stale = new ArrayList<>();
		for (Map.Entry<String, JsonElement> e : enchantments.entrySet()) {
			Identifier parsed = TradeMasterConfig.parseId(e.getKey());
			if (parsed != null && !c.enchantments.containsKey(parsed) && looksLikeTargetEntry(e.getValue())) {
				stale.add(e.getKey());
			}
		}
		for (String key : stale) enchantments.remove(key);
		for (Map.Entry<Identifier, EnchantmentTarget> entry : c.enchantments.entrySet()) {
			EnchantmentTarget t = entry.getValue();
			// seed from the entry on disk so a hand-written key inside it survives
			JsonObject o = entryObject(enchantments, entry.getKey());
			o.addProperty("enabled", t.enabled());
			o.addProperty("level", t.level());
			o.addProperty("maxPrice", t.maxPrice());
			enchantments.add(entry.getKey().toString(), o);
		}
		// one target, one key: a hand-written namespaceless key ("sharpness") that
		// duplicates a REAL target is the same id as "minecraft:sharpness" and would
		// otherwise stay alongside it forever. Only target-shaped entries are dropped — a
		// note object carrying none of the entry keys is left alone.
		List<String> aliases = new ArrayList<>();
		for (Map.Entry<String, JsonElement> e : enchantments.entrySet()) {
			Identifier parsed = TradeMasterConfig.parseId(e.getKey());
			if (parsed != null && c.enchantments.containsKey(parsed)
					&& !e.getKey().equals(parsed.toString()) && looksLikeTargetEntry(e.getValue())) {
				aliases.add(e.getKey());
			}
		}
		for (String key : aliases) enchantments.remove(key);
		root.add("enchantments", enchantments);

		// merge the adapter's keys into the on-disk object: same reason as above
		if (includeHotkeys) {
			JsonObject hotkeys = sectionForWrite(root, "hotkeys");
			for (Map.Entry<String, JsonElement> entry : MaliLibSupport.writeHotkeys().entrySet()) {
				hotkeys.add(entry.getKey(), entry.getValue());
			}
			root.add("hotkeys", hotkeys);
		}
	}

	private static boolean matchesAnyProfile(java.util.List<TradeMasterConfig.WorldProfile> profiles,
			TradeMasterConfig.WorldProfile candidate) {
		for (TradeMasterConfig.WorldProfile profile : profiles) {
			if (profile != null && samePositions(profile, candidate)) return true;
		}
		return false;
	}

	private static boolean samePositions(TradeMasterConfig.WorldProfile a, TradeMasterConfig.WorldProfile b) {
		return java.util.Objects.equals(a.lecternPos, b.lecternPos)
				&& java.util.Objects.equals(a.summonButtonPos, b.summonButtonPos)
				&& java.util.Objects.equals(a.sendAwayButtonPos, b.sendAwayButtonPos)
				&& java.util.Objects.equals(a.dispenserPos, b.dispenserPos)
				&& java.util.Objects.equals(a.grindstonePos, b.grindstonePos)
				&& java.util.Objects.equals(a.villagerRegionOrigin, b.villagerRegionOrigin)
				&& java.util.Objects.equals(a.villagerRegionDelta, b.villagerRegionDelta)
				&& a.villagerSphereRadius == b.villagerSphereRadius
				&& a.chestPositions.equals(b.chestPositions);
	}

	private static void clampProfile(TradeMasterConfig.WorldProfile p) {
		p.villagerSphereRadius = Math.max(1, Math.min(64, p.villagerSphereRadius));
		if (p.villagerRegionDelta != null
				&& (p.villagerRegionDelta.getX() < -64 || p.villagerRegionDelta.getX() > 64
				|| p.villagerRegionDelta.getY() < -64 || p.villagerRegionDelta.getY() > 64
				|| p.villagerRegionDelta.getZ() < -64 || p.villagerRegionDelta.getZ() > 64)) {
			p.villagerRegionDelta = null;
		}
		while (p.chestPositions.size() > TradeMasterConfig.MAX_CHESTS) {
			p.chestPositions.remove(p.chestPositions.size() - 1);
		}
	}

	private static TradeMasterConfig.WorldProfile readPositionsProfile(@Nullable JsonObject positions,
			@Nullable String world, @Nullable Identifier dimension) {
		TradeMasterConfig.WorldProfile profile = new TradeMasterConfig.WorldProfile(world, dimension);
		if (positions != null) {
			if (positions.has("lectern")) profile.lecternPos = readPos(positions.get("lectern"));
			if (positions.has("summonButton")) profile.summonButtonPos = readPos(positions.get("summonButton"));
			if (positions.has("sendAwayButton")) profile.sendAwayButtonPos = readPos(positions.get("sendAwayButton"));
			if (positions.has("dispenser")) profile.dispenserPos = readPos(positions.get("dispenser"));
			if (positions.has("villagerRegionOrigin")) profile.villagerRegionOrigin = readPos(positions.get("villagerRegionOrigin"));
			if (positions.has("villagerRegionDelta")) profile.villagerRegionDelta = readPos(positions.get("villagerRegionDelta"));
			profile.villagerSphereRadius = readInt(positions, "villagerSphereRadius", 8);
			JsonElement chests = positions.get("chests");
			if (chests != null && chests.isJsonArray()) {
				for (JsonElement e : chests.getAsJsonArray()) {
					if (profile.chestPositions.size() >= TradeMasterConfig.MAX_CHESTS) {
						TradeMaster.LOGGER.warn("Ignoring chests beyond the first {} in a world coordinate profile",
								TradeMasterConfig.MAX_CHESTS);
						break;
					}
					BlockPos pos = readPos(e);
					if (pos != null && !profile.chestPositions.contains(pos)) {
						profile.chestPositions.add(pos);
					}
				}
			}
		}
		clampProfile(profile);
		return profile;
	}

	private static TradeMasterConfig.WorldProfile readProfileBody(JsonObject o) {
		String world = o.has("world") && o.get("world").isJsonPrimitive()
				? o.get("world").getAsString().trim() : null;
		if (world != null && world.isEmpty()) world = null;
		String dimensionText = o.has("dimension") && o.get("dimension").isJsonPrimitive()
				? o.get("dimension").getAsString().trim() : null;
		Identifier dimension = dimensionText == null || dimensionText.isEmpty()
				? null : TradeMasterConfig.parseId(dimensionText);
		TradeMasterConfig.WorldProfile profile =
				readPositionsProfile(getSection(o, "positions"), world, dimension);
		if (o.has("grindstonePos")) profile.grindstonePos = readPos(o.get("grindstonePos"));
		return profile;
	}

	private static @Nullable JsonObject findWorldProfileJson(@Nullable JsonArray array,
			@Nullable String world, @Nullable Identifier dimension) {
		if (array == null || world == null) return null;
		String dimText = dimension == null ? null : dimension.toString();
		for (JsonElement element : array) {
			if (element == null || !element.isJsonObject()) continue;
			JsonObject o = element.getAsJsonObject();
			String w = o.has("world") && o.get("world").isJsonPrimitive()
					? o.get("world").getAsString().trim() : null;
			String d = o.has("dimension") && o.get("dimension").isJsonPrimitive()
					? o.get("dimension").getAsString().trim() : null;
			var parsedD = d == null || d.isEmpty() ? null : TradeMasterConfig.parseId(d);
			if (world.equals(w) && java.util.Objects.equals(dimension, parsedD)) return o;
		}
		return null;
	}

	private static JsonObject writeWorldProfileBody(TradeMasterConfig.WorldProfile p, boolean includeContext,
			@Nullable JsonObject existing) {
		JsonObject o = existing != null ? existing : new JsonObject();
		if (includeContext) {
			if (p.world != null) o.addProperty("world", p.world);
			else o.remove("world");
			if (p.dimension != null) o.addProperty("dimension", p.dimension.toString());
			else o.remove("dimension");
		} else {
			o.remove("world");
			o.remove("dimension");
		}
		JsonObject positions = getSection(o, "positions");
		if (positions == null) {
			positions = new JsonObject();
			o.add("positions", positions);
		}
		positions.add("lectern", writePos(p.lecternPos));
		positions.add("summonButton", writePos(p.summonButtonPos));
		positions.add("sendAwayButton", writePos(p.sendAwayButtonPos));
		positions.add("dispenser", writePos(p.dispenserPos));
		positions.add("villagerRegionOrigin", writePos(p.villagerRegionOrigin));
		positions.add("villagerRegionDelta", writePos(p.villagerRegionDelta));
		positions.addProperty("villagerSphereRadius", p.villagerSphereRadius);
		JsonArray chests = new JsonArray();
		for (BlockPos chest : p.chestPositions) {
			if (chest != null) chests.add(writePos(chest));
		}
		positions.add("chests", chests);
		o.add("positions", positions);
		o.add("grindstonePos", writePos(p.grindstonePos));
		return o;
	}

	private static JsonObject writeWorldProfile(TradeMasterConfig.WorldProfile p,
			@Nullable JsonObject existing) {
		return writeWorldProfileBody(p, true, existing);
	}

	/** Reads {@code root} into the model (see {@link #load}). Package-private so a test can
	 * round-trip the model through JSON without a FabricLoader config dir. */
	private static void readPendingUnproven(TradeMasterConfig c, JsonObject pending) {
		String world = pending.has("world") && pending.get("world").isJsonPrimitive()
				? pending.get("world").getAsString().trim() : null;
		String dimension = pending.has("dimension") && pending.get("dimension").isJsonPrimitive()
				? pending.get("dimension").getAsString() : null;
		java.util.LinkedHashSet<Identifier> targets = new java.util.LinkedHashSet<>();
		JsonElement targetArray = pending.get("targets");
		if (targetArray != null && targetArray.isJsonArray()) {
			for (JsonElement target : targetArray.getAsJsonArray()) {
				if (!target.isJsonPrimitive()) continue;
				Identifier id = TradeMasterConfig.parseId(target.getAsString());
				if (id != null) targets.add(id);
			}
		}
		if (targets.isEmpty()) return;
		// older builds produced the broken singleplayer key "sp:." (Path "."); keep
		// those skips matching any singleplayer world instead of losing them
		if ("sp:.".equals(world) || "sp:".equals(world)) world = "sp:*";
		TradeMasterConfig.PendingUnproven entry = c.pendingUnprovenEntry(
				world == null || world.isEmpty() ? null : world,
				dimension == null ? null : TradeMasterConfig.parseId(dimension));
		entry.targets.addAll(targets);
	}

	static void readInto(TradeMasterConfig c, JsonObject root) {
		readInto(c, root, true);
	}

	/** @param includeHotkeys false skips the maLiLib keybind read, the only part that
	 * needs a live Minecraft/maLiLib and therefore cannot run in a headless test */
	static void readInto(TradeMasterConfig c, JsonObject root, boolean includeHotkeys) {
		int fileVersion = readInt(root, "configVersion", 1);
		JsonObject mechanism = sectionOrRoot(root, "mechanism");
		if (mechanism != null) {
			c.rerollMechanism = readEnum(mechanism, "reroll", c.rerollMechanism);
			c.detectionMode = readEnum(mechanism, "detection", c.detectionMode);
			c.reserveCheaperTraders = readBool(mechanism, "reserveCheaperTraders", c.reserveCheaperTraders);
			c.minLockEmeralds = readInt(mechanism, "minLockEmeralds", c.minLockEmeralds);
			boolean hasNewBasis = isBoolean(mechanism, "discountedPriceAsSalePrice");
			boolean hasOldBasis = isBoolean(mechanism, "basePriceAsSalePrice");
			if (hasNewBasis && hasOldBasis && fileVersion < PRICE_BASIS_VERSION) {
				// a pre-v2 build saved the OLD key after a downgrade: its edit wins
				c.discountedPriceAsSalePrice = !readBool(mechanism, "basePriceAsSalePrice", true);
			} else if (hasNewBasis) {
				c.discountedPriceAsSalePrice = readBool(mechanism, "discountedPriceAsSalePrice",
						c.discountedPriceAsSalePrice);
			} else if (hasOldBasis) {
				// migrate the old "base price as sale" option: true meant discounted OFF
				c.discountedPriceAsSalePrice = !readBool(mechanism, "basePriceAsSalePrice", true);
			}
			c.compatibleWithVisibleTraders = readBool(mechanism, "compatibleWithVisibleTraders",
					c.compatibleWithVisibleTraders);
			c.timeoutEnabled = readBool(mechanism, "timeoutEnabled", c.timeoutEnabled);
			c.timeoutTicks = readDuration(mechanism, "timeoutTicks", c.timeoutTicks);
			c.phaseTimeoutsEnabled = readBool(mechanism, "phaseTimeoutsEnabled", c.phaseTimeoutsEnabled);
			c.villagerCheckInterval = readDuration(mechanism, "villagerCheckInterval", c.villagerCheckInterval);
			c.lecternHealGrace = readDuration(mechanism, "lecternHealGrace", c.lecternHealGrace);
			c.professionHealCapEnabled = readBool(mechanism, "professionHealCapEnabled", c.professionHealCapEnabled);
			c.professionHealCap = readInt(mechanism, "professionHealCap", c.professionHealCap);
			c.autoDisableAfterLock = readBool(mechanism, "autoDisableAfterLock", c.autoDisableAfterLock);
			c.huntCheaper = readBool(mechanism, "huntCheaper", c.huntCheaper);
			// hand-edited file may carry both: autoDisableAfterLock wins, same as maLiLib
			if (c.autoDisableAfterLock) c.huntCheaper = false;
			c.lockMaxRetries = readInt(mechanism, "lockMaxRetries", c.lockMaxRetries);
			c.postDispatchBreakRetries = Math.min(Math.max(-1,
					readInt(mechanism, "postDispatchBreakRetries", c.postDispatchBreakRetries)), 999);
			c.offhandSwapRetries = readInt(mechanism, "offhandSwapRetries", c.offhandSwapRetries);
			c.multiEnchantProtection = readBool(mechanism, "multiEnchantProtection", c.multiEnchantProtection);
			c.displayRolls = readBool(mechanism, "displayRolls", c.displayRolls);
			c.debugLog = readBool(mechanism, "debugLog", c.debugLog);
		}

		JsonObject naming = sectionOrRoot(root, "naming");
		if (naming != null) {
			// a FLAT file (no sections) cannot say which "enabled" it meant: reading the
			// root key here AND for the grindstone let one section switch off the other.
			// Only a real section object may carry it.
			if (naming != root) c.namingEnabled = readBool(naming, "enabled", c.namingEnabled);
			c.forceNamePriceOne = readBool(naming, "forceNamePriceOne", c.forceNamePriceOne);
			JsonObject customNames = getSection(naming, "customNames");
			// only clear when the file actually carries the section: a partial
			// file without it must keep the in-memory values
			if (customNames != null) {
				c.customEnchantNames.clear();
				for (Map.Entry<String, JsonElement> entry : customNames.entrySet()) {
					Identifier id = TradeMasterConfig.parseId(entry.getKey());
					if (id != null && entry.getValue().isJsonPrimitive()) {
						// trim: villager names are parsed with trim(), so a leading
						// space would make generated names unmatchable forever
						String name = entry.getValue().getAsString().trim();
						if (!name.isEmpty()) c.customEnchantNames.put(id, name);
					}
				}
			}
			JsonObject aliasChoices = getSection(naming, "aliasChoices");
			if (aliasChoices != null) {
				c.aliasChoices.clear();
				for (Map.Entry<String, JsonElement> entry : aliasChoices.entrySet()) {
					Identifier id = entry.getValue().isJsonPrimitive()
							? TradeMasterConfig.parseId(entry.getValue().getAsString())
							: null;
					String name = entry.getKey().trim();
					if (id != null && !name.isEmpty()) c.aliasChoices.put(name, id);
				}
			}
			JsonObject nameHistory = getSection(naming, "nameHistory");
			if (nameHistory != null) {
				c.nameHistory.clear();
				for (Map.Entry<String, JsonElement> entry : nameHistory.entrySet()) {
					String name = entry.getKey().trim();
					if (name.isEmpty() || !entry.getValue().isJsonPrimitive()) continue;
					Identifier id = TradeMasterConfig.parseId(entry.getValue().getAsString());
					if (id != null) c.nameHistory.put(name, id);
				}
				// a hand-edited file may exceed the cap: keep the newest entries
				while (c.nameHistory.size() > 256) {
					c.nameHistory.remove(c.nameHistory.keySet().iterator().next());
				}
			}
		}

		c.pendingUnproven.clear();
		JsonElement pendingElement = root.get("pendingUnproven");
		if (pendingElement != null && pendingElement.isJsonObject()) {
			JsonObject pending = pendingElement.getAsJsonObject();
			JsonElement entries = pending.get("entries");
			if (entries != null && entries.isJsonArray()) {
				for (JsonElement entry : entries.getAsJsonArray()) {
					if (entry != null && entry.isJsonObject()) {
						readPendingUnproven(c, entry.getAsJsonObject());
					}
				}
			} else {
				readPendingUnproven(c, pending);
			}
		}

		JsonObject positions = sectionOrRoot(root, "positions");
		TradeMasterConfig.WorldProfile rootPositions =
				readPositionsProfile(positions, null, null);

		JsonObject villagers = sectionOrRoot(root, "villagers");
		if (villagers != null) {
			c.workBlockId = readIdString(villagers, "workBlock", c.workBlockId);
			c.professionId = readIdString(villagers, "profession", c.professionId);
			JsonElement nonTradeable = villagers.get("nonTradeableProfessions");
			if (nonTradeable != null && nonTradeable.isJsonArray()) {
				// clear only when the file carries the array: a partial file must keep the list
				c.nonTradeableProfessions.clear();
				for (JsonElement e : nonTradeable.getAsJsonArray()) {
					if (!e.isJsonPrimitive()) continue;
					if (c.nonTradeableProfessions.size() >= TradeMasterConfig.MAX_NON_TRADEABLE) {
						TradeMaster.LOGGER.warn("Ignoring profession ids beyond the first {} in trade-master.json",
								TradeMasterConfig.MAX_NON_TRADEABLE);
						break;
					}
					// the same normalisation readIdString applies: a namespaceless entry means
					// minecraft:, a hand-written "NITWIT" would otherwise never match
					Identifier id = TradeMasterConfig.parseId(e.getAsString());
					if (id != null && !c.nonTradeableProfessions.contains(id.toString())) {
						c.nonTradeableProfessions.add(id.toString());
					}
				}
			}
		}

		JsonObject grindstone = sectionOrRoot(root, "grindstone");
		if (grindstone != null) {
			// see the naming branch: a flat file's single "enabled" must not drive both
			if (grindstone != root) c.grindstoneEnabled = readBool(grindstone, "enabled", c.grindstoneEnabled);
			if (grindstone.has("pos")) rootPositions.grindstonePos = readPos(grindstone.get("pos"));
			c.grindstoneOpenRetries = Math.min(Math.max(-1,
					readInt(grindstone, "openRetries", c.grindstoneOpenRetries)), 999);
			// absent keys mean unset (the writer drops null keys); do not keep a stale
			// in-memory direction across a reload of a file that omitted them
			c.curseDropYaw = grindstone.has("curseDropYaw") ? readFloat(grindstone.get("curseDropYaw")) : null;
			c.curseDropPitch = grindstone.has("curseDropPitch") ? readFloat(grindstone.get("curseDropPitch")) : null;
			JsonElement customCurses = grindstone.get("customCurses");
			if (customCurses != null && customCurses.isJsonArray()) {
				c.customCurseEnchantments.clear();
				for (JsonElement e : customCurses.getAsJsonArray()) {
					if (!e.isJsonPrimitive()) continue;
					Identifier id = TradeMasterConfig.parseId(e.getAsString());
					// vanilla ids are forbidden: vanilla curses are detected via
					// the curse tag, a hand-entered one could never add anything
					if (id != null && !"minecraft".equals(id.getNamespace())) {
						c.customCurseEnchantments.add(id.toString());
					}
				}
			}
		}

		c.resetWorldScopeRuntime();
		c.worldProfiles.clear();
		c.legacyPendingProfile = null;
		boolean hasProfileSection = root.has("worldProfiles") && root.get("worldProfiles").isJsonArray();
		if (hasProfileSection) {
			for (JsonElement entryElement : root.getAsJsonArray("worldProfiles")) {
				if (entryElement == null || !entryElement.isJsonObject()) continue;
				TradeMasterConfig.WorldProfile profile = readProfileBody(entryElement.getAsJsonObject());
				if (profile.world == null || profile.world.isBlank() || profile.dimension == null) continue;
				if (c.worldProfiles.size() >= TradeMasterConfig.MAX_WORLD_PROFILES) {
					TradeMaster.LOGGER.warn("Ignoring world coordinate profiles beyond the first {} in trade-master.json",
							TradeMasterConfig.MAX_WORLD_PROFILES);
					break;
				}
				TradeMasterConfig.WorldProfile existing =
						c.findWorldProfile(profile.world, profile.dimension);
				if (existing != null) existing.copyPositionsFrom(profile);
				else c.worldProfiles.add(profile);
			}
		}
		if ((!hasProfileSection || c.worldProfiles.isEmpty()) && rootPositions.hasAnyPosition()) {
			c.legacyPendingProfile = rootPositions;
		} else if (fileVersion < CONFIG_VERSION && rootPositions.hasAnyPosition()
				&& !matchesAnyProfile(c.worldProfiles, rootPositions)) {
			// an older build edited the global root coordinates after this v3 file
			// was created (downgrade edit): ask the user where those coordinates belong
			c.legacyPendingProfile = rootPositions;
		}
		JsonObject legacyElement = getSection(root, "legacyPendingPositions");
		if (legacyElement != null) {
			TradeMasterConfig.WorldProfile pending = readProfileBody(legacyElement);
			if (pending.hasAnyPosition()) c.legacyPendingProfile = pending;
		}

		// collect the file's enchantment ids BEFORE goods are parsed: offers is read
		// first, so on a fresh load c.enchantments is still empty here and a good id
		// colliding with a file enchantment would otherwise survive until inert
		java.util.Set<Identifier> fileEnchantmentIds = new java.util.HashSet<>();
		JsonObject rawEnchantmentsForKeys = sectionOrRoot(root, "enchantments");
		if (rawEnchantmentsForKeys != null) {
			for (Map.Entry<String, JsonElement> entry : rawEnchantmentsForKeys.entrySet()) {
				if (SECTION_NAMES.contains(entry.getKey())) continue;
				Identifier id = TradeMasterConfig.parseId(entry.getKey());
				if (id != null && looksLikeTargetEntry(entry.getValue())) fileEnchantmentIds.add(id);
			}
		}
		JsonObject offers = sectionOrRoot(root, "offers");
		if (offers != null) {
			JsonElement air = offers.get("airItems");
			if (air != null && air.isJsonArray()) {
				c.airItems.clear();
				for (JsonElement e : air.getAsJsonArray()) {
					if (!e.isJsonPrimitive()) continue;
					if (c.airItems.size() >= TradeMasterConfig.MAX_AIR_ITEMS) {
						TradeMaster.LOGGER.warn("Ignoring air items beyond the first {} in trade-master.json",
								TradeMasterConfig.MAX_AIR_ITEMS);
						break;
					}
					String raw = e.getAsString().trim().toLowerCase(java.util.Locale.ROOT);
					if (raw.isEmpty()) continue;
					// the same normalisation the offers tab uses: a namespaceless entry
					// means minecraft:, or a hand-written "AIR" would never match
					Identifier id = raw.indexOf(':') >= 0
							? TradeMasterConfig.parseId(raw)
							: TradeMasterConfig.parseId("minecraft:" + raw);
					if (id != null && !c.airItems.contains(id.toString())) c.airItems.add(id.toString());
				}
			}
			// the sentinel is structural (specs write it): never let a file drop it
			String airSentinel = "minecraft:air";
			ensureAirSentinel(c.airItems, airSentinel);
			// BEFORE reading goods: a good whose result is in airItems would be dropped by
			// the isAirItem check below. Remove those ids (and the book result) first, like
			// the Offers tab does. Target spec results are LEFT in the list: pointing a
			// target's spec result at an air marker is the supported switch-off.
			java.util.Set<String> forbiddenAir = new java.util.HashSet<>();
			forbiddenAir.add(dev.trademaster.config.TradeOfferSpec.ENCHANTED_BOOK.toString());
			JsonElement rawGoods = offers.get("goods");
			if (rawGoods != null && rawGoods.isJsonArray()) {
				for (JsonElement e : rawGoods.getAsJsonArray()) {
					if (!e.isJsonObject()) continue;
					JsonElement r = e.getAsJsonObject().get("result");
					if (r == null || !r.isJsonPrimitive()) continue;
					Identifier id = TradeMasterConfig.parseId(r.getAsString());
					if (id != null) forbiddenAir.add(id.toString());
				}
			}
			if (c.airItems.removeIf(id -> id == null || forbiddenAir.contains(id))) {
				TradeMaster.LOGGER.warn("Removed result ids from offers.airItems (they would disable goods/book trades)");
			}
			ensureAirSentinel(c.airItems, airSentinel);
			JsonObject specs = getSection(offers, "specs");
			if (specs != null) {
				c.tradeSpecs.clear();
				for (Map.Entry<String, JsonElement> entry : specs.entrySet()) {
					Identifier id = TradeMasterConfig.parseId(entry.getKey());
					if (id == null || !entry.getValue().isJsonObject()) continue;
					// a preserved hand-written note object is not a spec
					if (!looksLikeSpecEntry(entry.getValue())) continue;
					c.tradeSpecs.put(id, readOfferSpec(entry.getValue().getAsJsonObject()));
				}
			}
			JsonElement disposal = offers.get("nonBookDisposal");
			if (disposal != null && disposal.isJsonPrimitive()) {
				c.nonBookDisposal = readEnum(offers, "nonBookDisposal", c.nonBookDisposal);
			}
			JsonElement goods = offers.get("goods");
			if (goods != null && goods.isJsonArray()) {
				c.goods.clear();
				for (JsonElement e : goods.getAsJsonArray()) {
					if (!e.isJsonObject()) continue;
					if (c.goods.size() >= TradeMasterConfig.MAX_GOODS) {
						TradeMaster.LOGGER.warn("Ignoring goods beyond the first {} in trade-master.json",
								TradeMasterConfig.MAX_GOODS);
						break;
					}
					JsonObject o = e.getAsJsonObject();
					JsonElement resultElement = o.get("result");
					Identifier result = resultElement != null && resultElement.isJsonPrimitive()
							? TradeMasterConfig.parseId(resultElement.getAsString())
							: null;
					if (result == null || result.equals(TradeOfferSpec.ENCHANTED_BOOK)) continue;
					// an air result can never be produced (an offer's air result has
					// count 0): accept it and the good becomes an unsatisfiable need
					if (c.isAirItem(result)) continue;
					// several variants of one result item are allowed: the stable id keys
					// the needs/locked/hunt/name tables, the result is only the item
					Identifier key = result;
					JsonElement idElement = o.get("id");
					if (idElement != null && idElement.isJsonPrimitive()) {
						Identifier parsed = TradeMasterConfig.parseId(idElement.getAsString());
						if (parsed != null) key = parsed;
					}
					if (c.goodFor(key) != null || c.enchantments.containsKey(key)
							|| fileEnchantmentIds.contains(key)) {
						key = c.nextGoodKey(fileEnchantmentIds);
					}
					List<TradeOfferSpec.TradeCost> costs = readCosts(o.get("costs"));
					if (costs.isEmpty()) costs = TradeOfferSpec.defaultGoodCosts();
					ParsedEnchants enchants = readGoodEnchants(o.get("enchantments"), false, key);
					ParsedEnchants excluded = readGoodEnchants(o.get("excludeEnchantments"), true, key);
					c.goods.add(new GoodSpec(key, result,
							Math.max(1, Math.min(64, readInt(o, "resultCount", 1))),
							readBool(o, "enabled", true),
							Math.max(0, Math.min(64, readInt(o, "maxPrice", 64))),
							costs, readString(o, "name", ""),
							enchants.list(), readString(o, "nbt", ""),
							excluded.list(), readString(o, "excludeNbt", ""),
							enchants.invalid() || excluded.invalid(),
							enchants.rawJson(), excluded.rawJson()).normalized());
				}
			}
		}

		JsonObject antiCheat = sectionOrRoot(root, "antiCheat");
		if (antiCheat != null) {
			c.legitMode = readBool(antiCheat, "legitMode", c.legitMode);
			c.slowMode = readBool(antiCheat, "slowMode", c.slowMode);
			// same coupling as the legacy flat path: slow mode without legit is meaningless
			if (c.slowMode) c.legitMode = true;
			c.tpToVillager = readBool(antiCheat, "tpToVillager", c.tpToVillager);
			c.safeTp = readBool(antiCheat, "safeTp", c.safeTp);
			c.tpToItem = readBool(antiCheat, "tpToItem", c.tpToItem);
			c.preventAxeBreaking = readBool(antiCheat, "preventAxeBreaking", c.preventAxeBreaking);
			c.stopOnPlayerMove = readBool(antiCheat, "stopOnPlayerMove", c.stopOnPlayerMove);
			c.autoEat = readBool(antiCheat, "autoEat", c.autoEat);
			c.autoEatThreshold = Math.min(Math.max(
					readInt(antiCheat, "autoEatThreshold", c.autoEatThreshold), 1), 19);
			c.placeDelay = readInt(antiCheat, "placeDelay", c.placeDelay);
			c.interactDelay = readInt(antiCheat, "interactDelay", c.interactDelay);
		}

		JsonObject enchantmentSection = getSection(root, "enchantments");
		JsonObject enchantments = enchantmentSection != null ? enchantmentSection : root;
		if (enchantments != null) {
			// parse first, replace only when the file actually yielded targets: a
			// wrong-typed or absent section resolves to the flat root and finds nothing,
			// and clearing the whole table then would reset every enabled/level/price
			// choice to the registry defaults and persist that loss
			Map<Identifier, EnchantmentTarget> parsed = new LinkedHashMap<>();
			for (Map.Entry<String, JsonElement> entry : enchantments.entrySet()) {
				// a flat-root fallback must not read its sibling sections as targets
				if (SECTION_NAMES.contains(entry.getKey())) continue;
				Identifier id = TradeMasterConfig.parseId(entry.getKey());
				if (id == null || !entry.getValue().isJsonObject()) continue;
				JsonObject o = entry.getValue().getAsJsonObject();
				// a note object (none of the target keys) is not an entry: skip it, or it
				// becomes a bogus target id
				if (!looksLikeTargetEntry(o)) continue;
				parsed.put(id, new EnchantmentTarget(
						id,
						readBool(o, "enabled", false),
						Math.max(1, Math.min(99, readInt(o, "level", 1))),
						Math.max(1, Math.min(64, readInt(o, "maxPrice", 64)))));
			}
			if (enchantmentSection != null || !parsed.isEmpty()) {
				c.enchantments.clear();
				c.enchantments.putAll(parsed);
			}
		}

		// hand-edited values must land in the same ranges the GUIs enforce
		c.minLockEmeralds = Math.min(Math.max(c.minLockEmeralds, 1), 64);
		c.timeoutTicks = Math.max(c.timeoutTicks, 1200);
		c.villagerCheckInterval = Math.min(Math.max(c.villagerCheckInterval, 1), 72000);
		c.lecternHealGrace = Math.min(Math.max(c.lecternHealGrace, 20), 1200);
		c.professionHealCap = Math.min(Math.max(c.professionHealCap, 1), 20);
		c.lockMaxRetries = Math.min(Math.max(c.lockMaxRetries, -1), 999);
		c.offhandSwapRetries = Math.min(Math.max(c.offhandSwapRetries, -1), 999);
		c.postDispatchBreakRetries = Math.min(Math.max(c.postDispatchBreakRetries, -1), 999);
		c.placeDelay = Math.min(Math.max(c.placeDelay, 0), 20);
		c.interactDelay = Math.min(Math.max(c.interactDelay, 0), 20);
		// an out-of-range drop direction is a typo: drop it (unset) instead of
		// wrapping, or cursed books would fly somewhere the user never aimed
		if (c.curseDropYaw != null && (!Float.isFinite(c.curseDropYaw)
				|| c.curseDropYaw < -180f || c.curseDropYaw > 180f)) c.curseDropYaw = null;
		if (c.curseDropPitch != null && (!Float.isFinite(c.curseDropPitch)
				|| c.curseDropPitch < -90f || c.curseDropPitch > 90f)) c.curseDropPitch = null;
		// the delta is a size bounded ±64 in both GUIs
		if (c.villagerRegionDelta != null
				&& (c.villagerRegionDelta.getX() < -64 || c.villagerRegionDelta.getX() > 64
				|| c.villagerRegionDelta.getY() < -64 || c.villagerRegionDelta.getY() > 64
				|| c.villagerRegionDelta.getZ() < -64 || c.villagerRegionDelta.getZ() > 64)) {
			c.villagerRegionDelta = null;
		}
		c.villagerSphereRadius = Math.max(1, Math.min(64, c.villagerSphereRadius));

		if (includeHotkeys) MaliLibSupport.readHotkeys(sectionOrRoot(root, "hotkeys"));
	}

	/** Tolerates hand-edited files where a section has the wrong JSON type
	 * (e.g. "mechanism": []): skip the section instead of throwing and
	 * aborting every later section. */
	/** The editable token for a good enchantment filter: presence, exact, or at-least. */
	private static String enchantmentToken(GoodSpec.GoodEnchant enchantment) {
		return GoodEnchantFilter.token(enchantment, false);
	}

	/** Keeps an unparseable enchant filter usable for repair: write the ORIGINAL JSON
	 * element when the reader preserved it (this survives a result/id edit, where the
	 * on-disk seed lookup no longer matches), otherwise the parsed tokens. A good that
	 * is invalid without any preserved text gets a marker token so it cannot silently
	 * become "match everything" after a reload. */
	private static void writeEnchantArray(JsonObject o, String key,
			List<GoodSpec.GoodEnchant> parsed, @Nullable String rawJson,
			boolean filterInvalid, boolean exclude) {
		if (rawJson != null) {
			try {
				o.add(key, JsonParser.parseString(rawJson));
				return;
			} catch (RuntimeException ignored) {
				// fall through to the parsed form
			}
		}
		if (!parsed.isEmpty()) {
			JsonArray array = new JsonArray();
			for (GoodSpec.GoodEnchant enchantment : parsed) {
				array.add(GoodEnchantFilter.token(enchantment, false));
			}
			o.add(key, array);
			return;
		}
		if (filterInvalid) {
			JsonArray array = new JsonArray();
			array.add(INVALID_FILTER_MARKER);
			o.add(key, array);
		} else {
			o.remove(key);
		}
	}

	private static final String INVALID_FILTER_MARKER = "@@invalid-filter";

	/** Serialises the per-target trade shapes plus the shared "air item" list. Slot
	 * positions are preserved (slot 2 stays slot 2), so hand-added slots 3..N survive
	 * a save and are matched positionally. */
	private static JsonObject writeOffers(TradeMasterConfig c, JsonObject root) {
		// update the section IN PLACE: a hand-written key inside it (a note, a key from
		// a newer version) must survive a save, exactly like the rest of the file
		JsonObject offers = getSection(root, "offers");
		if (offers == null) offers = new JsonObject();
		JsonArray air = new JsonArray();
		for (String item : c.airItems) {
			if (item != null && !item.isBlank()) air.add(item.trim());
		}
		offers.add("airItems", air);
		// seed each entry from the object already on disk so a hand-written key INSIDE
		// an entry survives too: the section-level merge above only protects keys
		// directly under "offers", and rebuilding these sub-objects from scratch used
		// to drop a note/forward-compat key nested one level deeper
		JsonObject oldSpecs = getSection(offers, "specs");
		JsonObject specs = new JsonObject();
		// seed with the on-disk keys the model does NOT own: a hand-written note (an object
		// carrying neither entry key) survives a save, exactly like the enchantments section.
		// A stale SPEC entry is dropped instead of kept: the reader would turn it back into a
		// target the model no longer has.
		if (oldSpecs != null) {
			for (Map.Entry<String, JsonElement> e : oldSpecs.entrySet()) {
				if (looksLikeSpecEntry(e.getValue())) continue;
				specs.add(e.getKey(), e.getValue());
			}
		}
		for (Map.Entry<Identifier, TradeOfferSpec> entry : c.tradeSpecs.entrySet()) {
			TradeOfferSpec spec = entry.getValue().normalized();
			JsonObject o = entryObject(oldSpecs, entry.getKey());
			o.add("costs", writeCosts(spec.costs()));
			o.addProperty("result", spec.result().toString());
			specs.add(entry.getKey().toString(), o);
		}
		offers.add("specs", specs);

		JsonArray oldGoods = getArray(offers, "goods");
		JsonArray goods = new JsonArray();
		java.util.Set<JsonObject> claimedLegacy = java.util.Collections.newSetFromMap(
				new java.util.IdentityHashMap<>());
		for (GoodSpec good : c.goods) {
			GoodSpec g = good.normalized();
			JsonObject o = goodEntryObject(oldGoods, g.id(), g.result(), claimedLegacy);
			o.addProperty("id", g.id().toString());
			o.addProperty("result", g.result().toString());
			o.addProperty("resultCount", g.resultCount());
			o.addProperty("enabled", g.enabled());
			o.addProperty("maxPrice", g.maxPrice());
			o.add("costs", writeCosts(g.costs()));
			if (!g.filterName().isBlank()) o.addProperty("name", g.filterName());
			else o.remove("name");
			if (!g.filterNbt().isBlank()) o.addProperty("nbt", g.filterNbt());
			else o.remove("nbt");
			if (!g.filterNbtExclude().isBlank()) o.addProperty("excludeNbt", g.filterNbtExclude());
			else o.remove("excludeNbt");
			// the combined flag covers a bad include OR exclude field; only the field
			// whose raw JSON was not preserved (or the ambiguous no-raw case) gets the
			// marker, so a bad include never pollutes a valid/empty exclude list
			boolean includeInvalid = g.filterInvalid() && g.rawExcludeEnchants() == null;
			boolean excludeInvalid = g.filterInvalid() && g.rawIncludeEnchants() == null;
			writeEnchantArray(o, "enchantments", g.filterEnchantments(),
					g.rawIncludeEnchants(), includeInvalid, false);
			writeEnchantArray(o, "excludeEnchantments", g.excludedEnchantments(),
					g.rawExcludeEnchants(), excludeInvalid, true);
			goods.add(o);
		}
		offers.add("goods", goods);
		offers.addProperty("nonBookDisposal", c.nonBookDisposal.name());
		return offers;
	}

	/** Whether a JSON value looks like a spec entry (the writer always emits these keys), so a
	 * hand-written note can be told apart from an entry to preserve or drop. */
	private static boolean looksLikeSpecEntry(JsonElement value) {
		if (value == null || !value.isJsonObject()) return false;
		JsonObject o = value.getAsJsonObject();
		return o.has("costs") || o.has("result");
	}

	private static JsonArray writeCosts(List<TradeOfferSpec.TradeCost> costs) {
		JsonArray array = new JsonArray();
		for (TradeOfferSpec.TradeCost cost : costs) {
			JsonObject o = new JsonObject();
			o.addProperty("item", cost.item().toString());
			o.addProperty("count", cost.count());
			array.add(o);
		}
		return array;
	}

	/** Reads a cost slot list. A slot may be a plain item string ("minecraft:book",
	 * meaning one) or {item, count}; a slot whose item is missing or unparsable becomes
	 * air, i.e. "not required". Positions are never dropped or reordered. */
	private static List<TradeOfferSpec.TradeCost> readCosts(@Nullable JsonElement element) {
		List<TradeOfferSpec.TradeCost> costs = new ArrayList<>();
		if (element == null || !element.isJsonArray()) return costs;
		for (JsonElement e : element.getAsJsonArray()) {
			Identifier item = null;
			int count = 0;
			if (e.isJsonPrimitive()) {
				item = TradeMasterConfig.parseId(e.getAsString());
				count = 1;
			} else if (e.isJsonObject()) {
				JsonObject co = e.getAsJsonObject();
				JsonElement itemElement = co.get("item");
				if (itemElement != null && itemElement.isJsonPrimitive()) {
					item = TradeMasterConfig.parseId(itemElement.getAsString());
				}
				count = readInt(co, "count", 1);
			}
			costs.add(new TradeOfferSpec.TradeCost(item, count));
		}
		return costs;
	}

	/** Reads one spec. A slot may be written as a plain item string ("minecraft:book",
	 * meaning one) or as {item, count}; a slot whose item is missing or unparsable
	 * becomes air, i.e. "not required". Positions are never dropped or reordered.
	 * A spec written with NO costs at all is a mistake that would declare "pays
	 * nothing" and match nothing: it falls back to the default shape, exactly as an
	 * absent spec does. */
	private static TradeOfferSpec readOfferSpec(JsonObject o) {
		List<TradeOfferSpec.TradeCost> costs = readCosts(o.get("costs"));
		if (costs.isEmpty()) costs = TradeOfferSpec.defaults().costs();
		Identifier result = TradeOfferSpec.ENCHANTED_BOOK;
		JsonElement resultElement = o.get("result");
		if (resultElement != null && resultElement.isJsonPrimitive()) {
			Identifier parsed = TradeMasterConfig.parseId(resultElement.getAsString());
			if (parsed != null) result = parsed;
		}
		return new TradeOfferSpec(List.copyOf(costs), result).normalized();
	}

	/** A named section, or the root itself for a file that predates sections (the
	 * early flat layout wrote the same keys at the top level, and the reads fall back
	 * to their defaults when a key is absent either way). */
	private static JsonObject sectionOrRoot(JsonObject root, String name) {
		JsonObject section = getSection(root, name);
		return section != null ? section : root;
	}

	private static @Nullable JsonObject getSection(JsonObject root, String key) {
		JsonElement e = root.get(key);
		return e != null && e.isJsonObject() ? e.getAsJsonObject() : null;
	}

	private static @Nullable JsonArray getArray(JsonObject root, String key) {
		JsonElement e = root.get(key);
		return e != null && e.isJsonArray() ? e.getAsJsonArray() : null;
	}

	/** The named section already on disk, reused so hand-written keys this version does
	 * not know about survive a save; a fresh object when there is none (or it has the
	 * wrong type). Mirrors how the root itself is seeded from disk. */
	private static JsonObject sectionForWrite(JsonObject root, String name) {
		JsonObject existing = getSection(root, name);
		return existing != null ? existing : new JsonObject();
	}

	/** Whether a JSON value looks like a target entry (the writer always emits these
	 * keys), so a non-model key can be told apart from a hand-written note object. */
	private static boolean looksLikeTargetEntry(JsonElement value) {
		if (value == null || !value.isJsonObject()) return false;
		JsonObject o = value.getAsJsonObject();
		return o.has("enabled") || o.has("level") || o.has("maxPrice");
	}

	/** Reads an id stored as a string, normalising it the way the GUI writes it
	 * (lowercase; a namespaceless value means minecraft:). An unparsable/absent value
	 * keeps the current one rather than blanking it. */
	private static String readIdString(JsonObject o, String key, String fallback) {
		JsonElement e = o.get(key);
		if (e == null || !e.isJsonPrimitive()) return fallback;
		String raw = e.getAsString().trim().toLowerCase(java.util.Locale.ROOT);
		if (raw.isEmpty()) return fallback;
		Identifier id = raw.indexOf(':') >= 0 ? TradeMasterConfig.parseId(raw) : TradeMasterConfig.parseId("minecraft:" + raw);
		return id == null ? fallback : id.toString();
	}

	/** The object already stored for {@code id} under {@code specs}, so a hand-written
	 * key this version does not know about survives the save; a fresh object otherwise.
	 * Matching is by PARSED id: a namespaceless hand-written key ("sharpness") loads as
	 * minecraft:sharpness, so a raw-string lookup would miss it. When two disk keys parse
	 * to the same id the LAST wins, exactly as the reader's map put overwrites. */
	private static JsonObject entryObject(@Nullable JsonObject specs, Identifier id) {
		JsonObject found = null;
		if (specs != null) {
			for (Map.Entry<String, JsonElement> e : specs.entrySet()) {
				if (!e.getValue().isJsonObject()) continue;
				Identifier parsed = TradeMasterConfig.parseId(e.getKey());
				if (parsed != null && parsed.equals(id)) found = e.getValue().getAsJsonObject();
			}
		}
		return found != null ? found : new JsonObject();
	}

	/** The stored goods entry whose result is {@code result}: goods are identified by
	 * their result item, so that is the key a hand-written extra key hangs off. Matched
	 * by parsed id, for the same namespaceless reason as {@link #entryObject}. */
	private static JsonObject goodEntryObject(@Nullable JsonArray goods, Identifier key,
			Identifier result, java.util.Set<JsonObject> claimedLegacy) {
		if (goods != null) {
			JsonObject legacy = null;
			for (JsonElement e : goods) {
				if (!e.isJsonObject()) continue;
				JsonObject o = e.getAsJsonObject();
				JsonElement idElement = o.get("id");
				if (idElement != null && idElement.isJsonPrimitive()) {
					Identifier parsed = TradeMasterConfig.parseId(idElement.getAsString());
					if (parsed != null && parsed.equals(key)) return o;
				}
				JsonElement r = o.get("result");
				if (legacy == null && !claimedLegacy.contains(o)
						&& r != null && r.isJsonPrimitive()) {
					Identifier parsed = TradeMasterConfig.parseId(r.getAsString());
					if (parsed != null && parsed.equals(result) && idElement == null) legacy = o;
				}
			}
			if (legacy != null) {
				// id-less legacy entries are 1:1 with model goods; reusing one object for
				// two same-result variants corrupted both entries on write
				claimedLegacy.add(legacy);
				return legacy;
			}
		}
		return new JsonObject();
	}

	private static <E extends Enum<E>> E readEnum(JsonObject o, String key, E fallback) {
		JsonElement e = o.get(key);
		if (e == null || !e.isJsonPrimitive()) return fallback;
		try {
			return Enum.valueOf(fallback.getDeclaringClass(), e.getAsString());
		} catch (IllegalArgumentException ex) {
			return fallback;
		}
	}

	private static String readString(JsonObject o, String key, String fallback) {
		JsonElement e = o.get(key);
		return e != null && e.isJsonPrimitive() ? e.getAsString() : fallback;
	}

	private record ParsedEnchants(List<GoodSpec.GoodEnchant> list, boolean invalid,
			@Nullable String rawJson) {}

	/** Reads a good's structured enchantment filter from an object or token array.
	 * Object entries are {@code {id: level}} (0 = absence), token-array entries use the
	 * documented range syntax, and object-array entries honour {@code level}/{@code atLeast}
	 * or {@code minLevel}/{@code maxLevel}. Any token that cannot be parsed marks the
	 * WHOLE filter invalid: dropping it would silently turn the filter into "match any
	 * offer of this result item". */
	private static ParsedEnchants readGoodEnchants(@Nullable JsonElement element,
			boolean excludeField, Identifier key) {
		List<GoodSpec.GoodEnchant> result = new ArrayList<>();
		boolean invalid = false;
		if (element != null && element.isJsonObject()) {
			for (Map.Entry<String, JsonElement> entry : element.getAsJsonObject().entrySet()) {
				Identifier id = TradeMasterConfig.parseId(entry.getKey());
				if (id == null) {
					invalid = true;
					warnBadEnchant(key, entry.getKey(), "unknown id");
					continue;
				}
				Integer level = null;
				JsonElement value = entry.getValue();
				try {
					if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) level = value.getAsInt();
					else if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
						level = Integer.parseInt(value.getAsString().trim());
					}
				} catch (RuntimeException ignored) {
					level = null;
				}
				if (level == null || level < 0 || level > 99) {
					invalid = true;
					warnBadEnchant(key, entry.getKey(), "level out of range");
					continue;
				}
				result.add(level == 0 ? GoodSpec.GoodEnchant.absent(id)
						: GoodSpec.GoodEnchant.exact(id, level));
			}
		} else if (element != null && element.isJsonArray()) {
			for (JsonElement e : element.getAsJsonArray()) {
				if (e.isJsonPrimitive() && e.getAsJsonPrimitive().isString()) {
					GoodSpec.GoodEnchant parsed = GoodEnchantFilter.parseToken(e.getAsString(), excludeField);
					if (parsed == null) {
						invalid = true;
						warnBadEnchant(key, e.getAsString(), "bad range/token");
					} else {
						result.add(parsed);
					}
				} else if (e.isJsonObject()) {
					JsonObject o = e.getAsJsonObject();
					JsonElement idElement = o.get("id");
					if (idElement == null || !idElement.isJsonPrimitive()) {
						invalid = true;
						warnBadEnchant(key, e.toString(), "missing id");
						continue;
					}
					Identifier id = TradeMasterConfig.parseId(idElement.getAsString());
					if (id == null) {
						invalid = true;
						warnBadEnchant(key, e.toString(), "unknown id");
						continue;
					}
					if (o.has("minLevel") || o.has("maxLevel")) {
						int min = readLevel(o, "minLevel", 0);
						int max = readLevel(o, "maxLevel", 0);
						if (min == INVALID_LEVEL || max == INVALID_LEVEL || !validRange(min, max)) {
							invalid = true;
							warnBadEnchant(key, e.toString(), "bad min/max range");
							continue;
						}
						result.add(GoodSpec.GoodEnchant.range(id, min, max));
					} else {
						int level = readLevel(o, "level", 0);
						if (level == INVALID_LEVEL || level < 0 || level > 99) {
							invalid = true;
							warnBadEnchant(key, e.toString(), "level out of range");
							continue;
						}
						int atLeast = readOptionalBool(o, "atLeast");
						if (atLeast == BOOLEAN_INVALID) {
							invalid = true;
							warnBadEnchant(key, e.toString(), "bad atLeast");
							continue;
						}
						if (atLeast == 1) {
							result.add(GoodSpec.GoodEnchant.range(id, level <= 0 ? 1 : level, 0));
						} else {
							result.add(level == 0 ? GoodSpec.GoodEnchant.absent(id)
									: GoodSpec.GoodEnchant.exact(id, level));
						}
					}
				} else {
					invalid = true;
					warnBadEnchant(key, e.toString(), "not a string or object");
				}
			}
		} else if (element != null) {
			// a wrong-typed field (a bare string, a number) previously fell through with
			// an EMPTY valid list, which silently turned the filter into "match all"
			invalid = true;
			warnBadEnchant(key, element.toString(), "not an object or array");
		}
		return new ParsedEnchants(result, invalid,
				invalid && element != null ? element.toString() : null);
	}

	private static boolean validRange(int min, int max) {
		if (min < 0 || max < 0 || min > 99 || max > 99) return false;
		return max == 0 || max >= min;
	}

	private static final int INVALID_LEVEL = Integer.MIN_VALUE;

	/** Reads an optional level field strictly: a present non-number must not fall back
	 * to 0 (which means ABSENCE and would invert the filter). */
	private static int readLevel(JsonObject o, String key, int fallback) {
		JsonElement e = o.get(key);
		if (e == null) return fallback;
		if (!e.isJsonPrimitive()) return INVALID_LEVEL;
		try {
			return e.getAsInt();
		} catch (RuntimeException ex) {
			if (e.getAsJsonPrimitive().isString()) {
				try {
					return Integer.parseInt(e.getAsString().trim());
				} catch (RuntimeException ignored) {
					// fall through: invalid
				}
			}
			return INVALID_LEVEL;
		}
	}

	private static final int BOOLEAN_INVALID = -1;

	/** Strict optional boolean: a present garbage value must not silently mean false. */
	private static int readOptionalBool(JsonObject o, String key) {
		JsonElement e = o.get(key);
		if (e == null) return 0;
		if (!e.isJsonPrimitive()) return BOOLEAN_INVALID;
		JsonPrimitive p = e.getAsJsonPrimitive();
		if (p.isBoolean()) return p.getAsBoolean() ? 1 : 0;
		if (p.isString()) {
			if (p.getAsString().equalsIgnoreCase("true")) return 1;
			if (p.getAsString().equalsIgnoreCase("false")) return 0;
		}
		return BOOLEAN_INVALID;
	}

	private static void warnBadEnchant(Identifier key, String token, String reason) {
		if (TradeMaster.LOGGER != null) {
			TradeMaster.LOGGER.warn(
					"Invalid enchantment filter token for good {} ({}): {} - the good stays unusable until edited",
					key, reason, token);
		}
	}

	private static boolean readBool(JsonObject o, String key, boolean fallback) {
		JsonElement e = o.get(key);
		if (e == null || !e.isJsonPrimitive()) return fallback;
		JsonPrimitive p = e.getAsJsonPrimitive();
		if (p.isBoolean()) return p.getAsBoolean();
		// a number or a random string must not silently coerce a value
		if (p.isString()) {
			String s = p.getAsString();
			if (s.equalsIgnoreCase("true")) return true;
			if (s.equalsIgnoreCase("false")) return false;
		}
		return fallback;
	}

	private static int readInt(JsonObject o, String key, int fallback) {
		JsonElement e = o.get(key);
		if (e == null || !e.isJsonPrimitive()) return fallback;
		try {
			return e.getAsInt();
		} catch (RuntimeException ex) {
			// a malformed value (e.g. "3" in quotes) must fall back instead of
			// aborting the whole load and resetting every later section
			return fallback;
		}
	}

	private static @Nullable Float readFloat(@Nullable JsonElement e) {
		if (e == null || !e.isJsonPrimitive()) return null;
		try {
			float value = e.getAsFloat();
			// Gson parses "NaN"/"Infinity" strings; GSON.toJson later rejects those
			// values, so a hand-edited file must never load one into the model
			return Float.isFinite(value) ? value : null;
		} catch (RuntimeException ex) {
			return null;
		}
	}

	/** Whether the named object member is a value {@code readBool} can read: a JSON
	 * boolean or a case-insensitive "true"/"false" string (null/number/other strings
	 * must not be mistaken for a valid value and skip a valid old key). */
	private static boolean isBoolean(JsonObject o, String key) {
		JsonElement e = o.get(key);
		if (e == null || !e.isJsonPrimitive()) return false;
		JsonPrimitive p = e.getAsJsonPrimitive();
		if (p.isBoolean()) return true;
		if (p.isString()) {
			String s = p.getAsString();
			return s.equalsIgnoreCase("true") || s.equalsIgnoreCase("false");
		}
		return false;
	}

	/** Reads a tick count stored as a number or as a duration string like "1h30min". */
	private static int readDuration(JsonObject o, String key, int fallback) {
		JsonElement e = o.get(key);
		if (e == null || !e.isJsonPrimitive()) return fallback;
		try {
			if (e.getAsJsonPrimitive().isNumber()) {
				int value = e.getAsInt();
				return value > 0 ? value : fallback;
			}
			int parsed = DurationParser.parse(e.getAsString());
			return parsed > 0 ? parsed : fallback;
		} catch (RuntimeException ex) {
			return fallback;
		}
	}

	private static @Nullable JsonElement writePos(@Nullable BlockPos pos) {
		if (pos == null) return com.google.gson.JsonNull.INSTANCE;
		JsonArray arr = new JsonArray();
		arr.add(pos.getX());
		arr.add(pos.getY());
		arr.add(pos.getZ());
		return arr;
	}

	private static @Nullable BlockPos readPos(@Nullable JsonElement e) {
		if (e == null || !e.isJsonArray() || e.getAsJsonArray().size() != 3) return null;
		JsonArray arr = e.getAsJsonArray();
		try {
			long x = arr.get(0).getAsLong();
			long y = arr.get(1).getAsLong();
			long z = arr.get(2).getAsLong();
			// sanity bounds mirroring the GUIs; no level is available at load
			// time, so y is checked against the widest vanilla build range. Compare
			// as long so Integer.MIN_VALUE / out-of-int values cannot wrap past it.
			if (x < -30_000_000L || x > 30_000_000L || z < -30_000_000L || z > 30_000_000L) return null;
			if (y < -2048 || y > 2047) return null;
			return new BlockPos((int) x, (int) y, (int) z);
		} catch (RuntimeException ex) {
			return null;
		}
	}
}
