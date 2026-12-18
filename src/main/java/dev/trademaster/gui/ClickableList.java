package dev.trademaster.gui;

//? if >=26.1 {
/*import net.minecraft.client.input.MouseButtonEvent;*/
//?}

/**
 * Touch-input fallback for the native lists. On Android launchers a finger tap can
 * miss {@link net.minecraft.client.gui.components.AbstractSelectionList}'s own row
 * hit-testing (tabs/buttons still work). The screen retries the click on the active
 * list's entries when the base list did not handle it.
 */
public interface ClickableList {
	//? if >=26.1 {
	/*boolean activateAt(MouseButtonEvent event, boolean doubled);*/
	//?} else {
	boolean activateAt(double mouseX, double mouseY, int button);
	//?}

	/** Blur/commit focused edit fields the pointer is not on (deliberate-click semantics). */
	default void blurFieldsOutside(double mouseX, double mouseY) {}
}
