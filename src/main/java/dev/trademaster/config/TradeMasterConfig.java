package dev.trademaster.config;

import dev.trademaster.compat.McIds;
import dev.trademaster.compat.McEnchantTags;
import dev.trademaster.compat.McRegistry;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Registry;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.enchantment.Enchantment;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * Single source of truth for all settings. Every entry point (in-game main
 * menu, ModMenu, maLiLib GUI) reads and writes this model; the maLiLib
 * adapter is only a view on top of it.
 */
public final class TradeMasterConfig {

	public static final TradeMasterConfig INSTANCE = new TradeMasterConfig();

	// mechanism
	public RerollMechanism rerollMechanism = RerollMechanism.AXE;
	public DetectionMode detectionMode = DetectionMode.PACKET;

	// matching / locking
	public boolean reserveCheaperTraders = false;
	public int minLockEmeralds = 1;
	/** Treat the offer's ACTUALLY CHARGED (discounted / demand-adjusted) price as its
	 * sale price for matching, budgets and messages. Off by default: the base price is
	 * used, matching the historic behaviour. Cannot be switched while a run is active. */
	public boolean discountedPriceAsSalePrice = false;
	/** Coexist with preview mods that wrap the merchant menu (VisibleTraders and its
	 * ports): their client appends the villager's still-locked FUTURE trades to the open
	 * menu. Those entries cannot be bought, so matching/locking must read the server-
	 * confirmed offer list, never the menu's combined view. The VisibleTraders payload is
	 * watched for in the connection mixin as a diagnostic. On by default. */
	public boolean compatibleWithVisibleTraders = true;
	public boolean timeoutEnabled = false;
	public int timeoutTicks = 20 * 60 * 60;
	/** Per-phase safety timeouts (profession/detection/execution). Default on. */
	public boolean phaseTimeoutsEnabled = true;
	/** Ticks between villager presence scans while resting in AWAIT_VILLAGER. */
	public int villagerCheckInterval = 20;
	/** Grace before the lectern/profession self-heal fires (ticks). Default 6s. */
	public int lecternHealGrace = 20 * 6;
	/** Opt-in: dispatch a villager that still has no profession after the heal cap. */
	public boolean professionHealCapEnabled = false;
	/** Max lectern refreshes per villager while waiting for the profession. */
	public int professionHealCap = 3;
	/** Detection region: origin + (dx,dy,dz) extension. Both required for staging waits. */
	public @Nullable BlockPos villagerRegionOrigin = null;
	public @Nullable BlockPos villagerRegionDelta = null;
	/** Staging-area fallback: villagers within this radius of the lectern count as
	 * reachable by the minecart when the region coords are not configured. */
	public int villagerSphereRadius = 8;
	public boolean autoDisableAfterLock = false;
	/** Hunt-cheaper mode: a locked enchantment stays live and is re-rolled until a
	 * strictly cheaper copy appears. Mutually exclusive with autoDisableAfterLock;
	 * when both are somehow set, autoDisableAfterLock wins. */
	public boolean huntCheaper = false;
	/** Max lock retries after a CLEAN pre-click failure (the merchant menu vanished
	 * before the click): a click that was already sent is never re-sent, its unknown
	 * outcome is dispatched instead. -1 = unlimited. */
	public int lockMaxRetries = -1;
	/** Max post-dispatch lectern-break retries before the run stops; -1 retries
	 * forever. The break must eventually succeed, but a block that can never be
	 * broken (swapped out, out of reach) must not hang the run silently. */
	public int postDispatchBreakRetries = 2;
	/** Max offhand-swap retries per chest when the server rejects the swap and
	 * the chest still has space (deposit); -1 retries forever. */
	public int offhandSwapRetries = 3;
	/** Opt-in for modified librarian professions (datapacks that put several
	 * enchantments on one book): the start precheck then demands 64 emeralds
	 * (the hard price cap) so any rolled book stays payable. */
	public boolean multiEnchantProtection = false;
	public boolean displayRolls = true;
	public boolean debugLog = false;

