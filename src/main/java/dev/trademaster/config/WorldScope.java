package dev.trademaster.config;

import dev.trademaster.core.RerollController;
import dev.trademaster.gui.TradeMasterScreen;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.ResourceLocation;
import org.jetbrains.annotations.Nullable;

/** Identifies the current world/server + dimension and keeps the live coordinate view
 * bound to that world's profile. Also prompts once per join when an upgraded config has
 * legacy global coordinates waiting to be assigned. */
public final class WorldScope {

	private static boolean promptedLegacyThisJoin = false;

	private WorldScope() {}

	/** Stable world/server key: singleplayer save folder or multiplayer server address. */
	public static @Nullable String worldKey(Minecraft mc) {
		if (mc == null) return null;
		var server = mc.getCurrentServer();
		if (server != null) return "server:" + server.ip;
		var singleplayer = mc.getSingleplayerServer();
		if (singleplayer != null) {
			try {
				// LevelResource.ROOT is ".". getWorldPath(ROOT) yields <save>/., whose
				// raw getFileName() is "."; normalize first to get the save folder name
				java.nio.file.Path root = singleplayer.getWorldPath(
						net.minecraft.world.level.storage.LevelResource.ROOT).normalize();
				java.nio.file.Path name = root.getFileName();
				if (name == null || ".".equals(name.toString()) || name.toString().isEmpty()) {
					java.nio.file.Path dataDir =
							singleplayer.getWorldPath(net.minecraft.world.level.storage.LevelResource.LEVEL_DATA_FILE)
									.normalize().getParent();
					if (dataDir != null) name = dataDir.getFileName();
				}
				if (name != null && !name.toString().isEmpty() && !".".equals(name.toString())) {
					return "sp:" + name;
				}
				return "sp:" + singleplayer.getWorldData().getLevelName();
			} catch (RuntimeException ignored) {
				return "sp:" + singleplayer.getWorldData().getLevelName();
			}
		}
		return null;
	}

	public static @Nullable ResourceLocation dimensionKey(Minecraft mc) {
		if (mc == null || mc.level == null) return null;
		return dev.trademaster.compat.McRegistry.keyId(mc.level.dimension());
	}

	/** Re-binds the live coordinate fields for the world the client is currently in.
	 * Waits for both the world/server key and the level dimension; a loading screen
	 * must never create a dimension-less profile or leak the previous world's coords. */
	public static void sync(Minecraft mc) {
		TradeMasterConfig c = TradeMasterConfig.INSTANCE;
		if (mc == null || mc.level == null) {
			if (c.hasActiveWorldScope()) c.leaveWorldScope();
			return;
		}
		String world = worldKey(mc);
		var dimension = dimensionKey(mc);
		if (world == null || dimension == null) return;
		c.enterWorldScope(world, dimension);
	}

	public static void resetPrompt() {
		promptedLegacyThisJoin = false;
	}

	/** Opens the Settings tab once per joined world while legacy coordinates await a
	 * decision. Never interrupts an active run or another open screen. */
	public static void promptLegacyIfNeeded(Minecraft mc) {
		sync(mc);
		if (mc == null || mc.player == null || mc.level == null) return;
		if (RerollController.isRunning()) return;
		TradeMasterConfig c = TradeMasterConfig.INSTANCE;
		if (!c.hasLegacyPending()) return;
		if (!c.hasActiveWorldScope()) return;
		if (promptedLegacyThisJoin) return;
		if (dev.trademaster.compat.McClient.screen(mc) != null) return;
		promptedLegacyThisJoin = true;
		dev.trademaster.compat.McClient.setScreen(mc,
				new TradeMasterScreen(null, TradeMasterScreen.Tab.SETTINGS));
	}
}
