package dev.trademaster.compat;

import dev.trademaster.config.MaliLibAdapter;
import net.minecraft.client.gui.screens.Screen;

/** The only class that links the version-specific maLiLib adapter. Loaded by name from
 * {@link MaliLibSupport} so a game without maLiLib never resolves it. */
public final class MaliLibBootstrap {

	public static void register() {
		MaliLibAdapter.register();
	}

	public static Screen createConfigScreen(Screen parent) {
		MaliLibAdapter.register();
		return MaliLibAdapter.INSTANCE.screen(parent);
	}

	public static boolean isConfigScreenOpen() {
		return MaliLibAdapter.isConfigScreenOpen();
	}

	private MaliLibBootstrap() {}
}
