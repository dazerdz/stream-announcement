package com.dazerstudios.streamannouncement.integration.permissions;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.Map;
import net.minecraft.resources.Identifier;
import org.junit.jupiter.api.Test;

final class PermissionEvaluatorTest {
	@Test
	void enforcesSubNodeV1ToV0ToParentAdminToVanillaFallbackChain() {
		// Explicit sub-node FALSE denies even when parent admin is TRUE and vanilla is admin
		MapLookup subDeniedByV1 = new MapLookup()
				.v1(PermissionNodes.ADMIN_RELOAD_V1, PermissionTriState.FALSE)
				.v1(PermissionNodes.ADMIN_V1, PermissionTriState.TRUE);
		assertFalse(PermissionEvaluator.hasAdminReloadPermission(subDeniedByV1, true));

		// Sub-node UNSET, v0 sub-node TRUE allows reload, and root command predicate allows access
		MapLookup delegatedCheckV0 = new MapLookup()
				.v0(PermissionNodes.ADMIN_CHECK_V0, PermissionTriState.TRUE);
		assertTrue(PermissionEvaluator.hasAdminCheckPermission(delegatedCheckV0, false));
		assertFalse(PermissionEvaluator.hasAdminPermission(delegatedCheckV0, false));
		assertTrue(PermissionEvaluator.canAccessRootCommand(delegatedCheckV0, false, true, false));

		// Sub-node UNSET falls through to parent admin TRUE
		MapLookup parentAdminV1 = new MapLookup()
				.v1(PermissionNodes.ADMIN_V1, PermissionTriState.TRUE);
		assertTrue(PermissionEvaluator.hasAdminReloadPermission(parentAdminV1, false));
		assertTrue(PermissionEvaluator.hasAdminCheckPermission(parentAdminV1, false));

		// All UNSET falls back to vanilla admin check
		MapLookup allUnset = new MapLookup();
		assertTrue(PermissionEvaluator.hasAdminPermission(allUnset, true));
		assertFalse(PermissionEvaluator.hasAdminPermission(allUnset, false));
	}

	@Test
	void enforcesTriStateUsePermissionWithRequireWhitelistAndLiveRevocation() {
		// requireWhitelist = true, not whitelisted, UNSET -> denied
		MapLookup unset = new MapLookup();
		assertFalse(PermissionEvaluator.hasUsePermission(unset, true, false));
		assertTrue(PermissionEvaluator.hasUsePermission(unset, true, true));

		// requireWhitelist = true, not whitelisted, LuckPerms use = TRUE -> allowed without whitelist entry
		MapLookup grantedV1 = new MapLookup().v1(PermissionNodes.USE_V1, PermissionTriState.TRUE);
		assertTrue(PermissionEvaluator.hasUsePermission(grantedV1, true, false));

		// Explicit FALSE revokes even when whitelisted or requireWhitelist = false
		MapLookup revokedV0 = new MapLookup().v0(PermissionNodes.USE_V0, PermissionTriState.FALSE);
		assertFalse(PermissionEvaluator.hasUsePermission(revokedV0, true, true));
		assertFalse(PermissionEvaluator.hasUsePermission(revokedV0, false, true));
	}

	private static final class MapLookup implements PermissionEvaluator.TriStateLookup {
		private final Map<Identifier, PermissionTriState> v1 = new HashMap<>();
		private final Map<String, PermissionTriState> v0 = new HashMap<>();

		MapLookup v1(Identifier id, PermissionTriState val) {
			this.v1.put(id, val);
			return this;
		}

		MapLookup v0(String node, PermissionTriState val) {
			this.v0.put(node, val);
			return this;
		}

		@Override
		public PermissionTriState checkV1(Identifier id) {
			return this.v1.getOrDefault(id, PermissionTriState.UNSET);
		}

		@Override
		public PermissionTriState checkV0(String node) {
			return this.v0.getOrDefault(node, PermissionTriState.UNSET);
		}
	}
}