	// naming
	public boolean namingEnabled = false;
	public boolean forceNamePriceOne = false;
	public final LinkedHashMap<ResourceLocation, String> customEnchantNames = new LinkedHashMap<>();
	/** Manual owner for an ambiguous deduction name (alias / display name / registry
	 * path), keyed by the name text and mapped to one demand id. Persisted so the choice
	 * survives restarts; unresolved collisions drop the name from the deduction index. */
	public final LinkedHashMap<String, ResourceLocation> aliasChoices = new LinkedHashMap<>();
	/** Display names actually used at naming time, mapped back to their enchantment.
	 * Keeps named-villager deduction working across game-language switches. */
	public final LinkedHashMap<String, ResourceLocation> nameHistory = new LinkedHashMap<>();
	/** An unconfirmed purchase's targets carried past the next start; persisted so a
	 * client restart cannot re-demand (and re-buy) an item that may already have been
	 * delivered. One entry per (world, dimension) context so visiting another world
	 * cannot merge or retarget the skip; each entry is consumed only by a successful
	 * start in a matching context. */
	public final List<PendingUnproven> pendingUnproven = new ArrayList<>();

	/** Pending unproven-purchase skip for one world/dimension context. */
	public static final class PendingUnproven {
		public @Nullable String world;
		public @Nullable ResourceLocation dimension;
		public final java.util.LinkedHashSet<ResourceLocation> targets = new java.util.LinkedHashSet<>();

		public PendingUnproven(@Nullable String world, @Nullable ResourceLocation dimension) {
			this.world = world;
			this.dimension = dimension;
		}
	}

	/** Returns the existing entry for exactly this (world, dimension) pair or adds a new one. */
	public PendingUnproven pendingUnprovenEntry(@Nullable String world, @Nullable ResourceLocation dimension) {
		for (PendingUnproven entry : this.pendingUnproven) {
			if (java.util.Objects.equals(entry.world, world)
					&& java.util.Objects.equals(entry.dimension, dimension)) {
				return entry;
			}
		}
		PendingUnproven entry = new PendingUnproven(world, dimension);
		this.pendingUnproven.add(entry);
		return entry;
	}

	/** Whether an entry was captured in the current world/dimension (null = unknown). */
	public static boolean pendingUnprovenAppliesHere(PendingUnproven entry, @Nullable String currentWorld,
			@Nullable ResourceLocation currentDimension) {
		boolean worldMatches = entry.world == null || currentWorld == null
				|| entry.world.equals(currentWorld)
				|| ("sp:*".equals(entry.world) && currentWorld.startsWith("sp:"));
		boolean dimensionMatches = entry.dimension == null
				|| entry.dimension.equals(currentDimension);
		return worldMatches && dimensionMatches;
	}

	// ---- trade offers: unusual cost shapes ---------------------------------
	/** Item ids that mean "this cost slot is not charged at all". Applied to BOTH
	 * sides: a slot the OFFER fills with one of these counts as not charged, and the
	 * same id (or an empty field) in a spec means "this slot is not required". */
	public final List<String> airItems = new ArrayList<>(List.of("minecraft:air"));

	/** Per-target trade shape. Absent = {@link TradeOfferSpec#defaults()}, i.e. exactly
	 * the emerald + book trade the mod required before this feature existed. */
	public final LinkedHashMap<ResourceLocation, TradeOfferSpec> tradeSpecs = new LinkedHashMap<>();

	/** Whether an item id counts as "air" (not charged). A null id (an item that could
	 * not be parsed) also counts as air, so a spec field left empty means "not required". */
	public boolean isAirItem(@Nullable ResourceLocation id) {
		if (id == null) return true;
		String text = id.toString();
		// the canonical sentinel is ALWAYS air, even if the user emptied the list:
		// specs and the "switch a row off" action write it and must stay effective
		if ("minecraft:air".equals(text)) return true;
		for (String air : this.airItems) {
			if (air == null || air.isBlank()) continue;
			if (air.trim().equalsIgnoreCase(text)) return true;
		}
		return false;
	}

