package dev.trademaster.compat;

import dev.trademaster.matching.OfferCosts;
import dev.trademaster.testutil.McTest;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.trading.ItemCost;
import net.minecraft.world.item.trading.MerchantOffer;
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

	@Test
	void offerCostSlotUsesItemCostPredicateForDefaultValuedComponents() {
		ItemStack plain = McTest.plain(Items.BOOK);
		ItemStack altered = McTest.plain(Items.BOOK);
		altered.set(DataComponents.MAX_STACK_SIZE, 1);
		ItemCost cost = new ItemCost(Items.BOOK, 1)
				.withComponents(b -> b.expect(DataComponents.MAX_STACK_SIZE, 64));
		MerchantOffer offer = new MerchantOffer(cost, plain.copy(), 1, 0, 1.0f);
		OfferCosts.CostSlot slot = OfferCosts.chargedCostSlots(offer).get(0);
		assertTrue(slot.accepts(plain));
		assertFalse(slot.accepts(altered));
	}
}
