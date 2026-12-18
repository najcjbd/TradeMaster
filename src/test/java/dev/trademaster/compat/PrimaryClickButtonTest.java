package dev.trademaster.compat;

import net.minecraft.network.chat.Component;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PrimaryClickButtonTest {

	@Test
	void primaryButtonMatchesVanillaClickValidation() throws Exception {
		int primary = McInput.primaryClickButton();
		//? if >=26.1 {
		/*var button = net.minecraft.client.gui.components.Button.builder(Component.empty(), b -> {})
				.bounds(0, 0, 20, 20).build();
		Method valid = net.minecraft.client.gui.components.AbstractWidget.class
				.getDeclaredMethod("isValidClickButton", net.minecraft.client.input.MouseButtonInfo.class);
		valid.setAccessible(true);
		assertTrue((boolean) valid.invoke(button, new net.minecraft.client.input.MouseButtonInfo(primary, 0)));
		assertFalse((boolean) valid.invoke(button, new net.minecraft.client.input.MouseButtonInfo(primary ^ 1, 0)));
		*///?} else {
		assertEquals(0, primary);
		//?}
	}
}
