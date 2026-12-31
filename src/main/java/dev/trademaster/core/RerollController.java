package dev.trademaster.core;

import dev.trademaster.compat.McPlayer;
import dev.trademaster.anticheat.LookStep;
import dev.trademaster.anticheat.SmoothRotation;
import dev.trademaster.compat.McClient;
import dev.trademaster.compat.McRegistry;
import dev.trademaster.compat.McVillager;
import dev.trademaster.compat.McItem;
import dev.trademaster.compat.McEnchantments;
import dev.trademaster.compat.McBuiltIn;
import dev.trademaster.compat.McText;
import dev.trademaster.compat.VisibleTradersCompat;
import dev.trademaster.config.ConfigPersistence;
import dev.trademaster.config.DetectionMode;
import dev.trademaster.config.EnchantmentTarget;
import dev.trademaster.config.GoodSpec;
import dev.trademaster.config.RerollMechanism;
import dev.trademaster.config.TradeMasterConfig;
import dev.trademaster.config.TradeOfferSpec;
import dev.trademaster.detection.DetectionHub;
import dev.trademaster.detection.OfferSnapshot;
import dev.trademaster.exec.DispenserCheck;
import dev.trademaster.exec.BookDisposal;
import dev.trademaster.exec.ButtonPresser;
import dev.trademaster.exec.AliasChoices;
import dev.trademaster.exec.EnchantmentNamer;
import dev.trademaster.exec.ChestDepositor;
import dev.trademaster.exec.GrindstoneRecycler;
import dev.trademaster.exec.LockTradeExecutor;
import dev.trademaster.exec.NamingExecutor;
import dev.trademaster.gui.PositionPicker;
import dev.trademaster.matching.OfferCosts;
import dev.trademaster.matching.TradeMatcher;
import dev.trademaster.strategy.AxeRerollStrategy;
import dev.trademaster.strategy.LecternRestock;
import dev.trademaster.strategy.RigTarget;
import dev.trademaster.strategy.RerollStrategy;
import dev.trademaster.strategy.TaskChainRerollStrategy;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.npc.Villager;
import net.minecraft.world.entity.npc.VillagerProfession;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.MerchantMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.item.trading.MerchantOffer;
import net.minecraft.world.item.trading.MerchantOffers;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Static orchestrator for the whole pipeline. Drives the state machine:
 * PRECHECK -> SUMMON -> AWAIT_VILLAGER -> ENSURE_LECTERN -> WAIT_PROFESSION
 * -> CHECK_TRADE -> (hit: LOCK -> NAME? -> SEND_AWAY) / (miss: REROLL).
 */
public final class RerollController {

	private static Phase phase = Phase.IDLE;
	private static @Nullable RunSession session = null;

	private static @Nullable RerollStrategy strategy = null;
	private static @Nullable LecternGuardian guardian = null;
	private static @Nullable ButtonPresser summonPresser = null;
	/** The pending dispenser check (open/scan/close), or null when idle. */
	private static @Nullable dev.trademaster.exec.DispenserCheck dispenserCheck = null;
	/** The configured dispenser gate could not verify a cart (unopenable/missing/
	 * unreachable): from now on press the summon button directly, and retry it at an
	 * interval while a villager remains in the staging area. */
	private static boolean dispenserUnverified = false;
	/** The dispenser position the gate state above was computed for: changing the
	 * configured position (outside a run, or in tests) starts a fresh verification. */
	private static @Nullable BlockPos dispenserGatePos = null;
	private static final int FALLBACK_SUMMON_RETRY_TICKS = 40;
	/** Ticks left before re-checking a dispenser whose minecart is missing. */
	private static int dispenserWaitTicks = 0;
	/** Whether the once-per-run "no dispenser configured" warning was shown. */
	private static boolean dispenserUnsetWarned = false;
	/** Whether the once-per-run "dispenser out of reach" warning was shown. */
	private static boolean dispenserOutOfReachWarned = false;
	/** Consecutive dispenser OPEN failures: a missing cart may be waited out forever, a
	 * dispenser that cannot be opened must not be. */
	private static int dispenserFailedAttempts = 0;
	/** Consecutive NO_CART checks: a broken refill must not wait forever. */
	private static int dispenserNoCartChecks = 0;
	private static boolean dispenserNoCartWarned = false;
	private static @Nullable ButtonPresser sendAwayPresser = null;
	private static @Nullable LockTradeExecutor lockExecutor = null;
	private static @Nullable NamingExecutor namingExecutor = null;
	private static @Nullable BookDisposal depositor = null;
	/** Countdown of the stray-chest guard window after a depositor was active. */
	private static int strayChestTicks = 0;
	/** One-shot chat gate for the sneak-pause announcement. */
	private static boolean sneakPaused = false;
	/** Chat gate for the XP-based naming pause announcement; reset whenever XP is
	 * sufficient again, so each new XP-short episode announces itself once. */
	private static boolean xpNamingPaused = false;

	private static boolean detectionPending = false;
	private static boolean lockInteracted = false;
	/** The lock trade was sent to the server this LOCK attempt; never buy again. */
	private static boolean lockPurchaseInitiated = false;
	private static final LookStep checkLook = new LookStep();
	private static boolean restSummonPending = false;
	/** Set after send-away: wait until the lectern spot is empty again before the next cycle. */
	private static boolean awaitingRigClear = false;
	/** ENSURE_LECTERN is running its post-dispatch refresh: continue into AWAIT_VILLAGER when done. */
	private static boolean postDispatchRefresh = false;
	/** Break retries spent in the current post-dispatch refresh (capped by
	 * config.postDispatchBreakRetries, reset when the refresh starts). */
	private static int postDispatchBreakRetriesSpent = 0;
	/** This LOCK attempt already ran its pre-lock inventory/deposit check. */
	private static boolean lockSlotPrepared = false;
	/** Running sand-wheel mode definition captured at start() (see
	 * grindstoneConfigChanged). */
	private static boolean grindstoneSnapshotValid = false;
	private static boolean snapGrindstoneEnabled = false;
	private static java.util.List<BlockPos> snapChestPositions = java.util.List.of();
	private static dev.trademaster.config.NonBookDisposal snapNonBookDisposal =
			dev.trademaster.config.NonBookDisposal.CHEST_THEN_STOP;
	private static @Nullable Float snapCurseDropYaw = null;
	private static @Nullable Float snapCurseDropPitch = null;
	private static @Nullable BlockPos snapGrindstonePos = null;
	/** The dispenser gate's position at run start: mid-run edits apply to the next run,
	 * so a check can never authorise a summon for a position it did not scan. */
	private static @Nullable BlockPos snapDispenserPos = null;
	/** Whether the double-coordinate staging region was complete when the run
	 * started: losing it mid-run stops the run (see the check in tick()). */
	/** Dimension the run started in: a change mid-run invalidates every stored
	 * position, so the pipeline stops instead of flailing at empty coordinates. */
	private static @Nullable ResourceLocation sessionDimension = null;
	private static boolean snapRegionConfigured = false;
	/** The rig target (work block + target profession + non-tradeable list) the RUN started
	 * with. The rig breaks/re-places the work block and judges villagers by the profession, so
	 * a mid-run edit is a rig-definition change: stop the run rather than silently switching
	 * what the pipeline is working on (the grindstone guard mirrors this). */
	private static @Nullable String snapRigTarget = null;
	/** The lectern-sphere fallback was confirmed with /trademaster goon. Persists
	 * across runs, but only for the world it was granted in — RE-ENTERING a world
	 * asks again (decided 2026-09-25): a confirmation from elsewhere must never
	 * silently accept a sphere up to 64 blocks as the staging area, and re-prompting
	 * is one command. Enforced by the level check in start(). */
	private static boolean regionFallbackConfirmed = false;
	/** The level regionFallbackConfirmed belongs to (weak: the level is dropped on
	 * disconnect, and a stale confirmation must not survive into the next world). */
	private static java.lang.ref.WeakReference<Object> regionFallbackLevel = null;
	/** A start was refused because the region coords are incomplete and waits for the
	 * goon command; the command is invalid while this is false. */
	private static boolean regionFallbackPending = false;
	/** WAIT_PROFESSION self-heal refreshes for the current villager; capped per villager. */
	private static int professionHealCycles = 0;
	/** Consecutive ticks the arrival villager read as the wanted profession;
	 * a single lagged/claiming read must not trigger a needless heal cycle. */
	private static int professionStableTicks = 0;
	/** Consecutive ticks of rejected villager interactions in CHECK_TRADE. */
	private static int interactFailTicks = 0;
	/** Consecutive ticks the open container's carried stack could not be returned; a
	 * stale client prediction can clear itself, so stop only if this persists. */
	private static int cursorBlockTicks = 0;
	/** Consecutive ticks the CHECK_TRADE villager read as non-librarian (re-claim grace). */
	private static int nonLibrarianTicks = 0;
	private static boolean urgentProfessionHeal = false;
	/** How often the current run already swapped villagers over a blocked lectern placement. */
	private static int placementFailRetries = 0;
	/** Consecutive ticks in LOCK with lockInteracted set but no merchant menu opening. */
	private static int lockNoMenuTicks = 0;
	/** Ticks to wait before rebuilding the lock executor after a rejected purchase. */
	private static int lockRetryDelayTicks = 0;
	/** Server-rejected lock purchase attempts for the current matched trade. */
	private static int lockAttempts = 0;
	/** Hunt-cheaper mode: locked price per enchantment this run (the user-facing
	 * "price table"). A marked target only matches a strictly cheaper copy; the
	 * table resets on start/stop like the needs table itself. */
	private static final Map<ResourceLocation, Integer> huntMarkedPrices = new LinkedHashMap<>();
	/** Hunt-cheaper mode: temporary combo needs this run — a purchased
	 * multi-enchantment book records its qualifying-part set (id AND level) and
	 * price, and a later book with the SAME set only matches strictly cheaper
	 * (combo ratchet). Resets on start/stop together with the single-book price
	 * table. */
	private static final Map<Set<TradeMatcher.MatchPart>, Integer> comboHuntPrices = new LinkedHashMap<>();
	/** Whether the current needs table was built with the hunt overrides applied.
	 * Flips off when the user disables hunt-cheaper mid-run, triggering a plain
	 * rebuild (locked vouchers, named-villager deduction) on the next precheck. */
	private static boolean huntAppliedToNeeds = false;
	/** Hash of the live TARGET config (id/level/maxPrice of every enabled target, its spec
	 * shape, and the goods) the current needs table was built from, or null before the first
	 * refresh: any mid-run edit triggers a one-shot rebuild, same pattern as the hunt flip
	 * above. A long instead of a string because it is compared on EVERY tick — building a
	 * string cost an ArrayList plus a StringBuilder plus one ResourceLocation.toString() per enabled
	 * target per tick (tens of objects, twice a second on 20 tps). The rig target itself (work
	 * block / profession / non-tradeable list) is NOT part of it: those stop the run instead
	 * (see snapRigTarget). */
	private static @Nullable Long needsFingerprint = null;
	/** Lock retries exhausted with a full inventory: draining chests before rerolling on. */
	private static boolean lockExhaustionDepositPending = false;
	/** Ticks to wait before the next post-dispatch break attempt (spaces out retries). */
	private static int breakRetryTicks = 0;
	/** A NEWLY scanned villager must be this close to the arrival point to count as
	 * arrived. Kept tight (1.5 blocks): the rig parks the villager on the ray point,
	 * and a looser scan would let an unrelated bystander beside the lectern be picked. */
	private static final double ARRIVE_DISTANCE_SQR = 2.25;
	/** An ALREADY chosen villager is only treated as gone beyond this (2 blocks). The
	 * dead band between the two thresholds is deliberate: without it a villager that
	 * merely shuffled out of the tight arrival radius would be dispatched and a fresh
	 * one summoned, over and over, while a genuinely departing villager is still
	 * caught (just a little later; the check-trade recovery path has its own exit). */
	private static final double AWAY_DISTANCE_SQR = 4.0;
	private static int phaseTicks = 0;
	private static int runTicks = 0;
	/** An automatic stop fired while the run was finishing (a lock click is out, or
	 * the locked villager is being named/sent away): latch it and stop once the
	 * finish completes, instead of discarding the purchase/villager unproven. */
	private static boolean deferredMoveStop = false;
	private static boolean deferredTimeoutStop = false;
	/** A MANUAL stop hit the same committed finish: finish the lock/naming/send-away
	 * (and its post-dispatch break) before stopping, or the unlocked/unnamed villager
	 * is stranded and the next start can buy the same book again. */
	private static boolean deferredManualStop = false;
	/** Ticks a latched deferred stop has waited; a finish that never completes
	 * (a wedged name/send-away) must not defer the stop for ever. */
	private static int deferredStopTicks = 0;
	/** At least the naming phase's 600-tick backstop: a healthy slow name/deposit
	 * must not be cut short by the deferred stop. */
	private static final int DEFERRED_STOP_MAX_TICKS = 620;
	private static int slowInteractDelay = 0;
	private static int detectionArmedTick = 0;
	// statusText() is polled every tick (HUD + screen): cache it per (phase, tries)
	private static @Nullable String cachedStatusText = null;
	private static Phase cachedStatusPhase = Phase.IDLE;
	private static int cachedStatusTries = -1;
	private static @Nullable String cachedStatusLang = null;
	private static @Nullable String lastOverlayText = null;
	private static @Nullable Component lastOverlayComponent = null;

	private RerollController() {}

	// ---- public API ----------------------------------------------------------

	public static boolean isRunning() {
		return phase != Phase.IDLE;
	}

	/** The current pipeline phase. Package-private so a client game test in this package can
	 * watch the run advance. */
	static Phase currentPhase() {
		return phase;
	}

	/** Largest outstanding hunt budget (marked-1) across this run's marked prices.
	 * The hunt can demand more emeralds than any configured maxPrice, so the
	 * precheck's emerald floor must account for it. */
	public static int maxHuntBudget() {
		int max = 0;
		for (Map.Entry<ResourceLocation, Integer> entry : huntMarkedPrices.entrySet()) {
			// a target id wins over a same-id good (the round-30 precedence rule):
			// priceOf/specOf and admission already resolve it that way, so the hunt
			// floor must too or the precheck under-demands emeralds
			EnchantmentTarget target = TradeMasterConfig.INSTANCE.enchantments.get(entry.getKey());
			if (target != null) {
				// a DISABLED or currently UNMATCHABLE target's hunt is paused: its old
				// mark must not raise the precheck's emerald floor (buildNeeds and
				// applyHuntOverrides use targetMatchable as well)
				if (!target.enabled() || !TradeMatcher.targetMatchable(target)) continue;
				// a budget priced in ANOTHER item must not raise the EMERALD floor
				if (!pricedInEmeralds(TradeMasterConfig.INSTANCE.specFor(entry.getKey()))) continue;
				int budget = Math.min(entry.getValue() - 1, target.maxPrice());
				if (budget > max) max = budget;
				continue;
			}
			// a custom good's hunt is capped by its own price
			GoodSpec good = TradeMasterConfig.INSTANCE.goodFor(entry.getKey());
			if (good != null) {
				if (!good.enabled() || !TradeMatcher.goodMatchable(good)) continue;
				if (!pricedInEmeralds(good.spec())) continue;
				int goodBudget = Math.min(entry.getValue() - 1, good.maxPrice());
				if (goodBudget > max) max = goodBudget;
				continue;
			}
			// a target removed mid-run has no demand at all: skip its mark
		}
		return max;
	}

	/** Whether the spec's PRICE slot charges emeralds (the unit of the emerald floor). */
	private static boolean pricedInEmeralds(dev.trademaster.config.TradeOfferSpec spec) {
		dev.trademaster.config.TradeOfferSpec.TradeCost price = spec.costAt(0);
		return price != null && price.item() != null
				&& price.item().equals(dev.trademaster.config.TradeOfferSpec.EMERALD);
	}

	public static void toggle() {
		if (isRunning()) stopManual();
		// start() itself consumes a pending sphere-fallback confirmation, so the
		// hotkey, the GUI Start button and /trademaster start all behave the same
		else start();
	}

	public static boolean start() {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer player = mc.player;
		if (isRunning()) {
			chat(McText.translatable("commands.trademaster.already_running").withStyle(ChatFormatting.RED));
			return false;
		}
		if (player == null || mc.level == null) return false;
		if (dev.trademaster.anticheat.SafeTeleport.isAbortPushbackActive()
				|| dev.trademaster.anticheat.SafeTeleport.isFallResetPending()) {
			chat(McText.translatable("trademaster.message.pushback_in_progress")
					.withStyle(ChatFormatting.RED));
			return false;
		}
		// the maLiLib settings screen only pushes its edits into the model when it closes;
		// starting now would snapshot the pre-edit values
		if (dev.trademaster.compat.MaliLibSupport.isConfigScreenOpen()) {
			chat(McText.translatable("trademaster.message.config_screen_open").withStyle(ChatFormatting.RED));
			return false;
		}
		dev.trademaster.config.WorldScope.sync(mc);
		TradeMasterConfig config = TradeMasterConfig.INSTANCE;
		// commit any in-flight settings draft FIRST: the start can come from the command
		// or a hotkey while the settings screen is open with an unfocused draft, and the
		// "missing position" guard below reads the config the row has not written yet —
		// without this a run is refused with a bogus "position missing"
		if (McClient.screen(Minecraft.getInstance())
				instanceof dev.trademaster.gui.TradeMasterScreen settingsScreen) {
			settingsScreen.flushSettingsDrafts();
		}
		// name the position that is actually missing: always saying "lectern"
		// sends the user re-picking the wrong slot
		String missingPosKey = config.lecternPos == null ? "trademaster.settings.lecternPos"
				: config.summonButtonPos == null ? "trademaster.settings.summonButtonPos"
				: config.sendAwayButtonPos == null ? "trademaster.settings.sendAwayButtonPos" : null;
		if (missingPosKey != null) {
			chat(McText.translatable("trademaster.message.precheck_failed",
					McText.translatable(missingPosKey)).withStyle(ChatFormatting.RED));
			return false;
		}

		// a proper region supersedes an earlier acknowledgement of the sphere
		// fallback: once real coordinates are configured, a later loss of them must
		// ask for confirmation again
		if (regionConfigured()) regionFallbackConfirmed = false;
		// a loader config screen (maLiLib) only pushes its edits to the model on CLOSE:
		// starting now would snapshot the pre-edit values, so refuse and say why
		if (dev.trademaster.platform.Platforms.get().isConfigScreenOpen()) {
			chat(McText.translatable("trademaster.message.config_screen_open")
					.withStyle(ChatFormatting.RED));
			return false;
		}
		// the confirmation is only valid for the world it was granted in: entering
		// another world must ask again instead of silently using that world's sphere
		Object level = Minecraft.getInstance().level;
		// regionFallbackLevel is also stamped when the prompt is raised (below), so a
		// null value means "nothing to invalidate yet". Only a stored level that
		// DIFFERS can be a respawn/dimension change.
		if (level != null && regionFallbackLevel != null && regionFallbackLevel.get() != level) {
			regionFallbackConfirmed = false;
			regionFallbackPending = false;
		}
		// a SECOND start request (GUI button, command or hotkey) confirms the sphere
		// fallback the first one asked for; without this only the hotkey could ever
		// accept it, leaving GUI users (and 1.18.2, which has no command) stuck
		if (!regionConfigured() && regionFallbackPending) {
			regionFallbackPending = false;
			regionFallbackConfirmed = true;
			regionFallbackLevel = new java.lang.ref.WeakReference<>(Minecraft.getInstance().level);
		}
		// the staging area always exists: the configured region, or the lectern
		// sphere when its coords are not set. The fallback must be confirmed once
		// with /trademaster goon or a second start
		if (!regionConfigured() && !regionFallbackConfirmed) {
			regionFallbackPending = true;
			// scope the pending request to this world too: a respawn/dimension change
			// must invalidate it together with the acknowledgement
			regionFallbackLevel = new java.lang.ref.WeakReference<>(level);
			chat(McText.translatable("trademaster.message.region_fallback_prompt", sphereRadius())
					.withStyle(ChatFormatting.YELLOW));
			return false;
		}
		// a successful start consumes the pending request
		regionFallbackPending = false;
		if (!regionConfigured()) {
			chat(McText.translatable("trademaster.message.region_fallback_active", sphereRadius())
					.withStyle(ChatFormatting.YELLOW));
		}

		RunSession s = new RunSession(config.lecternPos, config.summonButtonPos,
				config.sendAwayButtonPos, player.position());
		s.movementGuard.start(player.position());
		java.util.List<TradeMasterConfig.PendingUnproven> carriedUnproven = new ArrayList<>();
		java.util.LinkedHashSet<ResourceLocation> carriedTargets = new java.util.LinkedHashSet<>();
		if (!config.pendingUnproven.isEmpty()) {
			ResourceLocation currentDimension = McRegistry.keyId(mc.level.dimension());
			String currentWorld = currentWorldKey();
			for (TradeMasterConfig.PendingUnproven entry : config.pendingUnproven) {
				if (entry == null || entry.targets.isEmpty()) continue;
				if (!TradeMasterConfig.pendingUnprovenAppliesHere(entry, currentWorld, currentDimension)) continue;
				s.lockedIds.addAll(entry.targets);
				carriedUnproven.add(entry);
				carriedTargets.addAll(entry.targets);
				// NOT cleared yet: a rejected start (missing axe/materials/all done)
				// must keep the skip; it is consumed only when the run starts
			}
			if (!carriedUnproven.isEmpty()) {
				chat(McText.translatable("trademaster.message.unproven_skipped",
								String.join(", ", carriedTargets.stream()
										.map(Object::toString).sorted().toList()))
						.withStyle(ChatFormatting.YELLOW));
			}
			// entries captured in another world/dimension stay for when the player
			// returns; dropping them would re-demand a possibly-delivered item
		}
		// sand-wheel mode definition snapshot: a mid-run change to the enable flag
		// or the grindstone position stops the run (see grindstoneConfigChanged)
		snapRigTarget = rigTargetDefinition(config);
		snapGrindstoneEnabled = config.grindstoneEnabled;
		snapGrindstonePos = config.grindstonePos;
		snapDispenserPos = config.dispenserPos;
		snapChestPositions = java.util.List.copyOf(config.chestPositions);
		snapNonBookDisposal = config.nonBookDisposal;
		snapCurseDropYaw = config.curseDropYaw;
		snapCurseDropPitch = config.curseDropPitch;
		grindstoneSnapshotValid = true;
		snapRegionConfigured = regionConfigured();
		huntMarkedPrices.clear();
		comboHuntPrices.clear();
		s.matcher.setHuntPrices(huntMarkedPrices);
		s.matcher.setComboHuntPrices(comboHuntPrices);
		refreshNeeds(mc, s);
		// the rig target is validated first (a bad work block / unknown profession would
		// make the pipeline stall with no explanation), then the demands, then the empty
		// check — a config whose demands are all dead must still explain itself
		warnRigTarget();
		warnUnmatchableDemands(mc);
		warnAliasCollisions(s);
		if (s.matcher.isEmpty()) {
			// a refused start must retain the skip: clearing it here would let the
			// very next start re-demand (and possibly double-buy) the unproven item
			chat(McText.translatable("trademaster.message.all_done").withStyle(ChatFormatting.GREEN));
			return false;
		}
		// material/axe/lectern failures must reject the start right here: deferring
		// them to the first precheck tick reported "started", closed the GUI and the
		// user's in-progress pick, then stopped one tick later
		Component preconditionFailure = Preconditions.check(s);
		if (preconditionFailure != null) {
			chat(preconditionFailure.copy().withStyle(ChatFormatting.RED));
			return false;
		}

		// An open trade GUI would block lectern breaking/interacting; close it only
		// now that the start survived every rejection (a refused start must keep
		// the player's own merchant screen and picker alive). The mod's OWN settings
		// screen is closed here too: in singleplayer a Screen pauses the integrated
		// server, so a hotkey/command start would otherwise report "running" while the
		// pipeline never ticks (the Start button already closes it on the same terms).
		// NOTE: only these two screens are handled — a chest/anvil screen open at start
		// still pauses a singleplayer run.
		if (McClient.screen(mc) instanceof net.minecraft.client.gui.screens.inventory.MerchantScreen
				|| McClient.screen(mc) instanceof dev.trademaster.gui.TradeMasterScreen) {
			McClient.setScreen(mc, null);
		}
		closeMerchantMenuIfOpen(mc);

		// second line of defence for the picker hijack: an armed pick would
		// capture the pipeline's own button presses into the rig positions —
		// cancel only now that the run actually proceeds, so a failed start
		// keeps the user's in-progress pick alive
		PositionPicker.cancel();
		loggedOnce.clear();
		if (!carriedUnproven.isEmpty()) {
			config.pendingUnproven.removeAll(carriedUnproven);
			config.save();
		}
		session = s;
		sessionDimension = mc.level == null ? null : McRegistry.keyId(mc.level.dimension());
		runTicks = 0;
		deferredMoveStop = false;
		deferredTimeoutStop = false;
		deferredManualStop = false;
		deferredStopTicks = 0;
		professionHealCycles = 0;
		professionStableTicks = 0;
		dispenserNoCartChecks = 0;
		dispenserNoCartWarned = false;
		cursorBlockTicks = 0;
		strayChestTicks = 0;
		sneakPaused = false;
		xpNamingPaused = false;
		LecternRestock.resetRestock();
		dev.trademaster.exec.OffhandStageUndo.reset();
		dev.trademaster.exec.DispenserCheck.resetLateOpenMemory();
		dispenserCheck = null;
		dispenserUnverified = false;
		dispenserGatePos = null;
		dispenserWaitTicks = 0;
		dispenserUnsetWarned = false;
		dispenserOutOfReachWarned = false;
		dispenserFailedAttempts = 0;
		s.goodBaseline.clear();
		s.lockedResults.clear();
		if (Minecraft.getInstance().player != null) {
			for (GoodSpec good : TradeMasterConfig.INSTANCE.goods) {
				Item item = good.resultItem();
				if (item != null) s.goodBaseline.put(item, Preconditions.countItem(Minecraft.getInstance().player, item));
			}
		}
		enter(Phase.PRECHECK);
		chat(McText.translatable("trademaster.message.started").withStyle(ChatFormatting.GREEN));
		return true;
	}

