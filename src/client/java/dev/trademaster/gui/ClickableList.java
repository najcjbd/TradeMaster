package dev.trademaster.gui;

import net.minecraft.client.input.MouseButtonEvent;

/** Implemented by the tab list widgets so TradeMasterScreen can retry a row
 * activation when a tap did not reach the list through the normal child dispatch
 * (Android touch launchers synthesize press events that can miss the list). */
public interface ClickableList {
	boolean activateAt(MouseButtonEvent event, boolean doubled);

	/** Blur/commit focused edit fields the pointer is not on (deliberate-click semantics). */
	default void blurFieldsOutside(double mouseX, double mouseY) {}
}
