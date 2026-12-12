package dev.trademaster.compat;

import com.terraformersmc.modmenu.api.ConfigScreenFactory;
import com.terraformersmc.modmenu.api.ModMenuApi;
import dev.trademaster.gui.TradeMasterScreen;
import net.minecraft.client.gui.screens.Screen;

/**
 * Optional Mod Menu entry. Declared only in the Fabric metadata; on a game without
 * Mod Menu the entrypoint is never loaded, so the mod still runs with the V hotkey.
 */
public class ModMenuImpl implements ModMenuApi {
	@Override
	public ConfigScreenFactory<?> getModConfigScreenFactory() {
		// maLiLib is optional: when a compatible copy is installed, Mod Menu opens its
		// config screen; otherwise the built-in six-tab screen is used. The in-game
		// V hotkey keeps opening the built-in screen either way.
		return parent -> {
			Screen maLiLib = MaliLibSupport.createConfigScreen(parent);
			return maLiLib != null ? maLiLib : new TradeMasterScreen(parent);
		};
	}
}
