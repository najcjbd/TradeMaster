package dev.trademaster.compat;

import dev.trademaster.TradeMasterClient;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.gui.screens.Screen;
import org.jetbrains.annotations.Nullable;

/**
 * Optional-maLiLib probe. Deliberately free of maLiLib types: the version-specific
 * adapter is only loaded by name once a compatible maLiLib is present.
 *
 * <p>The minimum version comes from this build's own {@code recommends: malilib}
 * metadata (per-node), evaluated by Fabric's predicate. An older maLiLib (or one whose
 * API cannot link) falls back to the built-in settings screen.
 */
public final class MaliLibSupport {

	private static @Nullable Boolean availableCache;
	private static @Nullable Class<?> bootstrapClass;
	private static boolean bootstrapChecked;

	public static boolean available() {
		Boolean cached = availableCache;
		if (cached != null) return cached;
		boolean result = false;
		try {
			if (FabricLoader.getInstance().isModLoaded("malilib")) {
				var installedContainer = FabricLoader.getInstance().getModContainer("malilib");
				var ownContainer = FabricLoader.getInstance().getModContainer(TradeMasterClient.MOD_ID);
				if (installedContainer.isPresent() && ownContainer.isPresent()) {
					var installed = installedContainer.get().getMetadata().getVersion();
					// the mod's own fabric.mod.json carries recommends: malilib >= <node floor>;
					// let Fabric's predicate decide, so every version uses its own minimum
					result = ownContainer.get().getMetadata().getRecommends().stream()
							.filter(dep -> "malilib".equals(dep.getModId()))
							.anyMatch(dep -> dep.matches(installed));
					if (!result) {
						TradeMasterClient.LOGGER.warn(
								"installed maLiLib {} does not satisfy this build's recommends range; using the built-in settings screen",
								installed.getFriendlyString());
					}
				}
			}
		} catch (Throwable t) {
			TradeMasterClient.LOGGER.warn("maLiLib compatibility probe failed; using the built-in settings screen", t);
			result = false;
		}
		availableCache = result;
		return result;
	}

	public static void register() {
		if (!available()) return;
		try {
			bootstrap().getMethod("register").invoke(null);
		} catch (Throwable t) {
			TradeMasterClient.LOGGER.warn("maLiLib early config registration failed", t);
		}
	}

	public static @Nullable Screen createConfigScreen(Screen parent) {
		if (!available()) return null;
		try {
			Object screen = bootstrap().getMethod("createConfigScreen", Screen.class).invoke(null, parent);
			return screen instanceof Screen s ? s : null;
		} catch (Throwable t) {
			TradeMasterClient.LOGGER.warn("maLiLib settings screen unavailable; using the built-in settings screen", t);
			return null;
		}
	}

	public static boolean isConfigScreenOpen() {
		if (!available()) return false;
		try {
			return Boolean.TRUE.equals(bootstrap().getMethod("isConfigScreenOpen").invoke(null));
		} catch (Throwable t) {
			return false;
		}
	}

	private static Class<?> bootstrap() throws ClassNotFoundException {
		if (!bootstrapChecked) {
			bootstrapChecked = true;
			bootstrapClass = Class.forName("dev.trademaster.compat.MaliLibBootstrap");
		}
		if (bootstrapClass == null) throw new ClassNotFoundException("MaliLibBootstrap");
		return bootstrapClass;
	}

	private MaliLibSupport() {}
}
