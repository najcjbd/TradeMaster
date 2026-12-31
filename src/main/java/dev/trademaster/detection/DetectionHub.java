package dev.trademaster.detection;

import dev.trademaster.config.DetectionMode;
import dev.trademaster.config.TradeMasterConfig;
import dev.trademaster.compat.PreviewCompat;
import dev.trademaster.compat.McRegistry;
import dev.trademaster.compat.McEnchantments;
import dev.trademaster.compat.McItem;
import dev.trademaster.matching.OfferCosts;
import net.minecraft.client.Minecraft;
import net.minecraft.world.inventory.MerchantMenu;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.EnchantmentHelper;
import net.minecraft.world.item.trading.Merchant;
import net.minecraft.world.item.trading.MerchantOffer;
import net.minecraft.world.item.trading.MerchantOffers;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.function.Consumer;

/**
 * Combines the two detection channels:
 * - PACKET: the {@code ClientboundMerchantOffersPacket} intercepted on the
 *   wire (LibrarianTradeFinder style; the merchant screen is cancelled).
 * - EVENT: the opened {@link MerchantMenu} observed through container
 *   initialize + offers-updated events (LPCTools style, mask == 3).
 * - BOTH: both channels must deliver a consistent snapshot.
 *
 * Mixins feed data through the static methods; only one check can be armed
 * at a time.
 */
public final class DetectionHub {

	private static final int DEFAULT_TIMEOUT_TICKS = 400;
	private static final long POST_DISARM_SUPPRESS_NANOS = 2_000_000_000L;

	// volatile: armed is read on the network thread by ConnectionMixin; the
	// intercept flag lives on the hub itself so a single volatile write publishes
	// both — a flag written after the hub reference could be missed by the reader
	private static volatile @Nullable DetectionHub armed = null;
	/** B2 defence: duplicate interact packets can open a second merchant screen after
	 * the first delivery disarmed us; keep suppressing MERCHANT open packets briefly. */
	private static volatile long suppressMerchantScreensUntilNanos = 0L;
	/** Container id of the most recently suppressed merchant screen. While a new
	 * check's own suppressed screen has not bound expectedContainerId yet, a late
	 * offers packet from THIS container is a leftover of the previous check and
	 * must not be delivered as the new check's result. */
	private static volatile int lastSuppressedContainerId = -1;

	private final DetectionMode mode;
	private final @Nullable Merchant expectedTrader;
	private final Consumer<OfferSnapshot> onResult;
	private final Consumer<String> onFail;
	/** PACKET mode: merchant screen opens are suppressed for this check. */
	private final boolean interceptScreens;

	private boolean gotPacket = false;
	private boolean gotEvent = false;
	private @Nullable MerchantOffers packetOffers = null;
	private @Nullable MerchantMenu eventMenu = null;
	private int eventMask = 0;
	private int ticksArmed = 0;
	/** Wall-clock arm time: late offers packets (>3s) are refused regardless of
	 * channel — an RTT-scale answer never takes that long, and ticksArmed only
	 * advances on client ticks, which stall when the client hangs. */
	private final long armedAtNanos = System.nanoTime();
	/** PACKET channel: containerId of the most recently suppressed merchant screen —
	 * our own interact's answer (latest wins: a duplicate interact can open a second
	 * screen, and its offers are the ones still in flight). Offers packets for any
	 * other container are not ours. */
	private int expectedContainerId = -1;
	/** A snapshot whose delivery waits (briefly) for Trade Peek's unlock-level sync. */
	private @Nullable OfferSnapshot deferred = null;
	private int deferredTicks = 0;

	private DetectionHub(DetectionMode mode, boolean interceptScreens, @Nullable Merchant expectedTrader,
			Consumer<OfferSnapshot> onResult, Consumer<String> onFail) {
		this.mode = mode;
		this.interceptScreens = interceptScreens;
		this.expectedTrader = expectedTrader;
		this.onResult = onResult;
		this.onFail = onFail;
	}

	/** Arms the hub for one check. NOTE: {@code expectedTrader} is currently UNUSED — the event
	 * channel's menu cannot be tied to a villager entity (a client merchant menu wraps a
	 * {@code ClientSideMerchant}), so it is kept only for a future identity check. */
	public static void arm(DetectionMode mode, boolean interceptScreen, @Nullable Merchant expectedTrader,
			Consumer<OfferSnapshot> onResult, Consumer<String> onFail) {
		// single volatile write: the hub and its intercept flag are published together
		armed = new DetectionHub(mode, interceptScreen, expectedTrader, onResult, onFail);
	}

