package dev.trademaster.compat;

import net.minecraft.world.item.trading.MerchantOffer;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Method;

/**
 * Server-side trade previews: a villager's still-locked FUTURE offers shown in the
 * merchant screen. They must never be matched or purchased. Known mechanisms:
 * - client menu wrappers (VisibleTraders): bypassed by reading the trader's real list;
 * - future offers emitted with maxUses=0 (Villager Trade Preview datapack/Fabric and
 *   ports of it): they are out of stock and therefore untradeable;
 * - normal offers gated by an unlock level (Trade Peek): its client state carries the
 *   per-offer unlock level, compared against the villager's current level here.
 */
public final class PreviewCompat {

	private static boolean peekChecked = false;
	private static @Nullable Method peekLevels = null;
	private static boolean peekLogged = false;

	/** True when an offer only previews a trade unlocked at a later villager level.
	 * Out-of-stock offers are NOT previews: a used-up real offer (or maxUses=0 preview)
	 * must stay classified as out-of-stock so callers can tell a locked future trade
	 * from a sold-out one. */
	public static boolean isPreview(MerchantOffer offer, int index, int containerId, int traderLevel) {
		return levelLocked(index, containerId, traderLevel);
	}

	/** Trade Peek is present (its client state class is loaded). */
	public static boolean tradePeekLoaded() {
		return peekLevels() != null;
	}

	/** The per-offer unlock levels for this container have been synced. */
	public static boolean levelsReady(int containerId) {
		int[] levels = levelsFor(containerId);
		if (levels == null || levels.length == 0) return false;
		if (!peekLogged) {
			peekLogged = true;
			dev.trademaster.TradeMasterClient.LOGGER.info("Trade Peek detected; level-gated preview offers are ignored for matching and locking");
		}
		return true;
	}

	private static boolean levelLocked(int index, int containerId, int traderLevel) {
		if (traderLevel < 0) return false;
		int[] levels = levelsFor(containerId);
		if (levels == null || index < 0 || index >= levels.length) return false;
		return levels[index] > traderLevel;
	}

	private static int[] levelsFor(int containerId) {
		Method method = peekLevels();
		if (method == null) return null;
		try {
			Object levels = method.invoke(null, containerId);
			return levels instanceof int[] array ? array : null;
		} catch (ReflectiveOperationException | RuntimeException e) {
			return null;
		}
	}

	private static @Nullable Method peekLevels() {
		if (!peekChecked) {
			peekChecked = true;
			try {
				Class<?> state = Class.forName("realmikoto.tradepeek.client.TradePeekClientState");
				peekLevels = state.getMethod("levelsFor", int.class);
			} catch (ClassNotFoundException | NoSuchMethodException | LinkageError ignored) {
				peekLevels = null;
			}
		}
		return peekLevels;
	}

	private PreviewCompat() {}
}
