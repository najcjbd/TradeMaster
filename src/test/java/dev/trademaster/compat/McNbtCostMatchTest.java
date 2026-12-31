package dev.trademaster.compat;

import dev.trademaster.testutil.McTest;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class McNbtCostMatchTest {

	@BeforeAll
	static void boot() {
		McTest.boot();
	}

	@Test
	void extraComponentsAreAcceptedButRequiredComponentsMustMatch() {
		ItemStack plain = McTest.plain(Items.BOOK);
		ItemStack renamed = McTest.plain(Items.BOOK);
		renamed.set(DataComponents.CUSTOM_NAME, Component.literal("Tome"));
		ItemStack plainCost = McTest.plain(Items.BOOK);
		ItemStack namedCost = McTest.plain(Items.BOOK);
		namedCost.set(DataComponents.CUSTOM_NAME, Component.literal("Tome"));
		assertTrue(McNbt.matchesCost(plain, plainCost));
		assertTrue(McNbt.matchesCost(renamed, plainCost));
		assertTrue(McNbt.matchesCost(renamed, namedCost));
		assertFalse(McNbt.matchesCost(plain, namedCost));
	}
}
