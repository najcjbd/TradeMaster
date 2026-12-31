package dev.trademaster.config;

import fi.dy.masa.malilib.config.ConfigManager;
import fi.dy.masa.malilib.config.IConfigBase;
import fi.dy.masa.malilib.config.IConfigHandler;
import fi.dy.masa.malilib.config.IConfigOptionListEntry;
import fi.dy.masa.malilib.config.options.ConfigBase;
import fi.dy.masa.malilib.config.options.ConfigBoolean;
import fi.dy.masa.malilib.config.options.ConfigInteger;
import fi.dy.masa.malilib.config.options.ConfigOptionList;
import fi.dy.masa.malilib.config.options.ConfigString;
import fi.dy.masa.malilib.gui.GuiConfigsBase;
import fi.dy.masa.malilib.gui.GuiConfigsBase.ConfigOptionWrapper;
//? if >=1.21.1 {
import fi.dy.masa.malilib.gui.GuiBase;
import fi.dy.masa.malilib.registry.Registry;
import fi.dy.masa.malilib.util.data.ModInfo;
//?}
import dev.trademaster.TradeMasterClient;
import dev.trademaster.compat.McClient;
import dev.trademaster.compat.McPlayer;
import dev.trademaster.compat.McText;
import dev.trademaster.core.RerollController;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.network.chat.Component;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * maLiLib view over {@link TradeMasterConfig}. The model stays the single source of
 * truth: values are pushed into these options when the maLiLib screen opens and pulled
 * back into the model when it closes ("OK"/apply).
 *
 * <p>Loaded only through {@code compat.MaliLibBootstrap} (reflection), so a game without
 * maLiLib never resolves these classes. The constructors are version-gated because
 * maLiLib's option API changed at 1.21.1 and again at 26.1.
 */
public class MaliLibAdapter implements IConfigHandler {

	public static final MaliLibAdapter INSTANCE = new MaliLibAdapter();

	private static boolean registered = false;

	private final List<IConfigBase> genericOptions = new ArrayList<>();
	private static final java.util.Map<Object, OptionEntry<?>> OPTION_CACHE = new java.util.HashMap<>();
	private boolean labelsStale = false;

	private ConfigOptionList optReroll, optDetection, optNonBookDisposal;
	private ConfigBoolean optReserveCheaper, optDisplayRolls, optDebugLog;
	private ConfigBoolean optDiscountedPriceAsSalePrice;
	private ConfigBoolean optCompatibleWithVisibleTraders;
	private ConfigBoolean optNaming, optForceNamePriceOne;
	private ConfigBoolean optTimeoutEnabled, optPhaseTimeouts, optAutoDisable, optHuntCheaper;
	private ConfigInteger optMinLockEmeralds, optTimeout, optVillagerCheckInterval, optLecternHealGrace;
	private ConfigBoolean optProfessionHealCapEnabled;
	private ConfigInteger optProfessionHealCap;
	private ConfigInteger optLockMaxRetries;
	private ConfigInteger optOffhandSwapRetries;
	private ConfigInteger optPostDispatchBreakRetries;
	private ConfigBoolean optMultiEnchantProtection;
	private ConfigInteger optPlaceDelay, optInteractDelay;
	private ConfigBoolean optLegit, optSlow, optTp, optTpItem, optSafeTp, optProtectAxe, optStopOnMove;
	private ConfigBoolean optAutoEat;
	private ConfigInteger optAutoEatThreshold;
	private ConfigString optLecternPos, optSummonButtonPos, optSendAwayButtonPos, optDispenserPos;
	private ConfigString optRegionOrigin, optRegionDelta;
	private ConfigInteger optSphereRadius;
	private ConfigBoolean optGrindstone;
	private ConfigInteger optGrindstoneOpenRetries;
	private ConfigString optGrindstonePos, optCurseDropDir, optCustomCurses;

	private String snapshotLecternPos = "", snapshotSummonPos = "", snapshotSendAwayPos = "", snapshotDispenserPos = "";
	private String snapshotRegionOrigin = "", snapshotRegionDelta = "";
	private String snapshotGrindstonePos = "", snapshotCurseDropDir = "", snapshotCustomCurses = "";
	private int snapshotSphereRadius = 8;
	/** World/dimension scope the widget snapshots above belong to. */
	private String snapshotScope = "";

	private MaliLibAdapter() {}

