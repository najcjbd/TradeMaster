package dev.trademaster.config;

import com.google.gson.JsonObject;
import net.minecraft.client.gui.screens.Screen;

/**
 * The only class that links against maLiLib/adapter types. It is loaded by
 * {@link MaliLibSupport} via reflection only after {@code available()} is true, so a
 * vanilla loader never resolves maLiLib or {@link MaliLibAdapter} (whose supertypes
 * include maLiLib's GuiBase).
 */
public final class MaliLibBootstrap {

	public static boolean register() {
		// "recommends" does not order mod initialization; register from maLiLib's
		// own init-done callback instead.
		fi.dy.masa.malilib.event.InitializationHandler.getInstance()
				.registerInitializationHandler(MaliLibAdapter::register);
		return true;
	}

	public static boolean isRegistered() {
		return MaliLibAdapter.isRegistered();
	}

	public static Screen createConfigScreen(Screen parent) {
		// opening the maLiLib screen before the init callback ran (or after a failed
		// registration) would lose edits on close; register idempotently first
		MaliLibAdapter.register();
		if (!MaliLibAdapter.isRegistered()) return null;
		return MaliLibAdapter.INSTANCE.get(parent);
	}

	public static JsonObject writeHotkeys() {
		return MaliLibAdapter.writeHotkeys();
	}

	public static void readHotkeys(JsonObject hotkeys) {
		MaliLibAdapter.readHotkeys(hotkeys);
	}

	public static String startStopKeys() {
		if (!MaliLibAdapter.isRegistered()) return null;
		return MaliLibAdapter.HOTKEY_START_STOP.getKeybind().getKeysDisplayString();
	}

	public static String pickPositionKeys() {
		if (!MaliLibAdapter.isRegistered()) return null;
		return MaliLibAdapter.HOTKEY_PICK_POSITION.getKeybind().getKeysDisplayString();
	}

	public static boolean isConfigScreenOpen() {
		return MaliLibAdapter.isConfigScreenOpen();
	}

	private MaliLibBootstrap() {}
}