	/** The spec for a target, or the default (emerald + book ×1) when none was set. */
	public TradeOfferSpec specFor(ResourceLocation id) {
		TradeOfferSpec spec = this.tradeSpecs.get(id);
		return spec == null ? TradeOfferSpec.defaults() : spec;
	}

	/** Custom goods to reroll for: offers whose result is not an enchanted book.
	 * Identified by a stable key so several NBT variants of one result item can coexist. */
	public final List<GoodSpec> goods = new ArrayList<>();

	/** What happens to a bought good when every bound chest refuses it: stop with a
	 * message, or drop it facing the configured drop direction. */
	public NonBookDisposal nonBookDisposal = NonBookDisposal.CHEST_THEN_STOP;

	public List<GoodSpec> enabledGoods() {
		List<GoodSpec> result = new ArrayList<>();
		for (GoodSpec good : this.goods) {
			if (good.enabled()) result.add(good);
		}
		return result;
	}

	/** The good whose stable key is {@code id}, or null. */
	public @Nullable GoodSpec goodFor(ResourceLocation id) {
		for (GoodSpec good : this.goods) {
			if (good.id().equals(id)) return good;
		}
		return null;
	}

	/** Every good whose result item is {@code result} (several NBT variants allowed). */
	public List<GoodSpec> goodsForResult(ResourceLocation result) {
		List<GoodSpec> found = new ArrayList<>();
		for (GoodSpec good : this.goods) {
			if (good.result().equals(result)) found.add(good);
		}
		return found;
	}

	/** Monotonic within this session so removing a good and adding a new one never
	 * reuses its id while an active run's locked/voucher state may still reference it. */
	private static int lastGoodKey = 0;

	private static int goodKeyNumber(ResourceLocation id) {
		if (id == null || !"trademaster".equals(id.getNamespace())) return 0;
		String p = id.getPath();
		if (!p.startsWith("good_")) return 0;
		try {
			return Math.max(0, Integer.parseInt(p.substring(5)));
		} catch (NumberFormatException e) {
			return 0;
		}
	}

	/** Remember a removed/generated key so a later add advances past it. */
	public static void noteGoodKey(ResourceLocation id) {
		lastGoodKey = Math.max(lastGoodKey, goodKeyNumber(id));
	}

	/** A fresh stable key for a newly added good variant; never collides with a good
	 * key or an enchantment id (all three share the needs table). */
	public ResourceLocation nextGoodKey() {
		return nextGoodKey(java.util.Set.of());
	}

	/** As {@link #nextGoodKey()}, also avoiding ids reserved by the file being loaded
	 * (enchantment targets are parsed after goods, so the model is still empty then). */
	public ResourceLocation nextGoodKey(java.util.Set<ResourceLocation> reserved) {
		for (GoodSpec good : this.goods) noteGoodKey(good.id());
		for (ResourceLocation id : this.customEnchantNames.keySet()) noteGoodKey(id);
		for (ResourceLocation id : this.aliasChoices.values()) noteGoodKey(id);
		for (ResourceLocation id : this.nameHistory.values()) noteGoodKey(id);
		for (ResourceLocation id : this.tradeSpecs.keySet()) noteGoodKey(id);
		if (reserved != null) for (ResourceLocation id : reserved) noteGoodKey(id);
		for (PendingUnproven entry : this.pendingUnproven) {
			if (entry == null) continue;
			for (ResourceLocation id : entry.targets) noteGoodKey(id);
		}
		for (int i = Math.max(1, lastGoodKey + 1); ; i++) {
			lastGoodKey = Math.max(lastGoodKey, i);
			ResourceLocation candidate = McIds.of("trademaster", "good_" + i);
			if (candidate == null) continue;
			if (goodFor(candidate) != null || this.enchantments.containsKey(candidate)
					|| this.tradeSpecs.containsKey(candidate)
					|| (reserved != null && reserved.contains(candidate))) continue;
			return candidate;
		}
	}

