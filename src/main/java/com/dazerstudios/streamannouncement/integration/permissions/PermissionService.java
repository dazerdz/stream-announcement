package com.dazerstudios.streamannouncement.integration.permissions;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;

/**
 * Runtime permission service delegating to native {@code fabric-permission-api-v1},
 * optional {@code fabric-permissions-api-v0}, and vanilla fallbacks.
 */
public final class PermissionService {
	private final boolean hasV0Api;

	public PermissionService() {
		this(FabricLoader.getInstance().isModLoaded("fabric-permissions-api-v0"));
	}

	public PermissionService(boolean hasV0Api) {
		this.hasV0Api = hasV0Api;
	}

	public boolean hasAdminPermission(CommandSourceStack source) {
		return PermissionEvaluator.hasAdminPermission(lookupForSource(source), isVanillaAdmin(source));
	}

	public boolean hasAdminReloadPermission(CommandSourceStack source) {
		return PermissionEvaluator.hasAdminReloadPermission(lookupForSource(source), isVanillaAdmin(source));
	}

	public boolean hasAdminCheckPermission(CommandSourceStack source) {
		return PermissionEvaluator.hasAdminCheckPermission(lookupForSource(source), isVanillaAdmin(source));
	}

	public boolean hasUsePermission(CommandSourceStack source, boolean requireWhitelist, boolean isWhitelisted) {
		return PermissionEvaluator.hasUsePermission(lookupForSource(source), requireWhitelist, isWhitelisted);
	}

	public boolean hasUsePermission(ServerPlayer player, boolean requireWhitelist, boolean isWhitelisted) {
		return PermissionEvaluator.hasUsePermission(lookupForPlayer(player), requireWhitelist, isWhitelisted);
	}

	public boolean canAccessRootCommand(CommandSourceStack source, boolean requireWhitelist, boolean isWhitelisted) {
		return PermissionEvaluator.canAccessRootCommand(
				lookupForSource(source), isVanillaAdmin(source), requireWhitelist, isWhitelisted);
	}

	private PermissionEvaluator.TriStateLookup lookupForSource(CommandSourceStack source) {
		return new PermissionEvaluator.TriStateLookup() {
			@Override
			public PermissionTriState checkV1(Identifier id) {
				return PermissionTriState.fromFabricTriState(source.checkPermission(id));
			}

			@Override
			public PermissionTriState checkV0(String node) {
				return PermissionService.this.hasV0Api
						? PermissionV0Bridge.checkSource(source, node)
						: PermissionTriState.UNSET;
			}
		};
	}

	private PermissionEvaluator.TriStateLookup lookupForPlayer(ServerPlayer player) {
		return new PermissionEvaluator.TriStateLookup() {
			@Override
			public PermissionTriState checkV1(Identifier id) {
				return PermissionTriState.fromFabricTriState(player.checkPermission(id));
			}

			@Override
			public PermissionTriState checkV0(String node) {
				return PermissionService.this.hasV0Api
						? PermissionV0Bridge.checkPlayer(player, node)
						: PermissionTriState.UNSET;
			}
		};
	}

	private static boolean isVanillaAdmin(CommandSourceStack source) {
		return Commands.hasPermission(Commands.LEVEL_ADMINS).test(source);
	}
}
