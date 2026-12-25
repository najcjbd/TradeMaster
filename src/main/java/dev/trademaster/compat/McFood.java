package dev.trademaster.compat;

import net.minecraft.world.item.ItemStack;
import org.jetbrains.annotations.Nullable;

/** Version-gated food properties. 1.21.1 moved food to DataComponents.FOOD, where the
 * saturation value is already the absolute saturation gained (the old properties held a
 * modifier that had to be multiplied by 2 * nutrition). */
public final class McFood {

	public record FoodValue(int nutrition, float saturation, boolean canAlwaysEat) {}

	public static @Nullable FoodValue value(ItemStack stack) {
		if (stack == null || stack.isEmpty()) return null;
		//? if >=1.21.1 {
		net.minecraft.world.food.FoodProperties props =
				stack.get(net.minecraft.core.component.DataComponents.FOOD);
		if (props == null) return null;
		return new FoodValue(props.nutrition(), props.saturation(), props.canAlwaysEat());
		//?} else {
		/*if (!stack.getItem().isEdible()) return null;
		net.minecraft.world.food.FoodProperties props = stack.getItem().getFoodProperties();
		if (props == null) return null;
		return new FoodValue(props.getNutrition(),
				props.getNutrition() * props.getSaturationModifier() * 2.0f,
				props.canAlwaysEat());*/
		//?}
	}

	public static boolean isFood(ItemStack stack) {
		return value(stack) != null;
	}

	private McFood() {}
}
