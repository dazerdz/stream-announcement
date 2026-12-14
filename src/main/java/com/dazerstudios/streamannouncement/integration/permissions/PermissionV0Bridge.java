package com.dazerstudios.streamannouncement.integration.permissions;

import java.util.concurrent.atomic.AtomicBoolean;
import me.lucko.fabric.api.permissions.v0.Permissions;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Isolated optional bridge for {@code fabric-permissions-api-v0}.
 * Uses {@link SharedSuggestionProvider} and {@link Entity} overloads for binary compatibility
 * across versions 0.7.0+, and degrades gracefully on {@link LinkageError}.
 */
final class PermissionV0Bridge {
	private static final Logger LOGGER = LoggerFactory.getLogger("StreamAnnouncement/Permissions");
	private static final AtomicBoolean LINKAGE_BROKEN = new AtomicBoolean(false);

	private PermissionV0Bridge() {
	}

	static PermissionTriState checkSource(CommandSourceStack source, String node) {
		if (source == null || LINKAGE_BROKEN.get()) {
			return PermissionTriState.UNSET;
		}
		try {
			return PermissionTriState.fromFabricTriState(
					Permissions.getPermissionValue((SharedSuggestionProvider) source, node));
		} catch (LinkageError e) {
			disableOnLinkageError(e);
			return PermissionTriState.UNSET;
		}
	}

	static PermissionTriState checkPlayer(ServerPlayer player, String node) {
		if (player == null || LINKAGE_BROKEN.get()) {
			return PermissionTriState.UNSET;
		}
		try {
			return PermissionTriState.fromFabricTriState(
					Permissions.getPermissionValue((Entity) player, node));
		} catch (LinkageError e) {
			disableOnLinkageError(e);
			return PermissionTriState.UNSET;
		}
	}

	private static void disableOnLinkageError(LinkageError e) {
		if (LINKAGE_BROKEN.compareAndSet(false, true)) {
			LOGGER.warn("Incompatible fabric-permissions-api-v0 detected ({}); falling back to v1/vanilla permissions.",
					e.getMessage());
		}
	}
}