	// positions (nullable until picked/configured)
	public @Nullable BlockPos lecternPos = null;
	public @Nullable BlockPos summonButtonPos = null;
	public @Nullable BlockPos sendAwayButtonPos = null;
	/** The minecart dispenser checked before each summon (null = skip the check). A
	 * dispenser's contents can only be read by opening it, so the check briefly opens and
	 * closes this block. */
	public @Nullable BlockPos dispenserPos = null;
	/** Overflow chests for enchanted books when the inventory is full; tried in order. */
	public final List<BlockPos> chestPositions = new ArrayList<>();

	/** Upper bound for bound chests: a hand-edited file with thousands of entries
	 * would otherwise be read, kept and rewritten in full on every save. */
	public static final int MAX_CHESTS = 64;

	/** Upper bound for the non-tradeable profession list: {@code isNonTradeable} scans it on
	 * hot paths, so a hand-edited file with thousands of entries must not be read in full. */
	public static final int MAX_NON_TRADEABLE = 64;

	/** Upper bound for the "air item" list and the custom-goods list: both are scanned per
	 * offer and a hand-edited/broken file with thousands of entries must not be read in
	 * full. Far above any real configuration. */
	public static final int MAX_AIR_ITEMS = 1024;
	public static final int MAX_GOODS = 1024;

	/** Upper bound for stored per-world/server coordinate profiles (a hand-edited file
	 * must not make every config read/save unbounded). */
	public static final int MAX_WORLD_PROFILES = 512;

	/** Coordinate profiles keyed by exact (world/server key, dimension). The live position
	 * fields below are a view of the active profile while in a world; leaving a world
	 * clears them so a new world never inherits another world's coordinates. */
	public final List<WorldProfile> worldProfiles = new ArrayList<>();
	/** Coordinates read from a pre-profile config file, waiting for the user to say which
	 * world/server they belong to (or discard them). */
	public @Nullable WorldProfile legacyPendingProfile = null;
	private @Nullable String activeWorldKey = null;
	private @Nullable ResourceLocation activeDimension = null;
	private transient @Nullable WorldProfile activeProfile = null;
	/** Last bound profile's position snapshot, kept for the legacy root mirror after
	 * leaving a world so a downgrade still sees the last played world's coordinates. */
	private transient @Nullable WorldProfile lastMirrorProfile = null;

	/** One world/server+dimension set of coordinates. */
	public static final class WorldProfile {
		public @Nullable String world;
		public @Nullable ResourceLocation dimension;
		public @Nullable BlockPos lecternPos;
		public @Nullable BlockPos summonButtonPos;
		public @Nullable BlockPos sendAwayButtonPos;
		public @Nullable BlockPos dispenserPos;
		public @Nullable BlockPos grindstonePos;
		public @Nullable BlockPos villagerRegionOrigin;
		public @Nullable BlockPos villagerRegionDelta;
		public final List<BlockPos> chestPositions = new ArrayList<>();
		public int villagerSphereRadius = 8;

		public WorldProfile(@Nullable String world, @Nullable ResourceLocation dimension) {
			this.world = world;
			this.dimension = dimension;
		}

		public boolean hasAnyPosition() {
			return this.lecternPos != null || this.summonButtonPos != null
					|| this.sendAwayButtonPos != null || this.dispenserPos != null
					|| this.grindstonePos != null || this.villagerRegionOrigin != null
					|| this.villagerRegionDelta != null || !this.chestPositions.isEmpty()
					|| this.villagerSphereRadius != 8;
		}

		public void loadInto(TradeMasterConfig c) {
			c.lecternPos = this.lecternPos;
			c.summonButtonPos = this.summonButtonPos;
			c.sendAwayButtonPos = this.sendAwayButtonPos;
			c.dispenserPos = this.dispenserPos;
			c.grindstonePos = this.grindstonePos;
			c.villagerRegionOrigin = this.villagerRegionOrigin;
			c.villagerRegionDelta = this.villagerRegionDelta;
			c.chestPositions.clear();
			for (BlockPos pos : this.chestPositions) {
				if (pos != null) c.chestPositions.add(pos.immutable());
			}
			c.villagerSphereRadius = Math.max(1, Math.min(64, this.villagerSphereRadius));
		}

