package dev.trademaster.compat;

import net.minecraft.client.gui.components.EditBox;

/** EditBox value helpers. */
public final class McEditBox {

	/** Sets a value without leaving an unfocused field scrolled past its left edge.
	 * {@code EditBox.setValue} moves the caret to the end and scrolls using the box's
	 * CURRENT width; fields created at a placeholder width and resized during layout
	 * otherwise keep that scroll offset and render their leading characters clipped. */
	public static void setValue(EditBox field, String value) {
		if (!value.equals(field.getValue())) field.setValue(value);
		if (!field.isFocused()) field.setCursorPosition(0);
	}

	private McEditBox() {}
}