	/** Registers the handler once, at the first Mod Menu request. maLiLib is only
	 * "recommends"-ed, so its own init order is not guaranteed; lazy registration avoids
	 * depending on it. */
	public static void register() {
		if (registered) return;
		ConfigManager.getInstance().registerConfigHandler(TradeMasterClient.MOD_ID, INSTANCE);
		// 1.21.1+ lets maLiLib's own config menu list this mod too; older versions have
		// no Registry and are reached through Mod Menu only.
		//? if >=1.21.1 {
		Registry.CONFIG_SCREEN.registerConfigScreenFactory(new ModInfo(
				TradeMasterClient.MOD_ID, "Trade Master",
				() -> (GuiBase) INSTANCE.screen(McClient.screen(Minecraft.getInstance()))));
		//?}
		registered = true;
		TradeMasterClient.LOGGER.info("Registered the Trade Master config with maLiLib");
	}

	/** Called by maLiLib 0.28+ on language change; no @Override so older maLiLib still compiles. */
	public void onLanguageChanged(String language) {
		this.labelsStale = true;
	}

	public Screen screen(Screen parent) {
		// rebuild on every open: 0.21-0.25 have no onLanguageChanged callback, so
		// captured I18n strings would otherwise stay in the old language
		this.labelsStale = false;
		buildOptions();
		refreshFromModel();
		ConfigGui gui = new ConfigGui(parent);
		// GuiConfigsBase ignores the constructor's parent argument from 0.16.3 on;
		// setParent is what closeGui() uses to return to Mod Menu.
		gui.setParent(parent);
		return gui;
	}

	public static boolean isConfigScreenOpen() {
		return McClient.screen(Minecraft.getInstance()) instanceof ConfigGui;
	}

	public List<IConfigBase> getGenericOptions() {
		return this.genericOptions;
	}

	// ---- option-list value adapter ----------------------------------------

	private static final class OptionEntry<T extends Enum<T> & OptionListEntry> implements IConfigOptionListEntry {
		private final T value;

		private OptionEntry(T value) { this.value = value; }

		@Override public String getStringValue() { return this.value.id(); }
		@Override public String getDisplayName() { return this.value.displayName(); }
		@SuppressWarnings("unchecked")
		@Override public IConfigOptionListEntry cycle(boolean forward) {
			return option((T) this.value.cycle(forward));
		}
		@SuppressWarnings("unchecked")
		@Override public IConfigOptionListEntry fromString(String text) {
			T next = (T) this.value.fromString(text);
			return next == null ? this : option(next);
		}
		@Override public boolean equals(Object o) {
			return o instanceof OptionEntry<?> e && this.value == e.value;
		}
		@Override public int hashCode() { return this.value.hashCode(); }
	}

	@SuppressWarnings("unchecked")
	private static <T extends Enum<T> & OptionListEntry> OptionEntry<T> option(T value) {
		return (OptionEntry<T>) OPTION_CACHE.computeIfAbsent(value,
				ignored -> new OptionEntry<>(value));
	}

	@SuppressWarnings("unchecked")
	private static <T extends Enum<T> & OptionListEntry> T optionValue(IConfigOptionListEntry entry) {
		return ((OptionEntry<T>) entry).value;
	}

	// ---- version-gated option constructors --------------------------------

	private static ConfigBoolean boolOpt(String name, boolean value, String key) {
		//? if >=1.21.1 {
		return labeled(new ConfigBoolean(name, value, "", ""), key);
		//?} else {
		/*return new ConfigBoolean(I18n.get(key), value, I18n.get(key + ".comment"), I18n.get(key));*/
		//?}
	}

	private static ConfigInteger intOpt(String name, int value, int min, int max, String key) {
		//? if >=1.21.1 {
		return labeled(new ConfigInteger(name, value, min, max, "", ""), key);
		//?} else {
		/*return new ConfigInteger(I18n.get(key), value, min, max, I18n.get(key + ".comment"));*/
		//?}
	}

	private static ConfigString strOpt(String name, String value, String key) {
		//? if >=1.21.1 {
		return labeled(new ConfigString(name, value, "", ""), key);
		//?} else {
		/*return new ConfigString(I18n.get(key), value, I18n.get(key + ".comment"));*/
		//?}
	}

	private static ConfigOptionList listOpt(String name, IConfigOptionListEntry value, String key) {
		//? if >=1.21.1 {
		return labeled(new ConfigOptionList(name, value, "", ""), key);
		//?} else {
		/*return new ConfigOptionList(I18n.get(key), value, I18n.get(key + ".comment"), I18n.get(key));*/
		//?}
	}

	private static <T extends IConfigBase> T labeled(T option, String key) {
		//? if >=1.21.1 {
		((ConfigBase<?>) option).setTranslatedName(I18n.get(key));
		option.setComment(I18n.get(key + ".comment"));
		//?} else {
		/*((ConfigBase<?>) option).setComment("");*/
		//?}
		return option;
	}