		public void captureFrom(TradeMasterConfig c) {
			this.lecternPos = c.lecternPos;
			this.summonButtonPos = c.summonButtonPos;
			this.sendAwayButtonPos = c.sendAwayButtonPos;
			this.dispenserPos = c.dispenserPos;
			this.grindstonePos = c.grindstonePos;
			this.villagerRegionOrigin = c.villagerRegionOrigin;
			this.villagerRegionDelta = c.villagerRegionDelta;
			this.chestPositions.clear();
			for (BlockPos pos : c.chestPositions) {
				if (pos != null) this.chestPositions.add(pos.immutable());
			}
			this.villagerSphereRadius = Math.max(1, Math.min(64, c.villagerSphereRadius));
		}

		public void copyPositionsFrom(WorldProfile other) {
			this.lecternPos = other.lecternPos;
			this.summonButtonPos = other.summonButtonPos;
			this.sendAwayButtonPos = other.sendAwayButtonPos;
			this.dispenserPos = other.dispenserPos;
			this.grindstonePos = other.grindstonePos;
			this.villagerRegionOrigin = other.villagerRegionOrigin;
			this.villagerRegionDelta = other.villagerRegionDelta;
			this.chestPositions.clear();
			for (BlockPos pos : other.chestPositions) {
				if (pos != null) this.chestPositions.add(pos.immutable());
			}
			this.villagerSphereRadius = Math.max(1, Math.min(64, other.villagerSphereRadius));
		}
	}

	public @Nullable WorldProfile findWorldProfile(@Nullable String world, @Nullable ResourceLocation dimension) {
		if (world == null) return null;
		for (WorldProfile p : this.worldProfiles) {
			if (p != null && world.equals(p.world)
					&& java.util.Objects.equals(dimension, p.dimension)) {
				return p;
			}
		}
		return null;
	}

	public @Nullable String activeWorldKey() { return this.activeWorldKey; }
	public @Nullable ResourceLocation activeDimension() { return this.activeDimension; }
	public @Nullable WorldProfile activeWorldProfile() { return this.activeProfile; }
	public @Nullable WorldProfile lastMirrorProfile() { return this.lastMirrorProfile; }
	public boolean hasActiveWorldScope() { return this.activeWorldKey != null && this.activeProfile != null; }
	public @Nullable String activeScopeLabel() {
		if (this.activeWorldKey == null) return null;
		return this.activeWorldKey + " / " + (this.activeDimension == null ? "?" : this.activeDimension.toString());
	}

	/** Captures the live position fields into the active profile (if any). A profile
	 * for a newly visited world is stored only once it has coordinates, so browsing
	 * many worlds does not fill the profile table with blank entries. */
	public void captureActiveProfile() {
		if (this.activeWorldKey == null || this.activeProfile == null) return;
		this.activeProfile.captureFrom(this);
		if (!this.activeProfile.hasAnyPosition()
				|| this.worldProfiles.contains(this.activeProfile)) return;
		if (this.worldProfiles.size() >= MAX_WORLD_PROFILES) {
			int empty = -1;
			for (int i = 0; i < this.worldProfiles.size(); i++) {
				WorldProfile existing = this.worldProfiles.get(i);
				if (existing == null || !existing.hasAnyPosition()) {
					empty = i;
					break;
				}
			}
			if (empty >= 0) {
				this.worldProfiles.remove(empty);
			} else if (!this.worldProfiles.isEmpty()) {
				this.worldProfiles.remove(0);
			}
		}
		this.worldProfiles.add(this.activeProfile);
	}

	/** Binds the live position fields to the profile for this world/server+dimension;
	 * a world with no profile gets blank coordinates (never another world's values). */
	public void enterWorldScope(@Nullable String world, @Nullable ResourceLocation dimension) {
		ResourceLocation dim = world == null || dimension == null ? null : dimension;
		if (java.util.Objects.equals(this.activeWorldKey, world)
				&& java.util.Objects.equals(this.activeDimension, dim)) return;
		captureActiveProfile();
		if (world == null || dim == null) {
			this.activeWorldKey = null;
			this.activeDimension = null;
			this.activeProfile = null;
			clearLivePositions();
			return;
		}
		this.activeWorldKey = world;
		this.activeDimension = dim;
		WorldProfile profile = findWorldProfile(world, dim);
		if (profile == null) profile = new WorldProfile(world, dim);
		this.activeProfile = profile;
		profile.loadInto(this);
	}