	public static void stopManual() {
		if (!isRunning()) {
			chat(McText.translatable("commands.trademaster.not_running").withStyle(ChatFormatting.RED));
			return;
		}
		if (deferredManualStop) return;
		if (finalizingRun()) {
			// a lock click is out, or the locked villager is being named/sent away:
			// stopping now would strand it (and the target) for the next start
			deferredManualStop = true;
			chat(McText.translatable("trademaster.message.stop_deferred")
					.withStyle(ChatFormatting.YELLOW));
			return;
		}
		stop(McText.translatable("trademaster.message.stopped"), ChatFormatting.YELLOW);
	}

	public static String statusText() {
		RunSession s = session;
		int tries = s == null ? 0 : s.tries;
		// the language joins the cache key: switching it mid-run (e.g. resting in
		// AWAIT_VILLAGER for minutes) must refresh the text, not serve the stale one
		String lang = Minecraft.getInstance().options.languageCode;
		if (cachedStatusText != null && cachedStatusPhase == phase && cachedStatusTries == tries
				&& lang.equals(cachedStatusLang)) {
			return cachedStatusText;
		}
		String base = switch (phase) {
			case IDLE -> McText.translatable("trademaster.status.idle").getString();
			case PRECHECK -> McText.translatable("trademaster.status.precheck").getString();
			case CHECK_TRADE -> McText.translatable("trademaster.status.check").getString();
			case REROLL -> McText.translatable("trademaster.status.break").getString();
			case SUMMON -> McText.translatable("trademaster.status.summon").getString();
			case AWAIT_VILLAGER -> McText.translatable("trademaster.status.await_villager").getString();
			case ENSURE_LECTERN -> McText.translatable("trademaster.status.place").getString();
			case WAIT_PROFESSION -> McText.translatable("trademaster.status.wait_profession").getString();
			case LOCK -> McText.translatable("trademaster.status.lock").getString();
			case NAME -> McText.translatable("trademaster.status.name").getString();
			case SEND_AWAY -> McText.translatable("trademaster.status.send_away").getString();
			case DEPOSIT -> McText.translatable("trademaster.status.deposit").getString();
		};
		// the "attempt N" suffix is about REROLLS: in LOCK/NAME/SEND_AWAY/DEPOSIT it
		// read as if those steps were being retried
		boolean rerolling = switch (phase) {
			case PRECHECK, CHECK_TRADE, REROLL, ENSURE_LECTERN, WAIT_PROFESSION -> true;
			default -> false;
		};
		cachedStatusText = !rerolling || tries <= 0
				? base
				: base + McText.translatable("trademaster.status.tries", tries).getString();
		cachedStatusPhase = phase;
		cachedStatusTries = tries;
		cachedStatusLang = lang;
		return cachedStatusText;
	}

	// ---- main tick -------------------------------------------------------------

	public static void tick(Minecraft client) {
		dev.trademaster.config.WorldScope.sync(client);
		dev.trademaster.exec.OffhandStageUndo.tick(client);
		if (dev.trademaster.anticheat.SafeTeleport.tickPendingFallReset(client)) return;
		if (dev.trademaster.anticheat.SafeTeleport.isAbortPushbackActive()) {
			if (client.player == null || client.level == null || client.player.isDeadOrDying()) {
				dev.trademaster.anticheat.SafeTeleport.abandon();
			} else if (!client.isPaused()) {
				dev.trademaster.anticheat.SafeTeleport.tick();
			}
			if (dev.trademaster.anticheat.SafeTeleport.isAbortPushbackActive()) return;
		}
		if (dev.trademaster.exec.AutoEat.tickActive(client)) return;
		if (phase == Phase.IDLE) return;
		SmoothRotation.renderTick();

		LocalPlayer player = client.player;
		if (player == null || client.level == null || client.isPaused()) return;
		// a dead player cannot finish any phase; AWAIT_VILLAGER is watchdog-exempt
		// and would stall forever, and respawn would later trip the movement
		// guard with a misleading "player moved" message
		if (player.isDeadOrDying()) {
			stop(McText.translatable("trademaster.message.player_died"), ChatFormatting.RED);
			return;
		}
		// a dimension change mid-run (portal, server teleport) leaves every stored
		// position behind: the pipeline would flail at empty coordinates. Compared by
		// DIMENSION, not by level identity, so a same-dimension reconnect is untouched
		if (sessionDimension != null
				&& !McRegistry.keyId(client.level.dimension()).equals(sessionDimension)) {
			stop(McText.translatable("trademaster.message.dimension_changed"), ChatFormatting.RED);
			return;
		}
		// riding a vehicle makes server-side move packets ignore our position; the
		// pipeline would think it teleported while the server snaps it back
		if (player.isPassenger()) {
			stop(McText.translatable("trademaster.message.player_riding"), ChatFormatting.RED);
			return;
		}
		// Advance an active safe teleport even while sneaking: vanilla skips
		// interactions while sneaking, but freezing the teleport mid-air leaves the
		// player hanging with gravity disabled.
		if (dev.trademaster.anticheat.SafeTeleport.isActive()
				&& !dev.trademaster.anticheat.SafeTeleport.tick()) {
			return;
		}
		// vanilla skips every block interaction while sneaking with a non-empty
		// hand (and the offhand holds the lectern during runs): freeze the
		// pipeline instead of burning retries into misleading failures
		if (player.isShiftKeyDown()) {
			if (!sneakPaused) {
				sneakPaused = true;
				chat(McText.translatable("trademaster.message.sneak_paused").withStyle(ChatFormatting.YELLOW));
			}
			return;
		}
		sneakPaused = false;
		DetectionHub.tick();

		RunSession s = session;
		if (s == null) {
			phase = Phase.IDLE;
			return;
		}

		// hunt-cheaper can be turned off mid-run from ANY phase: this rebuild used
		// to live in tickPrecheck, but region layouts loop without ever re-entering
		// PRECHECK, leaving the stale hunt budget live (a cheaper copy of an
		// already-locked enchantment could match again). One-shot on the flip tick.
		if (!TradeMasterConfig.INSTANCE.huntCheaper && huntAppliedToNeeds) {
			debug("hunt-cheaper disabled mid-run, rebuilding needs without hunt overrides");
			huntMarkedPrices.clear();
			comboHuntPrices.clear();
			refreshNeeds(client, s);
			if (s.matcher.isEmpty() && !finalizingRun()) {
				stopAllDone();
				return;
			}
		}

		// live target edits (enable/disable, level, maxPrice) reshape the needs
		// table immediately, not just at the next run: non-hunt runs in region
		// layouts never re-enter PRECHECK, and a stale budget queue would keep
		// matching above a lowered maxPrice. Same one-shot pattern as the hunt flip.
		// Note: finishLock's autoDisableAfterLock writes the config itself — that
		// self-edit lands here too, so the finalizing guard below is what keeps a
		// just-locked single target running through NAME/SEND_AWAY instead of
		// stopping before the villager is named and sent away.
		long targetsNow = targetsFingerprint();
		if (needsFingerprint != null && targetsNow != needsFingerprint) {
			debug("target config edited mid-run, rebuilding needs");
			refreshNeeds(client, s);
			if (s.matcher.isEmpty() && !finalizingRun()) {
				stopAllDone();
				return;
			}
		}

		TradeMasterConfig config = TradeMasterConfig.INSTANCE;
		// the sand-wheel mode definition belongs to the running rig: the deposit
		// factory only re-reads it at deposit time, so a mid-run change would
		// silently switch how books are disposed of — stop the normal way instead
		// a FINISHING run (naming / dispatching / a purchase in flight) keeps its own
		// rig definition; stopping here would strand the locked villager and discard
		// this run's lockedIds/lockedResults vouchers (see finalizingRun)
		if (!finalizingRun() && grindstoneSnapshotValid && grindstoneConfigChanged(config)) {
			stop(McText.translatable("trademaster.message.grindstone_config_changed"), ChatFormatting.RED);
			return;
		}
		// the staging area is part of the running rig too: losing the region coords
		// mid-run would silently move the staging wait to the lectern sphere
		// a FINISHING run (naming / dispatching / a lock in flight) keeps its own definition:
		// stopping here would strand the locked villager, and the edit only matters to the next
		// run anyway (the rename/needs paths exempt finalizingRun the same way)
		if (!finalizingRun() && snapRigTarget != null
				&& !snapRigTarget.equals(rigTargetDefinition(config))) {
			// the rig definition (work block / target profession / non-tradeable list) belongs
			// to the running rig: switching any of them mid-run makes the pipeline work the old
			// spot with the new rules (or break/place a block that is not there). Stop the
			// normal way instead of switching under the pipeline.
			stop(McText.translatable("trademaster.message.rig_target_config_changed"), ChatFormatting.RED);
			return;
		}
		if (!finalizingRun() && snapRegionConfigured && !regionConfigured()) {
			stop(McText.translatable("trademaster.message.region_broken"), ChatFormatting.RED);
			return;
		}
		if (!snapRegionConfigured && regionConfigured()) {
			// region coords were completed mid-run: the staging search already uses
			// them again. Treat this run as region-based from here on, so losing them
			// again stops the run (as documented) instead of silently reverting to
			// the sphere. A real region also revokes the earlier sphere acknowledgement
			// (same rule as start): if these coords are lost later, ask again.
			regionFallbackConfirmed = false;
			snapRegionConfigured = true;
		}
		// resting in AWAIT_VILLAGER is exempt: the player may walk around freely.
		// A FINISHING run (a sent purchase / naming / send-away) owns the villager:
		// latch the stop and apply it once the finish completes, or the purchase and
		// the villager would be discarded unproven and the next run could buy again.
		if (phase != Phase.AWAIT_VILLAGER && s.movementGuard.hasMoved(player)) {
			if (finalizingRun()) {
				deferredMoveStop = true;
				debug("movement stop deferred until the lock finish completes");
			} else {
				stop(McText.translatable("trademaster.message.player_moved"), ChatFormatting.RED);
				return;
			}
		}
		if (deferredMoveStop && !finalizingRun()) {
			stop(McText.translatable("trademaster.message.player_moved"), ChatFormatting.RED);
			return;
		}
		if (config.timeoutEnabled && phase != Phase.AWAIT_VILLAGER && ++runTicks > config.timeoutTicks) {
			if (finalizingRun()) {
				deferredTimeoutStop = true;
				debug("run timeout deferred until the lock finish completes");
			} else {
				stop(McText.translatable("trademaster.message.timeout"), ChatFormatting.RED);
				return;
			}
		}
		if (!config.timeoutEnabled) deferredTimeoutStop = false;
		if (!config.stopOnPlayerMove) deferredMoveStop = false;
		if (deferredTimeoutStop && !finalizingRun()) {
			stop(McText.translatable("trademaster.message.timeout"), ChatFormatting.RED);
			return;
		}
		if (deferredManualStop && !finalizingRun()) {
			// the committed lock/name/send-away and its post-dispatch break are done
			stop(McText.translatable("trademaster.message.stopped"), ChatFormatting.YELLOW);
			return;
		}
		// the finish normally ends within the naming/send-away budgets; a wedged one
		// must not keep the requested stop deferred for ever
		if (deferredMoveStop || deferredTimeoutStop || deferredManualStop) {
			// an active deposit is self-bounded (its own 120s/180s clock) only while
			// phase timeouts are on; with them off the deposit may never end, so the
			// deferred stop keeps its own deadline instead of being pinned for ever
			if (depositor != null && config.phaseTimeoutsEnabled) {
				deferredStopTicks = 0;
			} else if (++deferredStopTicks > DEFERRED_STOP_MAX_TICKS) {
				boolean movement = deferredMoveStop;
				boolean timeout = !movement && deferredTimeoutStop;
				stop(McText.translatable(movement
						? "trademaster.message.player_moved"
						: timeout ? "trademaster.message.timeout" : "trademaster.message.stopped"),
						movement || timeout ? ChatFormatting.RED : ChatFormatting.YELLOW);
				return;
			}
		} else {
			deferredStopTicks = 0;
		}
		phaseTicks++;
		if (overlayNoticeTicks > 0) {
			// a notice owns the action bar for a few seconds; the status line resumes
			// afterwards (lastOverlayText is cleared so it is re-posted even if the
			// text itself has not changed meanwhile)
			if (--overlayNoticeTicks == 0) {
				overlayNotice = null;
				lastOverlayText = null;
			}
		} else if (config.displayRolls) {
			String text = statusText();
			if (!text.equals(lastOverlayText)) {
				lastOverlayText = text;
				lastOverlayComponent = McText.literal(text);
			}
			McClient.setOverlayMessage(client, lastOverlayComponent, false);
		} else if (lastOverlayText != null) {
			// turned off mid-run: drop the stale line instead of leaving it on screen
			// until the next stop
			lastOverlayText = null;
			lastOverlayComponent = null;
			McClient.setOverlayMessage(client, McText.empty(), false);
		}

		// a dropped depositor can have a chest-open click in flight: the menu
		// arrives after it was abandoned and would block inventory SWAPs (axe
		// retrieval) in phases like REROLL. Only guard for a short window after
		// a depositor was active — otherwise this would force-close any chest
		// the user opens manually mid-run
		if (depositor != null) {
			strayChestTicks = 40;
		} else if (strayChestTicks > 0) {
			strayChestTicks--;
			if (player.containerMenu instanceof ChestMenu) {
				Interactions.closeMenuSafely(player);
			}
		}

		// Auto-eat between actions: only when no strategy/executor/teleport owns the
		// player, then pause the pipeline until it has eaten and restored the hotbar.
		if (autoEatAllowed() && dev.trademaster.exec.AutoEat.maybeStart(client)) {
			return;
		}

		switch (phase) {
			case PRECHECK -> tickPrecheck(client, player, s);
			case SUMMON -> tickSummon(s);
			case AWAIT_VILLAGER -> tickAwaitVillager(client, s);
			case ENSURE_LECTERN -> tickEnsureLectern(client, s);
			case WAIT_PROFESSION -> tickWaitProfession(client, s);
			case CHECK_TRADE -> tickCheckTrade(client, player, s);
			case REROLL -> tickReroll(client, s);
			case LOCK -> tickLock(client, player, s);
			case NAME -> tickName(client, player, s);
			case SEND_AWAY -> tickSendAway(client, s);
			case DEPOSIT -> tickDeposit(player);
		}
	}

	private static void enter(Phase next) {
		// a finishing sub-phase gets its own deferred-stop window (naming -> send-away
		// -> post-dispatch break can legitimately exceed one 620-tick budget)
		if (next == Phase.NAME || next == Phase.SEND_AWAY
				|| (next == Phase.ENSURE_LECTERN && postDispatchRefresh)) {
			deferredStopTicks = 0;
		}
		// a new phase gets a fresh cursor-block grace (the condition may clear with it)
		cursorBlockTicks = 0;
		if (next == Phase.WAIT_PROFESSION) professionStableTicks = 0;
		if (phase == Phase.AWAIT_VILLAGER && next != Phase.AWAIT_VILLAGER && session != null) {
			// re-baseline after resting: the player may have moved while exempt
			Minecraft client = Minecraft.getInstance();
			if (client.player != null) {
				session.movementGuard.start(client.player.position());
			}
		}
		if (next != phase) {
			debug("phase " + phase + " -> " + next);
		}
		phase = next;
		phaseTicks = 0;
	}

	/** Phase safety timeouts are optional; the global watchdog is separate. */
	private static boolean phaseTimedOut(int limit) {
		return TradeMasterConfig.INSTANCE.phaseTimeoutsEnabled && phaseTicks > limit;
	}

	// ---- phase ticks ---------------------------------------------------------

	/**
	 * Chooses the book-disposal flow. Grindstone mode replaces EVERY deposit
	 * step, but only when it is fully armed (toggle + position + both drop
	 * angles — the angles are the curse-book escape hatch, and dropping
	 * without a configured direction is never allowed); any missing piece
	 * falls back to the classic chest flow, and null means "no disposal
	 * available at all".
	 */
	private static @Nullable BookDisposal createBookDisposal() {
		TradeMasterConfig config = TradeMasterConfig.INSTANCE;
		// a FINISHING run is exempt from the mid-run rig guards, so it must read the
		// whole disposal definition it STARTED with: the live config may already point
		// somewhere else (the naming-path deposit would silently switch rigs)
		boolean finishing = finalizingRun();
		boolean grindstoneEnabled = finishing ? snapGrindstoneEnabled : config.grindstoneEnabled;
		BlockPos grindstonePos = finishing ? snapGrindstonePos : config.grindstonePos;
		java.util.List<BlockPos> chests = finishing ? snapChestPositions : config.chestPositions;
		dev.trademaster.config.NonBookDisposal nonBookDisposal =
				finishing ? snapNonBookDisposal : config.nonBookDisposal;
		Float dropYaw = finishing ? snapCurseDropYaw : config.curseDropYaw;
		Float dropPitch = finishing ? snapCurseDropPitch : config.curseDropPitch;
		// a bought GOOD cannot be disenchanted: while one sits in the inventory the
		// chest/drop path must run, whatever the book-disposal mode says. Only the
		// EXCESS over the run's baseline is touched, so the player's own items that
		// match a good's result are never stored or dropped
		LocalPlayer disposerHolder = Minecraft.getInstance().player;
		Map<Item, Integer> produced = producedGoods(disposerHolder);
		if (!produced.isEmpty()) {
			if (!chests.isEmpty()
					|| nonBookDisposal == dev.trademaster.config.NonBookDisposal.CHEST_THEN_DROP) {
				// in grindstone mode the books are still the recycler's business, so this
				// pass takes the produced goods only — but only when the grindstone path
				// will really be available for them (it needs its drop direction)
				boolean goodsOnly = grindstoneEnabled && grindstonePos != null
						&& dropYaw != null && dropPitch != null;
				// the BASELINE goes in, not the produced snapshot: the depositor derives
				// the allowance from the live inventory every tick, so a click the server
				// refuses can never spend it. The locked RESULTS go in too, so only a
				// stack that IS a locked trade's output (item + components) may be taken.
				RunSession locked = session;
				Map<Item, java.util.List<net.minecraft.world.item.ItemStack>> results =
						locked == null ? Map.of() : Map.copyOf(locked.lockedResults);
				return new ChestDepositor(chests, disposalBaseline(disposerHolder), results, goodsOnly,
						nonBookDisposal, dropYaw, dropPitch, finishing);
			}
			// no chest and no drop option: the produced goods cannot leave the inventory
			// here, but the ordinary path may still free space (grinding books), so fall
			// through instead of refusing to dispose anything at all
		}
		if (grindstoneEnabled && grindstonePos != null
				&& dropYaw != null && dropPitch != null) {
			return new GrindstoneRecycler(grindstonePos, dropYaw, dropPitch, chests, finishing);
		}
		if (chests.isEmpty()) return null;
		return new ChestDepositor(chests, java.util.Map.of(), java.util.Map.of(), false,
				nonBookDisposal, dropYaw, dropPitch, finishing);
	}

	/** How many of each good's result item this run PRODUCED (carried now minus the
	 * start-of-run baseline), for goods that were actually matched this run. Books are
	 * not part of it: they are the recycler's/depositor's usual business. */
	private static Map<Item, Integer> producedGoods(@Nullable LocalPlayer player) {
		Map<Item, Integer> produced = new LinkedHashMap<>();
		RunSession s = session;
		if (player == null || s == null) return produced;
		// derive from the ACTUAL purchased stacks, not the live good config: editing a
		// good's result (or removing it) right after a purchase must not orphan the item
		// already in the inventory
		for (Map.Entry<Item, java.util.List<net.minecraft.world.item.ItemStack>> entry
				: s.lockedResults.entrySet()) {
			Item item = entry.getKey();
			if (item == net.minecraft.world.item.Items.ENCHANTED_BOOK) continue;
			int now = Preconditions.countItem(player, item);
			int baseline = s.goodBaseline.getOrDefault(item, 0);
			int excess = now - baseline;
			if (excess > 0) produced.merge(item, excess, Integer::sum);
		}
		return produced;
	}