	private static void setStr(ConfigString option, String value) {
		//? if >=26.1 {
		/*option.setStringValue(value);*/
		//?} else {
		option.setValueFromString(value);
		//?}
	}

	private void buildOptions() {
		TradeMasterConfig d = TradeMasterConfig.defaults();
		this.genericOptions.clear();

		this.optReroll = listOpt("rerollMechanism", option(d.rerollMechanism), "trademaster.settings.mechanism");
		this.optDetection = listOpt("detectionMode", option(d.detectionMode), "trademaster.settings.detection");
		this.optNonBookDisposal = listOpt("nonBookDisposal", option(d.nonBookDisposal), "trademaster.settings.nonBookDisposal");

		this.optReserveCheaper = boolOpt("reserveCheaperTraders", d.reserveCheaperTraders, "trademaster.settings.reserveCheaperTraders");
		this.optMinLockEmeralds = intOpt("minLockEmeralds", d.minLockEmeralds, 1, 64, "trademaster.settings.minLockEmeralds");
		this.optDiscountedPriceAsSalePrice = boolOpt("discountedPriceAsSalePrice", d.discountedPriceAsSalePrice, "trademaster.settings.discountedPriceAsSalePrice");
		this.optCompatibleWithVisibleTraders = boolOpt("compatibleWithVisibleTraders", d.compatibleWithVisibleTraders, "trademaster.settings.compatibleWithVisibleTraders");
		this.optTimeoutEnabled = boolOpt("timeoutEnabled", d.timeoutEnabled, "trademaster.settings.timeoutEnabled");
		this.optTimeout = intOpt("timeoutTicks", d.timeoutTicks, 1200, Integer.MAX_VALUE, "trademaster.settings.timeoutTicks");
		this.optPhaseTimeouts = boolOpt("phaseTimeoutsEnabled", d.phaseTimeoutsEnabled, "trademaster.settings.phaseTimeoutsEnabled");
		this.optVillagerCheckInterval = intOpt("villagerCheckInterval", d.villagerCheckInterval, 1, 72000, "trademaster.settings.villagerCheckInterval");
		this.optLecternHealGrace = intOpt("lecternHealGrace", d.lecternHealGrace, 20, 1200, "trademaster.settings.lecternHealGrace");
		this.optProfessionHealCapEnabled = boolOpt("professionHealCapEnabled", d.professionHealCapEnabled, "trademaster.settings.professionHealCapEnabled");
		this.optProfessionHealCap = intOpt("professionHealCap", d.professionHealCap, 1, 20, "trademaster.settings.professionHealCap");
		this.optAutoDisable = boolOpt("autoDisableAfterLock", d.autoDisableAfterLock, "trademaster.settings.autoDisableAfterLock");
		this.optHuntCheaper = boolOpt("huntCheaper", d.huntCheaper, "trademaster.settings.huntCheaper");
		this.optLockMaxRetries = intOpt("lockMaxRetries", d.lockMaxRetries, -1, 999, "trademaster.settings.lockMaxRetries");
		this.optOffhandSwapRetries = intOpt("offhandSwapRetries", d.offhandSwapRetries, -1, 999, "trademaster.settings.offhandSwapRetries");
		this.optPostDispatchBreakRetries = intOpt("postDispatchBreakRetries", d.postDispatchBreakRetries, -1, 999, "trademaster.settings.postDispatchBreakRetries");
		this.optMultiEnchantProtection = boolOpt("multiEnchantProtection", d.multiEnchantProtection, "trademaster.settings.multiEnchantProtection");
		this.optDisplayRolls = boolOpt("displayRolls", d.displayRolls, "trademaster.settings.displayRolls");
		this.optDebugLog = boolOpt("debugLog", d.debugLog, "trademaster.settings.debugLog");

		this.optNaming = boolOpt("namingEnabled", d.namingEnabled, "trademaster.settings.namingEnabled");
		this.optForceNamePriceOne = boolOpt("forceNamePriceOne", d.forceNamePriceOne, "trademaster.settings.forceNamePriceOne");

		this.optLegit = boolOpt("legitMode", d.legitMode, "trademaster.settings.legitMode");
		this.optSlow = boolOpt("slowMode", d.slowMode, "trademaster.settings.slowMode");
		this.optTp = boolOpt("tpToVillager", d.tpToVillager, "trademaster.settings.tpToVillager");
		this.optTpItem = boolOpt("tpToItem", d.tpToItem, "trademaster.settings.tpToItem");
		this.optSafeTp = boolOpt("safeTp", d.safeTp, "trademaster.settings.safeTp");
		this.optProtectAxe = boolOpt("preventAxeBreaking", d.preventAxeBreaking, "trademaster.settings.preventAxeBreaking");
		this.optStopOnMove = boolOpt("stopOnPlayerMove", d.stopOnPlayerMove, "trademaster.settings.stopOnPlayerMove");
		this.optAutoEat = boolOpt("autoEat", d.autoEat, "trademaster.settings.autoEat");
		this.optAutoEatThreshold = intOpt("autoEatThreshold", d.autoEatThreshold, 1, 19, "trademaster.settings.autoEatThreshold");
		this.optPlaceDelay = intOpt("placeDelay", d.placeDelay, 0, 20, "trademaster.settings.placeDelay");
		this.optInteractDelay = intOpt("interactDelay", d.interactDelay, 0, 20, "trademaster.settings.interactDelay");

		this.optLecternPos = strOpt("lecternPos", posToString(d.lecternPos), "trademaster.settings.lecternPos");
		this.optSummonButtonPos = strOpt("summonButtonPos", posToString(d.summonButtonPos), "trademaster.settings.summonButtonPos");
		this.optSendAwayButtonPos = strOpt("sendAwayButtonPos", posToString(d.sendAwayButtonPos), "trademaster.settings.sendAwayButtonPos");
		this.optDispenserPos = strOpt("dispenserPos", posToString(d.dispenserPos), "trademaster.settings.dispenserPos");
		this.optRegionOrigin = strOpt("villagerRegionOrigin", posToString(d.villagerRegionOrigin), "trademaster.settings.villagerRegionOrigin");
		this.optRegionDelta = strOpt("villagerRegionDelta", posToString(d.villagerRegionDelta), "trademaster.settings.villagerRegionDelta");
		this.optSphereRadius = intOpt("villagerSphereRadius", d.villagerSphereRadius, 1, 64, "trademaster.settings.villagerSphereRadius");
		this.optGrindstone = boolOpt("grindstoneEnabled", d.grindstoneEnabled, "trademaster.settings.grindstoneEnabled");
		this.optGrindstoneOpenRetries = intOpt("grindstoneOpenRetries", d.grindstoneOpenRetries, -1, 999, "trademaster.settings.grindstoneOpenRetries");
		this.optGrindstonePos = strOpt("grindstonePos", posToString(d.grindstonePos), "trademaster.settings.grindstonePos");
		this.optCurseDropDir = strOpt("curseDropDirection", directionToString(d.curseDropYaw, d.curseDropPitch), "trademaster.settings.curseDropDirection");
		this.optCustomCurses = strOpt("customCurses", String.join(", ", d.customCurseEnchantments), "trademaster.settings.customCurses");

		this.genericOptions.addAll(List.of(
				this.optReroll, this.optDetection, this.optNonBookDisposal,
				this.optReserveCheaper, this.optMinLockEmeralds, this.optDiscountedPriceAsSalePrice,
				this.optCompatibleWithVisibleTraders,
				this.optTimeoutEnabled, this.optTimeout, this.optPhaseTimeouts,
				this.optVillagerCheckInterval, this.optLecternHealGrace, this.optProfessionHealCapEnabled, this.optProfessionHealCap,
				this.optAutoDisable, this.optHuntCheaper, this.optLockMaxRetries, this.optOffhandSwapRetries,
				this.optPostDispatchBreakRetries, this.optMultiEnchantProtection,
				this.optDisplayRolls, this.optDebugLog,
				this.optNaming, this.optForceNamePriceOne,
				this.optLegit, this.optSlow, this.optTp, this.optTpItem, this.optSafeTp, this.optProtectAxe, this.optStopOnMove,
				this.optAutoEat, this.optAutoEatThreshold,
				this.optPlaceDelay, this.optInteractDelay,
				this.optLecternPos, this.optSummonButtonPos, this.optSendAwayButtonPos, this.optDispenserPos,
				this.optRegionOrigin, this.optRegionDelta, this.optSphereRadius,
				this.optGrindstone, this.optGrindstoneOpenRetries, this.optGrindstonePos, this.optCurseDropDir, this.optCustomCurses));
	}

