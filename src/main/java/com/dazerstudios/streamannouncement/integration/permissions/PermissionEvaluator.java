package com.dazerstudios.streamannouncement.integration.permissions;

import net.minecraft.resources.Identifier;

/**
 * Pure tri-state permission evaluator enforcing {@code v1 -> v0 -> parent/fallback} precedence
 * where an explicit {@link PermissionTriState#FALSE} always denies without bypass.
 */
public final class PermissionEvaluator {
	private PermissionEvaluator() {
	}

	public interface TriStateLookup {
		PermissionTriState checkV1(Identifier id);

		PermissionTriState checkV0(String node);
	}

	public static boolean hasAdminPermission(TriStateLookup lookup, boolean vanillaAdminFallback) {
		return evaluateChain(
				lookup.checkV1(PermissionNodes.ADMIN_V1),
				lookup.checkV0(PermissionNodes.ADMIN_V0),
				vanillaAdminFallback
		);
	}

	public static boolean hasAdminReloadPermission(TriStateLookup lookup, boolean vanillaAdminFallback) {
		return evaluateChain(
				lookup.checkV1(PermissionNodes.ADMIN_RELOAD_V1),
				lookup.checkV0(PermissionNodes.ADMIN_RELOAD_V0),
				lookup.checkV1(PermissionNodes.ADMIN_V1),
				lookup.checkV0(PermissionNodes.ADMIN_V0),
				vanillaAdminFallback
		);
	}

	public static boolean hasAdminCheckPermission(TriStateLookup lookup, boolean vanillaAdminFallback) {
		return evaluateChain(
				lookup.checkV1(PermissionNodes.ADMIN_CHECK_V1),
				lookup.checkV0(PermissionNodes.ADMIN_CHECK_V0),
				lookup.checkV1(PermissionNodes.ADMIN_V1),
				lookup.checkV0(PermissionNodes.ADMIN_V0),
				vanillaAdminFallback
		);
	}

	public static boolean hasUsePermission(TriStateLookup lookup, boolean requireWhitelist, boolean isWhitelisted) {
		boolean fallback = !requireWhitelist || isWhitelisted;
		return evaluateChain(
				lookup.checkV1(PermissionNodes.USE_V1),
				lookup.checkV0(PermissionNodes.USE_V0),
				fallback
		);
	}

	public static boolean canAccessRootCommand(
			TriStateLookup lookup,
			boolean vanillaAdminFallback,
			boolean requireWhitelist,
			boolean isWhitelisted
	) {
		return hasUsePermission(lookup, requireWhitelist, isWhitelisted)
				|| hasAdminPermission(lookup, vanillaAdminFallback)
				|| hasAdminReloadPermission(lookup, vanillaAdminFallback)
				|| hasAdminCheckPermission(lookup, vanillaAdminFallback);
	}

	private static boolean evaluateChain(PermissionTriState first, PermissionTriState second, boolean fallback) {
		if (first == PermissionTriState.FALSE) {
			return false;
		}
		if (first == PermissionTriState.TRUE) {
			return true;
		}
		if (second == PermissionTriState.FALSE) {
			return false;
		}
		if (second == PermissionTriState.TRUE) {
			return true;
		}
		return fallback;
	}

	private static boolean evaluateChain(
			PermissionTriState subV1,
			PermissionTriState subV0,
			PermissionTriState parentV1,
			PermissionTriState parentV0,
			boolean fallback
	) {
		if (subV1 == PermissionTriState.FALSE) {
			return false;
		}
		if (subV1 == PermissionTriState.TRUE) {
			return true;
		}
		if (subV0 == PermissionTriState.FALSE) {
			return false;
		}
		if (subV0 == PermissionTriState.TRUE) {
			return true;
		}
		return evaluateChain(parentV1, parentV0, fallback);
	}
}