	public static void disarm() {
		DetectionHub hub = armed;
		if (hub != null && hub.interceptScreens) {
			suppressMerchantScreensUntilNanos = System.nanoTime() + POST_DISARM_SUPPRESS_NANOS;
		}
		armed = null;
	}

	/** Drops the residual suppression window left by {@link #disarm}. The LOCK
	 * phase re-opens the merchant menu on purpose right after a delivery, and a
	 * stopped pipeline must not swallow the player's own merchant screens. */
	public static void clearPostDisarmSuppression() {
		suppressMerchantScreensUntilNanos = 0L;
	}

	/** New connection/login: server container-id counters restart, so the stale-packet
	 * anchor must be forgotten here (not on every disarm/clear). */
	public static void resetSession() {
		armed = null;
		suppressMerchantScreensUntilNanos = 0L;
		lastSuppressedContainerId = -1;
	}

	/** One consistent read of the merchant-screen policy. The hub and the
	 * suppress decision come from the SAME {@code armed} snapshot: with two
	 * separate reads a disarm/re-arm in between could cancel a stale screen
	 * while binding the NEW hub's expectedContainerId to it, making that hub
	 * reject its own offers packet once. */
	public record ScreenInterception(@Nullable DetectionHub hub, boolean suppress) {}

	public static ScreenInterception screenInterception() {
		DetectionHub hub = armed;
		if (hub != null && hub.interceptScreens) return new ScreenInterception(hub, true);
		return new ScreenInterception(null, System.nanoTime() < suppressMerchantScreensUntilNanos);
	}

	// ---- mixin feeds -------------------------------------------------------

	public static void onOffersPacket(MerchantOffers offers, int containerId, int villagerLevel) {
		DetectionHub hub = armed;
		if (hub == null) return;
		Minecraft.getInstance().execute(() -> hub.feedPacket(offers, containerId, villagerLevel));
	}

	/** PACKET channel: a merchant screen open was suppressed; the latest one is the
	 * answer to our own interact (a duplicate interact can open a second screen
	 * whose offers are the ones still in flight) and fixes the expected container id.
	 *
	 * @param hub the hub captured by {@link #screenInterception()} when the packet
	 * ARRIVED; null means nothing was armed then, so only the static leftover
	 * marker is set. */
	public static void onMerchantScreenSuppressed(@Nullable DetectionHub hub, int containerId) {
		// a STALE hub (disarmed, or replaced by a later re-arm) must not act: disarm() clears
		// the marker on purpose, and re-writing a stale one would make the NEXT check (with no
		// bound anchor) refuse a legitimate offers packet. hub == null is NOT that case —
		// nothing was armed when the screen arrived, so there is no stale hub to guard against
		// and the leftover marker is still recorded (see @param) for a future check.
		if (hub != null && armed != hub) return;
		lastSuppressedContainerId = containerId;
		if (hub != null) hub.expectedContainerId = containerId;
	}

	public static void onMerchantMenuOpened(MerchantMenu menu) {
		DetectionHub hub = armed;
		if (hub == null) return;
		hub.eventMask |= 1;
		hub.eventMenu = menu;
		hub.tryDeliverEvent();
	}

	public static void onMerchantMenuOffersUpdated(MerchantMenu menu) {
		DetectionHub hub = armed;
		if (hub == null) return;
		hub.eventMask |= 2;
		hub.eventMenu = menu;
		hub.tryDeliverEvent();
	}

	// ---- per-check logic ---------------------------------------------------

	private void feedPacket(MerchantOffers offers, int containerId, int villagerLevel) {
		if (this.gotPacket) return;
		// an offers packet arriving >3s after arming cannot be our own interact's
		// answer (that is RTT-scale) on ANY channel: it is a different villager's
		// trade or a stale leftover, never this check's result
		if (System.nanoTime() - this.armedAtNanos > 3_000_000_000L) return;
		// a stray offers packet for a different container (leftover menu, another
		// villager) must not be consumed as this check's result
		if (this.eventMenu != null) {
			if (containerId != this.eventMenu.containerId) return;
		} else if (this.expectedContainerId >= 0) {
			if (containerId != this.expectedContainerId) return;
		} else {
			// anchor not bound yet (no suppressed screen since arm): refuse the
			// previous check's suppressed container — its offers packet can arrive
			// late under lag and would otherwise be delivered as this check's
			// result — and otherwise only accept a packet matching the merchant
			// menu the player actually has open
			if (containerId == lastSuppressedContainerId) return;
			Minecraft mc = Minecraft.getInstance();
			if (mc.player != null && mc.player.containerMenu instanceof MerchantMenu open
					&& containerId != open.containerId) {
				return;
			}
		}
		this.gotPacket = true;
		this.packetOffers = offers;
		if (this.mode == DetectionMode.PACKET) {
			deliver(new OfferSnapshot(offers, containerId, villagerLevel > 0 ? villagerLevel : expectedTraderLevel()));
		} else {
			tryDeliverBoth();
		}
	}

