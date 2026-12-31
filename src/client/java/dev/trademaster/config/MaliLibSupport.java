package dev.trademaster.config;

import com.google.gson.JsonObject;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.gui.screens.Screen;
import org.jetbrains.annotations.Nullable;


/**
 * Loads the maLiLib bridge only when maLiLib is installed. This class itself has NO
 * maLiLib or adapter references in its constant pool: those live in
 * {@link MaliLibBootstrap}, loaded by name only when {@link #available()} is true.
 * Without this split the verifier resolves MaliLibAdapter (whose supertypes include
 * maLiLib's GuiBase) even on a vanilla loader, crashing the client.
 */
public final class MaliLibSupport {

	private static @Nullable Boolean availableCache;
	private static @Nullable Class<?> bridgeClass;
	private static final java.util.Map<String, java.lang.reflect.Method> BRIDGE_METHODS =
			new java.util.HashMap<>();
	/** Methods whose reflection/bridge invocation already failed: log once, then stay off
	 * (hotkeysActive() is called every client tick and must not spam/retry). */
	private static final java.util.Set<String> FAILED_BRIDGE_METHODS = new java.util.HashSet<>();

	public static boolean available() {
		if (availableCache != null) return availableCache;
		boolean result;
		if (!FabricLoader.getInstance().isModLoaded("malilib")) {
			result = false;
		} else {
			var container = FabricLoader.getInstance().getModContainer("malilib");
			if (container.isEmpty()) {
				result = false;
			} else {
				try {
					result = container.get().getMetadata().getVersion()
							.compareTo(net.fabricmc.loader.api.Version.parse("0.29.3")) >= 0;
				} catch (net.fabricmc.loader.api.VersionParsingException e) {
					result = false;
				}
			}
		}
		availableCache = result;
		return result;
	}

	/** Attempts to install the maLiLib bridge; true only when the bridge call
	 * succeeded (the native key fallback stays active otherwise). */
	public static boolean register() {
		return Boolean.TRUE.equals(invoke("register"));
	}

	/** True once MaliLibAdapter.register() actually completed inside maLiLib. */
	public static boolean hotkeysActive() {
		return available() && Boolean.TRUE.equals(invoke("isRegistered"));
	}

	public static @Nullable Screen createConfigScreen(Screen parent) {
		return invoke("createConfigScreen", new Class<?>[]{Screen.class}, parent) instanceof Screen screen
				? screen : null;
	}

	public static JsonObject writeHotkeys() {
		return invoke("writeHotkeys") instanceof JsonObject hotkeys ? hotkeys : new JsonObject();
	}

	public static void readHotkeys(@Nullable JsonObject hotkeys) {
		if (hotkeys != null) invoke("readHotkeys", new Class<?>[]{JsonObject.class}, hotkeys);
	}

	public static String startStopKeys() {
		Object result = invoke("startStopKeys");
		if (result instanceof String keys) return keys;
		var key = dev.trademaster.TradeMaster.getStartStopKey();
		return key == null ? "-" : key.getTranslatedKeyMessage().getString();
	}

	public static String pickPositionKeys() {
		Object result = invoke("pickPositionKeys");
		if (result instanceof String keys) return keys;
		var key = dev.trademaster.TradeMaster.getPickPositionKey();
		return key == null ? "-" : key.getTranslatedKeyMessage().getString();
	}

	public static boolean isConfigScreenOpen() {
		return invoke("isConfigScreenOpen") instanceof Boolean open && open;
	}

	private static @Nullable Object invoke(String method, Class<?>[] parameterTypes, Object... args) {
		if (!available()) return null;
		String key = method + java.util.Arrays.toString(parameterTypes);
		if (FAILED_BRIDGE_METHODS.contains(key)) return null;
		try {
			java.lang.reflect.Method cached = BRIDGE_METHODS.get(key);
			if (cached == null) {
				if (bridgeClass == null) bridgeClass = Class.forName("dev.trademaster.config.MaliLibBootstrap");
				cached = bridgeClass.getMethod(method, parameterTypes);
				BRIDGE_METHODS.put(key, cached);
			}
			return cached.invoke(null, args);
		} catch (Throwable t) {
			// an API drift or failed class init in maLiLib must degrade to the built-in
			// screen, never crash the client during init; remember it so the per-tick
			// hotkeysActive() probe does not repeat/lookup/log the failure forever
			FAILED_BRIDGE_METHODS.add(key);
			dev.trademaster.TradeMaster.LOGGER.error("maLiLib bridge call {} failed", method, t);
			return null;
		}
	}

	private static @Nullable Object invoke(String method) {
		return invoke(method, new Class<?>[0]);
	}

	private MaliLibSupport() {}
}