	private void refreshFromModel() {
		TradeMasterConfig c = TradeMasterConfig.INSTANCE;
		this.optReroll.setOptionListValue(option(c.rerollMechanism));
		this.optDetection.setOptionListValue(option(c.detectionMode));
		this.optNonBookDisposal.setOptionListValue(option(c.nonBookDisposal));
		this.optReserveCheaper.setBooleanValue(c.reserveCheaperTraders);
		this.optMinLockEmeralds.setIntegerValue(c.minLockEmeralds);
		this.optDiscountedPriceAsSalePrice.setBooleanValue(c.discountedPriceAsSalePrice);
		this.optCompatibleWithVisibleTraders.setBooleanValue(c.compatibleWithVisibleTraders);
		this.optTimeoutEnabled.setBooleanValue(c.timeoutEnabled);
		this.optTimeout.setIntegerValue(c.timeoutTicks);
		this.optPhaseTimeouts.setBooleanValue(c.phaseTimeoutsEnabled);
		this.optVillagerCheckInterval.setIntegerValue(c.villagerCheckInterval);
		this.optLecternHealGrace.setIntegerValue(c.lecternHealGrace);
		this.optProfessionHealCapEnabled.setBooleanValue(c.professionHealCapEnabled);
		this.optProfessionHealCap.setIntegerValue(c.professionHealCap);
		this.optAutoDisable.setBooleanValue(c.autoDisableAfterLock);
		this.optHuntCheaper.setBooleanValue(c.huntCheaper);
		this.optLockMaxRetries.setIntegerValue(c.lockMaxRetries);
		this.optOffhandSwapRetries.setIntegerValue(c.offhandSwapRetries);
		this.optPostDispatchBreakRetries.setIntegerValue(c.postDispatchBreakRetries);
		this.optMultiEnchantProtection.setBooleanValue(c.multiEnchantProtection);
		this.optDisplayRolls.setBooleanValue(c.displayRolls);
		this.optDebugLog.setBooleanValue(c.debugLog);
		this.optNaming.setBooleanValue(c.namingEnabled);
		this.optForceNamePriceOne.setBooleanValue(c.forceNamePriceOne);
		this.optLegit.setBooleanValue(c.legitMode);
		this.optSlow.setBooleanValue(c.slowMode);
		this.optTp.setBooleanValue(c.tpToVillager);
		this.optTpItem.setBooleanValue(c.tpToItem);
		this.optSafeTp.setBooleanValue(c.safeTp);
		this.optProtectAxe.setBooleanValue(c.preventAxeBreaking);
		this.optStopOnMove.setBooleanValue(c.stopOnPlayerMove);
		this.optAutoEat.setBooleanValue(c.autoEat);
		this.optAutoEatThreshold.setIntegerValue(c.autoEatThreshold);
		this.optPlaceDelay.setIntegerValue(c.placeDelay);
		this.optInteractDelay.setIntegerValue(c.interactDelay);
		setStr(this.optLecternPos, posToString(c.lecternPos));
		setStr(this.optSummonButtonPos, posToString(c.summonButtonPos));
		setStr(this.optSendAwayButtonPos, posToString(c.sendAwayButtonPos));
		setStr(this.optDispenserPos, posToString(c.dispenserPos));
		setStr(this.optRegionOrigin, posToString(c.villagerRegionOrigin));
		setStr(this.optRegionDelta, posToString(c.villagerRegionDelta));
		this.optSphereRadius.setIntegerValue(c.villagerSphereRadius);
		this.optGrindstone.setBooleanValue(c.grindstoneEnabled);
		this.optGrindstoneOpenRetries.setIntegerValue(c.grindstoneOpenRetries);
		setStr(this.optGrindstonePos, posToString(c.grindstonePos));
		this.snapshotSphereRadius = this.optSphereRadius.getIntegerValue();
		setStr(this.optCurseDropDir, directionToString(c.curseDropYaw, c.curseDropPitch));
		setStr(this.optCustomCurses, String.join(", ", c.customCurseEnchantments));
		this.snapshotLecternPos = this.optLecternPos.getStringValue();
		this.snapshotSummonPos = this.optSummonButtonPos.getStringValue();
		this.snapshotSendAwayPos = this.optSendAwayButtonPos.getStringValue();
		this.snapshotDispenserPos = this.optDispenserPos.getStringValue();
		this.snapshotRegionOrigin = this.optRegionOrigin.getStringValue();
		this.snapshotRegionDelta = this.optRegionDelta.getStringValue();
		this.snapshotGrindstonePos = this.optGrindstonePos.getStringValue();
		this.snapshotCurseDropDir = this.optCurseDropDir.getStringValue();
		this.snapshotCustomCurses = this.optCustomCurses.getStringValue();
		this.snapshotScope = scopeKeyOf(c);
	}