	/** Saves the active profile and clears the live position view on disconnect. */
	public void leaveWorldScope() {
		captureActiveProfile();
		if (this.activeProfile != null) {
			WorldProfile snapshot = new WorldProfile(null, null);
			snapshot.copyPositionsFrom(this.activeProfile);
			this.lastMirrorProfile = snapshot;
		}
		this.activeWorldKey = null;
		this.activeDimension = null;
		this.activeProfile = null;
		clearLivePositions();
	}

	/** Drops runtime context state after the model is read from disk. */
	public void resetWorldScopeRuntime() {
		this.activeWorldKey = null;
		this.activeDimension = null;
		this.activeProfile = null;
		this.lastMirrorProfile = null;
		clearLivePositions();
	}

	private void clearLivePositions() {
		this.lecternPos = null;
		this.summonButtonPos = null;
		this.sendAwayButtonPos = null;
		this.dispenserPos = null;
		this.grindstonePos = null;
		this.villagerRegionOrigin = null;
		this.villagerRegionDelta = null;
		this.chestPositions.clear();
		this.villagerSphereRadius = 8;
	}

	public boolean hasLegacyPending() {
		return this.legacyPendingProfile != null && this.legacyPendingProfile.hasAnyPosition();
	}

	/** Copies the legacy pending coordinates into the current world/server profile. */
	public boolean assignLegacyPendingToActiveWorld() {
		if (!hasActiveWorldScope() || this.legacyPendingProfile == null) return false;
		this.activeProfile.copyPositionsFrom(this.legacyPendingProfile);
		this.activeProfile.loadInto(this);
		this.legacyPendingProfile = null;
		return true;
	}

	public boolean discardLegacyPending() {
		if (this.legacyPendingProfile == null) return false;
		this.legacyPendingProfile = null;
		return true;
	}

	/** Adds a chest unless it is already bound or the list is full. */
	public boolean addChest(BlockPos pos) {
		if (pos == null || this.chestPositions.size() >= MAX_CHESTS) return false;
		if (this.chestPositions.contains(pos)) return false;
		return this.chestPositions.add(pos);
	}

	// villagers (the rig's job-site block and the profession it should take)
	/** The job-site block the rig breaks / re-places / restocks. An id; a namespaceless
	 * value means minecraft: (resolved by {@code RigTarget}, which falls back to the
	 * lectern when the id is unknown). */
	public String workBlockId = "minecraft:lectern";
	/** The profession the rig's villager should take. The matching / naming / deduction
	 * still assume the profession SELLS ENCHANTED BOOKS — only the id is configurable. */
	public String professionId = "minecraft:librarian";
	/** Profession ids that can never sell a trade, beyond the built-in nitwit. A villager
	 * holding one is handled like a nitwit (dispatched as a blocker), and the configured
	 * target profession may not be one of them. Ids are stored normalised
	 * (namespaceless → minecraft:), like the air-item list. */
	public final List<String> nonTradeableProfessions = new ArrayList<>();

	/** {@link #workBlockId} as an id (namespaceless → minecraft:), or null. */
	public @Nullable ResourceLocation workBlockIdentifier() {
		return parseId(this.workBlockId);
	}

	/** {@link #professionId} as an id (namespaceless → minecraft:), or null. */
	public @Nullable ResourceLocation professionIdentifier() {
		return parseId(this.professionId);
	}

	/** Parses a config id: namespaceless means {@code minecraft:}, a blank or unparsable
	 * value means null. Shared with the Villagers tab's profession list. */
	public static @Nullable ResourceLocation parseId(String raw) {
		if (raw == null) return null;
		String text = raw.trim().toLowerCase(java.util.Locale.ROOT);
		if (text.isEmpty()) return null;
		return McIds.tryParse(text.indexOf(':') >= 0 ? text : "minecraft:" + text);
	}