	/** The start-of-run count of every locked good's result item (0 when the player
	 * carried none). The depositor is handed this and re-derives the allowance as
	 * "count now minus baseline" from the live inventory each tick, so a click the
	 * server refuses is corrected back and can never spend the allowance. */
	private static Map<Item, Integer> disposalBaseline(@Nullable LocalPlayer player) {
		Map<Item, Integer> baseline = new LinkedHashMap<>();
		RunSession s = session;
		if (player == null || s == null) return baseline;
		for (Item item : s.lockedResults.keySet()) {
			if (item == net.minecraft.world.item.Items.ENCHANTED_BOOK) continue;
			baseline.putIfAbsent(item, s.goodBaseline.getOrDefault(item, 0));
		}
		return baseline;
	}

	private static void tickPrecheck(Minecraft client, LocalPlayer player, RunSession s) {
		// hunt-cheaper honors live config edits: a target toggled off mid-run
		// pauses its hunt, toggled back on resumes it — resync every precheck.
		// Enabling hunt mid-run is refused at the config surfaces, so only the
		// OFF transition can happen here: rebuild the needs table without the
		// hunt overrides (locked vouchers and named-villager deduction return)
		if (TradeMasterConfig.INSTANCE.huntCheaper) {
			s.matcher.resyncTargets(s.lockedIds);
			if (s.matcher.isEmpty() && !finalizingRun()) {
				stopAllDone();
				return;
			}
		}
		// the precheck walks the whole inventory and builds four collections: it only
		// needs to run periodically, not on every tick of the PRECHECK phase
		int precheckInterval = Math.max(1, TradeMasterConfig.INSTANCE.villagerCheckInterval);
		if (phaseTicks % precheckInterval == 0) {
			Component failure = Preconditions.check(s);
			if (failure != null) {
				stop(failure.copy().withStyle(ChatFormatting.RED), null);
				return;
			}
		}
		if (!Preconditions.hasFreeSlot(player)) {
			depositor = createBookDisposal();
			if (depositor == null) {
				stop(McText.translatable("trademaster.message.inventory_full"), ChatFormatting.RED);
			} else {
				enter(Phase.DEPOSIT);
			}
			return;
		}
		// Baby freeze: while ANY baby occupies the arrival point, nothing else
		// happens — no picking (even of a usable adult), no dispatching, no
		// summoning. A baby grows into a usable villager on its own; once no
		// babies remain, the normal flow resumes exactly where it left off.
		// one scan for both the baby and the blocker question below: this runs every
		// PRECHECK tick, and a second query would repeat the same entity lookup
		List<Villager> atArrival = villagersAtArrivalPoint(client, s.lecternPos, s.arrivalOrigin);
		boolean babyAtArrival = atArrival.stream().anyMatch(Villager::isBaby);
		if (babyAtArrival) {
			debug("precheck: baby at detection point, waiting until no babies remain");
			guardian = null;
			summonPresser = null;
			// keep the staging wait armed: with the arrival point merged into the
			// staging scan a baby there still freezes the wait, and the moment no
			// baby is left the summon can be pressed again. (false would strand this
			// phase: it only scans the arrival point, so a baby that wanders away
			// left nothing that could ever press summon.)
			restSummonPending = true;
			enter(Phase.AWAIT_VILLAGER);
			return;
		}
		// A librarian can be rolled directly; an unemployed villager already at the
		// arrival point is just as usable — place the lectern and let it take the
		// profession instead of summoning another villager.
		s.villager = findArrivedVillager(client, s.lecternPos, s.arrivalOrigin);
		if (s.villager == null) {
			// a nitwit (or a villager employed in any non-librarian profession)
			// already squatting at the detection point would block later arrivals
			// and can never become a librarian: send it away first
			boolean blockerAtArrival = atArrival.stream()
					.anyMatch(v -> !v.isBaby() && unusableProfession(McVillager.profession(v)));
			if (blockerAtArrival) {
				debug("precheck: unusable villager at detection point, sending away first");
				sendAwayPresser = null;
				restSummonPending = true;
				enter(Phase.SEND_AWAY);
				return;
			}
			guardian = null;
			summonPresser = null;
			// the minecart can only grab a villager standing in the staging area: wait
			// for one to appear there before pressing summon (the area is the
			// configured region, or the lectern sphere when it is not set)
			restSummonPending = true;
			enter(Phase.AWAIT_VILLAGER);
			return;
		}
		guardian = new LecternGuardian();
		professionHealCycles = 0;
		professionStableTicks = 0;
		enter(Phase.ENSURE_LECTERN);
	}

	private static void tickDeposit(LocalPlayer player) {
		if (depositor == null) {
			enter(Phase.PRECHECK);
			return;
		}
		RerollStrategy.StepResult result = depositor.tick();
		if (result.step() == RerollStrategy.Step.DONE) {
			depositor = null;
			if (!Preconditions.hasFreeSlot(player)) {
				// everything depositable is gone but the inventory is still full
				// (non-book items): re-running PRECHECK would bounce straight back
				// here and open/close the chests forever
				stop(McText.translatable("trademaster.message.inventory_full"), ChatFormatting.RED);
				return;
			}
			enter(Phase.PRECHECK);
			return;
		}
		if (result.step() == RerollStrategy.Step.FAILED_FULL) {
			// FAILED_FULL only means "no chest/drop slot would take the rest": the
			// pass may already have stored books and freed a slot. Treat it like
			// tickLock/tickName do — clean up and re-check — instead of stopping a
			// run that can proceed. (FAILED_FULL skips the disposer's own restore.)
			depositor.abortCleanly();
			depositor = null;
			if (!Preconditions.hasFreeSlot(player)) {
				stop(result.reason(), ChatFormatting.RED);
				return;
			}
			enter(Phase.PRECHECK);
			return;
		}
		if (result.step() == RerollStrategy.Step.FAILED) {
			stop(result.reason(), ChatFormatting.RED);
		}
	}

	/** Whether the summon may proceed: true when no dispenser is configured (with a
	 * once-per-run warning), or when the configured one currently holds a minecart.
	 *
	 * <p>A MISSING CART is waited out a minute at a time (the rig recycles carts, so it is
	 * normally transient). An unreachable position is treated as unset. A position that holds
	 * no dispenser, or one that repeatedly refuses to open, is a rig/config error: it is
	 * reported and the run stops instead of waiting for ever.
	 *
	 * <p>Package-private so a client game test in this package can drive the gate against a
	 * real dispenser. */
	/** Drops an in-flight dispenser check (closing any container it opened) and its pending
	 * wait: the gate is being turned off, and neither may linger into a later check. */
	private static void releaseCheck() {
		if (dispenserCheck != null) {
			// the player can already be gone here (stop() runs from the disconnect hook), and
			// abort() is null-safe: a half-stopped pipeline would otherwise NPE on every stop
			dispenserCheck.abort(Minecraft.getInstance().player);
			dispenserCheck = null;
		}
		dispenserWaitTicks = 0;
	}

	/** Turns the optional minecart gate into the direct-button fallback: the summon
	 * button/dispenser mechanism still works without the client-side cart check. */
	private static void unverifyDispenser(@Nullable BlockPos pos) {
		releaseCheck();
		if (dispenserUnverified) return;
		dispenserUnverified = true;
		chat(McText.translatable("trademaster.message.dispenser_fallback",
						pos == null ? "?" : pos.toShortString())
				.withStyle(ChatFormatting.YELLOW));
	}

	static boolean dispenserReady() {
		// a real run uses the start-of-run snapshot (mid-run edits apply next run);
		// direct calls outside a run (e.g. the gate's game test) use the live config
		var pos = session != null ? snapDispenserPos : TradeMasterConfig.INSTANCE.dispenserPos;
		// a changed position must clear the previous fallback/verification state: once a
		// bad or unreachable coordinate degraded the gate, pointing it at a real dispenser
		// (or clearing/re-setting it) has to run the check again instead of inheriting
		// "unverified" forever
		if (dispenserGatePos == null ? pos != null : !dispenserGatePos.equals(pos)) {
			releaseCheck();
			dispenserGatePos = pos == null ? null : pos.immutable();
			dispenserUnverified = false;
			dispenserWaitTicks = 0;
			dispenserNoCartChecks = 0;
			dispenserNoCartWarned = false;
			dispenserFailedAttempts = 0;
			dispenserUnsetWarned = false;
			dispenserOutOfReachWarned = false;
		}
		if (dispenserUnverified) {
			releaseCheck();
			return true;
		}
		if (pos == null) {
			// the gate is off: drop any in-flight check (its open container would swallow the
			// button press) and the pending wait, so neither lingers into a later check
			releaseCheck();
			dispenserUnverified = true;
			if (!dispenserUnsetWarned) {
				dispenserUnsetWarned = true;
				notice(McText.translatable("trademaster.message.dispenser_unset"));
			}
			return true;
		}
		LocalPlayer dispenserPlayer = Minecraft.getInstance().player;
		// a coordinate the player cannot REACH is as good as unset: the open would just
		// fail and we would wait a minute for nothing, so treat it like a parse failure
		if (dispenserPlayer == null || !McPlayer.withinBlockInteractionRange(dispenserPlayer, pos, 1.0)) {
			// as above: an unreachable position must not leave a wait (or an open menu) behind
			releaseCheck();
			dispenserUnverified = true;
			if (!dispenserOutOfReachWarned) {
				dispenserOutOfReachWarned = true;
				chat(McText.translatable("trademaster.message.dispenser_out_of_reach")
						.withStyle(ChatFormatting.YELLOW));
			}
			return true;
		}
		if (dispenserWaitTicks > 0) {
			dispenserWaitTicks--;
			return false;
		}
		if (dispenserCheck == null) dispenserCheck = new dev.trademaster.exec.DispenserCheck(pos);
		switch (dispenserCheck.tick()) {
			case RUNNING -> {
				return false;
			}
			case HAS_CART -> {
				releaseCheck();
				dispenserFailedAttempts = 0;
				dispenserNoCartChecks = 0;
				dispenserNoCartWarned = false;
				return true;
			}
			case NO_CART -> {
				// transient by design: the clone/hopper refills the dispenser. The open
				// itself worked, so the consecutive-failure counter starts over. A refill
				// that stays broken, however, must not wait forever.
				boolean announce = !dispenserNoCartWarned;
				releaseCheck();
				dispenserFailedAttempts = 0;
				if (announce) {
					dispenserNoCartWarned = true;
					chat(McText.translatable("trademaster.message.dispenser_no_cart")
							.withStyle(ChatFormatting.YELLOW));
				}
				if (++dispenserNoCartChecks >= 5) {
					stop(McText.translatable("trademaster.message.dispenser_no_cart_stop"), ChatFormatting.RED);
					return false;
				}
				dispenserWaitTicks = 20 * 60;
				debug("summon: dispenser has no minecart yet, retrying in a minute");
				return false;
			}
			case NO_DISPENSER -> {
				// the optional gate is unusable (wrong coordinate/replaced block):
				// degrade to the direct summon button instead of blocking every start
				unverifyDispenser(pos);
				return true;
			}
			case CURSOR_BLOCKED -> {
				// the check was blocked by a carried stack the inventory cannot take:
				// report the real cause instead of blaming the dispenser
				releaseCheck();
				stop(McText.translatable("trademaster.message.cursor_full"), ChatFormatting.RED);
				return false;
			}
			case MENU_BLOCKED -> {
				// a container the player opened is blocking the check (not a dispenser failure)
				releaseCheck();
				stop(McText.translatable("trademaster.message.menu_blocked"), ChatFormatting.RED);
				return false;
			}
			case FAILED -> {
				// the open was refused or timed out: a few times may be lag. After that,
				// the optional gate degrades to the direct summon button; a real broken
				// summon mechanism is reported by the arrival wait instead.
				releaseCheck();
				if (++dispenserFailedAttempts >= 3) {
					unverifyDispenser(pos);
					return true;
				}
				dispenserWaitTicks = 20 * 5;
				debug("summon: could not open the dispenser, retrying shortly (attempt "
						+ dispenserFailedAttempts + ")");
				return false;
			}
			default -> {
				// a future DispenserCheck result must not fall through to the silent
				// "return false" and stall the summon
				releaseCheck();
				stop(McText.translatable("trademaster.message.dispenser_open_failed"),
						ChatFormatting.RED);
				return false;
			}
		}
	}

	private static void tickSummon(RunSession s) {
		// the minecart gate: with a dispenser configured the summon must not fire without
		// a cart (the villager could not be sent away afterwards and the rig jams). The
		// check opens the dispenser — the only client-side way to see its slots — and a
		// missing cart is WAITED OUT (the rig recycles carts; the return path is long).
		// the gate is consulted ONCE per summon attempt: re-opening the dispenser on every
		// press tick would starve the button presser (its confirm window is counted in press
		// ticks) and open/close the container while the button is being pressed
		if (summonPresser == null && !dispenserReady()) return;
		if (summonPresser == null) summonPresser = new ButtonPresser(s.summonButtonPos);
		RerollStrategy.StepResult result = summonPresser.tick();
		if (result.step() == RerollStrategy.Step.DONE) {
			summonPresser = null;
			enter(Phase.AWAIT_VILLAGER);
		} else if (result.step() == RerollStrategy.Step.FAILED) {
			stop(result.reason(), ChatFormatting.RED);
		}
	}

	private static void tickAwaitVillager(Minecraft client, RunSession s) {
		int interval = Math.max(1, TradeMasterConfig.INSTANCE.villagerCheckInterval);
		if (phaseTicks % interval != 0) return;
		TradeMasterConfig config = TradeMasterConfig.INSTANCE;
		if (awaitingRigClear) {
			// the send-away button was pressed; wait until the ray detection point
			// is empty again, otherwise the departing (falling) entity gets
			// re-targeted and the whole run loops on it. Uses the LOOSE threshold:
			// a villager still in the dead band has not left yet — reading it as
			// gone lets the staging scan pick it straight back up
			if (!villagersAtArrivalPoint(client, arrivalPoint(s.lecternPos, s.arrivalOrigin), AWAY_DISTANCE_SQR)
					.isEmpty()) {
				return;
			}
			awaitingRigClear = false;
			// keep resting here until a villager enters the staging area (the region
			// box, or the lectern sphere when the region coords are not set)
		}

		List<Villager> villagers;
		int blockerCount = 0;
		if (restSummonPending) {
			// Staging wait: the minecart can only grab a villager standing in the
			// staging area (the configured region, or the lectern sphere when the
			// region coords are not set), so only look there before summoning.
			villagers = stagingVillagers(client, s);
		} else {
			// Arrival wait: the rig lines player -> lectern -> villager up on one
			// ray; only villagers standing on the ray detection point count.
			villagers = villagersAtArrivalPoint(client, s.lecternPos, s.arrivalOrigin);
		}
		// Baby freeze (arrival wait): while ANY baby stands at the detection
		// point, nothing else happens — not even picking a usable adult or
		// dispatching a nitwit. Babies grow up on their own; the normal flow
		// resumes once none are left.
		if (!restSummonPending && villagers.stream().anyMatch(Villager::isBaby)) {
			debugOnce("await-baby-detection", "await-villager: baby at detection point, waiting until no babies remain");
			return;
		}
		if (restSummonPending) {
			// a baby can never claim the lectern: wait until it is gone from the
			// staging region instead of summoning it into the rig, where it would
			// trigger the endless profession-heal loop
			for (Villager villager : villagers) {
				if (villager.isBaby()) {
					debugOnce("await-baby-staging", "await-villager: baby villager in the staging region, waiting");
					return;
				}
			}
			// the region box need not contain the arrival point, so check it too: a
			// baby standing there blocks the rig exactly like one in the staging area
			if (villagersAtArrivalPoint(client, s.lecternPos, s.arrivalOrigin).stream().anyMatch(Villager::isBaby)) {
				debugOnce("await-baby-arrival", "await-villager: baby at the arrival point, waiting");
				return;
			}
		}
		for (Villager villager : villagers) {
			// a baby at the arrival point grows into a usable villager on its
			// own: skip it and keep waiting (same trap as findArrivedVillager —
			// it could never claim the lectern)
			if (villager.isBaby()) continue;
			var profession = McVillager.profession(villager);
			if (unusableProfession(profession)) {
				// a nitwit can never take a profession, and an employed
				// non-librarian will never switch to one at this lectern: never
				// treat either as rollable, just count it so the blockage gets
				// cleared below
				blockerCount++;
				continue;
			}
			// PRECHECK only runs at start; materials (books/emeralds, axe,
			// lectern, name tags) can run out after several locks. Re-check before
			// spending another villager + rerolls on a lock that cannot happen.
			Component materials = Preconditions.check(s);
			if (materials != null) {
				stop(materials.copy().withStyle(ChatFormatting.RED), null);
				return;
			}
			if (restSummonPending) {
				// a villager is back in the zone: dispatch it with the summon button
				debug("await-villager: villager in staging zone, pressing summon");
				restSummonPending = false;
				summonPresser = null;
				enter(Phase.SUMMON);
				return;
			}
			debug("await-villager: villager arrived at detection point (profession=" + professionName(profession) + ")");
			s.villager = villager;
			professionHealCycles = 0;
		professionStableTicks = 0;
			guardian = new LecternGuardian();
			enter(Phase.ENSURE_LECTERN);
			return;
		}
		// No usable villager found but blocker(s) present: clear the blockage.
		if (blockerCount > 0) {
			if (restSummonPending) {
				// staging zone: dispatch the blocker through the normal summon path;
				// it gets sent away once it reaches the arrival point
				debug("await-villager: " + blockerCount + " unusable villager(s) in staging zone, pressing summon");
				restSummonPending = false;
				summonPresser = null;
				enter(Phase.SUMMON);
			} else {
				// arrival point: the blocker can never become a librarian — press the
				// send-away button instead of waiting on it forever
				debug("await-villager: " + blockerCount + " unusable villager(s) at detection point, sending away");
				sendAwayPresser = null;
				restSummonPending = true;
				enter(Phase.SEND_AWAY);
			}
			return;
		}
		// Dispenser gate could not verify/open: the button press is the summon now.
		// If no villager arrived, keep pressing at an interval while one waits in the
		// staging area (a missing cart is supplied/replaced by the rig meanwhile).
		if (!restSummonPending && dispenserUnverified && villagers.isEmpty()
				&& phaseTicks >= FALLBACK_SUMMON_RETRY_TICKS
				&& stagingVillagers(client, s).stream().anyMatch(v -> !v.isBaby())) {
			debugOnce("fallback-summon-retry",
					"await-villager: no arrival yet; pressing summon again");
			summonPresser = null;
			enter(Phase.SUMMON);
		}
	}

	/**
	 * No villager available: pause the loop, like a cashier resting between
	 * customers. The run keeps going and the matcher's needs list is preserved,
	 * so already-found/auto-disabled/re-cheaper logic stays intact for the
	 * session. The send-away button is pressed once to clear the rig, then the
	 * run rests in AWAIT_VILLAGER; once a villager reappears in the detection
	 * zone, the summon button is pressed to dispatch it (restSummonPending).
	 */
	private static void awaitNextVillager(Minecraft client, RunSession s) {
		s.villager = null;
		if (s.matchedTrade != null) {
			// a locked target is out of the needs (dropLocked); restoring its budget
			// would resurrect it via computeIfAbsent for a duplicate purchase (e.g.
			// hunt turned off after a cheaper copy matched). Hunt-marked targets stay
			// live through applyHuntOverrides and keep their restore path
			if (!matchLockedDone(s)) {
				s.matcher.restoreBudget(s.matchedTrade);
			}
		}
		s.matchedTrade = null;
		lockExecutor = null;
		if (namingExecutor != null) {
			namingExecutor.abortCleanly();
			namingExecutor = null;
		}
		if (guardian != null) {
			guardian.abort();
			guardian = null;
		}
		if (strategy != null) {
			strategy.abort();
			strategy = null;
		}
		detectionPending = false;
		DetectionHub.disarm();
		// a non-delivery disarm leaves no screen in flight: drop the residual
		// suppression so it cannot swallow a later legitimate merchant screen
		DetectionHub.clearPostDisarmSuppression();
		lockInteracted = false;
		lockPurchaseInitiated = false;
		checkLook.reset();
		lockSlotPrepared = false;
		professionHealCycles = 0;
		professionStableTicks = 0;
		interactFailTicks = 0;
		nonLibrarianTicks = 0;
		cursorBlockTicks = 0;
		urgentProfessionHeal = false;
		slowInteractDelay = 0;
		if (McClient.screen(client) instanceof net.minecraft.client.gui.screens.inventory.MerchantScreen) {
			McClient.setScreen(client, null);
		}
		closeMerchantMenuIfOpen(client);
		sendAwayPresser = null;
		restSummonPending = true;
		enter(Phase.SEND_AWAY);
	}

	private static void tickEnsureLectern(Minecraft client, RunSession s) {
		if (breakRetryTicks > 0) {
			breakRetryTicks--;
			return;
		}
		if (guardian == null) guardian = new LecternGuardian();
		RerollStrategy.StepResult result = guardian.tick(s);
		if (result.step() == RerollStrategy.Step.DONE) {
			guardian = null;
			placementFailRetries = 0;
			if (postDispatchRefresh) {
				// the post-dispatch break is done and the lectern spot is empty; now
				// rest until the dispatched villager is gone and a new one arrives —
				// the lectern is re-placed on the arrival path, not here
				postDispatchRefresh = false;
				awaitingRigClear = true;
				restSummonPending = true;
				if (s.matcher.isEmpty()) {
					stopAllDone();
					return;
				}
				enter(Phase.AWAIT_VILLAGER);
			} else {
				enter(Phase.WAIT_PROFESSION);
			}
		} else if (result.step() == RerollStrategy.Step.FAILED) {
			if (postDispatchRefresh) {
				if (isPermanentAxeFailure(result.reason())) {
					// no usable axe left: retrying can never succeed, and neither the
					// global watchdog (off by default) nor a phase timeout bounds this
					// loop — surface the reason and stop instead of hanging silently
					stop(result.reason(), ChatFormatting.RED);
					return;
				}
				// the post-dispatch break releases the old profession claim and must
				// eventually succeed, but a lectern that can never be broken (swapped
				// out, out of reach, gamemode stuck) must not hang the run silently:
				// the retries are capped by config.postDispatchBreakRetries
				// (-1 = forever; 2s between attempts so instant failures do not busy-loop)
				int maxBreakRetries = TradeMasterConfig.INSTANCE.postDispatchBreakRetries;
				if (maxBreakRetries >= 0 && postDispatchBreakRetriesSpent >= maxBreakRetries) {
					debug("ensure-lectern: post-dispatch break retries exhausted ("
							+ postDispatchBreakRetriesSpent + "), stopping");
					stop(result.reason(), ChatFormatting.RED);
					return;
				}
				postDispatchBreakRetriesSpent++;
				debug("ensure-lectern: post-dispatch break failed, retrying ("
						+ postDispatchBreakRetriesSpent + "/"
						+ (maxBreakRetries < 0 ? "inf" : maxBreakRetries) + ")");
				guardian.abort();
				guardian = LecternGuardian.breakOnly();
				breakRetryTicks = 40;
				return;
			}
			// !postDispatchRefresh is always true here (audited 2026-09-19): both exits
			// of the postDispatchRefresh branch above return.
			if (!postDispatchRefresh && guardian.placementBlocked() && placementFailRetries < 2) {
				// placement keeps failing with this villager around (it can sit on
				// the spot and never move out of the way); dispatch it and try
				// again with the next one instead of stopping the run
				placementFailRetries++;
				debug("ensure-lectern: placement blocked, dispatching villager (retry "
						+ placementFailRetries + ")");
				awaitNextVillager(client, s);
				return;
			}
			stop(result.reason(), ChatFormatting.RED);
		}
	}