	private static String scopeKeyOf(TradeMasterConfig c) {
		return c.hasActiveWorldScope()
				? c.activeWorldKey() + "|" + c.activeDimension()
				: "<unbound>";
	}

	private void applyToModel() {
		TradeMasterConfig c = TradeMasterConfig.INSTANCE;
		boolean huntWasOn = c.huntCheaper;
		c.rerollMechanism = optionValue(this.optReroll.getOptionListValue());
		c.detectionMode = optionValue(this.optDetection.getOptionListValue());
		c.nonBookDisposal = optionValue(this.optNonBookDisposal.getOptionListValue());
		c.reserveCheaperTraders = this.optReserveCheaper.getBooleanValue();
		c.minLockEmeralds = this.optMinLockEmeralds.getIntegerValue();
		boolean basisRequested = this.optDiscountedPriceAsSalePrice.getBooleanValue();
		if (basisRequested != c.discountedPriceAsSalePrice && RerollController.isRunning()) {
			this.optDiscountedPriceAsSalePrice.setBooleanValue(c.discountedPriceAsSalePrice);
			chatRed("trademaster.message.price_basis_locked");
		} else {
			boolean turningOff = c.discountedPriceAsSalePrice && !basisRequested;
			c.discountedPriceAsSalePrice = basisRequested;
			if (turningOff) {
				// caps lowered below the vanilla minimum while charged pricing was on are
				// unreachable under base pricing: raise them now (same as the built-in row)
				for (EnchantmentTarget target : c.enabledTargets()) {
					int floor = Math.min(64, c.minimumEditablePrice(target.id(), target.level()));
					if (target.maxPrice() < floor) {
						c.enchantments.put(target.id(), target.withMaxPrice(floor));
					}
				}
			}
		}
		c.compatibleWithVisibleTraders = this.optCompatibleWithVisibleTraders.getBooleanValue();
		c.timeoutEnabled = this.optTimeoutEnabled.getBooleanValue();
		c.timeoutTicks = this.optTimeout.getIntegerValue();
		c.phaseTimeoutsEnabled = this.optPhaseTimeouts.getBooleanValue();
		c.villagerCheckInterval = this.optVillagerCheckInterval.getIntegerValue();
		c.lecternHealGrace = this.optLecternHealGrace.getIntegerValue();
		c.professionHealCapEnabled = this.optProfessionHealCapEnabled.getBooleanValue();
		c.professionHealCap = this.optProfessionHealCap.getIntegerValue();
		c.autoDisableAfterLock = this.optAutoDisable.getBooleanValue();
		boolean huntRequested = this.optHuntCheaper.getBooleanValue();
		c.huntCheaper = huntRequested;
		if (c.autoDisableAfterLock && c.huntCheaper) {
			c.huntCheaper = false;
			if (!huntWasOn) chatRed("trademaster.message.hunt_blocked_by_autodisable");
		}
		if (c.huntCheaper && !huntWasOn && RerollController.isRunning()) {
			c.huntCheaper = false;
			chatRed("trademaster.message.hunt_enable_blocked");
		}
		c.lockMaxRetries = this.optLockMaxRetries.getIntegerValue();
		c.offhandSwapRetries = this.optOffhandSwapRetries.getIntegerValue();
		c.postDispatchBreakRetries = this.optPostDispatchBreakRetries.getIntegerValue();
		c.multiEnchantProtection = this.optMultiEnchantProtection.getBooleanValue();
		c.displayRolls = this.optDisplayRolls.getBooleanValue();
		c.debugLog = this.optDebugLog.getBooleanValue();
		c.namingEnabled = this.optNaming.getBooleanValue();
		c.forceNamePriceOne = this.optForceNamePriceOne.getBooleanValue();
		c.legitMode = this.optLegit.getBooleanValue();
		c.slowMode = this.optSlow.getBooleanValue();
		if (!c.legitMode) c.slowMode = false;
		if (c.slowMode) c.legitMode = true;
		c.tpToVillager = this.optTp.getBooleanValue();
		c.tpToItem = this.optTpItem.getBooleanValue();
		c.safeTp = this.optSafeTp.getBooleanValue();
		c.preventAxeBreaking = this.optProtectAxe.getBooleanValue();
		c.stopOnPlayerMove = this.optStopOnMove.getBooleanValue();
		c.autoEat = this.optAutoEat.getBooleanValue();
		c.autoEatThreshold = this.optAutoEatThreshold.getIntegerValue();
		c.placeDelay = this.optPlaceDelay.getIntegerValue();
		c.interactDelay = this.optInteractDelay.getIntegerValue();
		boolean scopeChanged = !this.snapshotScope.equals(scopeKeyOf(c));
		boolean positionsEdited = !this.snapshotLecternPos.equals(this.optLecternPos.getStringValue())
				|| !this.snapshotSummonPos.equals(this.optSummonButtonPos.getStringValue())
				|| !this.snapshotSendAwayPos.equals(this.optSendAwayButtonPos.getStringValue())
				|| !this.snapshotDispenserPos.equals(this.optDispenserPos.getStringValue())
				|| !this.snapshotRegionOrigin.equals(this.optRegionOrigin.getStringValue())
				|| !this.snapshotRegionDelta.equals(this.optRegionDelta.getStringValue())
				|| !this.snapshotGrindstonePos.equals(this.optGrindstonePos.getStringValue())
				|| this.snapshotSphereRadius != this.optSphereRadius.getIntegerValue();
		if (c.hasActiveWorldScope() && !scopeChanged) {
			applyPosIfEdited(this.optLecternPos, this.snapshotLecternPos, c.lecternPos, v -> c.lecternPos = v, true, true);
			applyPosIfEdited(this.optSummonButtonPos, this.snapshotSummonPos, c.summonButtonPos, v -> c.summonButtonPos = v, true, true);
			applyPosIfEdited(this.optSendAwayButtonPos, this.snapshotSendAwayPos, c.sendAwayButtonPos, v -> c.sendAwayButtonPos = v, true, true);
			applyPosIfEdited(this.optDispenserPos, this.snapshotDispenserPos, c.dispenserPos, v -> c.dispenserPos = v, true, false);
			applyPosIfEdited(this.optRegionOrigin, this.snapshotRegionOrigin, c.villagerRegionOrigin, v -> c.villagerRegionOrigin = v, true, false);
			if (!this.snapshotRegionDelta.equals(this.optRegionDelta.getStringValue())) {
				applyDelta(this.optRegionDelta, c.villagerRegionDelta, v -> c.villagerRegionDelta = v);
			}
			if (this.snapshotSphereRadius != this.optSphereRadius.getIntegerValue()) {
				c.villagerSphereRadius = this.optSphereRadius.getIntegerValue();
			}
			applyPosIfEdited(this.optGrindstonePos, this.snapshotGrindstonePos, c.grindstonePos, v -> c.grindstonePos = v, true, false);
		} else if (positionsEdited) {
			chatRed("trademaster.message.positions_world_only");
		}
		c.grindstoneEnabled = this.optGrindstone.getBooleanValue();
		c.grindstoneOpenRetries = this.optGrindstoneOpenRetries.getIntegerValue();
		if (!this.snapshotCurseDropDir.equals(this.optCurseDropDir.getStringValue())) {
			String text = this.optCurseDropDir.getStringValue();
			if (text == null || text.isBlank()) {
				c.curseDropYaw = null;
				c.curseDropPitch = null;
			} else {
				float[] parsed = parseDirection(text);
				if (parsed != null) {
					c.curseDropYaw = parsed[0];
					c.curseDropPitch = parsed[1];
				}
			}
		}
		if (!this.snapshotCustomCurses.equals(this.optCustomCurses.getStringValue())) {
			c.customCurseEnchantments.clear();
			String text = this.optCustomCurses.getStringValue();
			if (text != null) {
				for (String token : text.split("[,\\s]+")) {
					if (token.isEmpty()) continue;
					ResourceLocation id = TradeMasterConfig.parseId(token);
					if (id != null && !"minecraft".equals(id.getNamespace())) {
						c.customCurseEnchantments.add(id.toString());
					}
				}
			}
		}
		c.save();
		refreshFromModel();
	}

