package dev.trademaster.detection;

import net.minecraft.world.item.trading.MerchantOffers;

/** One observation of the villager's current trade list. */
public record OfferSnapshot(MerchantOffers offers, int containerId, int traderLevel) {
	// the EVENT channel hands us the villager's LIVE offer list, which the
	// server can rewrite on restock/profession change; copy so the snapshot
	// stays valid even if it is consumed a tick later than today (R20-12)
	public OfferSnapshot {
		offers = dev.trademaster.compat.McTrade.copyOffers(offers);
	}

	public OfferSnapshot(MerchantOffers offers) {
		this(offers, -1, -1);
	}

	/** A preview of a still-locked future trade (see {@link dev.trademaster.compat.PreviewCompat}). */
	public boolean isPreview(int index) {
		return index >= 0 && index < this.offers.size()
				&& dev.trademaster.compat.PreviewCompat.isPreview(
						this.offers.get(index), index, this.containerId, this.traderLevel);
	}
}