	private static void tickWaitProfession(Minecraft client, RunSession s) {
		if (s.villager == null || !s.villager.isAlive()) {
			s.villager = findArrivedVillager(client, s.lecternPos, s.arrivalOrigin);
			if (s.villager == null) {
				awaitNextVillager(client, s);
			} else {
				professionHealCycles = 0;
		professionStableTicks = 0;
				urgentProfessionHeal = false;
			}
			return;
		}
		if (McVillager.profession(s.villager).is(RigTarget.professionKey())) {
			if (++professionStableTicks < 2) return;
			professionStableTicks = 0;
			urgentProfessionHeal = false;
			checkLook.reset();
			enter(Phase.CHECK_TRADE);
			return;
		}
		professionStableTicks = 0;
		// Not a librarian yet. Under heavy lag the stored reference can point at a
		// stale/recreated entity whose profession never updates: re-scan the arrival
		// point for a librarian and switch to it if one is there. Throttled like the
		// other waits — this ran an entity query EVERY tick for the whole wait
		int scanInterval = Math.max(1, TradeMasterConfig.INSTANCE.villagerCheckInterval);
		if (phaseTicks % scanInterval != 0) return;
		Villager found = findArrivedVillager(client, s.lecternPos, s.arrivalOrigin);
		if (found != null && found != s.villager
				&& McVillager.profession(found).is(RigTarget.professionKey())) {
			debug("wait-profession: stale reference, switched to librarian at arrival point");
			s.villager = found;
			professionHealCycles = 0;
		professionStableTicks = 0;
			return;
		}
		// Self-heal after 10s (or immediately when CHECK_TRADE falls back with
		// urgentProfessionHeal): if the lectern is missing re-place it; if it is
		// present but the villager still has no profession, break+re-place it to
		// drop any stale claim and force the villager to re-take the profession.
		// This is recovery, not a timeout, so it always runs regardless of
		// phaseTimeoutsEnabled.
		if (urgentProfessionHeal || phaseTicks > Math.max(20, TradeMasterConfig.INSTANCE.lecternHealGrace)) {
			urgentProfessionHeal = false;
			TradeMasterConfig healConfig = TradeMasterConfig.INSTANCE;
			if (healConfig.professionHealCapEnabled
					&& professionHealCycles >= Math.max(1, healConfig.professionHealCap)) {
				// repeated refreshes never produced a profession: this villager is
				// unusable (stuck out of lectern range, claimed elsewhere...), so
				// dispatch it and work with the next one instead of idling here
				debug("wait-profession: no profession after " + professionHealCycles
						+ " refresh cycles, dispatching villager");
				awaitNextVillager(client, s);
				return;
			}
			professionHealCycles++;
			boolean lecternThere = LecternRestock.isWorkBlockAt(client.level, s.lecternPos);
			debug("wait-profession: no profession (read="
					+ professionName(McVillager.profession(s.villager)) + ", lectern="
					+ (lecternThere ? "present" : "missing") + ", cycle " + professionHealCycles + ") -> "
					+ (lecternThere ? "refresh lectern" : "re-place lectern"));
			guardian = lecternThere ? LecternGuardian.refresh() : new LecternGuardian();
			enter(Phase.ENSURE_LECTERN);
		}
	}

	private static void tickCheckTrade(Minecraft client, LocalPlayer player, RunSession s) {
		// NOTE: every budget in this pipeline counts CLIENT TICKS, on purpose: the run
		// can only act on a tick, so a client-side stall freezes both. The one window
		// that must be wall-clock is the detection hub's (a packet arriving 3s after
		// the interact is not this check's answer) and it enforces that itself.
		if (phaseTimedOut(20 * 60)) {
			stop(McText.translatable("trademaster.message.timeout"), ChatFormatting.RED);
			return;
		}
		if (s.villager == null || !s.villager.isAlive()) {
			awaitNextVillager(client, s);
			return;
		}
		// a carried stack the inventory cannot take would be dropped by the next
		// merchant menu open: do not count it as a rejected interact (that would
		// churn villagers forever) — stop with the real cause
		if (player.containerMenu != player.inventoryMenu
				&& !player.containerMenu.getCarried().isEmpty()
				&& !Interactions.hasRoomForCarried(player)) {
			// a stale predicted-full inventory can clear itself; stop only if it persists
			if (++cursorBlockTicks >= 3) {
				stop(McText.translatable("trademaster.message.cursor_full"), ChatFormatting.RED);
				return;
			}
			return;
		}
		cursorBlockTicks = 0;
		if (detectionPending) {
			// wait for the armed detection; if no offers arrive in time the
			// attempt is stale (villager not ready, menu didn't open...) —
			// disarm and re-interact instead of sitting on one click. This must
			// run before the profession check below: a transiently non-librarian
			// read would otherwise leave the hub armed until its own timeout.
			if (phaseTicks - detectionArmedTick > 3 * 20) {
				DetectionHub.disarm();
				DetectionHub.clearPostDisarmSuppression();
				detectionPending = false;
				closeMerchantMenuIfOpen(client);
			} else {
				return;
			}
		}
		if (!McVillager.profession(s.villager).is(RigTarget.professionKey())) {
			// After a reroll the villager has to re-claim the lectern; under lag
			// that can take a long time or fail outright. Waiting here used to
			// stall until the phase timeout killed the run — instead, allow a
			// grace period and then hand over to WAIT_PROFESSION, which heals
			// the lectern (break+re-place) and forces the villager to re-bind.
			int healGrace = Math.max(20, TradeMasterConfig.INSTANCE.lecternHealGrace);
			if (++nonLibrarianTicks > healGrace) {
				debug("check-trade: villager lost the librarian profession for "
						+ (healGrace / 20) + "s"
						+ " (read=" + professionName(McVillager.profession(s.villager))
						+ "), falling back to wait-profession");
				nonLibrarianTicks = 0;
				urgentProfessionHeal = true;
				interactFailTicks = 0;
				checkLook.reset();
				enter(Phase.WAIT_PROFESSION);
			}
			return;
		}
		nonLibrarianTicks = 0;

		// A villager that wanders away from the arrival point can no longer be
		// interacted with reliably; the phase used to retry silently until the
		// watchdog killed the run. Recover: take over another LIBRARIAN at the
		// arrival point if there is one, otherwise dispatch this villager and
		// summon a replacement.
		Vec3 arrival = arrivalPoint(s.lecternPos, s.arrivalOrigin);
		if (s.villager.position().distanceToSqr(arrival) > AWAY_DISTANCE_SQR) {
			debug("check-trade: villager left the arrival point ("
					+ String.format("%.1f", Math.sqrt(s.villager.position().distanceToSqr(arrival)))
					+ " blocks away), recovering");
			DetectionHub.disarm();
			DetectionHub.clearPostDisarmSuppression();
			detectionPending = false;
			Villager replacement = findArrivedVillager(client, s.lecternPos, s.arrivalOrigin);
			if (replacement != null && replacement != s.villager
					&& McVillager.profession(replacement).is(RigTarget.professionKey())) {
				// an EVENT-mode detection can have left the merchant menu open; the
				// replacement villager needs a fresh interact, so clear it
				closeMerchantMenuIfOpen(client);
				s.villager = replacement;
				professionHealCycles = 0;
		professionStableTicks = 0;
				interactFailTicks = 0;
				checkLook.reset();
			} else {
				awaitNextVillager(client, s);
			}
			return;
		}

		// Like LTF: keep interacting until the trade offers were actually detected.
		TradeMasterConfig config = TradeMasterConfig.INSTANCE;
		Vec3 eyes = s.villager.getEyePosition();
		if (!checkLook.tick(player, eyes)) return;

		if (config.slowMode) {
			if (slowInteractDelay > 0) {
				slowInteractDelay--;
				return;
			}
			slowInteractDelay = config.interactDelay;
		}

		if (interactVillager(client, s.villager)) {
			interactFailTicks = 0;
			detectionPending = true;
			detectionArmedTick = phaseTicks;
			DetectionMode mode = config.detectionMode;
			DetectionHub.arm(mode, mode == DetectionMode.PACKET, s.villager,
					RerollController::handleOffers, RerollController::handleDetectionFail);
		} else if (++interactFailTicks > 20 * 5) {
			// 5s of rejected interactions: the client thinks the villager is in
			// range but the server disagrees (stale position under lag) — stop
			// staring at it and get a fresh villager
			debug("check-trade: interactions rejected for 5s, recovering");
			interactFailTicks = 0;
			DetectionHub.disarm();
			DetectionHub.clearPostDisarmSuppression();
			detectionPending = false;
			awaitNextVillager(client, s);
		}
		// a single failed interact is normal mid-movement: keep retrying
	}

	private static void tickReroll(Minecraft client, RunSession s) {
		if (strategy == null) {
			strategy = TradeMasterConfig.INSTANCE.rerollMechanism == RerollMechanism.TASK_CHAIN
					? new TaskChainRerollStrategy()
					: new AxeRerollStrategy();
			strategy.begin(s);
			return;
		}
		RerollStrategy.StepResult result = strategy.tick();
		if (result.step() == RerollStrategy.Step.DONE) {
			strategy.abort();
			strategy = null;
			checkLook.reset();
			slowInteractDelay = 0;
			enter(Phase.CHECK_TRADE);
		} else if (result.step() == RerollStrategy.Step.FAILED
				|| result.step() == RerollStrategy.Step.FAILED_FULL) {
			if (s.villager == null || !s.villager.isAlive()) {
				awaitNextVillager(client, s);
			} else if (strategy.placementBlocked() && placementFailRetries < 2) {
				// placement keeps failing with this villager around (it can sit on
				// the lectern spot); dispatch it and retry with the next one,
				// same recovery as the guardian ENSURE path
				placementFailRetries++;
				debug("reroll: placement blocked, dispatching villager (retry "
						+ placementFailRetries + ")");
				awaitNextVillager(client, s);
			} else {
				stop(result.reason(), ChatFormatting.RED);
			}
		}
	}

	private static void tickLock(Minecraft client, LocalPlayer player, RunSession s) {
		if (lockExhaustionDepositPending) {
			finishLockExhaustion(client, player, s);
			return;
		}
		if (s.matchedTrade != null) {
			// a mid-run maxPrice drop or level raise leaves the pending match outside
			// the edited budget. Measured with the SAME ruler tryMatch admitted with:
			// hunt-marked targets contribute mark-1 (not maxPrice), and a match
			// admitted via a recorded combo need is only measured against that
			// record — comparing either against the raw config sum would
			// revert-reloop against a match tryMatch keeps re-admitting
			boolean editedOut = s.matchedTrade.anyTargetGone()
					|| s.matchedTrade.anyPartBelowConfigLevel()
					|| priceOutOfAdmissionBudget(s.matchedTrade)
					|| !TradeMatcher.costsStillAllowed(s.matchedTrade);
			if (editedOut) {
				if (lockPurchaseInitiated && lockExecutor != null && lockExecutor.purchaseSent()) {
					// the click is already out, so the villager may be locked even though we
					// cannot see it yet. The executor's remaining stages decide the outcome
					// from the INVENTORY (not the menu), so tick it to a verdict: a menu the
					// server closed is NOT a rejection, and reverting here would re-demand
					// the target and then reroll a villager that can no longer reroll.
					switch (lockExecutor.tick()) {
						case DONE -> {
							debug("lock: matched target was disabled mid-run, but the purchase succeeded; finishing it");
							finishLock(s);
						}
						case FAILED -> {
							if (lockExecutor.uncertain() || lockExecutor.drifted()) {
								// a book may exist even though we could not prove it: do not
								// undo the match (that would re-demand the target) — dispatch
								// this villager instead, like the main failure path
								boolean unconfirmed = lockExecutor.uncertain();
								debug("lock: matched target disabled mid-run, click sent, outcome "
										+ (unconfirmed ? "unconfirmed" : "drifted") + " — dispatching");
								notice(McText.translatable(unconfirmed
										? "trademaster.message.lock_unconfirmed"
										: "trademaster.message.lock_drift_purchased"));
								// voucher the attempted target first: the rebuild re-enqueues
								// every enabled target, and re-demanding this one would buy a
								// SECOND copy (see handleLockFailure)
								voucherUnprovenPurchase(s);
								// the edit may have emptied the matcher, and the tick-top check
								// is a one-shot on the fingerprint (suppressed while
								// finalizing): finish the run here instead of parking in
								// AWAIT_VILLAGER with nothing left to roll for
								refreshNeeds(client, s);
								if (s.matcher.isEmpty()) {
									stopAllDone();
									return;
								}
								awaitNextVillager(client, s);
							} else {
								// nothing was bought (the cursor check refused the click): the
								// config edit stands — give the budget back and reroll
								revertDisabledMatch(client, s);
							}
						}
						case RUNNING -> {}
					}
					return;
				}
				// disabled before the purchase actually went out: discard the pending
				// executor (it would otherwise buy on the next tick), give the budget
				// back and reroll — the villager is still unlocked
				revertDisabledMatch(client, s);
				return;
			}
		}
		Component failedFullReason = null;
		if (!lockSlotPrepared) {
			boolean hasRoom = Preconditions.hasFreeSlot(player);
			if (!hasRoom && s.lockRoomCosts != null) {
				hasRoom = Preconditions.hasRoomForLock(player, s.lockRoomCosts, s.lockRoomResult);
			} else if (!hasRoom && s.matchedTrade != null) {
				hasRoom = Preconditions.hasRoomForLock(player,
						s.matchedTrade.purchase().chargedCosts(), s.matchedTrade.purchase().result());
			}
			if (!hasRoom || depositor != null) {
				if (depositor == null) {
					depositor = createBookDisposal();
				}
				if (depositor != null) {
					// keep ticking to a terminal state even after the first book frees
					// a slot: abandoning a half-spent depositor (open chest menu,
					// switched hotbar slot) leaks it into later phases
					RerollStrategy.StepResult result = depositor.tick();
					if (result.step() == RerollStrategy.Step.FAILED) {
						stop(result.reason(), ChatFormatting.RED);
						return;
					}
					if (result.step() == RerollStrategy.Step.RUNNING) {
						// draining several chests can exceed the 20s LOCK timeout;
						// keep the clock fresh so a half-spent depositor is not abandoned
						phaseTicks = 0;
						return;
					}
					// DONE or FAILED_FULL: either way the depositor is spent. FAILED_FULL
					// skips its own end-of-run restore, so clean it up here or the item
					// a staging swap displaced stays in the offhand. Keep its real reason
					// (chests full / no drop slot) for the stop below.
					if (result.step() == RerollStrategy.Step.FAILED_FULL) {
						failedFullReason = result.reason();
					}
					depositor.abortCleanly();
					depositor = null;
					phaseTicks = 0;
				}
				boolean roomNow = Preconditions.hasFreeSlot(player)
						|| (s.lockRoomCosts != null && Preconditions.hasRoomForLock(
								player, s.lockRoomCosts, s.lockRoomResult))
						|| (s.lockRoomCosts == null && s.matchedTrade != null
								&& Preconditions.hasRoomForLock(player,
										s.matchedTrade.purchase().chargedCosts(),
										s.matchedTrade.purchase().result()));
				if (!roomNow) {
					// no room for the book the lock purchase would yield: it would
					// be dropped on the ground (possibly into the void). Stop before
					// locking and leave the villager in place — once the player frees
					// a slot the run resumes and re-locks the same villager
					stop(failedFullReason != null ? failedFullReason
							: McText.translatable("trademaster.message.inventory_full"), ChatFormatting.RED);
					return;
				}
			}
			lockSlotPrepared = true;
		}
		if (phaseTimedOut(20 * 20)) {
			// a click already sent must reach its verdict: the executor's own stage
			// waits are bounded well under this timeout, and a bare stop would leave
			// a possibly-locked villager unvouchered (and re-buyable next run)
			if (lockExecutor == null || !lockExecutor.purchaseSent()) {
				stop(McText.translatable("trademaster.message.timeout"), ChatFormatting.RED);
				return;
			}
		}
		// the deposit/edited-out recoveries above have run; now a carried stack that
		// cannot be returned blocks the interact. Never applies while a purchase is in
		// flight: its executor must reach a verdict (and voucher the purchase).
		if ((lockExecutor == null || !lockExecutor.purchaseSent())
				&& player.containerMenu != player.inventoryMenu
				&& !player.containerMenu.getCarried().isEmpty()
				&& !Interactions.hasRoomForCarried(player)) {
			if (++cursorBlockTicks >= 3) {
				stop(McText.translatable("trademaster.message.cursor_full"), ChatFormatting.RED);
				return;
			}
			return;
		}
		cursorBlockTicks = 0;
		if (s.villager == null || !s.villager.isAlive()) {
			// judge by the executor's actual state: lockPurchaseInitiated is set at
			// executor construction, before any click went out. Once the click IS out
			// the villager vanishing must not end the judging — the server still
			// completes (or refuses) the trade, and only its verdict may decide.
			// Finishing on the click alone could celebrate a trade that never happened;
			// before the click, the villager simply vanished: restore and wait
			if (lockExecutor != null && lockExecutor.purchaseSent()) {
				switch (lockExecutor.tick()) {
					case DONE -> finishLock(s);
					case FAILED -> {
						// the click is out and the outcome is unknown: voucher the attempted
						// target, or the next villager buys a SECOND copy (same rule as
						// handleLockFailure). The voucher only takes effect once the needs are
						// rebuilt (dropLocked), and awaitNextVillager does NOT rebuild — so do it
						// here. Without the rebuild the target stays matchable (with
						// reserveCheaperTraders it even keeps a price-1 slot) and it is re-bought.
						boolean unproven = lockExecutor.uncertain() || lockExecutor.drifted();
						if (unproven) {
							voucherUnprovenPurchase(s);
							refreshNeeds(client, s);
							if (s.matcher.isEmpty()) {
								stopAllDone();
								return;
							}
						}
						awaitNextVillager(client, s);
					}
					case RUNNING -> {}
				}
			} else {
				awaitNextVillager(client, s);
			}
			return;
		}
		if (!(player.containerMenu instanceof MerchantMenu menu)) {
			if (lockExecutor != null) {
				if (lockExecutor.menu() != player.containerMenu && !lockExecutor.closing()
						&& !lockExecutor.purchaseSent()) {
					// the menu vanished before the purchase click was sent: this is a
					// rejection, not an uncertain purchase (never tick stage 1 on a dead menu)
					lockExecutor = null;
					lockInteracted = false;
					lockRejected(client, s);
					return;
				}
				// the executor closes the menu in its second-to-last stage and reports
				// DONE one tick later; keep ticking it here or the lock never completes
				switch (lockExecutor.tick()) {
					case DONE -> finishLock(s);
					case FAILED -> handleLockFailure(client, s);
					case RUNNING -> {}
				}
				return;
			}
			if (lockPurchaseInitiated) {
				finishLock(s);
				return;
			}
			// a leftover non-merchant menu (e.g. anvil from naming) blocks the
			// villager interaction; clear it only when its cursor stack is returnable
			if (player.containerMenu != player.inventoryMenu) {
				Interactions.closeMenuSafely(player);
				return;
			}
			if (!lockInteracted) {
				// same pacing as CHECK_TRADE: slow mode spaces interacts by the
				// configured delay, normal mode retries every 5 ticks
				boolean tryInteract = true;
				TradeMasterConfig paceConfig = TradeMasterConfig.INSTANCE;
				if (paceConfig.slowMode) {
					if (slowInteractDelay > 0) {
						slowInteractDelay--;
						return;
					}
					slowInteractDelay = paceConfig.interactDelay;
				} else {
					tryInteract = phaseTicks % 5 == 1;
				}
				if (tryInteract && interactVillager(client, s.villager)) {
					lockInteracted = true;
					lockNoMenuTicks = 0;
				}
			} else {
				// the interact landed client-side but no menu opened (position desync
				// under lag): keep retrying forever, 5s apart — the only bounds are
				// the global watchdog and the freshness check once the menu opens
				if (++lockNoMenuTicks > 20 * 5) {
					lockNoMenuTicks = 0;
					lockInteracted = false;
				}
			}
			return;
		}

		if (lockExecutor == null) {
			// Defensive, unreachable today (audited 2026-09-19): the flag is set in the
			// same statement pair that builds the executor (below), and every site
			// that drops the executor also clears the flag.
			if (lockPurchaseInitiated) {
				finishLock(s);
				return;
			}
			MerchantOffers offers = VisibleTradersCompat.menuOffers(menu);
			if (offers.isEmpty()) return; // offers packet not applied yet
			// Trade Peek's unlock levels sync just after the menu opens; choosing the
			// emergency alt before they arrive can pick a still-locked preview. Wait for
			// the sync briefly (bounded by the LOCK phase timeout), like detection does.
			if (s.matchedTrade != null
					&& dev.trademaster.compat.PreviewCompat.tradePeekLoaded()
					&& !dev.trademaster.compat.PreviewCompat.levelsReady(menu.containerId)
					&& phaseTicks < 60) {
				return;
			}
			if (s.matchedTrade != null && !matchedOfferUnchanged(offers, s.matchedTrade)) {
				// the offer recorded at detection is gone or drifted (profession
				// auto-reroll regenerated the menu: same enchantment at a higher
				// price, a different book at the old slot). The villager is NOT
				// locked, so this counts as a free reroll — put the budget back
				// and re-detect the fresh offers on the same villager under the
				// proper budget instead of locking blindly or sending it away
				// (a mid-run target disable is already handled at the top of this
				// method before we ever get here)
				freeReroll(client, s);
				return;
			}
			int slot = resolveLockSlot(offers, s, menu);
			if (slot < 0) {
				// nothing on the list can be paid for at all: name what the matched offer
				// asks for when we can point at it, otherwise stay generic
				Component reason = McText.translatable("trademaster.message.material_short");
				if (s.matchedTrade != null && s.matchedTrade.offerIndex() >= 0
						&& s.matchedTrade.offerIndex() < offers.size()) {
					Component lack = Preconditions.shortfall(player,
							offers.get(s.matchedTrade.offerIndex()));
					if (lack != null) reason = lack;
				}
				stop(reason, ChatFormatting.RED);
				return;
			}
			MerchantOffer offer = offers.get(slot);
			if (dev.trademaster.compat.PreviewCompat.isPreview(offer, slot, menu.containerId, menu.getTraderLevel())) {
				debug("lock: slot previews a still-locked trade, rerolling");
				previewReroll(client, s);
				return;
			}
			s.lockRoomCosts = OfferCosts.chargedCostSlots(offer);
			s.lockRoomResult = offer.getResult().copy();
			if (!Preconditions.checkLockMaterials(player, offer)) {
				// the matched offer became unaffordable (emeralds spent manually):
				// the villager is still unlocked, so treat it like a drift — give the
				// budget back and re-detect. The affordability gate in handleOffers
				// keeps this same book from matching again; either another qualifying
				// book takes over or the villager gets rerolled. (The old fallback of
				// buying some other book could never pass the purchase fingerprint and
				// only reignited the re-detect loop.)
				freeReroll(client, s);
				return;
			}
			if (!Preconditions.hasRoomForLock(player, offer)) {
				// The live offer is fuller/less stackable than the pre-check expected:
				// close and run the disposer (the pre-check now uses lockRoomCosts, so
				// a failed deposit rechecks this exact offer and stops cleanly).
				closeMerchantMenuIfOpen(client);
				if (player.containerMenu instanceof MerchantMenu) {
					// the cursor stack cannot be returned while the inventory is full:
					// never start a disposer with the merchant menu still open
					stop(McText.translatable("trademaster.message.cursor_full"), ChatFormatting.RED);
					return;
				}
				lockSlotPrepared = false;
				lockInteracted = false;
				if (depositor == null) depositor = createBookDisposal();
				if (depositor != null) return;
				stop(McText.translatable("trademaster.message.inventory_full"), ChatFormatting.RED);
				return;
			}
			if (lockRetryDelayTicks > 0) {
				// spacing after a rejected purchase: do not hammer the server
				lockRetryDelayTicks--;
				return;
			}
			// the fingerprint must describe the offer this slot actually holds: for an
			// emergency buy (the matched book is unaffordable) it is built from that
			// offer, otherwise a stale matched-trade fingerprint drifts and livelocks
			boolean buysMatched = s.matchedTrade != null && slot == s.matchedTrade.offerIndex();
			TradeMatcher.MatchedTrade expectation = buysMatched ? s.matchedTrade
					: new TradeMatcher.MatchedTrade(List.of(bookFingerprint(offer, slot)), List.of(),
							s.matchedTrade == null ? 0 : s.matchedTrade.needsVersion());
			lockExecutor = new LockTradeExecutor(menu, slot, expectation);
			lockPurchaseInitiated = true;
		}

		// closing() = WE closed it, and the stage-3 server confirmation is still
		// running: only a menu that vanished before that is the server's doing
		if (lockExecutor != null && lockExecutor.menu() != player.containerMenu && !lockExecutor.closing()) {
			// the server closed or replaced the menu mid-execution. A click already sent
			// must NOT be re-clicked (a librarian offer still has uses, so a retry buys a
			// SECOND book), and the executor's later stages prove the purchase from the
			// INVENTORY, not the menu — so keep ticking it to a verdict instead of
			// discarding it as a rejection.
			if (!lockExecutor.purchaseSent()) {
				lockExecutor = null;
				lockInteracted = false;
				lockRejected(client, s);
				return;
			}
			// purchaseSent(): fall through and let the switch below tick it
		}

		switch (lockExecutor.tick()) {
			case DONE -> finishLock(s);
			case FAILED -> handleLockFailure(client, s);
			case RUNNING -> {}
		}
	}

