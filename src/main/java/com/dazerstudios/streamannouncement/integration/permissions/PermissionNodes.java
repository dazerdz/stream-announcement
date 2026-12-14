package com.dazerstudios.streamannouncement.integration.permissions;

import com.dazerstudios.streamannouncement.StreamAnnouncementMod;
import net.minecraft.resources.Identifier;

/**
 * Canonical permission identifiers for Fabric Permission API v1 and v0.
 */
public final class PermissionNodes {
	public static final Identifier ADMIN_V1 = Identifier.fromNamespaceAndPath(StreamAnnouncementMod.MOD_ID, "admin");
	public static final Identifier ADMIN_RELOAD_V1 = Identifier.fromNamespaceAndPath(StreamAnnouncementMod.MOD_ID, "admin/reload");
	public static final Identifier ADMIN_CHECK_V1 = Identifier.fromNamespaceAndPath(StreamAnnouncementMod.MOD_ID, "admin/check");
	public static final Identifier USE_V1 = Identifier.fromNamespaceAndPath(StreamAnnouncementMod.MOD_ID, "use");

	public static final String ADMIN_V0 = "stream-announcement.admin";
	public static final String ADMIN_RELOAD_V0 = "stream-announcement.admin.reload";
	public static final String ADMIN_CHECK_V0 = "stream-announcement.admin.check";
	public static final String USE_V0 = "stream-announcement.use";

	private PermissionNodes() {
	}
}
