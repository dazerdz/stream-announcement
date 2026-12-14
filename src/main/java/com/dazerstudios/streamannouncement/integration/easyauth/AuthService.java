package com.dazerstudios.streamannouncement.integration.easyauth;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.level.ServerPlayer;

/**
 * Authentication facade supporting vanilla/online-mode and hybrid EasyAuth servers.
 */
public final class AuthService {
	private final boolean easyAuthLoaded;

	public AuthService() {
		this(FabricLoader.getInstance().isModLoaded("easyauth"));
	}

	public AuthService(boolean easyAuthLoaded) {
		this.easyAuthLoaded = easyAuthLoaded;
	}

	public boolean isEasyAuthLoaded() {
		return this.easyAuthLoaded;
	}

	public boolean isAuthenticated(ServerPlayer player) {
		if (player == null) {
			return false;
		}
		if (!this.easyAuthLoaded) {
			return true;
		}
		return EasyAuthBridge.isAuthenticated(player);
	}
}