	/** Routes a failed lock executor by WHY it failed. Only a failure with NOTHING
	 * clicked (or a drift detected before the click) may retry: a click is applied
	 * server-side the moment it is sent, so re-clicking a sent-but-unconfirmed purchase
	 * buys a SECOND book. Unsent-but-drifted -> free reroll; sent -> dispatch the villager
	 * without re-buying. */
	private static void handleLockFailure(Minecraft client, RunSession s) {
		if (lockExecutor == null) return;
		if (lockExecutor.preview()) {
			// the matched slot is only a PREVIEW of a trade unlocked at a later level
			// (e.g. a server-side preview mod): nothing can be bought there, so undo
			// the match and reroll instead of retrying or dispatching the villager
			debug("lock: slot previews a still-locked trade, rerolling");
			previewReroll(client, s);
			return;
		}
		if (lockExecutor.refused()) {
			// the raw pickup click produced no server result at all: nothing was bought,
			// so this is a clean rejection rather than an uncertain purchase
			debug("lock: purchase click refused by the server, counting as rejection");
			lockRejected(client, s);
			return;
		}
		if (!lockExecutor.drifted() && !lockExecutor.uncertain()) {
			// nothing was clicked, or the click was cleanly refused at the cursor check
			lockRejected(client, s);
		} else if (lockExecutor.purchaseSent()) {
			boolean unconfirmed = lockExecutor.uncertain();
			debug("lock: click sent, outcome " + (unconfirmed ? "unconfirmed" : "drifted")
					+ " — dispatching the villager instead of re-buying");
			notice(McText.translatable(unconfirmed
					? "trademaster.message.lock_unconfirmed"
					: "trademaster.message.lock_drift_purchased"));
			// the click is out and the outcome is unknown: the target must not be re-demanded,
			// or the next villager buys a SECOND copy. The needs rebuild re-enqueues every
			// still-enabled target, so voucher the attempted ones as obtained for this run first
			// (no auto-disable, no hunt mark: the purchase is not proven).
			voucherUnprovenPurchase(s);
			// the rebuild also finishes a run whose targets were all disabled in the meantime,
			// like the edited-out path does
			refreshNeeds(client, s);
			if (s.matcher.isEmpty()) {
				stopAllDone();
				return;
			}
			awaitNextVillager(client, s);
		} else {
			// a drift detected BEFORE the click: nothing was bought, still rerollable
			freeReroll(client, s);
		}
	}

	/**
	 * The matched target was disabled, removed or edited out of budget mid-run
	 * and the purchase is not (or no longer) viable: give the budget back and
	 * reroll. Needs are rebuilt from the live config — the matcher snapshot was
	 * taken at start(), and without the rebuild the stale enchantment would
	 * keep matching and the run would loop revert-reroll forever.
	 */
	private static void revertDisabledMatch(Minecraft client, RunSession s) {
		debug("lock: matched target was disabled or edited mid-run, reverting match and rerolling");
		lockExecutor = null;
		lockPurchaseInitiated = false;
		lockInteracted = false;
		// a deposit may be mid-flight to free a slot for a lock that is now
		// cancelled: drop it here, otherwise the half-spent depositor leaks
		// into the next LOCK/naming run — but let it close its open chest and
		// restore the hotbar selection first
		if (depositor != null) {
			depositor.abortCleanly();
			depositor = null;
		}
		s.matcher.undoMatch(s.matchedTrade);
		s.matchedTrade = null;
		closeMerchantMenuIfOpen(client);
		refreshNeeds(client, s);
		if (s.matcher.isEmpty()) {
			stopAllDone();
			return;
		}
		enter(Phase.REROLL);
	}

	/**
	 * The lock purchase did not complete (server rejected it or the menu went
	 * stale mid-execution): the villager stays unlocked and the trade intact.
	 * Retry after a delay; once the configured retry cap (lockMaxRetries,
	 * -1 = unlimited) is exceeded, undo the match-time state changes and keep
	 * rerolling the same villager — it was never locked, so its trades can
	 * still be rerolled.
	 */
	private static void lockRejected(Minecraft client, RunSession s) {
		debug("lock: purchase rejected by the server, retrying");
		lockExecutor = null;
		lockPurchaseInitiated = false;
		// the server often closes the menu on rejection; stale interact state would
		// send the menu-less branch into its 100-tick wait counter before retrying
		lockInteracted = false;
		lockSlotPrepared = false;
		lockNoMenuTicks = 0;
		lockAttempts++;
		int maxRetries = TradeMasterConfig.INSTANCE.lockMaxRetries;
		if (maxRetries >= 0 && lockAttempts > maxRetries) {
			notice(McText.translatable("trademaster.message.lock_retry_exhausted", lockAttempts));
			if (s.matchedTrade != null) {
				// same guard as awaitNextVillager: undoMatch's computeIfAbsent would
				// resurrect a locked target that dropLocked removed after hunt was
				// turned off mid-run; hunt-marked targets stay live and keep the undo
				if (!matchLockedDone(s)) {
					s.matcher.undoMatch(s.matchedTrade);
				}
				s.matchedTrade = null;
			}
			closeMerchantMenuIfOpen(client);
			sendAwayPresser = null;
			if (client.player != null && !Preconditions.hasFreeSlot(client.player)) {
				// stash enchanted books to free a slot before rerolling on
				depositor = createBookDisposal();
				if (depositor == null) {
					stop(McText.translatable("trademaster.message.inventory_full"), ChatFormatting.RED);
					return;
				}
				lockExhaustionDepositPending = true;
				return;
			}
			resumeAfterLockExhaustion(client, s);
			return;
		}
		lockRetryDelayTicks = 40;
		phaseTicks = 0;
	}

	/**
	 * Completes the post-exhaustion flow when the inventory was full: the
	 * depositor stashes enchanted books one per tick, then the freed slot is
	 * rechecked and rerolling resumes. Runs at the top of tickLock so the
	 * pending state can never fall through into villager interaction.
	 */
	private static void finishLockExhaustion(Minecraft client, LocalPlayer player, RunSession s) {
		Component failedFullReason = null;
		// Defensive, unreachable today (audited 2026-09-19): the flag is only set
		// together with the depositor in lockRejected.
		if (depositor != null) {
			RerollStrategy.StepResult result = depositor.tick();
			if (result.step() == RerollStrategy.Step.FAILED) {
				stop(result.reason(), ChatFormatting.RED);
				return;
			}
			if (result.step() == RerollStrategy.Step.RUNNING) return;
			// DONE or FAILED_FULL: the recheck below decides whether to resume.
			// Keep the real reason (chests full / no drop slot) for the stop below.
			if (result.step() == RerollStrategy.Step.FAILED_FULL) {
				failedFullReason = result.reason();
			}
			depositor.abortCleanly();
			depositor = null;
		}
		lockExhaustionDepositPending = false;
		if (!Preconditions.hasFreeSlot(player)) {
			stop(failedFullReason != null ? failedFullReason
					: McText.translatable("trademaster.message.inventory_full"), ChatFormatting.RED);
			return;
		}
		resumeAfterLockExhaustion(client, s);
	}

	private static void resumeAfterLockExhaustion(Minecraft client, RunSession s) {
		Component materials = Preconditions.check(s);
		if (materials != null) {
			stop(materials.copy().withStyle(ChatFormatting.RED), null);
			return;
		}
		lockAttempts = 0;
		enter(Phase.REROLL);
	}

	/** axe_required / axe_breaking / tool_* never self-resolve: retrying them is a silent
	 * hang. tool_cannot_harvest is included: no retry can conjure the missing tool. */
	private static boolean isPermanentAxeFailure(@Nullable Component reason) {
		if (reason == null) return false;
		String key = McText.translationKey(reason);
		if (key == null) return false;
		return key.equals("trademaster.message.axe_required") || key.equals("trademaster.message.axe_breaking")
				|| key.equals("trademaster.message.tool_required") || key.equals("trademaster.message.tool_breaking")
				|| key.equals("trademaster.message.tool_cannot_harvest");
	}

	/** Targets from a purchase click whose outcome is unknown are carried into the NEXT
	 * run: the item may have been delivered, and re-demanding it would buy a second copy.
	 * The next run skips them once, then they are free to be hunted again. Captured at
	 * VOUCH time, not only at stop: a deferred stop kicks the pending lock through
	 * handleLockFailure, which nulls the executor and the match before stop() runs. */

	private static @Nullable String currentWorldKey() {
		return dev.trademaster.config.WorldScope.worldKey(Minecraft.getInstance());
	}

	private static void carryUnprovenTargets(RunSession s) {
		if (s == null || s.unprovenCarryOverCaptured) return;
		s.unprovenCarryOverCaptured = true;
		TradeMatcher.MatchedTrade expected = lockExecutor == null ? null : lockExecutor.expected();
		boolean emergency = expected != null && expected != s.matchedTrade;
		TradeMasterConfig config = TradeMasterConfig.INSTANCE;
		java.util.LinkedHashSet<ResourceLocation> ids = new java.util.LinkedHashSet<>();
		if (emergency) {
			// locking the villager covers the matched targets even through a different
			// emergency book (same rule as finishLock's lockedIds vouching); carry both
			// so an uncertain click cannot make the next run buy them again
			if (s.matchedTrade != null) ids.addAll(s.matchedTrade.matchedIds());
			ids.addAll(fulfilledTargetIds(expected));
		} else if (s.matchedTrade != null) {
			ids.addAll(s.matchedTrade.matchedIds());
		}
		if (!ids.isEmpty()) {
			// keyed by the capture context: a later unproven click in another world or
			// dimension must never retarget or merge into this entry
			TradeMasterConfig.PendingUnproven entry =
					config.pendingUnprovenEntry(currentWorldKey(), sessionDimension);
			if (entry.targets.addAll(ids)) config.save();
		}
		debug("unproven purchase: carrying its targets into the next run");
	}

	private static void captureUnprovenForNextRun() {
		RunSession s = session;
		if (s == null) return;
		if (lockExecutor == null || !lockExecutor.purchaseSent()) return;
		carryUnprovenTargets(s);
	}

	/** Vouchers an UNPROVEN purchase (a click was sent, the outcome is unknown) for the rest of
	 * this run: the attempted targets must not be re-demanded, or the next villager buys a
	 * SECOND copy. No auto-disable and no hunt mark (the purchase is not proven), but the
	 * expected result IS remembered so an actually-delivered item can still be disposed of. */
	private static void voucherUnprovenPurchase(RunSession s) {
		if (s.matchedTrade == null || s.unprovenPurchaseVouchered) return;
		carryUnprovenTargets(s);
		s.unprovenPurchaseVouchered = true;
		s.lockedIds.addAll(s.matchedTrade.matchedIds());
		// the executor may have attempted an EMERGENCY book instead of the matched
		// one: remember what it actually tried to buy, never an unbought matched result
		TradeMatcher.MatchedTrade expected = lockExecutor == null ? null : lockExecutor.expected();
		rememberProduced(s.lockedResults,
				expected != null ? expected.purchase().result() : s.matchedTrade.purchase().result());
		voucherEmergencyBook(s, expected);
	}

	/** An EMERGENCY buy purchases a DIFFERENT book than the matched one (the matched book
	 * was unaffordable). That book's own target(s) are physically satisfied by the purchase,
	 * but they are not in {@code matchedTrade.matchedIds()} — without vouching them the needs
	 * rebuild re-demands that target and a later villager sells a SECOND copy. Only targets
	 * the bought book actually FULFILS are vouched (its level must meet the configured level),
	 * so a below-level copy cannot mask a genuinely-needed higher-level one. */
	private static void voucherEmergencyBook(RunSession s, TradeMatcher.@Nullable MatchedTrade bought) {
		if (bought == null || bought == s.matchedTrade) return;
		s.lockedIds.addAll(fulfilledTargetIds(bought));
		rememberProduced(s.lockedResults, bought.purchase().result());
	}

	/** Ids of a bought book that its OWN purchase fulfils: an enabled enchantment target
	 * whose configured level the bought part meets. */
	static List<TradeMatcher.MatchPart> fulfilledParts(TradeMatcher.MatchedTrade bought) {
		List<TradeMatcher.MatchPart> parts = new ArrayList<>();
		for (TradeMatcher.MatchedBook book : bought.books()) {
			for (TradeMatcher.MatchPart part : book.parts()) {
				boolean seen = false;
				for (TradeMatcher.MatchPart prev : parts) {
					if (prev.id().equals(part.id())) { seen = true; break; }
				}
				if (seen) continue;
				if (part.level() == 0) {
					GoodSpec good = TradeMasterConfig.INSTANCE.goodFor(part.id());
					if (good != null && good.enabled() && TradeMatcher.goodMatchable(good)
							&& book.result().getCount() >= good.resultCount()
							&& good.matches(book.result())) {
						parts.add(part);
					}
				} else {
					EnchantmentTarget target = TradeMasterConfig.INSTANCE.enchantments.get(part.id());
					if (target != null && target.enabled() && part.level() >= target.level()) {
						parts.add(part);
					}
				}
			}
		}
		return parts;
	}

	static List<ResourceLocation> fulfilledTargetIds(TradeMatcher.MatchedTrade bought) {
		List<ResourceLocation> ids = new ArrayList<>();
		for (TradeMatcher.MatchPart part : fulfilledParts(bought)) {
			if (!ids.contains(part.id())) ids.add(part.id());
		}
		return ids;
	}

	/** Remembers a distinct produced stack (item AND components) so the disposal only ever
	 * takes a stack that IS one of this run's outputs. */
	private static void rememberProduced(
			Map<Item, java.util.List<net.minecraft.world.item.ItemStack>> into,
			@Nullable net.minecraft.world.item.ItemStack produced) {
		if (produced == null || produced.isEmpty()) return;
		java.util.List<net.minecraft.world.item.ItemStack> known =
				into.computeIfAbsent(produced.getItem(), k -> new java.util.ArrayList<>());
		for (net.minecraft.world.item.ItemStack prev : known) {
			if (McItem.sameItemSameComponents(prev, produced)) return;
		}
		known.add(produced.copy());
	}

	private static void finishLock(RunSession s) {
		// capture the actually-bought trade BEFORE the executor is dropped: an emergency buy
		// fingers a different, affordable book and its targets need vouching too (below)
		TradeMatcher.MatchedTrade bought = lockExecutor == null ? null : lockExecutor.expected();
		lockExecutor = null;
		lockInteracted = false;
		// session-level voucher: survives the needs rebuild even when the villager
		// leaves unnamed and auto-disable is off (otherwise the same target would
		// be re-demanded and locked endlessly). Every matched target of the combo
		// is covered by this one villager, so all of them count as locked
		// Defensive, unreachable today (audited 2026-09-19): finishLock only runs in
		// LOCK, which is entered once with a non-null match. Guard kept against NPE.
		if (s.matchedTrade != null) {
			s.lockedIds.addAll(s.matchedTrade.matchedIds());
			// remember every distinct stack this trade yields (item AND components), so the
			// disposal only ever takes a stack that IS one of this run's outputs
			// the stack that entered the inventory is the EXECUTOR's trade (an emergency
			// book may have been bought instead of the matched one)
			rememberProduced(s.lockedResults,
					bought != null ? bought.purchase().result() : s.matchedTrade.purchase().result());
			// hunt-cheaper: mark what was ACTUALLY purchased (an emergency buy is a
			// different offer/trade!), so the acquired book stops being hunted and
			// the never-purchased match does not get a bogus price mark
			TradeMatcher.MatchedTrade actual = bought != null ? bought : s.matchedTrade;
			s.namingTrade = combinedNamingTrade(s.matchedTrade, actual);
			TradeMatcher.MatchedBook purchased = actual.purchase();
			if (TradeMasterConfig.INSTANCE.huntCheaper && purchased.parts().size() == 1) {
				// The hunt mark only ever moves DOWN: it records the price actually
				// paid, and only when that is strictly cheaper than the current mark.
				int paid = actual.price();
				ResourceLocation markedId = purchased.parts().get(0).id();
				Integer prevMark = huntMarkedPrices.get(markedId);
				if (prevMark == null || paid < prevMark) {
					huntMarkedPrices.put(markedId, paid);
				}
			} else if (TradeMasterConfig.INSTANCE.huntCheaper && purchased.parts().size() >= 2) {
				// the purchased book carries several matched enchantments: its price
				// cannot be attributed, so record the combo itself as a temporary
				// need (qualifying set + price). An identical set only matches
				// strictly cheaper afterwards (combo ratchet); a book with a
				// different-but-qualifying set records its own entry when purchased
				Set<TradeMatcher.MatchPart> key = TradeMatcher.comboKey(purchased.parts());
				Integer prev = comboHuntPrices.get(key);
				if (prev == null || purchased.price() < prev) {
					comboHuntPrices.put(key, purchased.price());
					debug("hunt: combo need recorded " + key + " at " + purchased.price());
					chat(McText.translatable("trademaster.message.combo_need_recorded",
									describeBook(purchased), purchased.price())
							.withStyle(ChatFormatting.YELLOW));
				}
			}
			// every OTHER qualifying book of this villager counts as obtained too
			// (one purchase locks it), so each additional single-target book must
			// contribute its own offered price — otherwise a second qualifying book's
			// cheaper-hunt was silently dropped. Combos are skipped: their price
			// cannot seed a per-target ratchet (they go through comboHuntPrices).
			if (TradeMasterConfig.INSTANCE.huntCheaper) {
				int purchasedIndex = actual.offerIndex();
				for (TradeMatcher.MatchedBook book : s.matchedTrade.books()) {
					if (book.parts().size() != 1 || book.offerIndex() == purchasedIndex) continue;
					ResourceLocation id = book.parts().get(0).id();
					Integer prevMark = huntMarkedPrices.get(id);
					if (prevMark == null || book.price() < prevMark) {
						huntMarkedPrices.put(id, book.price());
					}
				}
			}
			// an emergency buy bought a DIFFERENT (affordable) book: voucher the targets THAT
			// book fulfils too, or the needs rebuild re-demands them and a later villager sells
			// a second copy (see voucherEmergencyBook)
			voucherEmergencyBook(s, bought);
		}
		// an EVENT-mode detection can leave the merchant menu open; naming needs to
		// open an anvil, so clear it out first
		closeMerchantMenuIfOpen(Minecraft.getInstance());
		TradeMasterConfig lockConfig = TradeMasterConfig.INSTANCE;
		if (lockConfig.autoDisableAfterLock && s.matchedTrade != null) {
			boolean changed = false;
			// the matched targets, plus (for an emergency buy) the DIFFERENT book's fulfilled
			// targets: both were vouched into lockedIds, so both must be disabled or the next
			// run re-farms the emergency book's target (see voucherEmergencyBook)
			// KIND-AWARE: a level-0 part is a good and must disable that row even when an
			// enchantment shares its id; an enchantment part disables the target row.
			for (TradeMatcher.MatchPart part : s.matchedTrade.matchedParts()) {
				changed |= disableLockedRow(lockConfig, part.id(), part.level() == 0);
			}
			if (bought != null && bought != s.matchedTrade) {
				for (TradeMatcher.MatchPart part : fulfilledParts(bought)) {
					changed |= disableLockedRow(lockConfig, part.id(), part.level() == 0);
				}
			}
			if (changed) lockConfig.save();
		}
		// the tail obeys the same guard as the body: with no matched trade there is
		// nothing to name, and NamingExecutor would NPE on trade.books()
		// the finish has advanced: give the naming/send-away phase its own window
		deferredStopTicks = 0;
		if (s.matchedTrade != null && lockConfig.namingEnabled) {
			namingExecutor = null;
			enter(Phase.NAME);
		} else {
			sendAwayPresser = null;
			enter(Phase.SEND_AWAY);
		}
	}

