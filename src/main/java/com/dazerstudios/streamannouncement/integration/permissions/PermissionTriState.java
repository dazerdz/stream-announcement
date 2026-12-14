package com.dazerstudios.streamannouncement.integration.permissions;

import net.fabricmc.fabric.api.util.TriState;

/**
 * Provider-neutral tri-state permission value.
 */
public enum PermissionTriState {
	TRUE,
	FALSE,
	UNSET;

	public static PermissionTriState fromFabricTriState(TriState triState) {
		if (triState == null) {
			return UNSET;
		}
		return switch (triState) {
			case TRUE -> TRUE;
			case FALSE -> FALSE;
			case DEFAULT -> UNSET;
		};
	}
}