	private static void applyPosIfEdited(ConfigString option, String snapshot, @Nullable BlockPos current,
			java.util.function.Consumer<BlockPos> setter, boolean allowRelative, boolean required) {
		if (snapshot.equals(option.getStringValue())) return;
		applyPos(option, current, setter, allowRelative, required);
	}

	private static void applyPos(ConfigString option, @Nullable BlockPos current,
			java.util.function.Consumer<BlockPos> setter, boolean allowRelative, boolean required) {
		String text = option.getStringValue();
		if (text == null || text.isBlank()) {
			if (!required) setter.accept(null);
			return;
		}
		BlockPos parsed = parsePos(text, allowRelative, true);
		if (parsed != null) {
			setter.accept(parsed);
		} else if (current == null) {
			setter.accept(null);
		}
	}

	private static void applyDelta(ConfigString option, @Nullable BlockPos current,
			java.util.function.Consumer<BlockPos> setter) {
		String text = option.getStringValue();
		if (text == null || text.isBlank()) {
			setter.accept(null);
			return;
		}
		BlockPos parsed = parsePos(text, false, false);
		if (parsed != null
				&& parsed.getX() >= -64 && parsed.getX() <= 64
				&& parsed.getY() >= -64 && parsed.getY() <= 64
				&& parsed.getZ() >= -64 && parsed.getZ() <= 64) {
			setter.accept(parsed);
		} else if (current == null) {
			setter.accept(null);
		}
	}

