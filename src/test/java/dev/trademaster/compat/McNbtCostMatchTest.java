package dev.trademaster.compat;

import dev.trademaster.matching.OfferCosts;
import dev.trademaster.testutil.McTest;
//? if >=1.20.5 {
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
//?} else {
/*import net.minecraft.nbt.CompoundTag;*/
//?}
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
//? if >=1.21 {
import net.minecraft.world.item.trading.ItemCost;
import net.minecraft.world.item.trading.MerchantOffer;
//?}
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
		//? if >=1.20.5 {
		ItemStack plain = McTest.plain(Items.BOOK);
		ItemStack renamed = McTest.plain(Items.BOOK);
		renamed.set(DataComponents.CUSTOM_NAME, Component.literal("Tome"));
		ItemStack plainCost = McTest.plain(Items.BOOK);
		ItemStack namedCost = McTest.plain(Items.BOOK);
		namedCost.set(DataComponents.CUSTOM_NAME, Component.literal("Tome"));
		//?} else {
		/*ItemStack plain = new ItemStack(Items.BOOK);
		ItemStack renamed = new ItemStack(Items.BOOK);
		CompoundTag renamedTag = new CompoundTag();
		CompoundTag renamedDisplay = new CompoundTag();
		renamedDisplay.putString("Name", "\"Tome\"");
		renamedTag.put("display", renamedDisplay);
		renamed.setTag(renamedTag);
		ItemStack plainCost = new ItemStack(Items.BOOK);
		ItemStack namedCost = new ItemStack(Items.BOOK);
		CompoundTag namedTag = new CompoundTag();
		CompoundTag namedDisplay = new CompoundTag();
		namedDisplay.putString("Name", "\"Tome\"");
		namedTag.put("display", namedDisplay);
		namedCost.setTag(namedTag);*/
		//?}
		assertTrue(McNbt.matchesCost(plain, plainCost));
		//? if >=1.20.5 {
		assertTrue(McNbt.matchesCost(renamed, plainCost));
		//?} else {
		/*assertFalse(McNbt.matchesCost(renamed, plainCost));*/
		//?}
		assertTrue(McNbt.matchesCost(renamed, namedCost));
		assertFalse(McNbt.matchesCost(plain, namedCost));
	}

	//? if >=1.21 {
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
	//?}
}
