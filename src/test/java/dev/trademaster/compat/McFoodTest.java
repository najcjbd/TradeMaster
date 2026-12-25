package dev.trademaster.compat;

import dev.trademaster.testutil.McTest;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class McFoodTest {

	@BeforeAll
	static void boot() {
		McTest.boot();
	}

	@Test
	void readsFoodValuesAndComparesSaturationAcrossVersions() {
		McFood.FoodValue carrot = McFood.value(McTest.food(Items.GOLDEN_CARROT, 6, 14.4f, false));
		McFood.FoodValue bread = McFood.value(McTest.food(Items.BREAD, 5, 6.0f, false));
		assertNotNull(carrot, "golden carrot must be edible");
		assertNotNull(bread, "bread must be edible");
		assertTrue(carrot.nutrition() > 0, "nutrition must be positive");
		assertTrue(carrot.saturation() > bread.saturation(),
				"golden carrot must report higher restored saturation than bread");
		//? if >=1.20.5 {
		assertNull(McFood.value(McTest.plain(Items.STONE)), "stone is not food");
		//?} else {
		/*assertNull(McFood.value(new ItemStack(Items.STONE)), "stone is not food");*/
		//?}
		assertNull(McFood.value(ItemStack.EMPTY), "empty stack is not food");
	}
}
