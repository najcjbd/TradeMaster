package dev.trademaster.compat;

import net.minecraft.world.item.ItemStack;
import org.jetbrains.annotations.Nullable;

/** Food properties from the 1.21+ data component (saturation is the absolute gain). */
public final class McFood {

	public record FoodValue(int nutrition, float saturation, boolean canAlwaysEat) {}

	public static @Nullable FoodValue value(ItemStack stack) {
		if (stack == null || stack.isEmpty()) return null;
		net.minecraft.world.food.FoodProperties props =
				stack.get(net.minecraft.core.component.DataComponents.FOOD);
		if (props == null) return null;
		return new FoodValue(props.nutrition(), props.saturation(), props.canAlwaysEat());
	}

	public static boolean isFood(ItemStack stack) {
		return value(stack) != null;
	}

	private McFood() {}
}
