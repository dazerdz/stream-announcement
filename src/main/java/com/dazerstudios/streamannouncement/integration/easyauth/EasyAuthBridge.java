package com.dazerstudios.streamannouncement.integration.easyauth;

import net.minecraft.server.level.ServerPlayer;
import xyz.nikitacartes.easyauth.interfaces.PlayerAuth;

/**
 * Isolated bridge for EasyAuth 3.5.3. Loaded strictly when {@code isModLoaded("easyauth")} is true.
 */
final class EasyAuthBridge {
	private EasyAuthBridge() {
	}

	static boolean isAuthenticated(ServerPlayer player) {
		return player instanceof PlayerAuth auth && auth.easyAuth$isAuthenticated();
	}
}