	/** Disables the one row a matched part refers to (good vs enchantment). */
	private static boolean disableLockedRow(TradeMasterConfig config, ResourceLocation id, boolean goodPart) {
		if (goodPart) {
			GoodSpec good = config.goodFor(id);
			if (good != null && good.enabled()) {
				config.goods.set(config.goods.indexOf(good), good.withEnabled(false));
				return true;
			}
			return false;
		}
		EnchantmentTarget target = config.enchantments.get(id);
		if (target != null && target.enabled()) {
			config.enchantments.put(id, target.withEnabled(false));
			return true;
		}
		return false;
	}

	/** Naming lists every qualifying book the locked villager is being credited for:
	 * the matched set plus an emergency-bought offer that was not part of it. */
	private static TradeMatcher.MatchedTrade combinedNamingTrade(
			TradeMatcher.MatchedTrade matched, TradeMatcher.MatchedTrade actual) {
		if (matched == null) return actual;
		if (actual == null || actual == matched) return matched;
		java.util.List<TradeMatcher.MatchedBook> books = new ArrayList<>(matched.books());
		for (TradeMatcher.MatchedBook book : actual.books()) {
			if (book.parts().isEmpty()) continue;
			boolean duplicate = false;
			for (TradeMatcher.MatchedBook prev : books) {
				if (prev.offerIndex() == book.offerIndex()
						&& prev.price() == book.price()
						&& prev.parts().equals(book.parts())
						&& dev.trademaster.compat.McItem.sameItemSameComponents(prev.result(), book.result())) {
					duplicate = true;
					break;
				}
			}
			if (!duplicate) books.add(book);
		}
		return new TradeMatcher.MatchedTrade(List.copyOf(books), matched.consumed(), matched.needsVersion());
	}

	private static void tickName(Minecraft client, LocalPlayer player, RunSession s) {
		if (namingExecutor == null) {
			// a fresh tag costs one level: below that, naming is temporarily turned
			// off — the book stays locked, the villager goes away unnamed, and the
			// next villager is named again once XP is back (no manual switch needed)
			if (!McPlayer.hasInfiniteMaterials(player) && player.experienceLevel < 1) {
				if (!xpNamingPaused) {
					xpNamingPaused = true;
					chat(McText.translatable("trademaster.message.xp_short").withStyle(ChatFormatting.YELLOW));
				}
				closeMerchantMenuIfOpen(client);
				sendAwayPresser = null;
				enter(Phase.SEND_AWAY);
				return;
			}
			xpNamingPaused = false;
			// The renamed name tag needs a free slot, but right after buying the book
			// the inventory is often full. Deposit books into the bound chests first to
			// make room, instead of failing at the anvil take step (take-tag).
			if (!Preconditions.hasFreeSlot(player) || depositor != null) {
				TradeMasterConfig config = TradeMasterConfig.INSTANCE;
				if (depositor == null) {
					debug("naming: inventory full, disposing books to free a slot");
					depositor = createBookDisposal();
				}
				if (depositor != null) {
					// as in tickLock: run to a terminal state, never abandon mid-run
					RerollStrategy.StepResult result = depositor.tick();
					if (result.step() == RerollStrategy.Step.RUNNING) return;
					if (result.step() == RerollStrategy.Step.FAILED) {
						// a hard deposit failure (swap rejected after its retries,
						// phase timeout): stop like the other deposit sites do.
						// FAILED_FULL stays lenient — the hasFreeSlot recheck below
						// decides whether naming can still proceed
						stop(result.reason(), ChatFormatting.RED);
						return;
					}
					if (result.step() != RerollStrategy.Step.DONE) {
						debug("naming: deposit ended early: " + result.reason().getString());
					}
					depositor.abortCleanly();
					depositor = null;
					phaseTicks = 0;
				}
				if (!Preconditions.hasFreeSlot(player)) {
					// could not free a slot (no chests / chests full / nothing to deposit):
					// naming would fail, so skip it and keep the already-locked book
					debug("naming: could not free a slot (chests bound="
							+ config.chestPositions.size() + "), skipping naming");
					closeMerchantMenuIfOpen(client);
					notice(McText.translatable("trademaster.message.naming_skipped",
							McText.translatable("trademaster.naming_skip.inventory_full")));
					sendAwayPresser = null;
					enter(Phase.SEND_AWAY);
					return;
				}
				debug("naming: slot freed, proceeding");
			}
			namingExecutor = new NamingExecutor(s,
					s.namingTrade != null ? s.namingTrade : s.matchedTrade);
			phaseTicks = 0; // the naming timeout starts when the executor actually begins
			return;
		}
		switch (namingExecutor.tick()) {
			case DONE -> {
				recordNameHistory(namingExecutor.nameRecords());
				namingExecutor = null;
				SmoothRotation.reset();
				closeMerchantMenuIfOpen(Minecraft.getInstance());
				sendAwayPresser = null;
				enter(Phase.SEND_AWAY);
			}
			case FAILED -> {
				String reason = namingExecutor.failReason();
				// the APPLY interact was already sent: the villager may carry the name
				// despite the failure (verify-timeout and the like). Record it, or the
				// next session finds no ledger entry and buys the same enchantment again
				if (namingExecutor.hasSentTag()) recordNameHistory(namingExecutor.nameRecords());
				// same cleanup as the timeout backstop: fire the pending EQUIP
				// swap-back and close the anvil, or a failed rename strands the
				// displaced hand item AND leaves the anvil open, wedging every
				// later phase (bringToolToHand never leaves WORKING)
				namingExecutor.abortCleanly();
				namingExecutor = null;
				SmoothRotation.reset();
				// the abort refused to close an anvil whose carried stack the inventory
				// cannot take: continuing would leave that screen open through SEND_AWAY
				// and the next menu open would drop the stack. Stop with the real cause.
				if (player.containerMenu != player.inventoryMenu
						&& !player.containerMenu.getCarried().isEmpty()
						&& !Interactions.hasRoomForCarried(player)) {
					stop(McText.translatable("trademaster.message.cursor_full"), ChatFormatting.RED);
					return;
				}
				closeMerchantMenuIfOpen(Minecraft.getInstance());
				debug("naming failed: " + reason);
				notice(McText.translatable("trademaster.message.naming_skipped",
						McText.translatable("trademaster.naming_skip.failed",
								NamingExecutor.describeFailure(reason))));
				sendAwayPresser = null;
				enter(Phase.SEND_AWAY);
			}
			case RUNNING -> {}
		}
		// Checked AFTER the tick: a failure landing exactly on the timeout tick must
		// get its chance to divert into RESTORE before being discarded. This is a
		// phase-timeout backstop, so it honours phaseTimeoutsEnabled — with the switch
		// OFF the user wants no timeouts at all, wedging included
		if (TradeMasterConfig.INSTANCE.phaseTimeoutsEnabled
				&& namingExecutor != null && phaseTicks > 20 * 30 && !namingExecutor.isRestoring()) {
			// the interact may already have been sent (the executor wedged in APPLY or
			// VERIFY): record the names before the discard, same reason as FAILED
			if (namingExecutor.hasSentTag()) recordNameHistory(namingExecutor.nameRecords());
			// abortCleanly fires the pending EQUIP swap-back if one is outstanding;
			// a bare discard would strand the displaced hand item in the tag slot
			namingExecutor.abortCleanly();
			namingExecutor = null;
			// same rule as the FAILED branch: with an unreturnable cursor the anvil
			// stays open; do not continue into SEND_AWAY and a later menu-open drop
			if (player.containerMenu != player.inventoryMenu
					&& !player.containerMenu.getCarried().isEmpty()
					&& !Interactions.hasRoomForCarried(player)) {
				stop(McText.translatable("trademaster.message.cursor_full"), ChatFormatting.RED);
				return;
			}
			closeMerchantMenuIfOpen(Minecraft.getInstance());
			notice(McText.translatable("trademaster.message.naming_skipped",
					McText.translatable("trademaster.naming_skip.timeout")));
			sendAwayPresser = null;
			enter(Phase.SEND_AWAY);
		}
	}

	private static void tickSendAway(Minecraft client, RunSession s) {
		if (sendAwayPresser == null) sendAwayPresser = new ButtonPresser(s.sendAwayButtonPos);
		RerollStrategy.StepResult result = sendAwayPresser.tick();
		if (result.step() == RerollStrategy.Step.DONE) {
			sendAwayPresser = null;
			s.villager = null;
			s.matchedTrade = null;
			lockExecutor = null;
			lockPurchaseInitiated = false;
			namingExecutor = null;
			guardian = null;
			if (restSummonPending) {
				if (s.matcher.isEmpty()) {
					stopAllDone();
					return;
				}
				// villager-gone cleanup: release the old claim before resting, or the
				// next villager cannot take the lectern. The post-dispatch path then
				// waits for the rig to clear and resumes the staging wait.
				if (RigTarget.isWorkBlockAt(client.level, s.lecternPos)) {
					debug("send-away: rig cleared with no lock, breaking the lectern to release its claim");
					guardian = LecternGuardian.breakOnly();
					postDispatchRefresh = true;
					postDispatchBreakRetriesSpent = 0;
					enter(Phase.ENSURE_LECTERN);
				} else {
					debug("send-away: rig cleared with no lock, resting for next villager");
					awaitingRigClear = true;
					enter(Phase.AWAIT_VILLAGER);
				}
				return;
			}
			// a locked villager was just dispatched: refresh the needs list the
			// LPCTools way (named villagers count as already obtained), then rest
			// until the rig is clear instead of immediately re-scanning — the
			// departing villager is still a client entity while it falls and would
			// otherwise be re-targeted, looping the run forever
			refreshNeeds(client, s);
			if (s.matcher.isEmpty()) {
				stopAllDone();
				return;
			}
			s.tries = 0;
			// the sent-away villager keeps the lectern claimed until it is broken, so
			// break it right now to release the claim. Do NOT re-place it yet: leaving
			// the spot empty until the next villager actually arrives prevents the
			// still-falling/passing villager from grabbing it and failing to re-roll.
			// The arrival path (ENSURE_LECTERN) re-places it when a villager shows up.
			debug("send-away: locked villager dispatched, breaking lectern (no re-place yet)");
			guardian = LecternGuardian.breakOnly();
			postDispatchRefresh = true;
			postDispatchBreakRetriesSpent = 0;
			enter(Phase.ENSURE_LECTERN);
		} else if (result.step() == RerollStrategy.Step.FAILED) {
			stop(result.reason(), ChatFormatting.RED);
		}
	}

	// ---- detection callbacks ---------------------------------------------------

	private static void handleOffers(OfferSnapshot snapshot) {
		detectionPending = false;
		RunSession s = session;
		if (s == null || phase != Phase.CHECK_TRADE) return;

		if (TradeMasterConfig.INSTANCE.debugLog) {
			for (int i = 0; i < snapshot.offers().size(); i++) {
				MerchantOffer offer = snapshot.offers().get(i);
				StringBuilder enchants = new StringBuilder();
				for (var entry : dev.trademaster.compat.McEnchantments.of(offer.getResult()).entrySet()) {
					var id = entry.getKey().unwrapKey().map(dev.trademaster.compat.McRegistry::keyId).orElse(null);
					if (id != null) enchants.append(' ').append(id).append(':').append(entry.getValue());
				}
				debug("offer " + i + ": " + offer.getResult().getHoverName().getString()
						+ " x" + offer.getResult().getCount() + " maxUses=" + offer.getMaxUses()
						+ enchants + " preview=" + snapshot.isPreview(i));
			}
		}
		TradeMatcher.MatchedTrade hit = s.matcher.tryMatch(snapshot.offers(), snapshot::isPreview);
		s.lockRoomCosts = null;
		s.lockRoomResult = null;

		// the match budget is the config's, not the player's: a combo's price can
		// exceed the carried emeralds even though every single target fits its own
		// max price. An unaffordable match must not enter LOCK — the purchase would
		// fail the material check and livelock against the reroll loop — so treat
		// it as a miss and reroll; the miss branch's own material precheck stops
		// the run once the emeralds fall below the floor
		if (hit != null) {
			LocalPlayer player = Minecraft.getInstance().player;
			MerchantOffer matchedOffer = snapshot.offers().get(hit.offerIndex());
			boolean payable = player != null
					&& Preconditions.checkLockMaterials(player, matchedOffer);
			if (!payable) {
				// The matched book cannot be paid for. Locking the villager is what the
				// run is after and a single purchase does it, so buy the cheapest OTHER
				// book that IS affordable; when nothing on the list is affordable the
				// run stops instead of rerolling into the same unaffordable match.
				int alt = player == null ? -1 : cheapestAffordableBookSlot(snapshot.offers(), player, snapshot::isPreview);
				if (alt >= 0) {
					MerchantOffer altOffer = snapshot.offers().get(alt);
					s.lockRoomCosts = OfferCosts.chargedCostSlots(altOffer);
					s.lockRoomResult = altOffer.getResult().copy();
					debug("offers: matched " + hit.price() + ", unaffordable; emergency buy at slot " + alt);
					// lowest-priced affordable book (the run only needs the LOCK); name the
					// ACTUAL price item, which need not be an emerald under custom specs
					java.util.List<net.minecraft.world.item.ItemStack> altCosts = OfferCosts.chargedSlots(altOffer);
					Component priceText = altCosts.isEmpty() || altCosts.get(0).isEmpty()
							? McText.literal(String.valueOf(TradeMatcher.offerPrice(altOffer)))
							: McText.literal(TradeMatcher.offerPrice(altOffer) + "x ")
									.append(altCosts.get(0).getHoverName());
					chat(McText.translatable("trademaster.message.emergency_purchase",
									describeBook(bookFingerprint(altOffer, alt)), priceText)
							.withStyle(ChatFormatting.YELLOW));
					// keep the match: LOCK re-picks the affordable slot and fingerprints the
					// offer it actually buys, while locked ids / auto-disable / hunt marks still
					// follow the matched targets. That is deliberate: the run's goal is a
					// LOCKED villager, and a locked villager keeps selling what the matched
					// target wanted (its offers do not disappear), so locking it via another of
					// its books reaches the same end state — the matched book stays buyable
				} else {
					debug("offers: matched " + hit.price() + " emeralds and nothing is affordable, stopping");
					// a combo's price is the sum of its parts and can exceed an emerald
					// floor that only knows single-target max prices — only seeing the
					// offer reveals it, so name the switch that would have covered it
					if (hit.purchase().parts().size() >= 2
							&& !TradeMasterConfig.INSTANCE.multiEnchantProtection) {
						chat(McText.translatable("trademaster.message.combo_shortage_hint")
								.withStyle(ChatFormatting.YELLOW));
					}
					// tryMatch already dequeued the matched targets' budget slots: return
					// them, then stop. Rerolling would only re-match the same unaffordable
					// book — the miss branch's material precheck cannot catch a combo
					// priced above the emerald floor — so this must not fall through.
					s.matcher.undoMatch(hit);
					closeMerchantMenuIfOpen(Minecraft.getInstance());
					// name the slot that cannot be paid; the emerald wording stays as the
					// fallback when the offer vanished before we could look at it
					Component lack = player != null && hit.offerIndex() < snapshot.offers().size()
							? Preconditions.shortfall(player, snapshot.offers().get(hit.offerIndex()))
							: null;
					stop(lack != null ? lack
							: McText.translatable("trademaster.message.material_short"),
							ChatFormatting.RED);
					return;
				}
			}
		}

		if (hit != null) {
			s.matchedTrade = hit;
			s.unprovenPurchaseVouchered = false;
			s.unprovenCarryOverCaptured = false;
			debug("offers: matched " + hit.id() + " " + hit.level()
					+ " for " + hit.price() + " on roll " + (s.tries + 1));
			chat(McText.translatable("trademaster.message.found",
							describeEnchantment(hit), hit.price(), s.tries + 1)
					.withStyle(ChatFormatting.GREEN));
			lockInteracted = false;
			lockPurchaseInitiated = false;
			lockExecutor = null;
			lockSlotPrepared = false;
			lockNoMenuTicks = 0;
			lockRetryDelayTicks = 0;
			lockAttempts = 0;
			// the delivery's disarm left a merchant-screen suppression window; LOCK
			// re-opens the menu on purpose within a few ticks, so drop it or the
			// first interact's screen gets swallowed and the lock stalls ~5s
			DetectionHub.clearPostDisarmSuppression();
			enter(Phase.LOCK);
		} else {
			// materials can run out mid-run while one villager keeps being rerolled
			// (the pre-summon recheck only runs between villagers); re-check before
			// every new roll so the run stops instead of burning axe durability
			Component materials = Preconditions.check(s);
			if (materials != null) {
				closeMerchantMenuIfOpen(Minecraft.getInstance());
				stop(materials.copy().withStyle(ChatFormatting.RED), null);
				return;
			}
			s.tries++;
			debug("offers: " + snapshot.offers().size() + " offers, no match (roll " + s.tries + ") -> reroll");
			closeMerchantMenuIfOpen(Minecraft.getInstance());
			// same reason as the hit path: the delivery's disarm left a suppression
			// window, and if the detection mode is switched before the next check,
			// that check's own merchant screen would be swallowed by the leftover
			DetectionHub.clearPostDisarmSuppression();
			enter(Phase.REROLL);
		}
	}

	private static void handleDetectionFail(String reason) {
		detectionPending = false;
		RunSession s = session;
		if (s == null) return;
		debug("detection failed: " + reason);
		// the hub disarmed on its way in; drop the suppression window it left behind
		// like every other disarm site, or the next 2s of merchant screens are swallowed
		DetectionHub.clearPostDisarmSuppression();
		// retry the interaction; the CHECK_TRADE phase timeout is the guard
		closeMerchantMenuIfOpen(Minecraft.getInstance());
	}

	// ---- helpers ----------------------------------------------------------------

	private static boolean interactVillager(Minecraft client, Villager villager) {
		if (client.gameMode == null || client.player == null) return false;
		// opening the merchant menu auto-closes the previous one: never do that with
		// a carried stack the inventory cannot take, or the server drops it
		if (!Interactions.resolveDirtyCursorBeforeMenuOpen(client.player)) return false;
		return Interactions.interactEntity(client, client.player, villager) == InteractionResult.SUCCESS;
	}

	/** Rebuilds the matcher's needs list, counting named villagers as obtained. */
	private static void refreshNeeds(Minecraft client, RunSession s) {
		if (client.level == null) return;
		// a good added mid-run has no start-of-run baseline. Capture it HERE, before
		// the matcher can lock one: disposal otherwise falls back to a baseline of 0
		// and treats the player's own copies as this run's output.
		if (client.player != null) {
			for (GoodSpec good : TradeMasterConfig.INSTANCE.goods) {
				net.minecraft.world.item.Item item = good.resultItem();
				if (item != null && !s.goodBaseline.containsKey(item)) {
					s.goodBaseline.put(item, Preconditions.countItem(client.player, item));
				}
			}
		}
		List<Villager> villagers = client.level.getEntitiesOfClass(Villager.class,
				AABB.ofSize(Vec3.atCenterOf(s.lecternPos), 256, 128, 256));
		s.matcher.buildNeeds();
		// hunt-cheaper automatically cancels the named-villager deduction: a
		// named villager must never pause the hunt for a cheaper copy
		if (!TradeMasterConfig.INSTANCE.huntCheaper) {
			s.matcher.deductNamedVillagers(villagers);
		}
		s.matcher.dropLocked(s.lockedIds);
		// hunt-cheaper runs last: it re-adds locked enchantments at marked-1 budget
		s.matcher.setHuntPrices(huntMarkedPrices);
		s.matcher.setComboHuntPrices(comboHuntPrices);
		if (TradeMasterConfig.INSTANCE.huntCheaper) {
			s.matcher.applyHuntOverrides();
		}
		huntAppliedToNeeds = TradeMasterConfig.INSTANCE.huntCheaper;
		needsFingerprint = targetsFingerprint();
	}

	/** Stable hash of the live target config: any enabled/disabled toggle or
	 * level/maxPrice edit changes it, so the tick-top detector rebuilds once.
	 * Allocation-free on purpose (iterates the map directly, no target list):
	 * this runs every tick. */
	private static long targetsFingerprint() {
		long h = 1125899906842597L;
		// the air list decides whether a spec result / cost item counts, so it changes
		// which demands are live: editing it mid-run must rebuild the needs too
		for (String item : TradeMasterConfig.INSTANCE.airItems) {
			h = h * 31 + (item == null ? 0 : item.hashCode());
		}
		// price-basis edits change minimumEditablePrice/targetMatchable pruning
		h = h * 31 + (TradeMasterConfig.INSTANCE.discountedPriceAsSalePrice ? 1 : 0);
		for (EnchantmentTarget target : TradeMasterConfig.INSTANCE.enchantments.values()) {
			h = h * 31 + (target.enabled() ? 1 : 0);
			if (!target.enabled()) continue;
			h = h * 31 + target.id().hashCode();
			h = h * 31 + target.level();
			h = h * 31 + target.maxPrice();
			// the cost shape and the (air) result decide whether the row can be
			// offered at all, so editing them must rebuild the needs too
			TradeOfferSpec spec = TradeMasterConfig.INSTANCE.specFor(target.id());
			h = h * 31 + (spec.result() == null ? 0 : spec.result().hashCode());
			for (TradeOfferSpec.TradeCost cost : spec.costs()) {
				h = h * 31 + (cost == null || cost.item() == null ? 0 : cost.item().hashCode());
				h = h * 31 + (cost == null ? 0 : cost.count());
			}
		}
		// custom goods shape the needs too (enabling one, or editing its price/amount,
		// must rebuild the table just like an enchantment edit)
		for (GoodSpec good : TradeMasterConfig.INSTANCE.goods) {
			h = h * 31 + (good.enabled() ? 1 : 0);
			if (!good.enabled()) continue;
			h = h * 31 + (good.filterInvalid() ? 1 : 0);
			h = h * 31 + good.id().hashCode();
			h = h * 31 + good.result().hashCode();
			h = h * 31 + good.maxPrice();
			h = h * 31 + good.resultCount();
			h = h * 31 + good.filterName().hashCode();
			h = h * 31 + good.filterNbt().hashCode();
			h = h * 31 + good.filterNbtExclude().hashCode();
			// list markers: include [A] and exclude [A] must not hash alike
			h = h * 31 + 1;
			for (GoodSpec.GoodEnchant enchantment : good.filterEnchantments()) {
				h = h * 31 + (enchantment.id() == null ? 0 : enchantment.id().hashCode());
				h = h * 31 + enchantment.minLevel();
				h = h * 31 + enchantment.maxLevel();
			}
			h = h * 31 + 2;
			for (GoodSpec.GoodEnchant enchantment : good.excludedEnchantments()) {
				h = h * 31 + (enchantment.id() == null ? 0 : enchantment.id().hashCode());
				h = h * 31 + enchantment.minLevel();
				h = h * 31 + enchantment.maxLevel();
			}
			for (TradeOfferSpec.TradeCost cost : good.costs()) {
				h = h * 31 + (cost == null || cost.item() == null ? 0 : cost.item().hashCode());
				h = h * 31 + (cost == null ? 0 : cost.count());
			}
		}
		// aliases are the deduction-index keys: renaming one mid-run must rebuild
		// the needs/index instead of leaving the old name live
		for (Map.Entry<ResourceLocation, String> entry
				: TradeMasterConfig.INSTANCE.customEnchantNames.entrySet()) {
			h = h * 31 + (entry.getKey() == null ? 0 : entry.getKey().hashCode());
			h = h * 31 + (entry.getValue() == null ? 0 : entry.getValue().hashCode());
		}
		return h;
	}