	// grindstone recycling (replaces the chest deposit steps when fully configured)
	public boolean grindstoneEnabled = true;
	public @Nullable BlockPos grindstonePos = null;
	/** Max retries when the grindstone menu never opens (laggy servers); -1 retries forever. */
	public int grindstoneOpenRetries = 1;
	/** Direction cursed books are dropped in when no chest can take them.
	 * Yaw: -180=N, -90=E, 0=S, 90=W; pitch: positive looks down. */
	public @Nullable Float curseDropYaw = null;
	public @Nullable Float curseDropPitch = null;
	/** Mod-added curse enchantment ids not covered by the vanilla curse tag;
	 * minecraft: ids are rejected everywhere (vanilla curses are tag-detected). */
	public final java.util.LinkedHashSet<String> customCurseEnchantments = new java.util.LinkedHashSet<>();

	// anti-cheat
	public boolean legitMode = true;
	public boolean slowMode = false;
	public boolean tpToVillager = false;
	public boolean tpToItem = false;
	/** Server-friendly stepping teleport: move client+server together in small steps
	 * instead of one raw multi-block Pos packet. Default on. */
	public boolean safeTp = true;
	public boolean preventAxeBreaking = true;
	public boolean stopOnPlayerMove = true;
	/** While running, automatically eat the highest-saturation food available when the
	 * player's hunger is low, then restore the original hotbar slot/items. */
	public boolean autoEat = true;
	/** Hunger level (1-19) at or below which auto-eat triggers. */
	public int autoEatThreshold = 14;
	public int placeDelay = 3;
	public int interactDelay = 2;

	// targets, keyed by enchantment id; only #minecraft:tradeable entries
	public final LinkedHashMap<ResourceLocation, EnchantmentTarget> enchantments = new LinkedHashMap<>();

	private TradeMasterConfig() {}

	/** A fresh model holding the factory defaults (the handler keeps constructor values
	 * as reset targets, and tests assert the real defaults through this seam). */
	static TradeMasterConfig defaults() {
		return new TradeMasterConfig();
	}

	/** True between beginBatch/endBatch: save() is deferred to the end of the batch. */
	private boolean batchSave = false;

	public void beginBatch() {
		this.batchSave = true;
	}

	public void endBatch() {
		this.batchSave = false;
		save();
	}

	public void save() {
		if (this.batchSave) return;
		captureActiveProfile();
		ConfigPersistence.save(this);
	}

	/**
	 * Merges stored targets with the live enchantment registry (like LTF does
	 * on join): new tradeable enchantments are added disabled, existing entries
	 * keep their settings, and stored entries that are currently unknown or
	 * untradeable are kept so the user's level/price choices survive re-joins.
	 *
	 * @return how many stored caps were raised to their effective minimum (they are
	 * persisted here, and the caller can tell the player about the change).
	 */
	public int syncEnchantmentsFromRegistry(Registry<Enchantment> registry) {
		int raised = 0;
		LinkedHashMap<ResourceLocation, EnchantmentTarget> merged = new LinkedHashMap<>();
		List<ResourceLocation> ids = new ArrayList<>();
		for (ResourceLocation id : registry.keySet()) {
			if (!McEnchantTags.isTradeable(registry, id)) continue;
			ids.add(id);
		}
		ids.sort(ResourceLocation::compareTo);
		for (ResourceLocation id : ids) {
			EnchantmentTarget existing = this.enchantments.get(id);
			Enchantment enchantment = McRegistry.value(registry, id);
			if (enchantment == null) continue;
			if (existing != null) {
				int maxLevel = enchantment.getMaxLevel();
				// 99 cap mirrors the file-load clamp and the 2-digit GUI field:
				// a stored >=100 level truncates on display and the reconciliation
				// responder would silently persist the truncated value
				int level = Math.max(1, Math.min(existing.level(), Math.min(maxLevel, 99)));
				// a cap below the EFFECTIVE minimum (emerald price slot, charged-price
				// basis off) can never match: raise it instead of leaving a silently
				// dead target (capped at 64 like the GUI clamp, even when the minima
				// exceed it)
				int floor = Math.min(64, minimumEditablePrice(id, level));
				int price = Math.min(64, Math.max(Math.min(existing.maxPrice(), 64), floor));
				if (price > existing.maxPrice()) raised++;
				merged.put(id, existing.withLevel(level).withMaxPrice(price));
			} else {
				merged.put(id, new EnchantmentTarget(id, false, Math.min(enchantment.getMaxLevel(), 99), 64));
			}
		}
		for (var stored : this.enchantments.entrySet()) {
			// lost its TRADEABLE tag (datapack/mod change): an enabled entry could
			// never produce its trade and would reroll forever — disable it, but
			// keep the entry so the user's level/price choices survive
			EnchantmentTarget target = stored.getValue();
			merged.putIfAbsent(stored.getKey(), target.enabled() ? target.withEnabled(false) : target);
		}
		this.enchantments.clear();
		this.enchantments.putAll(merged);
		if (raised > 0) save();
		return raised;
	}

