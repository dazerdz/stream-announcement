package com.dazerstudios.streamannouncement.integration.placeholders;

import com.dazerstudios.streamannouncement.StreamAnnouncementMod;
import com.dazerstudios.streamannouncement.service.StreamAnnouncementRuntime;
import eu.pb4.placeholders.api.PlaceholderResult;
import eu.pb4.placeholders.api.Placeholders;
import java.util.function.Function;
import java.util.function.Supplier;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;

/**
 * Isolated optional bridge for Patbox Placeholder API.
 * Loaded strictly when {@code FabricLoader.getInstance().isModLoaded("placeholder-api")} is true.
 */
public final class PlaceholderBridge {
	private PlaceholderBridge() {
	}

	public record PlayerStreamSnapshot(
			boolean live,
			Component badge,
			String platformList,
			String primaryUrl,
			String primaryTitle
	) {
		public static PlayerStreamSnapshot offline() {
			return new PlayerStreamSnapshot(false, Component.empty(), "", "", "");
		}
	}

	public static void registerFromActiveRuntime(Supplier<StreamAnnouncementRuntime> runtimeSupplier) {
		registerAll(player -> {
			StreamAnnouncementRuntime runtime = runtimeSupplier != null ? runtimeSupplier.get() : null;
			return runtime != null ? runtime.buildPlaceholderSnapshot(player) : PlayerStreamSnapshot.offline();
		});
	}

	public static void registerAll(Function<ServerPlayer, PlayerStreamSnapshot> snapshotProvider) {
		Placeholders.registerServer(
				Identifier.fromNamespaceAndPath(StreamAnnouncementMod.MOD_ID, "badge"),
				(ctx, arg) -> {
					if (!ctx.hasServerPlayer()) {
						return PlaceholderResult.invalid("No player context");
					}
					PlayerStreamSnapshot snap = safeGet(snapshotProvider, ctx.serverPlayer());
					return PlaceholderResult.value(snap.live() ? snap.badge() : Component.empty());
				}
		);
		Placeholders.registerServer(
				Identifier.fromNamespaceAndPath(StreamAnnouncementMod.MOD_ID, "is_live"),
				(ctx, arg) -> {
					if (!ctx.hasServerPlayer()) {
						return PlaceholderResult.invalid("No player context");
					}
					PlayerStreamSnapshot snap = safeGet(snapshotProvider, ctx.serverPlayer());
					return PlaceholderResult.value(Boolean.toString(snap.live()));
				}
		);
		Placeholders.registerServer(
				Identifier.fromNamespaceAndPath(StreamAnnouncementMod.MOD_ID, "platform"),
				(ctx, arg) -> {
					if (!ctx.hasServerPlayer()) {
						return PlaceholderResult.invalid("No player context");
					}
					PlayerStreamSnapshot snap = safeGet(snapshotProvider, ctx.serverPlayer());
					return PlaceholderResult.value(snap.live() ? snap.platformList() : "");
				}
		);
		Placeholders.registerServer(
				Identifier.fromNamespaceAndPath(StreamAnnouncementMod.MOD_ID, "url"),
				(ctx, arg) -> {
					if (!ctx.hasServerPlayer()) {
						return PlaceholderResult.invalid("No player context");
					}
					PlayerStreamSnapshot snap = safeGet(snapshotProvider, ctx.serverPlayer());
					return PlaceholderResult.value(snap.live() ? snap.primaryUrl() : "");
				}
		);
		Placeholders.registerServer(
				Identifier.fromNamespaceAndPath(StreamAnnouncementMod.MOD_ID, "title"),
				(ctx, arg) -> {
					if (!ctx.hasServerPlayer()) {
						return PlaceholderResult.invalid("No player context");
					}
					PlayerStreamSnapshot snap = safeGet(snapshotProvider, ctx.serverPlayer());
					return PlaceholderResult.value(snap.live() ? snap.primaryTitle() : "");
				}
		);
	}

	private static PlayerStreamSnapshot safeGet(
			Function<ServerPlayer, PlayerStreamSnapshot> snapshotProvider,
			ServerPlayer player
	) {
		if (player == null || snapshotProvider == null) {
			return PlayerStreamSnapshot.offline();
		}
		PlayerStreamSnapshot snapshot = snapshotProvider.apply(player);
		return snapshot != null ? snapshot : PlayerStreamSnapshot.offline();
	}
}