	/** Stops with the run's success message, unless an automatic stop was latched
	 * while the run was finishing: report the real cause instead of a green "all done". */
	private static void stopAllDone() {
		if (deferredMoveStop) {
			stop(McText.translatable("trademaster.message.player_moved"), ChatFormatting.RED);
		} else if (deferredTimeoutStop) {
			stop(McText.translatable("trademaster.message.timeout"), ChatFormatting.RED);
		} else if (deferredManualStop) {
			stop(McText.translatable("trademaster.message.stopped"), ChatFormatting.YELLOW);
		} else {
			stop(McText.translatable("trademaster.message.all_done"), ChatFormatting.GREEN);
		}
	}

	/** Auto-eat is allowed only between pipeline actions: never mid-lock/name/send,
	 * mid-executor, mid-strategy, or during a safe teleport. */
	private static boolean autoEatAllowed() {
		if (phase == Phase.IDLE || finalizingRun()) return false;
		if (dev.trademaster.anticheat.SafeTeleport.isActive()) return false;
		if (detectionPending || lockInteracted) return false;
		if (strategy != null || guardian != null) return false;
		return lockExecutor == null && namingExecutor == null && depositor == null
				&& dispenserCheck == null && summonPresser == null && sendAwayPresser == null;
	}

	/** A rebuild drained the needs while the run is already committed: a LOCK
	 * purchase was sent (the server may have locked the villager) or the locked
	 * villager is being named/sent away. Stopping now would strand it unnamed
	 * and undispatched; these paths all end in their own refreshNeeds, which
	 * stops the run once the finish is actually complete. */
	private static boolean finalizingRun() {
		return phase == Phase.NAME || phase == Phase.SEND_AWAY
				|| (phase == Phase.LOCK && lockExecutor != null && lockExecutor.purchaseSent())
				// the post-dispatch break releases the sent-away villager's claim; an
				// automatic/manual stop must not abort it halfway and leave the claim
				|| (phase == Phase.ENSURE_LECTERN && postDispatchRefresh);
	}

	/** Warns (yellow, non-blocking) when the configured rig target cannot work: the work
	 * block is not a job site any villager profession can use, or the profession id is
	 * unknown. Both would otherwise stall the pipeline silently (no villager ever takes
	 * the job at the block). */
	private static void warnRigTarget() {
		for (Component warning : rigTargetWarnings()) {
			chat(warning.copy().withStyle(ChatFormatting.YELLOW));
		}
	}

	/** The rig-target warnings for the current config, in order (empty when the rig target
	 * is fine). Pure so the decisions and their message keys can be tested without a client;
	 * {@link #warnRigTarget} only styles and sends them. */
	static List<Component> rigTargetWarnings() {
		TradeMasterConfig config = TradeMasterConfig.INSTANCE;
		List<Component> warnings = new ArrayList<>(4);
		// an UNKNOWN block id silently falls back to the lectern, so report the config
		// itself (the job-site check below would pass on the fallback and stay quiet)
		ResourceLocation blockId = config.workBlockIdentifier();
		net.minecraft.world.level.block.Block resolved = blockId == null ? null
				: McRegistry.value(McBuiltIn.blocks(), blockId);
		boolean blockUsable = blockId != null && resolved != null
				&& resolved != net.minecraft.world.level.block.Blocks.AIR;
		if (!blockUsable) {
			warnings.add(McText.translatable("trademaster.message.workblock_unknown", config.workBlockId));
		} else if (!RigTarget.isJobSiteBlock(resolved)) {
			warnings.add(McText.translatable("trademaster.message.workblock_invalid", resolved.getName()));
		} else if (RigTarget.professionKnown()
				&& !RigTarget.professionKey().equals(McVillager.none())
				&& !RigTarget.isJobSiteBlockFor(resolved, RigTarget.professionKey())) {
			// a valid job site, but not for THIS profession: the villager can never take the
			// job, so waiting for a profession would never end (a composter is never a
			// librarian's job site). Skipped for the unemployed target, which needs no job.
			warnings.add(McText.translatable("trademaster.message.workblock_not_for_profession",
					resolved.getName()));
		}
		if (config.professionIdentifier() == null) {
			// blank or unparsable. A BLANK id is the documented default (the runtime uses the
			// librarian), so only a real typo is worth a warning.
			if (config.professionId != null && !config.professionId.isBlank()) {
				warnings.add(McText.translatable("trademaster.message.profession_invalid",
						config.professionId));
			}
		} else if (!RigTarget.professionKnown()) {
			warnings.add(McText.translatable("trademaster.message.profession_invalid", config.professionId));
		} else if (RigTarget.professionConfiguredNonTradeable()) {
			// the target degrades to the librarian: say which id was ignored
			warnings.add(McText.translatable("trademaster.message.profession_not_tradeable",
					config.professionId));
		} else if (RigTarget.professionKey().equals(McVillager.none())) {
			// unemployed sells no trade: as a target the run can never lock, so say so even
			// though the pairing check above deliberately skips it
			warnings.add(McText.translatable("trademaster.message.profession_unemployed",
					config.professionId));
		}
		// a non-librarian profession may sell GOODS instead of books: an enchantment
		// target only matches an enchanted-book result, so an enabled one would never
		// match and the run would spin. Point at the goods table instead. Only for a KNOWN,
		// tradeable profession — an unknown one already has its own warning.
		// the EFFECTIVE key: a non-tradeable target degrades to the librarian, and warning
		// about the (ignored) raw id would be wrong
		ResourceLocation profession = config.professionIdentifier();
		if (RigTarget.professionKnown() && profession != null
				&& !RigTarget.professionKey().equals(McVillager.librarian())
				// unemployed sells nothing at all, so the goods-table hint cannot apply to it
				// (only the profession_unemployed warning above is right for it)
				&& !RigTarget.professionKey().equals(McVillager.none())
				&& !config.enabledTargets().isEmpty()) {
			warnings.add(McText.translatable("trademaster.message.profession_not_book"));
		}
		return warnings;
	}

	/** Enabled demands that buildNeeds leaves out because they can never match, so the
	 * user sees why nothing is rolled for them: enchantment targets whose vanilla
	 * minimum price exceeds the configured max, targets no longer in the registry /
	 * not tradeable, and goods that cannot be offered (result item gone or air, price
	 * cap 0, or no payable price slot). */
	private static void warnAliasCollisions(RunSession s) {
		java.util.List<String> collisions = s.matcher.unresolvedNameCollisions();
		if (collisions.isEmpty()) return;
		chat(McText.translatable("trademaster.message.alias_collisions",
						String.join("; ", collisions))
				.withStyle(ChatFormatting.YELLOW));
	}

	private static void warnUnmatchableDemands(Minecraft mc) {
		List<String> dead = new ArrayList<>();
		List<String> unavailable = new ArrayList<>();
		List<String> uncosted = new ArrayList<>();
		List<String> blankPrice = new ArrayList<>();
		List<String> goods = new ArrayList<>();
		List<String> unknownGoodEnchants = new ArrayList<>();
		List<String> shadowed = new ArrayList<>();
		for (EnchantmentTarget target : TradeMasterConfig.INSTANCE.enabledTargets()) {
			if (!TradeMatcher.registryTradeable(target.id())) {
				unavailable.add(target.id().toString());
				continue;
			}
			// a spec with no payable slot declares "pays nothing": no offer can satisfy it
			// ALONE (it may still ride a combo), so warn instead of spinning silently
			if (!TradeMatcher.targetHasPayableCost(target)) {
				uncosted.add(target.id().toString());
				continue;
			}
			// a BLANK price slot (slot 0) declares no item, so only a trade that charges
			// nothing there can match: a normal librarian trade always charges emeralds, so
			// the demand silently never matches (it may still ride a combo). The GUI lets the
			// row be left empty (= "not required"), so this is reachable without hand-editing.
			if (blankPriceSlot(TradeMasterConfig.INSTANCE.specFor(target.id()))) {
				blankPrice.add(target.id().toString());
				continue;
			}
			if (TradeMatcher.targetPriceUnreachable(target)) {
				Enchantment enchantment = McRegistry.value(McRegistry.enchantments(mc.level), target.id());
				dead.add(enchantment != null
						? McEnchantments.fullname(Holder.direct(enchantment), target.level()).getString()
						: target.id().toString());
			}
		}
		for (GoodSpec good : TradeMasterConfig.INSTANCE.enabledGoods()) {
			// a same-id enchantment target owns the id (target-first): name that cause
			// instead of the generic "unmatchable good" reasons
			if (TradeMasterConfig.INSTANCE.enchantments.containsKey(good.id())) {
				shadowed.add(good.id().toString());
				continue;
			}
			if (!TradeMatcher.goodMatchable(good)) {
				var unknown = TradeMatcher.unknownGoodEnchantIds(good);
				if (unknown.isEmpty()) {
					goods.add(good.id().toString());
				} else {
					unknownGoodEnchants.add(good.id() + " -> " + unknown);
				}
				continue;
			}
			if (blankPriceSlot(good.spec())) blankPrice.add(good.id().toString());
		}
		if (!dead.isEmpty()) {
			chat(McText.translatable("trademaster.message.unmatchable_targets", String.join(", ", dead))
					.withStyle(ChatFormatting.YELLOW));
		}
		if (!unavailable.isEmpty()) {
			chat(McText.translatable("trademaster.message.unavailable_targets", String.join(", ", unavailable))
					.withStyle(ChatFormatting.YELLOW));
		}
		if (!goods.isEmpty()) {
			chat(McText.translatable("trademaster.message.unmatchable_goods", String.join(", ", goods))
					.withStyle(ChatFormatting.YELLOW));
		}
		if (!unknownGoodEnchants.isEmpty()) {
			chat(McText.translatable("trademaster.message.unknown_good_enchants",
							String.join(", ", unknownGoodEnchants))
					.withStyle(ChatFormatting.YELLOW));
		}
		if (!shadowed.isEmpty()) {
			chat(McText.translatable("trademaster.message.shadowed_goods", String.join(", ", shadowed))
					.withStyle(ChatFormatting.YELLOW));
		}
		if (!uncosted.isEmpty()) {
			chat(McText.translatable("trademaster.message.uncosted_targets", String.join(", ", uncosted))
					.withStyle(ChatFormatting.YELLOW));
		}
		if (!blankPrice.isEmpty()) {
			chat(McText.translatable("trademaster.message.blank_price_slot", String.join(", ", blankPrice))
					.withStyle(ChatFormatting.YELLOW));
		}
	}

	/** Whether a spec's PRICE slot (slot 0) declares no item, so only a trade charging nothing
	 * there can match it. */
	static boolean blankPriceSlot(TradeOfferSpec spec) {
		TradeOfferSpec.TradeCost first = spec.costAt(0);
		return first == null || first.item() == null || TradeMasterConfig.INSTANCE.isAirItem(first.item());
	}

	/** Closes a leftover merchant menu (EVENT/BOTH detection leaves it open).
	 * Merchant menus only: closing ANY container would also tear down a chest
	 * menu a depositor may be using or an anvil mid-naming. */
	private static void closeMerchantMenuIfOpen(Minecraft client) {
		if (client.player != null && client.player.containerMenu instanceof MerchantMenu) {
			Interactions.closeMenuSafely(client.player);
		}
	}

	/** Remembers the display names actually used at naming time: if the game language
	 * changes later, deductNamedVillagers can still resolve the villagers. A multi-book
	 * name covers every matched enchantment, so each one is recorded. Called on success
	 * and on a failure that happened AFTER the tag interact was sent (the villager may
	 * already carry the name). */
	/** A choice may only be recorded for a demand that actually owns the name
	 * (its alias/display name or registry path), and is live/matchable. Otherwise a
	 * stale or third-party id would be injected into the deduction index through
	 * nameHistory. */
	private static boolean ownsName(ResourceLocation id, String displayName) {
		TradeMasterConfig config = TradeMasterConfig.INSTANCE;
		GoodSpec good = config.goodFor(id);
		if (good != null && good.enabled() && TradeMatcher.goodMatchable(good)) {
			if (nameMatches(displayName, good.displayName())
					|| nameMatches(displayName, good.path())) return true;
		}
		var target = config.enchantments.get(id);
		if (target != null && target.enabled() && TradeMatcher.targetMatchable(target)) {
			String translated = EnchantmentNamer.displayName(id,
					"enchantment." + id.getNamespace() + "." + id.getPath());
			if (nameMatches(displayName, translated)
					|| nameMatches(displayName, id.getPath())) return true;
		}
		return false;
	}

	private static boolean nameMatches(String historyName, String candidate) {
		String raw = EnchantmentNamer.canonical(historyName);
		String rawAlias = EnchantmentNamer.canonical(EnchantmentNamer.sanitizeAlias(historyName));
		String candidateRaw = EnchantmentNamer.canonical(candidate);
		String candidateAlias = EnchantmentNamer.canonical(EnchantmentNamer.sanitizeAlias(candidate));
		return raw.equals(candidateRaw) || raw.equals(candidateAlias)
				|| rawAlias.equals(candidateRaw) || rawAlias.equals(candidateAlias);
	}

	private static void recordNameHistory(List<NamingExecutor.NameRecord> records) {
		TradeMasterConfig config = TradeMasterConfig.INSTANCE;
		for (NamingExecutor.NameRecord record : records) {
			String displayName = record.displayName();
			ResourceLocation id = record.id();
			ResourceLocation previous = config.nameHistory.get(displayName);
			ResourceLocation chosen = AliasChoices.resolve(displayName, config.aliasChoices);
			if (chosen != null && ownsName(chosen, displayName)) {
				// the player declared which variant owns this ambiguous name
				config.nameHistory.remove(displayName);
				config.nameHistory.put(displayName, chosen);
			} else if (previous != null && !previous.equals(id)) {
				// same display name, different enchantment (custom-name collision):
				// the entry is ambiguous — drop it instead of silently overwriting
				config.nameHistory.remove(displayName);
			} else {
				// remove+put moves the entry to the tail so recency survives:
				// a plain put on an existing key keeps its old insertion order,
				// and the cap trim would evict still-recent names first
				config.nameHistory.remove(displayName);
				config.nameHistory.put(displayName, id);
			}
		}
		while (config.nameHistory.size() > 256) {
			config.nameHistory.remove(config.nameHistory.keySet().iterator().next());
		}
		ConfigPersistence.save(config);
	}

	/**
	 * The villager to work with at the arrival point: a librarian if there is
	 * one, otherwise the nearest unemployed villager (still usable — it can take
	 * the lectern and become a librarian). Babies are skipped: they cannot trade
	 * or take a profession, so picking one would stall the run.
	 */
	private static @Nullable Villager findArrivedVillager(Minecraft client, BlockPos lecternPos, Vec3 origin) {
		if (client.level == null || client.player == null) return null;
		Vec3 arrival = arrivalPoint(lecternPos, origin);
		Villager bestLibrarian = null;
		Villager bestUnemployed = null;
		double bestLibrarianDistance = Double.POSITIVE_INFINITY;
		double bestUnemployedDistance = Double.POSITIVE_INFINITY;
		for (Villager villager : villagersAtArrivalPoint(client, arrival)) {
			if (villager.isBaby()) continue;
			double distance = villager.position().distanceToSqr(arrival);
			if (McVillager.profession(villager).is(RigTarget.professionKey())) {
				if (distance < bestLibrarianDistance) {
					bestLibrarianDistance = distance;
					bestLibrarian = villager;
				}
			} else if (McVillager.profession(villager).is(McVillager.none())) {
				if (distance < bestUnemployedDistance) {
					bestUnemployedDistance = distance;
					bestUnemployed = villager;
				}
			}
		}
		return bestLibrarian != null ? bestLibrarian : bestUnemployed;
	}

	/**
	 * The ray detection point: player position as origin, lectern as direction,
	 * extended one block past the lectern (two blocks along the ray in the rig
	 * layout player -> lectern -> villager). This is the ONLY place that decides
	 * whether a villager has arrived and is the one to roll.
	 */
	private static Vec3 arrivalPoint(BlockPos lecternPos, Vec3 origin) {
		Vec3 lecternCenter = Vec3.atCenterOf(lecternPos);
		Vec3 dir = lecternCenter.subtract(origin);
		if (dir.lengthSqr() < 1.0E-8) dir = new Vec3(0.0, 0.0, 1.0);
		else dir = dir.normalize();
		return lecternCenter.add(dir);
	}

	private static List<Villager> villagersAtArrivalPoint(Minecraft client, BlockPos lecternPos, Vec3 origin) {
		return villagersAtArrivalPoint(client, arrivalPoint(lecternPos, origin));
	}

	private static List<Villager> villagersAtArrivalPoint(Minecraft client, Vec3 arrival) {
		return villagersAtArrivalPoint(client, arrival, ARRIVE_DISTANCE_SQR);
	}

	/** Same scan with an explicit radius. The rig-clear wait passes the LOOSE
	 * threshold: "has the dispatched villager left" must not read someone in the
	 * dead band as gone, or the staging scan re-grabs them and the run re-summons. */
	private static List<Villager> villagersAtArrivalPoint(Minecraft client, Vec3 arrival, double maxDistSqr) {
		// getEntitiesOfClass already returns a fresh mutable list: the extra copy
		// this used to make was pure garbage on every scan
		List<Villager> villagers = client.level.getEntitiesOfClass(Villager.class,
				AABB.ofSize(arrival, 4, 4, 4));
		villagers.removeIf(v -> v.position().distanceToSqr(arrival) > maxDistSqr);
		return villagers;
	}

	/** Whether the double-coordinate staging region is fully configured. */
	private static boolean regionConfigured() {
		TradeMasterConfig config = TradeMasterConfig.INSTANCE;
		return config.villagerRegionOrigin != null && config.villagerRegionDelta != null;
	}

	/** Configured staging-sphere radius, clamped defensively. */
	private static int sphereRadius() {
		return Math.max(1, Math.min(64, TradeMasterConfig.INSTANCE.villagerSphereRadius));
	}

	/** /trademaster goon: confirms the lectern-sphere staging fallback that the last
	 * refused start asked for, then starts. Invalid while nothing is pending. */
	public static void confirmRegionFallback() {
		if (!regionFallbackPending) {
			chat(McText.translatable("trademaster.message.goon_nothing_pending")
					.withStyle(ChatFormatting.RED));
			return;
		}
		// the pending request belongs to the world it was raised in: a respawn or
		// dimension change invalidates it even when no start() ran in between
		Object level = Minecraft.getInstance().level;
		if (level != null && regionFallbackLevel != null && regionFallbackLevel.get() != level) {
			regionFallbackPending = false;
			chat(McText.translatable("trademaster.message.goon_nothing_pending")
					.withStyle(ChatFormatting.RED));
			return;
		}
		regionFallbackPending = false;
		regionFallbackConfirmed = true;
		regionFallbackLevel = new java.lang.ref.WeakReference<>(Minecraft.getInstance().level);
		// start() announces the active sphere itself; printing here would duplicate it
		start();
	}

	/** Villagers the minecart can grab: the configured region box when it is set,
	 * otherwise a sphere around the lectern (the region spec's fallback). Read live,
	 * so completing the region coords mid-run switches back to them automatically. */
	private static List<Villager> stagingVillagers(Minecraft client, RunSession s) {
		TradeMasterConfig config = TradeMasterConfig.INSTANCE;
		BlockPos origin = config.villagerRegionOrigin;
		BlockPos delta = config.villagerRegionDelta;
		if (origin != null && delta != null) {
			BlockPos far = origin.offset(delta);
			AABB box = new AABB(
					Math.min(origin.getX(), far.getX()), Math.min(origin.getY(), far.getY()), Math.min(origin.getZ(), far.getZ()),
					Math.max(origin.getX(), far.getX()) + 1, Math.max(origin.getY(), far.getY()) + 1, Math.max(origin.getZ(), far.getZ()) + 1);
			List<Villager> region = new ArrayList<>(client.level.getEntitiesOfClass(Villager.class, box));
			// the arrival point need not lie inside the configured region (see
			// tickAwaitVillager's baby check): a villager parked there is grabbable, so
			// include it — otherwise rest mode waits forever for one that never enters
			// the box, checking only the box here but the arrival point for babies
			for (Villager arrived : villagersAtArrivalPoint(client, s.lecternPos, s.arrivalOrigin)) {
				if (!region.contains(arrived)) region.add(arrived);
			}
			return region;
		}
		Vec3 center = Vec3.atCenterOf(s.lecternPos);
		double radius = sphereRadius();
		List<Villager> result = new ArrayList<>(client.level.getEntitiesOfClass(Villager.class,
						AABB.ofSize(center, radius * 2, radius * 2, radius * 2)).stream()
				.filter(v -> v.position().distanceToSqr(center) <= radius * radius)
				.toList());
		// the rig parks the villager at the arrival point, which can lie outside a
		// small radius: one standing there is certainly grabbable, so include it —
		// otherwise a radius below ~3 would wait for a villager that never counts
		for (Villager arrived : villagersAtArrivalPoint(client, s.lecternPos, s.arrivalOrigin)) {
			if (!result.contains(arrived)) result.add(arrived);
		}
		return result;
	}