	private void tryDeliverEvent() {
		if (this.gotEvent || this.eventMask != 3 || this.eventMenu == null) return;
		// the same 3s wall-clock window the packet channel enforces: an answer that
		// arrives later is a foreign/stale menu. tick() enforces it too, but tick is
		// skipped while paused or sneaking, so the event path must check it itself.
		if (System.nanoTime() - this.armedAtNanos > 3_000_000_000L) return;
		// NOTE: the event channel only exposes the MENU, and a client merchant menu wraps a
		// ClientSideMerchant (which holds no villager reference), so the opening cannot be tied
		// to the villager this check armed for: any menu that arrives is accepted. A foreign
		// menu is bounded instead by the LOCK phase, which re-interacts the session villager and
		// refuses a drifted offer (see RerollController). expectedTrader is kept for a future
		// identity check.
		this.gotEvent = true;
		if (this.mode == DetectionMode.EVENT) {
			OfferSnapshot event = eventSnapshot();
			if (event == null) {
				fail("event channel produced no merchant");
				return;
			}
			deliver(event);
		} else {
			tryDeliverBoth();
		}
	}

	private void tryDeliverBoth() {
		if (this.mode != DetectionMode.BOTH) return;
		if (!this.gotPacket || !this.gotEvent) return;
		OfferSnapshot event = eventSnapshot();
		if (event == null) {
			fail("event channel produced no merchant");
			return;
		}
		if (!offersMatch(this.packetOffers, event.offers())) {
			fail("packet and event snapshots disagree");
			return;
		}
		deliver(event);
	}

	/** The event channel opens for ANY merchant the player trades with, and its menu
	 * wraps a freshly constructed ClientSideMerchant that carries no position or
	 * identity — it cannot be compared against the session villager entity, so this
	 * accepts whatever menu the event channel produced. A proximity guess ("the
	 * session villager must be the nearest one") was tried and rejected: on a real rig
	 * a bystander in the staging pen is often nearer, which failed EVERY EVENT/BOTH
	 * check. Consequences per mode: PACKET correlates the containerId and never takes
	 * a menu; BOTH additionally cross-checks {@link #offersMatch}; a pure EVENT check
	 * has NEITHER, so a merchant screen the player (or another mod) opens while a check
	 * is armed would be delivered as this check's result. The last line in every mode
	 * is the LOCK-time fingerprint re-check (slotStillMatches), which refuses to buy
	 * any offer that no longer matches the matched trade. */
	private @Nullable OfferSnapshot eventSnapshot() {
		if (this.eventMenu == null) return null;
		Merchant trader = ((dev.trademaster.mixin.MerchantMenuAccessor) this.eventMenu).getTrader();
		if (trader == null) return null;
		return new OfferSnapshot(trader.getOffers(), this.eventMenu.containerId, this.eventMenu.getTraderLevel());
	}

	private void deliver(OfferSnapshot snapshot) {
		// a late delivery (queued via Minecraft.execute) must not wipe a freshly re-armed hub
		if (armed != this) return;
		// Trade Peek syncs its per-offer unlock levels just after the offers packet.
		// Matching must see them, or a level-locked preview would be taken for a real
		// offer; wait briefly (tick() below), then deliver even without them.
		if (snapshot.traderLevel() >= 0 && snapshot.containerId() >= 0
				&& PreviewCompat.tradePeekLoaded()
				&& !PreviewCompat.levelsReady(snapshot.containerId())) {
			this.deferred = snapshot;
			return;
		}
		finishDeliver(snapshot);
	}

	private void finishDeliver(OfferSnapshot snapshot) {
		if (armed != this) return;
		disarm();
		this.onResult.accept(snapshot);
	}