	public int emeraldFloor(List<EnchantmentTarget> enabled) {
		int max = 0;
		for (EnchantmentTarget target : enabled) {
			if (target.maxPrice() > max) {
				max = target.maxPrice();
			}
		}
		return Math.max(max, this.minLockEmeralds);
	}

	public List<EnchantmentTarget> enabledTargets() {
		List<EnchantmentTarget> result = new ArrayList<>();
		for (EnchantmentTarget target : this.enchantments.values()) {
			if (target.enabled()) {
				result.add(target);
			}
		}
		return result;
	}

	/**
	 * The lowest price at which a target can ever be offered (and therefore the
	 * lowest cap the GUI lets the user enter). The vanilla emerald minimum only
	 * applies when the PRICE slot actually charges emeralds: a custom spec whose
	 * slot 0 is another item has no such formula, and with
	 * {@code discountedPriceAsSalePrice} on the charged price can fall to 1.
	 */
	public int minimumEditablePrice(ResourceLocation id, int level) {
		if (this.discountedPriceAsSalePrice) return 1;
		TradeOfferSpec.TradeCost price = this.specFor(id).costAt(0);
		if (price == null || price.item() == null
				|| !price.item().equals(TradeOfferSpec.EMERALD)) return 1;
		return minPrice(level, id);
	}

	/** Vanilla minimum price formula: 2 + 3 * level. */
	public static int minPrice(int level) {
		return 2 + 3 * level;
	}

	/**
	 * Vanilla minimum price for a specific enchantment: #minecraft:double_trade_price
	 * entries (the tradeable treasures: mending, frost walker, both curses) cost double.
	 * The book part of the trade is unaffected and always costs 1.
	 */
	public static int minPrice(int level, ResourceLocation id) {
		int min = minPrice(level);
		return isDoubleTradePrice(id) ? min * 2 : min;
	}

	/** Last known #minecraft:double_trade_price ids, used while client.level is null. */
	private static java.util.Set<ResourceLocation> DOUBLE_TRADE_PRICE_CACHE = java.util.Set.of();
	private static Registry<Enchantment> doublePriceCacheSource = null;

	public static boolean isDoubleTradePrice(ResourceLocation id) {
		Minecraft client = Minecraft.getInstance();
		if (client == null || client.level == null) {
			// main menu / before join (and headless tests): fall back to the last known tag membership
			return DOUBLE_TRADE_PRICE_CACHE.contains(id);
		}
		Registry<Enchantment> registry = McRegistry.enchantments(client.level);
		if (doublePriceCacheSource != registry) {
			var cache = new java.util.LinkedHashSet<ResourceLocation>();
			for (ResourceLocation candidate : registry.keySet()) {
				if (McEnchantTags.isDoubleTradePrice(registry, candidate)) {
					cache.add(candidate);
				}
			}
			DOUBLE_TRADE_PRICE_CACHE = cache;
			doublePriceCacheSource = registry;
		}
		return DOUBLE_TRADE_PRICE_CACHE.contains(id);
	}
}