	@Override
	public void onConfigsChanged() {
		applyToModel();
	}

	@Override
	public void load() {
		boolean basis = TradeMasterConfig.INSTANCE.discountedPriceAsSalePrice;
		boolean hunt = TradeMasterConfig.INSTANCE.huntCheaper;
		ConfigPersistence.load(TradeMasterConfig.INSTANCE);
		WorldScope.sync(Minecraft.getInstance());
		if (RerollController.isRunning()) {
			TradeMasterConfig.INSTANCE.discountedPriceAsSalePrice = basis;
			TradeMasterConfig.INSTANCE.huntCheaper = hunt && TradeMasterConfig.INSTANCE.huntCheaper;
		}
		if (!RerollController.isRunning() && !this.genericOptions.isEmpty()) {
			refreshFromModel();
		}
	}

	@Override
	public void save() {
		TradeMasterConfig.INSTANCE.save();
	}

	private static void chatRed(String key) {
		Minecraft client = Minecraft.getInstance();
		Component message = McText.literal("[Trade Master] ")
				.append(McText.translatable(key).withStyle(ChatFormatting.RED));
		if (client.player != null) {
			McPlayer.sendSystemMessage(client.player, message);
		} else {
			// Mod Menu opens this screen on the title screen too; there is no chat there
			TradeMasterClient.LOGGER.warn("Trade Master settings: {}", key);
			McClient.showToast(client, McText.literal("Trade Master"), message);
		}
	}