	/** The matched slot only previews a still-locked future trade: undo the match
	 * and reroll the villager instead of re-checking the same offers. */
	private static void previewReroll(Minecraft client, RunSession s) {
		// like freeReroll, but the same villager would only re-offer the same preview:
		// break the lectern / reroll instead of re-checking it. undoMatch (not
		// resetBudget) restores the exact pre-match budget: the preview price must
		// not become a reserve "seen price - 1" that hides later real offers
		if (!matchLockedDone(s)) {
			s.matcher.undoMatch(s.matchedTrade);
		}
		s.matchedTrade = null;
		lockExecutor = null;
		lockPurchaseInitiated = false;
		lockInteracted = false;
		lockSlotPrepared = false;
		checkLook.reset();
		closeMerchantMenuIfOpen(client);
		enter(Phase.REROLL);
	}

	/** The matched offer drifted or vanished while the villager was still
	 * unlocked: give the budget back and re-detect the fresh offers on the same
	 * villager (a free reroll — nothing was bought). */
	private static void freeReroll(Minecraft client, RunSession s) {
		debug("lock: offers changed before locking, treating as free reroll");
		// same guard as awaitNextVillager: a locked target is out of the
		// needs (dropLocked); resetting its budget would resurrect it for
		// a duplicate purchase after hunt was turned off mid-run
		if (!matchLockedDone(s)) {
			s.matcher.resetBudget(s.matchedTrade);
		}
		s.matchedTrade = null;
		// same cleanup as lockRejected: a leftover executor/interact state would be
		// read by the re-entered CHECK_TRADE as if this lock attempt were still live
		lockExecutor = null;
		lockPurchaseInitiated = false;
		lockInteracted = false;
		lockSlotPrepared = false;
		checkLook.reset();
		closeMerchantMenuIfOpen(client);
		enter(Phase.CHECK_TRADE);
	}

	/** Every matched target of the pending match is locked this run and none is
	 * hunt-marked: the combo is fully covered, and returning its budget would
	 * resurrect locked targets via computeIfAbsent for a duplicate purchase
	 * (e.g. hunt turned off after a cheaper copy matched). Hunt-marked targets
	 * stay live through applyHuntOverrides and keep their restore path. */
	private static boolean matchLockedDone(RunSession s) {
		if (s.matchedTrade == null) return true;
		for (ResourceLocation id : s.matchedTrade.matchedIds()) {
			if (!s.lockedIds.contains(id) || huntMarkedPrices.containsKey(id)) return false;
		}
		return true;
	}

	/** Whether the pending purchase no longer fits the budget tryMatch admitted it
	 * with: each part contributes its hunt mark-1 (when marked) or its live configured
	 * max price, capped at 64 like admission, and a recorded combo ratchet must also
	 * still be strictly cheaper than the last paid combo price. */
	private static boolean priceOutOfAdmissionBudget(TradeMatcher.MatchedTrade trade) {
		TradeMatcher.MatchedBook purchase = trade.purchase();
		if (purchase.parts().size() >= 2) {
			Integer comboMark = comboHuntPrices.get(TradeMatcher.comboKey(purchase.parts()));
			if (comboMark != null && purchase.price() >= comboMark) return true;
		}
		int budget = 0;
		for (TradeMatcher.MatchPart part : purchase.parts()) {
			boolean goodPart = part.level() == 0;
			Integer marked = huntMarkedPrices.get(part.id());
			if (marked != null) {
				// same rule as TradeMatcher.budgetFor: the hunt lowers the budget and
				// the configured max price caps it, so a mid-run maxPrice drop also
				// invalidates an already-pending match. The part's KIND (level 0 = good)
				// chooses which row to read when both share the id.
				EnchantmentTarget markedTarget = TradeMasterConfig.INSTANCE.enchantments.get(part.id());
				GoodSpec markedGood = TradeMasterConfig.INSTANCE.goodFor(part.id());
				if (goodPart && markedGood != null) {
					budget += Math.min(marked - 1, markedGood.maxPrice());
					continue;
				}
				if (!goodPart && markedTarget != null) {
					budget += Math.min(marked - 1, markedTarget.maxPrice());
					continue;
				}
				if (markedGood != null) {
					budget += Math.min(marked - 1, markedGood.maxPrice());
					continue;
				}
				if (markedTarget != null) {
					budget += Math.min(marked - 1, markedTarget.maxPrice());
					continue;
				}
				// an unknown target (disabled/removed mid-run) is left uncapped
				budget += marked - 1;
				continue;
			}
			EnchantmentTarget target = TradeMasterConfig.INSTANCE.enchantments.get(part.id());
			GoodSpec good = TradeMasterConfig.INSTANCE.goodFor(part.id());
			if (goodPart && good != null) {
				budget += good.maxPrice();
			} else if (!goodPart && target != null) {
				budget += target.maxPrice();
			} else if (good != null) {
				budget += good.maxPrice();
			} else if (target != null) {
				budget += target.maxPrice();
			}
		}
		return purchase.price() > Math.min(budget, 64);
	}

	/** Whether the exact offer that matched at detection is still sitting at the
	 * recorded slot, unchanged: same enchantment, level and price. An unlocked
	 * villager's profession can auto-reroll during the LOCK window (deposit
	 * detours make it long), regenerating the offers — the same enchantment may
	 * come back at a higher price, or a different book may take the old slot.
	 * Any drift must go through the free-reroll re-match instead of locking
	 * blindly at a price the budget never accepted. */
	private static boolean matchedOfferUnchanged(MerchantOffers offers, TradeMatcher.MatchedTrade trade) {
		if (trade.offerIndex() < 0 || trade.offerIndex() >= offers.size()) return false;
		MerchantOffer offer = offers.get(trade.offerIndex());
		if (offer.isOutOfStock()) return false;
		// the WHOLE cost shape and the result, not a hardcoded "emerald + book +
		// enchanted book": a custom spec (or a custom good, whose result is any item)
		// must be judged against what was actually matched
		if (!trade.purchase().costsMatch(OfferCosts.slots(offer))) return false;
		// with the discounted-price basis the base slots can stay identical while the
		// actual price (cure/demand) changed: never lock at a price the budget never saw
		if (TradeMasterConfig.INSTANCE.discountedPriceAsSalePrice
				&& TradeMatcher.offerPrice(offer) != trade.purchase().price()) return false;
		return trade.purchase().resultMatches(offer.getResult())
				&& offer.getResult().getCount() >= trade.purchase().result().getCount();
	}

	private static int resolveLockSlot(MerchantOffers offers, RunSession s, MerchantMenu menu) {
		TradeMatcher.MatchedTrade hit = s.matchedTrade;
		LocalPlayer player = Minecraft.getInstance().player;
		java.util.function.IntPredicate skipPreview = i -> dev.trademaster.compat.PreviewCompat.isPreview(
				offers.get(i), i, menu.containerId, menu.getTraderLevel());
		boolean matchedIsPreview = hit != null && hit.offerIndex() >= 0 && hit.offerIndex() < offers.size()
				&& skipPreview.test(hit.offerIndex());
		// a preview can never be purchased: choose the matched slot so the caller
		// routes it through previewReroll before any emergency alternative is bought
		if (matchedIsPreview) return hit.offerIndex();
		boolean matchedPayable = hit != null && player != null
				&& hit.offerIndex() >= 0 && hit.offerIndex() < offers.size()
				&& Preconditions.checkLockMaterials(player, offers.get(hit.offerIndex()));
		if (!matchedPayable && player != null) {
			// the matched book is unaffordable (emeralds spent, or a combo priced
			// above what the player carries while every single target still fits):
			// the cheapest affordable real book locks the villager just as well; a
			// preview-only slot must never be chosen for the emergency buy
			int alt = cheapestAffordableBookSlot(offers, player, skipPreview);
			if (alt >= 0) return alt;
		}
		if (hit != null && hit.offerIndex() >= 0 && hit.offerIndex() < offers.size()
				&& hit.purchase().resultMatches(offers.get(hit.offerIndex()).getResult())
				&& offers.get(hit.offerIndex()).getResult().getCount()
						>= hit.purchase().result().getCount()) {
			return hit.offerIndex();
		}
		// Defensive tail, unreachable today (audited 2026-09-19): LOCK is only entered
		// from a detected match, and every branch above returns. Kept so a future
		// caller without a matched trade still gets a sane slot instead of -1.
		for (int i = 0; i < offers.size(); i++) {
			if (!skipPreview.test(i) && offers.get(i).getResult().is(Items.ENCHANTED_BOOK)) return i;
		}
		return -1;
	}

	/** Cheapest enchanted-book offer the player can actually pay for, or -1. The cost
	 * SHAPE is not hardcoded: custom specs (another price item, no second slot) are
	 * valid alternatives too, and the executor fingerprints the offer it picks. */
	private static int cheapestAffordableBookSlot(MerchantOffers offers, LocalPlayer player) {
		return cheapestAffordableBookSlot(offers, player, index -> false);
	}

	private static int cheapestAffordableBookSlot(MerchantOffers offers, LocalPlayer player,
			java.util.function.IntPredicate skipPreview) {
		int bestSlot = -1;
		int bestPrice = Integer.MAX_VALUE;
		for (int i = 0; i < offers.size(); i++) {
			if (skipPreview.test(i)) continue;
			MerchantOffer offer = offers.get(i);
			if (offer.isOutOfStock()) continue;
			if (offer.getResult().is(Items.ENCHANTED_BOOK)) {
				// a book whose enchantments have no registry keys cannot be fingerprinted
				boolean allKeyed = !McEnchantments.of(offer.getResult()).isEmpty();
				for (var holder : McEnchantments.of(offer.getResult()).keySet()) {
					if (holder.unwrapKey().isEmpty()) { allKeyed = false; break; }
				}
				if (!allKeyed) continue;
			} else if (goodPartForOffer(offer) == null) {
				// non-book alternatives are usable only when a configured good
				// identifies the result (so it can be fingerprinted and disposed)
				continue;
			}
			int price = TradeMatcher.offerPrice(offer);
			if (price >= bestPrice) continue;
			if (!Preconditions.checkLockMaterials(player, offer)) continue;
			bestSlot = i;
			bestPrice = price;
		}
		return bestSlot;
	}

	/** The configured good that identifies a non-book offer's result, or null. */
	private static TradeMatcher.@Nullable MatchPart goodPartForOffer(MerchantOffer offer) {
		var result = offer.getResult();
		if (result.isEmpty() || result.is(Items.ENCHANTED_BOOK)) return null;
		ResourceLocation resultItem = McBuiltIn.items().getKey(result.getItem());
		if (resultItem == null) return null;
		GoodSpec best = null;
		for (GoodSpec candidate : TradeMasterConfig.INSTANCE.goodsForResult(resultItem)) {
			if (candidate == null || !candidate.enabled() || !TradeMatcher.goodMatchable(candidate)) continue;
			if (result.getCount() < candidate.resultCount()) continue;
			if (!candidate.matches(result)) continue;
			if (best == null || candidate.filterSpecificity() > best.filterSpecificity()) best = candidate;
		}
		return best == null ? null : new TradeMatcher.MatchPart(best.id(), 0);
	}

	private static TradeMatcher.MatchedBook bookFingerprint(MerchantOffer offer, int slot) {
		TradeMasterConfig config = TradeMasterConfig.INSTANCE;
		java.util.ArrayList<TradeMatcher.MatchPart> qualifying = new java.util.ArrayList<>();
		java.util.ArrayList<TradeMatcher.MatchPart> all = new java.util.ArrayList<>();
		if (offer.getResult().is(Items.ENCHANTED_BOOK)) {
			var enchantments = McEnchantments.of(offer.getResult());
			for (var entry : enchantments.entrySet()) {
				ResourceLocation id = entry.getKey().unwrapKey().map(McRegistry::keyId).orElse(null);
				if (id == null) continue;
				TradeMatcher.MatchPart part = new TradeMatcher.MatchPart(id, entry.getValue());
				all.add(part);
				// parts mirror tryMatch's qualifying set: only configured enabled matchable
				// targets whose level is met; unconfigured extras stay in bookEnchantments
				EnchantmentTarget target = config.enchantments.get(id);
				if (target != null && target.enabled() && part.level() >= target.level()
						&& TradeMatcher.targetMatchable(target)) {
					qualifying.add(part);
				}
			}
		} else {
			TradeMatcher.MatchPart goodPart = goodPartForOffer(offer);
			if (goodPart != null) qualifying.add(goodPart);
		}
		return new TradeMatcher.MatchedBook(List.copyOf(qualifying), List.copyOf(all),
				TradeMatcher.offerPrice(offer), slot,
				TradeMatcher.MatchedBook.fingerprintCosts(OfferCosts.slots(offer)),
				offer.getResult().copy(), OfferCosts.chargedCostSlots(offer));
	}

	/** One book's matched parts joined with "+" (vanilla fullname per part). */
	private static MutableComponent describeBook(TradeMatcher.MatchedBook book) {
		Minecraft mc = Minecraft.getInstance();
		MutableComponent bookText = null;
		for (TradeMatcher.MatchPart part : book.parts()) {
			MutableComponent partText = null;
			if (part.level() <= 0) {
				// a custom good: the part is an item, not an enchantment, so the
				// enchantment registry lookup below would print its raw id
				partText = McText.literal(EnchantmentNamer.demandDisplayName(part.id()));
			} else if (mc.level != null) {
				Enchantment enchantment = McRegistry.value(McRegistry.enchantments(mc.level), part.id());
				if (enchantment != null) {
					partText = McEnchantments.fullname(Holder.direct(enchantment), part.level()).copy();
				}
			}
			if (partText == null) partText = McText.literal(part.id() + " " + part.level());
			bookText = bookText == null ? partText : bookText.append(McText.literal("+")).append(partText);
		}
		return bookText == null ? McText.literal("?") : bookText;
	}

	private static Component describeEnchantment(TradeMatcher.MatchedTrade trade) {
		List<TradeMatcher.MatchedBook> books = new java.util.ArrayList<>(trade.books());
		books.sort(java.util.Comparator.comparingInt(TradeMatcher.MatchedBook::offerIndex));
		MutableComponent result = null;
		for (TradeMatcher.MatchedBook book : books) {
			MutableComponent bookText = describeBook(book);
			result = result == null ? bookText : result.append(McText.literal(" ")).append(bookText);
		}
		return result == null ? McText.literal("?") : result;
	}

	/** Readable registry id of a profession for debug output (e.g. "minecraft:librarian"). */
	private static String professionName(Holder<VillagerProfession> profession) {
		return String.valueOf(McBuiltIn.villagerProfessions().getKey(profession.value()));
	}

	/** Nitwits can never take a profession, and villagers already employed in any
	 * other non-librarian profession will not switch at this lectern: neither is
	 * rollable, they must be dispatched. */
	private static boolean unusableProfession(Holder<VillagerProfession> profession) {
		return RigTarget.isUnusable(profession);
	}

	/** The rig-target definition as one string: the mid-run change guard compares this. */
	private static String rigTargetDefinition(TradeMasterConfig config) {
		return config.workBlockId + "\u0000" + config.professionId + "\u0000"
				+ String.join(",", config.nonTradeableProfessions);
	}

	/** Whether the sand-wheel mode definition changed while the run was going. The
	 * enable flag and the grindstone position define the mode itself, and the
	 * deposit factory only re-reads them at deposit time — switching mid-run would
	 * silently change how books are disposed of. The drop DIRECTION is deliberately
	 * not checked: editing it mid-run is allowed, DROP_AIM re-reads it live. */
	private static boolean grindstoneConfigChanged(TradeMasterConfig config) {
		if (config.grindstoneEnabled != snapGrindstoneEnabled) return true;
		if (config.grindstonePos == null) return snapGrindstonePos != null;
		return !config.grindstonePos.equals(snapGrindstonePos);
	}

	/** The lectern the RUN started with, or the configured one when idle. Runtime
	 * prechecks must judge this, not the live config: the settings rows commit per
	 * keystroke, so typing a new lectern coordinate mid-run otherwise reported a
	 * bogus lectern_lost and stopped a healthy run. */
	public static @Nullable BlockPos runningLecternPos() {
		RunSession s = session;
		return s == null ? TradeMasterConfig.INSTANCE.lecternPos : s.lecternPos;
	}

	/** The summon-button position the RUN started with, or the configured one when idle. */
	public static @Nullable BlockPos runningSummonButtonPos() {
		RunSession s = session;
		return s == null ? TradeMasterConfig.INSTANCE.summonButtonPos : s.summonButtonPos;
	}

	/** The send-away-button position the RUN started with, or the configured one when idle. */
	public static @Nullable BlockPos runningSendAwayButtonPos() {
		RunSession s = session;
		return s == null ? TradeMasterConfig.INSTANCE.sendAwayButtonPos : s.sendAwayButtonPos;
	}

	private static void stop(@Nullable Component message, @Nullable ChatFormatting color) {
		// a safe teleport in flight must not keep stepping after the run is dropped;
		// the strategy/guardian abort below sends the raw return to the rig
		dev.trademaster.anticheat.SafeTeleport.abort();
		// a forced stop (death, dimension change, the deferred-stop backstop) can land
		// while a purchase click is out: remember the targets so the NEXT run does not
		// buy a second copy of an item that may already have been delivered
		captureUnprovenForNextRun();
		releaseCheck();
		dev.trademaster.exec.DispenserCheck.resetLateOpenMemory();
		dispenserUnsetWarned = false;
		dispenserOutOfReachWarned = false;
		dispenserFailedAttempts = 0;
		DetectionHub.disarm();
		grindstoneSnapshotValid = false;
		snapRegionConfigured = false;
		snapRigTarget = null;
		snapChestPositions = java.util.List.of();
		snapNonBookDisposal = dev.trademaster.config.NonBookDisposal.CHEST_THEN_STOP;
		snapCurseDropYaw = null;
		snapCurseDropPitch = null;
		snapDispenserPos = null;
		dispenserGatePos = null;
		sessionDimension = null;
		regionFallbackPending = false;
		// a stopped pipeline sends no more interacts: the residual suppression
		// window would only swallow the player's own merchant screens
		DetectionHub.clearPostDisarmSuppression();
		if (strategy != null) {
			strategy.abort();
			strategy = null;
		}
		if (guardian != null) {
			guardian.abort();
			guardian = null;
		}
		SmoothRotation.reset();
		strayChestTicks = 0;
		// a press can be interrupted mid-way with the hotbar selection parked on its
		// temporary empty slot: hand it back instead of just dropping the reference
		if (summonPresser != null) {
			summonPresser.abortCleanly();
			summonPresser = null;
		}
		if (sendAwayPresser != null) {
			sendAwayPresser.abortCleanly();
			sendAwayPresser = null;
		}
		lockExecutor = null;
		if (namingExecutor != null) {
			namingExecutor.abortCleanly();
			namingExecutor = null;
		}
		if (depositor != null) {
			depositor.abortCleanly();
			depositor = null;
		}
		// AFTER the pressers and the naming/depositor aborts: each of them restores
		// the slot captured later in the run, so restore the run-start slot last
		LecternRestock.restoreOriginalSelection();
		// a manual stop can land mid-naming (anvil open) or mid-deposit (chest
		// open): clear it only when the cursor stack can be returned (the helper
		// leaves it otherwise, so the server cannot drop it on the next menu open)
		{
			Minecraft closeClient = Minecraft.getInstance();
			if (closeClient.player != null) Interactions.closeMenuSafely(closeClient.player);
		}
		detectionPending = false;
		lockInteracted = false;
		lockPurchaseInitiated = false;
		checkLook.reset();
		restSummonPending = false;
		awaitingRigClear = false;
		postDispatchRefresh = false;
		postDispatchBreakRetriesSpent = 0;
		lockSlotPrepared = false;
		lockExhaustionDepositPending = false;
		professionHealCycles = 0;
		professionStableTicks = 0;
		interactFailTicks = 0;
		nonLibrarianTicks = 0;
		cursorBlockTicks = 0;
		urgentProfessionHeal = false;
		placementFailRetries = 0;
		lockNoMenuTicks = 0;
		lockRetryDelayTicks = 0;
		lockAttempts = 0;
		breakRetryTicks = 0;
		slowInteractDelay = 0;
		// hunt-cheaper price table is per-run: a stop (/trademaster stop etc.)
		// wipes the marked prices, so the next start hunts from scratch
		huntMarkedPrices.clear();
		comboHuntPrices.clear();
		huntAppliedToNeeds = false;
		needsFingerprint = null;
		cachedStatusText = null;
		lastOverlayText = null;
		session = null;
		deferredMoveStop = false;
		deferredTimeoutStop = false;
		deferredManualStop = false;
		deferredStopTicks = 0;
		phase = Phase.IDLE;
		Minecraft mc = Minecraft.getInstance();
		if (mc.isSameThread()) {
			McClient.setOverlayMessage(mc, McText.literal(""), false);
			overlayNotice = null;
			overlayNoticeTicks = 0;
		}
		if (message != null) {
			chat(color == null ? message : message.copy().withStyle(color));
		}
	}

	/** Silent stop used on disconnect: no chat, no overlay writes from foreign threads. */
	public static void shutdown() {
		stop(null, null);
		dev.trademaster.anticheat.SafeTeleport.abandon();
		dev.trademaster.exec.AutoEat.reset();
		dev.trademaster.exec.AutoEat.clearPendingUndo();
	}

	/** Repeating notices (per villager / per retry) go to the ACTION BAR instead of
	 * the chat: they used to push everything else out of the small Android chat box.
	 * While one is showing it takes precedence over the status line. */
	private static int overlayNoticeTicks = 0;
	private static @Nullable Component overlayNotice = null;

	private static void notice(Component component) {
		Minecraft mc = Minecraft.getInstance();
		overlayNotice = component;
		overlayNoticeTicks = 20 * 4;
		if (mc.gui != null) McClient.setOverlayMessage(mc, component, false);
	}

	/** Diagnostics go to the game log file, never to the chat bar. */
	private static final org.apache.logging.log4j.Logger LOGGER =
			org.apache.logging.log4j.LogManager.getLogger("TradeMaster");

	public static void debug(String message) {
		if (!TradeMasterConfig.INSTANCE.debugLog) return;
		LOGGER.info("[TradeMaster] {}", message);
	}

	/** True once per debug-logging session per key: keeps a repeating wait from
	 * filling the log with the same line. */
	private static final java.util.Set<String> loggedOnce = new java.util.HashSet<>();

	public static boolean debugOnce(String key, String message) {
		if (!TradeMasterConfig.INSTANCE.debugLog) return false;
		if (!loggedOnce.add(key)) return false;
		LOGGER.info("[TradeMaster] {}", message);
		return true;
	}

	private static void chat(Component component) {
		Minecraft mc = Minecraft.getInstance();
		if (mc.player == null) return;
		if (mc.isSameThread()) {
			McPlayer.sendSystemMessage(mc.player, component);
		} else {
			// never touch the chat list from a foreign thread: quitting the world
			// crashed with a ConcurrentModificationException in ChatComponent
			mc.execute(() -> {
				if (mc.player != null) McPlayer.sendSystemMessage(mc.player, component);
			});
		}
	}
}