	/** The target villager's current level: gates the preview offers a server-side
	 * preview mod exposes with normal maxUses (Trade Peek). */
	private int expectedTraderLevel() {
		//? if >=1.21.5 {
		/*return this.expectedTrader instanceof net.minecraft.world.entity.npc.Villager villager
				? villager.getVillagerData().level() : -1;*/
		//?} else {
		return this.expectedTrader instanceof net.minecraft.world.entity.npc.Villager villager
				? villager.getVillagerData().getLevel() : -1;
		//?}
	}

	private void fail(String reason) {
		if (armed != this) return;
		disarm();
		this.onFail.accept(reason);
	}

	/** Called from the controller tick; enforces the timeout window. */
	public static void tick() {
		DetectionHub hub = armed;
		if (hub == null) return;
		hub.ticksArmed++;
		// an ACCEPTED snapshot (both feeds checked the window on receipt) must survive a
		// pause/hitch while the level sync is awaited; expiring it here would turn an
		// in-window answer into a failed check just because no tick ran for 3 seconds
		if (hub.deferred != null) {
			hub.deferredTicks++;
			if (PreviewCompat.levelsReady(hub.deferred.containerId()) || hub.deferredTicks >= 2) {
				OfferSnapshot pending = hub.deferred;
				hub.deferred = null;
				hub.finishDeliver(pending);
			}
			return;
		}
		// the SAME window the packet feed enforces (3s wall clock): a packet arriving
		// after it is discarded there, so the check can never succeed any more — end it
		// now instead of making the controller wait for its own tick counter, which
		// stalls exactly when the wall clock ran ahead (main-thread hitch). This is NOT
		// a configurable phase timeout: with phase timeouts off the alternative would
		// be a permanently hung CHECK_TRADE.
		if (System.nanoTime() - hub.armedAtNanos > 3_000_000_000L) {
			hub.fail("detection window expired");
			return;
		}
		if (!TradeMasterConfig.INSTANCE.phaseTimeoutsEnabled) return;
		if (hub.ticksArmed > DEFAULT_TIMEOUT_TICKS) {
			hub.fail("detection timed out");
		}
	}

	/** Deep-compare two offer lists so a stale or foreign snapshot can never be
	 * delivered as this check's result in BOTH mode: same size, per-offer result
	 * item, every enchantment id+level on enchanted books, and both cost stacks
	 * including their counts (isSameItem ignores count, but the emerald amount
	 * is part of the trade's identity). The last line against cross-villager
	 * confusion remains the LOCK-time fingerprint re-check. */
	private static boolean offersMatch(@Nullable MerchantOffers a, MerchantOffers b) {
		if (a == null || a.size() != b.size()) return false;

		for (int i = 0; i < a.size(); i++) {
			MerchantOffer oa = a.get(i);
			MerchantOffer ob = b.get(i);

			// the result COUNT is part of the offer's identity everywhere else in the
			// pipeline (goods match on result.getCount()), so a channel disagreement
			// on it must be rejected here too
			if (!McItem.sameItemSameComponents(oa.getResult(), ob.getResult())
					|| oa.getResult().getCount() != ob.getResult().getCount()) return false;

			if (oa.getResult().is(Items.ENCHANTED_BOOK)) {
				var enchantmentsA = McEnchantments.of(oa.getResult());
				var enchantmentsB = McEnchantments.of(ob.getResult());
				if (enchantmentsA.size() != enchantmentsB.size()) return false;

				for (var entryA : enchantmentsA.entrySet()) {
					var idA = entryA.getKey().unwrapKey().map(McRegistry::keyId).orElse(null);
					int levelA = entryA.getValue();

					boolean found = false;
					for (var entryB : enchantmentsB.entrySet()) {
						var idB = entryB.getKey().unwrapKey().map(McRegistry::keyId).orElse(null);
						if (idA != null && idB != null && idA.equals(idB) && levelA == entryB.getValue()) {
							found = true;
							break;
						}
					}
					if (!found) return false;
				}
			}

			List<ItemStack> costsA = OfferCosts.slots(oa);
			List<ItemStack> costsB = OfferCosts.slots(ob);
			if (costsA.size() != costsB.size()) return false;
			for (int c = 0; c < costsA.size(); c++) {
				if (!McItem.sameItemSameComponents(costsA.get(c), costsB.get(c))
						|| costsA.get(c).getCount() != costsB.get(c).getCount()) return false;
			}
		}

		return true;
	}
}