	private static String posToString(@Nullable BlockPos pos) {
		return pos == null ? "" : pos.getX() + "," + pos.getY() + "," + pos.getZ();
	}

	private static String directionToString(@Nullable Float yaw, @Nullable Float pitch) {
		if (yaw == null || pitch == null) return "";
		return trimAngle(yaw) + "," + trimAngle(pitch);
	}

	private static String trimAngle(float value) {
		return value == Math.rint(value) ? String.valueOf((int) value) : String.valueOf(value);
	}

	private static float @Nullable [] parseDirection(String text) {
		String[] parts = text.trim().split("[,\\s]+");
		if (parts.length != 2) return null;
		try {
			float yaw = Float.parseFloat(parts[0]);
			float pitch = Float.parseFloat(parts[1]);
			if (Float.isNaN(yaw) || Float.isNaN(pitch)) return null;
			if (yaw < -180f || yaw > 180f || pitch < -90f || pitch > 90f) return null;
			return new float[]{yaw, pitch};
		} catch (NumberFormatException e) {
			return null;
		}
	}

	private static @Nullable BlockPos parsePos(String s, boolean allowRelative, boolean worldBounds) {
		if (s == null || s.isBlank()) return null;
		String[] parts = s.trim().split("[,\\s]+");
		if (parts.length != 3) return null;
		Minecraft client = Minecraft.getInstance();
		BlockPos base = client.player != null ? client.player.blockPosition() : null;
		long[] coords = new long[3];
		for (int i = 0; i < 3; i++) {
			String part = parts[i].trim();
			try {
				if (part.startsWith("~")) {
					if (!allowRelative || base == null) return null;
					long offset = part.length() == 1 ? 0 : Long.parseLong(part.substring(1));
					coords[i] = (i == 0 ? base.getX() : i == 1 ? base.getY() : base.getZ()) + offset;
				} else {
					coords[i] = Long.parseLong(part);
				}
			} catch (NumberFormatException e) {
				return null;
			}
		}
		if (coords[0] < Integer.MIN_VALUE || coords[0] > Integer.MAX_VALUE
				|| coords[1] < Integer.MIN_VALUE || coords[1] > Integer.MAX_VALUE
				|| coords[2] < Integer.MIN_VALUE || coords[2] > Integer.MAX_VALUE) return null;
		if (worldBounds) {
			if (coords[0] < -30_000_000L || coords[0] > 30_000_000L
					|| coords[2] < -30_000_000L || coords[2] > 30_000_000L) return null;
			int minY;
			int height;
			if (client.level != null) {
				minY = client.level.dimensionType().minY();
				height = client.level.dimensionType().height();
			} else {
				minY = -2048;
				height = 4096;
			}
			if (coords[1] < minY || coords[1] >= (long) minY + height) return null;
		}
		return new BlockPos((int) coords[0], (int) coords[1], (int) coords[2]);
	}

	private class ConfigGui extends GuiConfigsBase {
		ConfigGui(Screen parent) {
			super(10, 50, TradeMasterClient.MOD_ID, parent, "trademaster.malilib.title");
		}

		@Override
		public List<ConfigOptionWrapper> getConfigs() {
			return ConfigOptionWrapper.createFor(new ArrayList<>(getGenericOptions()));
		}
	}
}
