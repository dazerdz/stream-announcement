package com.dazerstudios.streamannouncement.commands;

import com.dazerstudios.streamannouncement.api.ChannelLookupResult;
import com.dazerstudios.streamannouncement.api.Platform;
import com.dazerstudios.streamannouncement.api.StreamPollStatus;
import com.dazerstudios.streamannouncement.config.ConfigData;
import com.dazerstudios.streamannouncement.config.ResolvedCredentials;
import com.dazerstudios.streamannouncement.lang.LangManager;
import com.dazerstudios.streamannouncement.service.IdentityResolver;
import com.dazerstudios.streamannouncement.service.LiveStateEngine;
import com.dazerstudios.streamannouncement.service.StreamAnnouncementRuntime;
import com.dazerstudios.streamannouncement.storage.StreamerRecord;
import com.dazerstudios.streamannouncement.storage.StreamerStore;
import com.dazerstudios.streamannouncement.util.InputSanitizer;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

/**
 * Brigadier command tree for {@code /stream ...} covering admin, streamer, and diagnostic commands.
 */
public final class StreamCommands {
	private static final Style INFO_STYLE = Style.EMPTY.withColor(TextColor.fromRgb(0xE0E0E0));
	private static final Style SUCCESS_STYLE = Style.EMPTY.withColor(TextColor.fromRgb(0x55FF55));
	private static final Style WARN_STYLE = Style.EMPTY.withColor(TextColor.fromRgb(0xFFAA00));
	private static final Style ERROR_STYLE = Style.EMPTY.withColor(TextColor.fromRgb(0xFF5555));
	private static final Style LINK_STYLE = Style.EMPTY.withColor(TextColor.fromRgb(0x55FFFF)).withUnderlined(true);
	private static final Style CONFIRM_STYLE = Style.EMPTY.withColor(TextColor.fromRgb(0x55FF55)).withBold(true);
	private static final Style DELETE_CONFIRM_STYLE = Style.EMPTY.withColor(TextColor.fromRgb(0xFF5555)).withBold(true);
	private static final Style CANCEL_STYLE = Style.EMPTY.withColor(TextColor.fromRgb(0xAAAAAA)).withBold(true);

	private static final SuggestionProvider<CommandSourceStack> PLATFORM_SUGGESTIONS =
			(ctx, builder) -> SharedSuggestionProvider.suggest(Platform.defaultPriorityIds(), builder);

	private static final SuggestionProvider<CommandSourceStack> PLAYER_SUGGESTIONS =
			(ctx, builder) -> suggestPlayersAndRecords(builder, true);

	private static final SuggestionProvider<CommandSourceStack> RECORD_SUGGESTIONS =
			(ctx, builder) -> suggestPlayersAndRecords(builder, false);

	private StreamCommands() {
	}

	public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
		dispatcher.register(Commands.literal("stream")
				.requires(StreamCommands::canAccessRoot)
				// Streamer commands
				.then(Commands.literal("link")
						.requires(StreamCommands::canUseStreamerCommands)
						.then(Commands.argument("platform", StringArgumentType.word())
								.suggests(PLATFORM_SUGGESTIONS)
								.then(Commands.argument("channel", StringArgumentType.greedyString())
										.executes(StreamCommands::executeLink))))
				.then(Commands.literal("confirm")
						.requires(StreamCommands::canUseStreamerCommands)
						.executes(StreamCommands::executeConfirm))
				.then(Commands.literal("cancel")
						.requires(StreamCommands::canUseStreamerCommands)
						.executes(StreamCommands::executeCancel))
				.then(Commands.literal("unlink")
						.requires(StreamCommands::canUseStreamerCommands)
						.executes(ctx -> executeUnlink(ctx, null))
						.then(Commands.argument("platform", StringArgumentType.word())
								.suggests(PLATFORM_SUGGESTIONS)
								.executes(ctx -> executeUnlink(ctx, StringArgumentType.getString(ctx, "platform")))))
				.then(Commands.literal("status")
						.requires(StreamCommands::canUseStreamerCommands)
						.executes(StreamCommands::executeStatus))
				.then(Commands.literal("quiet")
						.requires(StreamCommands::canUseStreamerCommands)
						.executes(StreamCommands::executeQuiet))
				// Admin commands
				.then(Commands.literal("allow")
						.requires(StreamCommands::canRunAdmin)
						.then(Commands.argument("player", StringArgumentType.string())
								.suggests(PLAYER_SUGGESTIONS)
								.executes(StreamCommands::executeAllow)))
				.then(Commands.literal("disallow")
						.requires(StreamCommands::canRunAdmin)
						.then(Commands.argument("player", StringArgumentType.string())
								.suggests(RECORD_SUGGESTIONS)
								.executes(StreamCommands::executeDisallowPrompt)
								.then(Commands.literal("confirm")
										.executes(StreamCommands::executeDisallowConfirm))
								.then(Commands.literal("cancel")
										.executes(StreamCommands::executeDisallowCancel))))
				.then(Commands.literal("list")
						.requires(StreamCommands::canRunAdmin)
						.executes(StreamCommands::executeList))
				.then(Commands.literal("check")
						.requires(StreamCommands::canRunAdminCheck)
						.executes(ctx -> executeCheck(ctx, null))
						.then(Commands.argument("player", StringArgumentType.string())
								.suggests(PLAYER_SUGGESTIONS)
								.executes(ctx -> executeCheck(ctx, StringArgumentType.getString(ctx, "player")))))
				.then(Commands.literal("reload")
						.requires(StreamCommands::canRunAdminReload)
						.executes(StreamCommands::executeReload))
				.then(Commands.literal("admin")
						.requires(StreamCommands::canRunAdmin)
						.then(Commands.literal("unlink")
								.then(Commands.argument("player", StringArgumentType.string())
										.suggests(RECORD_SUGGESTIONS)
										.executes(ctx -> executeAdminUnlink(ctx, StringArgumentType.getString(ctx, "player"), null))
										.then(Commands.argument("platform", StringArgumentType.word())
												.suggests(PLATFORM_SUGGESTIONS)
												.executes(ctx -> executeAdminUnlink(
														ctx,
														StringArgumentType.getString(ctx, "player"),
														StringArgumentType.getString(ctx, "platform"))))))
						.then(Commands.literal("migrate")
								.then(Commands.argument("source", StringArgumentType.string())
										.suggests(RECORD_SUGGESTIONS)
										.then(Commands.argument("destination", StringArgumentType.string())
												.suggests(PLAYER_SUGGESTIONS)
												.executes(StreamCommands::executeAdminMigrate))))
						.then(Commands.literal("rebind")
								.then(Commands.argument("player", StringArgumentType.string())
										.suggests(RECORD_SUGGESTIONS)
										.executes(StreamCommands::executeAdminRebind))))
		);
	}

	private static boolean canAccessRoot(CommandSourceStack source) {
		StreamAnnouncementRuntime runtime = StreamAnnouncementRuntime.getActiveRuntime();
		if (runtime == null) {
			return false;
		}
		ConfigData config = runtime.getConfigManager().getConfig();
		boolean whitelisted = false;
		if (source.getPlayer() != null) {
			ServerPlayer p = source.getPlayer();
			whitelisted = runtime.getIdentityResolver().isWhitelisted(
					p.getUUID(), p.getGameProfile().name(), config.identityMode);
		}
		return runtime.getPermissionService().canAccessRootCommand(source, config.requireWhitelist, whitelisted);
	}

	private static boolean canUseStreamerCommands(CommandSourceStack source) {
		StreamAnnouncementRuntime runtime = StreamAnnouncementRuntime.getActiveRuntime();
		if (runtime == null || source.getPlayer() == null) {
			return false;
		}
		ServerPlayer player = source.getPlayer();
		if (!runtime.getAuthService().isAuthenticated(player)) {
			return false;
		}
		return runtime.hasUsePermission(player);
	}

	private static boolean canRunAdmin(CommandSourceStack source) {
		StreamAnnouncementRuntime runtime = StreamAnnouncementRuntime.getActiveRuntime();
		return runtime != null && runtime.getPermissionService().hasAdminPermission(source);
	}

	private static boolean canRunAdminCheck(CommandSourceStack source) {
		StreamAnnouncementRuntime runtime = StreamAnnouncementRuntime.getActiveRuntime();
		return runtime != null && runtime.getPermissionService().hasAdminCheckPermission(source);
	}

	private static boolean canRunAdminReload(CommandSourceStack source) {
		StreamAnnouncementRuntime runtime = StreamAnnouncementRuntime.getActiveRuntime();
		return runtime != null && runtime.getPermissionService().hasAdminReloadPermission(source);
	}

	private static CompletableFuture<Suggestions> suggestPlayersAndRecords(
			SuggestionsBuilder builder,
			boolean includeOnline
	) {
		StreamAnnouncementRuntime runtime = StreamAnnouncementRuntime.getActiveRuntime();
		if (runtime == null) {
			return builder.buildFuture();
		}
		Set<String> candidates = new LinkedHashSet<>();
		if (includeOnline) {
			for (ServerPlayer p : runtime.getServer().getPlayerList().getPlayers()) {
				candidates.add(StringArgumentType.escapeIfRequired(p.getGameProfile().name()));
			}
		}
		for (StreamerRecord rec : runtime.getStreamerStore().allRecordsSnapshot()) {
			if (rec.username != null && !rec.username.isBlank()) {
				candidates.add(StringArgumentType.escapeIfRequired(rec.username));
			}
		}
		return SharedSuggestionProvider.suggest(candidates, builder);
	}

	// ==================== Streamer Commands ====================

	private static int executeLink(CommandContext<CommandSourceStack> ctx) {
		CommandSourceStack source = ctx.getSource();
		StreamAnnouncementRuntime runtime = StreamAnnouncementRuntime.getActiveRuntime();
		if (runtime == null) {
			return 0;
		}
		ServerPlayer player = requireAuthenticatedStreamer(source, runtime);
		if (player == null) {
			return 0;
		}
		String lang = resolveLang(runtime, source);
		if (runtime.getStreamerStore().isSafeMode() || runtime.getConfigManager().isSafeMode()) {
			sendError(source, runtime, lang, "common.safe_mode_blocked", Map.of());
			return 0;
		}

		String rawPlatform = StringArgumentType.getString(ctx, "platform");
		Optional<Platform> platformOpt = Platform.fromId(rawPlatform);
		if (platformOpt.isEmpty()) {
			sendError(source, runtime, lang, "common.unknown_platform", Map.of("platform", rawPlatform));
			return 0;
		}
		Platform platform = platformOpt.get();
		if (!isPlatformLookupAvailable(runtime, platform)) {
			sendError(source, runtime, lang, "common.platform_disabled", Map.of("platform", platform.displayName()));
			return 0;
		}

		String rawChannel = StringArgumentType.getString(ctx, "channel").trim();
		if (!isValidChannelSyntax(platform, rawChannel)) {
			sendError(source, runtime, lang, "common.invalid_channel_format", Map.of("platform", platform.displayName()));
			return 0;
		}

		ConfirmationCoordinator coordinator = runtime.getConfirmationCoordinator();
		ConfirmationCoordinator.LookupAcquireResult slot = coordinator.tryAcquireLookupSlot(player.getUUID());
		if (slot.status() == ConfirmationCoordinator.LookupAcquireStatus.IN_FLIGHT) {
			sendError(source, runtime, lang, "command.link.in_flight", Map.of());
			return 0;
		}
		if (slot.status() == ConfirmationCoordinator.LookupAcquireStatus.COOLDOWN) {
			sendError(source, runtime, lang, "command.link.cooldown",
					Map.of("seconds", Long.toString(slot.remainingSeconds())));
			return 0;
		}

		sendInfo(source, runtime, lang, "command.link.checking",
				Map.of("platform", platform.displayName(), "channel", rawChannel));

		CompletableFuture<ChannelLookupResult> lookupFuture = switch (platform) {
			case TWITCH -> runtime.getTwitchClient().lookupChannel(rawChannel);
			case KICK -> runtime.getKickClient().lookupChannel(rawChannel);
			case YOUTUBE -> runtime.getYoutubeClient().lookupChannel(rawChannel);
		};

		UUID playerUuid = player.getUUID();
		MinecraftServer server = runtime.getServer();
		lookupFuture.whenComplete((result, error) -> {
			coordinator.releaseLookupSlot(playerUuid);
			if (runtime.isShuttingDown()) {
				return;
			}
			server.execute(() -> {
				ServerPlayer onlinePlayer = server.getPlayerList().getPlayer(playerUuid);
				if (onlinePlayer == null || !runtime.getAuthService().isAuthenticated(onlinePlayer)) {
					return;
				}
				String currentLang = resolveLang(runtime, onlinePlayer.createCommandSourceStack());
				if (error != null || result == null || result.status() == ChannelLookupResult.Status.API_ERROR) {
					onlinePlayer.sendSystemMessage(runtime.getLangManager()
							.renderText(currentLang, "command.link.api_error",
									Map.of("platform", platform.displayName()), ERROR_STYLE));
					return;
				}
				if (result.status() == ChannelLookupResult.Status.NOT_FOUND) {
					onlinePlayer.sendSystemMessage(runtime.getLangManager()
							.renderText(currentLang, "command.link.not_found",
									Map.of("platform", platform.displayName(), "channel", rawChannel), ERROR_STYLE));
					return;
				}

				Optional<StreamerRecord> owner = runtime.getStreamerStore()
						.findChannelOwner(platform, result.immutableId());
				if (owner.isPresent() && !playerUuid.equals(owner.get().uuid)) {
					onlinePlayer.sendSystemMessage(runtime.getLangManager()
							.renderText(currentLang, "command.link.already_claimed",
									Map.of("platform", platform.displayName()), ERROR_STYLE));
					return;
				}

				Optional<StreamerRecord> selfRec = runtime.getStreamerStore().findByUuid(playerUuid);
				if (selfRec.isPresent() && selfRec.get().getDisplayChannel(platform).isPresent()) {
					onlinePlayer.sendSystemMessage(runtime.getLangManager()
							.renderText(currentLang, "command.link.replace_warning",
									Map.of(
											"platform", platform.displayName(),
											"old_channel", selfRec.get().getDisplayChannel(platform).get()
									),
									WARN_STYLE));
				}

				coordinator.createPendingLink(
						playerUuid,
						platform,
						result.immutableId(),
						result.numericId(),
						result.displayName(),
						result.profileUrl()
				);

				Component channelComp = Component.literal(result.displayName())
						.withStyle(Style.EMPTY.withColor(TextColor.fromRgb(platform.colorRgb())).withBold(true));
				Component urlComp = result.profileUrl() != null
						? Component.literal(result.profileUrl().toString()).withStyle(LINK_STYLE
								.withClickEvent(new ClickEvent.OpenUrl(result.profileUrl())))
						: Component.literal("");
				Component confirmBtn = Component.literal(runtime.getLangManager().getRaw(currentLang, "common.confirm_button"))
						.withStyle(CONFIRM_STYLE
								.withClickEvent(new ClickEvent.RunCommand("/stream confirm"))
								.withHoverEvent(new HoverEvent.ShowText(Component.literal("/stream confirm"))));
				Component cancelBtn = Component.literal(runtime.getLangManager().getRaw(currentLang, "common.cancel_button"))
						.withStyle(CANCEL_STYLE
								.withClickEvent(new ClickEvent.RunCommand("/stream cancel"))
								.withHoverEvent(new HoverEvent.ShowText(Component.literal("/stream cancel"))));

				onlinePlayer.sendSystemMessage(runtime.getLangManager().render(
						currentLang,
						"command.link.confirm_prompt",
						Map.of(
								"platform", Component.literal(platform.displayName()).withStyle(INFO_STYLE),
								"channel", channelComp,
								"url", urlComp,
								"confirm", confirmBtn,
								"cancel", cancelBtn
						),
						INFO_STYLE
				));
				onlinePlayer.sendSystemMessage(runtime.getLangManager().renderText(
						currentLang,
						"command.link.confirm_expires",
						Map.of("seconds", Long.toString(ConfirmationCoordinator.LINK_CONFIRM_TTL.toSeconds())),
						INFO_STYLE
				));
			});
		});
		return 1;
	}

	private static int executeConfirm(CommandContext<CommandSourceStack> ctx) {
		CommandSourceStack source = ctx.getSource();
		StreamAnnouncementRuntime runtime = StreamAnnouncementRuntime.getActiveRuntime();
		if (runtime == null) {
			return 0;
		}
		ServerPlayer player = requireAuthenticatedStreamer(source, runtime);
		if (player == null) {
			return 0;
		}
		String lang = resolveLang(runtime, source);
		ConfirmationCoordinator.LinkConfirmResult confirm = runtime.getConfirmationCoordinator().confirmPendingLink(
				player.getUUID(),
				player.getGameProfile().name(),
				true,
				runtime.getAuthService().isAuthenticated(player),
				runtime.hasUsePermission(player),
				runtime.getStreamerStore()
		);

		return switch (confirm.status()) {
			case NONE_PENDING -> {
				sendError(source, runtime, lang, "command.confirm.none_pending", Map.of());
				yield 0;
			}
			case EXPIRED -> {
				sendError(source, runtime, lang, "command.confirm.expired", Map.of());
				yield 0;
			}
			case ALREADY_CLAIMED -> {
				sendError(source, runtime, lang, "command.link.already_claimed",
						Map.of("platform", confirm.request().platform().displayName()));
				yield 0;
			}
			case SAFE_MODE_BLOCKED -> {
				sendError(source, runtime, lang, "common.safe_mode_blocked", Map.of());
				yield 0;
			}
			case NO_PERMISSION -> {
				sendError(source, runtime, lang, "common.no_permission", Map.of());
				yield 0;
			}
			case NOT_AUTHENTICATED, NOT_ONLINE -> {
				sendError(source, runtime, lang, "common.not_authenticated", Map.of());
				yield 0;
			}
			case SUCCESS -> {
				ConfirmationCoordinator.PendingLinkRequest req = confirm.request();
				if (confirm.replacedPreviousSamePlatform()) {
					runtime.getLiveStateEngine().clearPlatformState(player.getUUID(), req.platform());
					runtime.evaluateAndSyncOnlinePlayer(player, runtime.getConfigManager().getConfig());
				}
				sendSuccess(source, runtime, lang, "command.confirm.success",
						Map.of("platform", req.platform().displayName(), "channel", req.displayName()));
				runtime.triggerCoordinatedCheck(List.of(player));
				yield 1;
			}
		};
	}

	private static int executeCancel(CommandContext<CommandSourceStack> ctx) {
		CommandSourceStack source = ctx.getSource();
		StreamAnnouncementRuntime runtime = StreamAnnouncementRuntime.getActiveRuntime();
		if (runtime == null) {
			return 0;
		}
		ServerPlayer player = requireAuthenticatedStreamer(source, runtime);
		if (player == null) {
			return 0;
		}
		String lang = resolveLang(runtime, source);
		if (runtime.getConfirmationCoordinator().cancelPendingLink(player.getUUID())) {
			sendSuccess(source, runtime, lang, "command.cancel.success", Map.of());
			return 1;
		}
		sendError(source, runtime, lang, "command.cancel.none_pending", Map.of());
		return 0;
	}

	private static int executeUnlink(CommandContext<CommandSourceStack> ctx, String rawPlatform) {
		CommandSourceStack source = ctx.getSource();
		StreamAnnouncementRuntime runtime = StreamAnnouncementRuntime.getActiveRuntime();
		if (runtime == null) {
			return 0;
		}
		ServerPlayer player = requireAuthenticatedStreamer(source, runtime);
		if (player == null) {
			return 0;
		}
		String lang = resolveLang(runtime, source);
		if (runtime.getStreamerStore().isSafeMode()) {
			sendError(source, runtime, lang, "common.safe_mode_blocked", Map.of());
			return 0;
		}

		Platform platform = null;
		if (rawPlatform != null) {
			Optional<Platform> parsed = Platform.fromId(rawPlatform);
			if (parsed.isEmpty()) {
				sendError(source, runtime, lang, "common.unknown_platform", Map.of("platform", rawPlatform));
				return 0;
			}
			platform = parsed.get();
		}

		Platform targetPlatform = platform;
		StreamerStore.MutationOutcome<Boolean> outcome = runtime.getStreamerStore().mutate(view -> {
			for (StreamerRecord rec : view.records()) {
				if (!player.getUUID().equals(rec.uuid)) {
					continue;
				}
				boolean changed = targetPlatform != null
						? rec.clearPlatform(targetPlatform)
						: rec.clearAllPlatforms();
				if (changed) {
					if (!rec.allowed && !rec.hasAnyLinkedAccount()) {
						view.records().remove(rec);
					}
					view.markDirty();
				}
				return changed;
			}
			return false;
		});

		if (outcome.safeModeBlocked()) {
			sendError(source, runtime, lang, "common.safe_mode_blocked", Map.of());
			return 0;
		}
		if (!Boolean.TRUE.equals(outcome.value())) {
			if (targetPlatform != null) {
				sendError(source, runtime, lang, "command.unlink.none", Map.of("platform", targetPlatform.displayName()));
			} else {
				sendError(source, runtime, lang, "command.unlink.none_all", Map.of());
			}
			return 0;
		}

		if (targetPlatform != null) {
			runtime.getLiveStateEngine().clearPlatformState(player.getUUID(), targetPlatform);
			sendSuccess(source, runtime, lang, "command.unlink.success", Map.of("platform", targetPlatform.displayName()));
		} else {
			runtime.getLiveStateEngine().clearPlayerLiveStatusKeepCooldown(player.getUUID());
			sendSuccess(source, runtime, lang, "command.unlink.success_all", Map.of());
		}
		runtime.evaluateAndSyncOnlinePlayer(player, runtime.getConfigManager().getConfig());
		return 1;
	}

	private static int executeStatus(CommandContext<CommandSourceStack> ctx) {
		CommandSourceStack source = ctx.getSource();
		StreamAnnouncementRuntime runtime = StreamAnnouncementRuntime.getActiveRuntime();
		if (runtime == null) {
			return 0;
		}
		ServerPlayer player = requireAuthenticatedStreamer(source, runtime);
		if (player == null) {
			return 0;
		}
		String lang = resolveLang(runtime, source);
		Optional<StreamerRecord> recOpt = runtime.getStreamerStore().findByUuid(player.getUUID());
		if (recOpt.isEmpty() || !recOpt.get().hasAnyLinkedAccount()) {
			sendInfo(source, runtime, lang, "command.status.empty", Map.of());
			return 1;
		}

		StreamerRecord rec = recOpt.get();
		String quietLabel = runtime.getLangManager().getRaw(lang,
				rec.quiet ? "command.status.yes" : "command.status.no");
		sendInfo(source, runtime, lang, "command.status.header",
				Map.of("player", player.getGameProfile().name(), "quiet", quietLabel));

		for (Platform p : Platform.values()) {
			Optional<String> display = rec.getDisplayChannel(p);
			if (display.isEmpty()) {
				continue;
			}
			LiveStateEngine.PlatformStatusSnapshot snap = runtime.getLiveStateEngine()
					.getPlatformSnapshot(player.getUUID(), p);
			String key;
			if (snap.detectedLive()) {
				key = snap.gameAllowed() ? "command.status.entry_live" : "command.status.entry_live_filtered";
			} else if (snap.status() == StreamPollStatus.UNKNOWN) {
				key = "command.status.entry_unknown";
			} else {
				key = "command.status.entry_offline";
			}
			sendInfo(source, runtime, lang, key, Map.of("platform", p.displayName(), "channel", display.get()));
		}
		return 1;
	}

	private static int executeQuiet(CommandContext<CommandSourceStack> ctx) {
		CommandSourceStack source = ctx.getSource();
		StreamAnnouncementRuntime runtime = StreamAnnouncementRuntime.getActiveRuntime();
		if (runtime == null) {
			return 0;
		}
		ServerPlayer player = requireAuthenticatedStreamer(source, runtime);
		if (player == null) {
			return 0;
		}
		String lang = resolveLang(runtime, source);
		if (runtime.getStreamerStore().isSafeMode()) {
			sendError(source, runtime, lang, "common.safe_mode_blocked", Map.of());
			return 0;
		}

		StreamerStore.MutationOutcome<Boolean> outcome = runtime.getStreamerStore().mutate(view -> {
			for (StreamerRecord rec : view.records()) {
				if (player.getUUID().equals(rec.uuid)) {
					rec.quiet = !rec.quiet;
					view.markDirty();
					return rec.quiet;
				}
			}
			StreamerRecord created = new StreamerRecord(
					player.getUUID(), player.getGameProfile().name(), false, true);
			view.records().add(created);
			view.markDirty();
			return true;
		});

		if (outcome.safeModeBlocked()) {
			sendError(source, runtime, lang, "common.safe_mode_blocked", Map.of());
			return 0;
		}

		boolean nowQuiet = Boolean.TRUE.equals(outcome.value());
		runtime.evaluateAndSyncOnlinePlayer(player, runtime.getConfigManager().getConfig());
		sendSuccess(source, runtime, lang, nowQuiet ? "command.quiet.enabled" : "command.quiet.disabled", Map.of());
		return 1;
	}

	// ==================== Admin Commands ====================

	private static int executeAllow(CommandContext<CommandSourceStack> ctx) {
		CommandSourceStack source = ctx.getSource();
		StreamAnnouncementRuntime runtime = StreamAnnouncementRuntime.getActiveRuntime();
		if (runtime == null) {
			return 0;
		}
		String lang = resolveLang(runtime, source);
		if (runtime.getStreamerStore().isSafeMode()) {
			sendError(source, runtime, lang, "common.safe_mode_blocked", Map.of());
			return 0;
		}

		String query = StringArgumentType.getString(ctx, "player").trim();
		Optional<ServerPlayer> onlinePlayer = findOnlinePlayer(runtime.getServer(), query);
		Optional<IdentityResolver.OnlinePlayerAuth> onlineAuth = onlinePlayer
				.filter(p -> runtime.getAuthService().isAuthenticated(p))
				.map(p -> new IdentityResolver.OnlinePlayerAuth(p.getUUID(), p.getGameProfile().name(), true));

		IdentityResolver.AllowResult res = runtime.getIdentityResolver().allowPlayer(query, onlineAuth);
		return switch (res.status()) {
			case SAFE_MODE_BLOCKED -> {
				sendError(source, runtime, lang, "common.safe_mode_blocked", Map.of());
				yield 0;
			}
			case INVALID_INPUT -> {
				sendError(source, runtime, lang, "common.player_not_found", Map.of("query", query));
				yield 0;
			}
			case AMBIGUOUS -> {
				sendError(source, runtime, lang, "common.ambiguous_player",
						Map.of("query", query, "uuids", String.join(", ", res.ambiguousUuids())));
				yield 0;
			}
			case ALREADY_ALLOWED -> {
				sendInfo(source, runtime, lang, "command.allow.already_allowed", Map.of("player", query));
				yield 1;
			}
			case ALLOWED_NEW -> {
				sendSuccess(source, runtime, lang, "command.allow.success", Map.of("player", query));
				if (onlineAuth.isPresent() && onlinePlayer.isPresent()) {
					runtime.getServer().getCommands().sendCommands(onlinePlayer.get());
					runtime.triggerCoordinatedCheck(List.of(onlinePlayer.get()));
				}
				yield 1;
			}
		};
	}

	private static int executeDisallowPrompt(CommandContext<CommandSourceStack> ctx) {
		CommandSourceStack source = ctx.getSource();
		StreamAnnouncementRuntime runtime = StreamAnnouncementRuntime.getActiveRuntime();
		if (runtime == null) {
			return 0;
		}
		String lang = resolveLang(runtime, source);
		if (runtime.getStreamerStore().isSafeMode()) {
			sendError(source, runtime, lang, "common.safe_mode_blocked", Map.of());
			return 0;
		}

		String query = StringArgumentType.getString(ctx, "player").trim();
		IdentityResolver.TargetLookupResult lookup = runtime.getIdentityResolver().resolveAdminTarget(query);
		if (lookup.status() == IdentityResolver.LookupStatus.NOT_FOUND) {
			sendError(source, runtime, lang, "common.player_not_found", Map.of("query", query));
			return 0;
		}
		if (lookup.status() == IdentityResolver.LookupStatus.AMBIGUOUS) {
			sendError(source, runtime, lang, "common.ambiguous_player",
					Map.of("query", query, "uuids", String.join(", ", lookup.ambiguousUuids())));
			return 0;
		}

		StreamerRecord rec = lookup.record();
		String accountsSummary = formatAccountsSummary(rec, runtime.getLangManager().getRaw(lang, "command.disallow.no_accounts"));
		String displayTarget = !rec.username.isBlank() ? rec.username : rec.uuid.toString();

		runtime.getConfirmationCoordinator().createPendingDisallow(
				executorKey(source), query, rec.uuid, rec.username);

		String rawTargetArg = rec.uuid != null ? rec.uuid.toString() : rec.username;
		String escapedArg = StringArgumentType.escapeIfRequired(rawTargetArg);
		String confirmCmd = "/stream disallow " + escapedArg + " confirm";
		String cancelCmd = "/stream disallow " + escapedArg + " cancel";

		if (source.isPlayer()) {
			Component confirmBtn = Component.literal(runtime.getLangManager().getRaw(lang, "common.confirm_delete_button"))
					.withStyle(DELETE_CONFIRM_STYLE
							.withClickEvent(new ClickEvent.RunCommand(confirmCmd))
							.withHoverEvent(new HoverEvent.ShowText(Component.literal(confirmCmd))));
			Component cancelBtn = Component.literal(runtime.getLangManager().getRaw(lang, "common.cancel_button"))
					.withStyle(CANCEL_STYLE
							.withClickEvent(new ClickEvent.RunCommand(cancelCmd))
							.withHoverEvent(new HoverEvent.ShowText(Component.literal(cancelCmd))));
			source.sendSuccess(() -> runtime.getLangManager().render(
					lang,
					"command.disallow.prompt_chat",
					Map.of(
							"player", Component.literal(displayTarget).withStyle(WARN_STYLE),
							"accounts", Component.literal(accountsSummary).withStyle(INFO_STYLE),
							"confirm", confirmBtn,
							"cancel", cancelBtn
					),
					WARN_STYLE
			), false);
		} else {
			source.sendSuccess(() -> runtime.getLangManager().renderText(
					lang,
					"command.disallow.prompt_console",
					Map.of(
							"player", displayTarget,
							"accounts", accountsSummary,
							"command", confirmCmd,
							"seconds", Long.toString(ConfirmationCoordinator.DISALLOW_CONFIRM_TTL.toSeconds())
					),
					WARN_STYLE
			), false);
		}
		return 1;
	}

	private static int executeDisallowConfirm(CommandContext<CommandSourceStack> ctx) {
		CommandSourceStack source = ctx.getSource();
		StreamAnnouncementRuntime runtime = StreamAnnouncementRuntime.getActiveRuntime();
		if (runtime == null) {
			return 0;
		}
		String lang = resolveLang(runtime, source);
		if (runtime.getStreamerStore().isSafeMode()) {
			sendError(source, runtime, lang, "common.safe_mode_blocked", Map.of());
			return 0;
		}

		String query = StringArgumentType.getString(ctx, "player").trim();
		IdentityResolver.TargetLookupResult lookup = runtime.getIdentityResolver().resolveAdminTarget(query);
		if (lookup.status() == IdentityResolver.LookupStatus.NOT_FOUND) {
			sendError(source, runtime, lang, "common.player_not_found", Map.of("query", query));
			return 0;
		}
		if (lookup.status() == IdentityResolver.LookupStatus.AMBIGUOUS) {
			sendError(source, runtime, lang, "common.ambiguous_player",
					Map.of("query", query, "uuids", String.join(", ", lookup.ambiguousUuids())));
			return 0;
		}

		StreamerRecord rec = lookup.record();
		ConfirmationCoordinator.DisallowConsumeResult consumed = runtime.getConfirmationCoordinator()
				.consumePendingDisallow(executorKey(source), rec.uuid, rec.username, query);
		if (consumed.status() == ConfirmationCoordinator.DisallowConsumeStatus.NONE_PENDING) {
			sendError(source, runtime, lang, "command.disallow.none_pending", Map.of("player", query));
			return 0;
		}
		if (consumed.status() == ConfirmationCoordinator.DisallowConsumeStatus.EXPIRED) {
			sendError(source, runtime, lang, "command.disallow.expired", Map.of("player", query));
			return 0;
		}

		StreamerStore.MutationOutcome<Boolean> outcome = runtime.getStreamerStore().mutate(view -> {
			for (StreamerRecord item : view.records()) {
				boolean match = rec.uuid != null
						? rec.uuid.equals(item.uuid)
						: (item.uuid == null && rec.username.equals(item.username));
				if (match) {
					view.records().remove(item);
					view.markDirty();
					return true;
				}
			}
			return false;
		});

		if (outcome.safeModeBlocked()) {
			sendError(source, runtime, lang, "common.safe_mode_blocked", Map.of());
			return 0;
		}

		if (rec.uuid != null) {
			runtime.getConfirmationCoordinator().cancelPendingLink(rec.uuid);
			runtime.getLiveStateEngine().clearPlayerState(rec.uuid);
			ServerPlayer online = runtime.getServer().getPlayerList().getPlayer(rec.uuid);
			if (online != null) {
				runtime.getScoreboardBadgeService().removeLiveBadge(online.getScoreboardName());
				runtime.getServer().getCommands().sendCommands(online);
			}
		}

		String display = !rec.username.isBlank() ? rec.username : String.valueOf(rec.uuid);
		sendSuccess(source, runtime, lang, "command.disallow.success", Map.of("player", display));
		return 1;
	}

	private static int executeDisallowCancel(CommandContext<CommandSourceStack> ctx) {
		CommandSourceStack source = ctx.getSource();
		StreamAnnouncementRuntime runtime = StreamAnnouncementRuntime.getActiveRuntime();
		if (runtime == null) {
			return 0;
		}
		String lang = resolveLang(runtime, source);
		String query = StringArgumentType.getString(ctx, "player").trim();
		IdentityResolver.TargetLookupResult lookup = runtime.getIdentityResolver().resolveAdminTarget(query);
		UUID uuid = lookup.record() != null ? lookup.record().uuid : null;
		String name = lookup.record() != null ? lookup.record().username : query;

		if (runtime.getConfirmationCoordinator().cancelPendingDisallow(executorKey(source), uuid, name, query)) {
			sendSuccess(source, runtime, lang, "command.disallow.cancelled", Map.of("player", query));
			return 1;
		}
		sendError(source, runtime, lang, "command.disallow.none_pending", Map.of("player", query));
		return 0;
	}

	private static int executeList(CommandContext<CommandSourceStack> ctx) {
		CommandSourceStack source = ctx.getSource();
		StreamAnnouncementRuntime runtime = StreamAnnouncementRuntime.getActiveRuntime();
		if (runtime == null) {
			return 0;
		}
		String lang = resolveLang(runtime, source);
		List<StreamerRecord> streamers = runtime.getStreamerStore().listVisibleStreamers();
		if (streamers.isEmpty()) {
			sendInfo(source, runtime, lang, "command.list.empty", Map.of());
			return 1;
		}

		sendInfo(source, runtime, lang, "command.list.header", Map.of("count", Integer.toString(streamers.size())));
		ConfigData config = runtime.getConfigManager().getConfig();
		for (StreamerRecord rec : streamers) {
			String displayPlayer = !rec.username.isBlank()
					? rec.username
					: (rec.uuid != null ? rec.uuid.toString() : "unknown");
			if (rec.uuid != null && !rec.username.isBlank()) {
				displayPlayer = rec.username + " (" + rec.uuid + ")";
			}

			boolean live = false;
			if (rec.uuid != null) {
				ServerPlayer online = runtime.getServer().getPlayerList().getPlayer(rec.uuid);
				if (online != null && runtime.getAuthService().isAuthenticated(online)) {
					boolean hasUse = runtime.getPermissionService().hasUsePermission(
							online, config.requireWhitelist, rec.allowed);
					live = runtime.getLiveStateEngine().isPlayerVisiblyLive(rec.uuid, hasUse, rec.quiet);
				}
			}

			String stateText = runtime.getLangManager().getRaw(
					lang, live ? "command.list.state_live" : "command.list.state_offline");
			String accounts = formatAccountsSummary(rec, "-");

			sendInfo(source, runtime, lang, "command.list.entry", Map.of(
					"player", displayPlayer,
					"allowed", Boolean.toString(rec.allowed),
					"state", stateText,
					"quiet", Boolean.toString(rec.quiet),
					"accounts", accounts
			));
		}
		return 1;
	}

	private static int executeAdminUnlink(
			CommandContext<CommandSourceStack> ctx,
			String query,
			String rawPlatform
	) {
		CommandSourceStack source = ctx.getSource();
		StreamAnnouncementRuntime runtime = StreamAnnouncementRuntime.getActiveRuntime();
		if (runtime == null) {
			return 0;
		}
		String lang = resolveLang(runtime, source);
		if (runtime.getStreamerStore().isSafeMode()) {
			sendError(source, runtime, lang, "common.safe_mode_blocked", Map.of());
			return 0;
		}

		Platform platform = null;
		if (rawPlatform != null) {
			Optional<Platform> parsed = Platform.fromId(rawPlatform);
			if (parsed.isEmpty()) {
				sendError(source, runtime, lang, "common.unknown_platform", Map.of("platform", rawPlatform));
				return 0;
			}
			platform = parsed.get();
		}

		IdentityResolver.TargetLookupResult lookup = runtime.getIdentityResolver().resolveAdminTarget(query.trim());
		if (lookup.status() == IdentityResolver.LookupStatus.NOT_FOUND) {
			sendError(source, runtime, lang, "common.player_not_found", Map.of("query", query));
			return 0;
		}
		if (lookup.status() == IdentityResolver.LookupStatus.AMBIGUOUS) {
			sendError(source, runtime, lang, "common.ambiguous_player",
					Map.of("query", query, "uuids", String.join(", ", lookup.ambiguousUuids())));
			return 0;
		}

		StreamerRecord target = lookup.record();
		Platform finalPlatform = platform;
		StreamerStore.MutationOutcome<Boolean> outcome = runtime.getStreamerStore().mutate(view -> {
			for (StreamerRecord rec : view.records()) {
				boolean match = target.uuid != null
						? target.uuid.equals(rec.uuid)
						: (rec.uuid == null && target.username.equals(rec.username));
				if (match) {
					boolean changed = finalPlatform != null
							? rec.clearPlatform(finalPlatform)
							: rec.clearAllPlatforms();
					if (changed) {
						view.markDirty();
					}
					return changed;
				}
			}
			return false;
		});

		if (outcome.safeModeBlocked()) {
			sendError(source, runtime, lang, "common.safe_mode_blocked", Map.of());
			return 0;
		}
		String display = !target.username.isBlank() ? target.username : String.valueOf(target.uuid);
		if (!Boolean.TRUE.equals(outcome.value())) {
			sendError(source, runtime, lang, "command.admin_unlink.none", Map.of("player", display));
			return 0;
		}

		if (target.uuid != null) {
			if (finalPlatform != null) {
				runtime.getLiveStateEngine().clearPlatformState(target.uuid, finalPlatform);
			} else {
				runtime.getLiveStateEngine().clearPlayerLiveStatusKeepCooldown(target.uuid);
			}
			ServerPlayer online = runtime.getServer().getPlayerList().getPlayer(target.uuid);
			if (online != null) {
				runtime.evaluateAndSyncOnlinePlayer(online, runtime.getConfigManager().getConfig());
			}
		}

		if (finalPlatform != null) {
			sendSuccess(source, runtime, lang, "command.admin_unlink.success",
					Map.of("platform", finalPlatform.displayName(), "player", display));
		} else {
			sendSuccess(source, runtime, lang, "command.admin_unlink.success_all", Map.of("player", display));
		}
		return 1;
	}

	private static int executeAdminMigrate(CommandContext<CommandSourceStack> ctx) {
		CommandSourceStack source = ctx.getSource();
		StreamAnnouncementRuntime runtime = StreamAnnouncementRuntime.getActiveRuntime();
		if (runtime == null) {
			return 0;
		}
		String lang = resolveLang(runtime, source);
		if (runtime.getStreamerStore().isSafeMode()) {
			sendError(source, runtime, lang, "common.safe_mode_blocked", Map.of());
			return 0;
		}

		String srcQuery = StringArgumentType.getString(ctx, "source").trim();
		String dstQuery = StringArgumentType.getString(ctx, "destination").trim();
		IdentityResolver.MigrateResult res = runtime.getIdentityResolver().migrateRecord(srcQuery, dstQuery);

		return switch (res.status()) {
			case SAFE_MODE_BLOCKED -> {
				sendError(source, runtime, lang, "common.safe_mode_blocked", Map.of());
				yield 0;
			}
			case SOURCE_NOT_FOUND -> {
				sendError(source, runtime, lang, "common.player_not_found", Map.of("query", srcQuery));
				yield 0;
			}
			case SOURCE_AMBIGUOUS -> {
				sendError(source, runtime, lang, "common.ambiguous_player",
						Map.of("query", srcQuery, "uuids", String.join(", ", res.ambiguousUuids())));
				yield 0;
			}
			case DEST_AMBIGUOUS -> {
				sendError(source, runtime, lang, "common.ambiguous_player",
						Map.of("query", dstQuery, "uuids", String.join(", ", res.ambiguousUuids())));
				yield 0;
			}
			case SAME_RECORD -> {
				sendError(source, runtime, lang, "command.migrate.same_record", Map.of());
				yield 0;
			}
			case DEST_HAS_ACCOUNTS -> {
				sendError(source, runtime, lang, "command.migrate.destination_has_accounts", Map.of("target", dstQuery));
				yield 0;
			}
			case SUCCESS -> {
				UUID oldUuid = res.previousSource() != null ? res.previousSource().uuid : null;
				UUID newUuid = res.updatedDestination() != null ? res.updatedDestination().uuid : null;
				if (oldUuid != null) {
					runtime.getConfirmationCoordinator().cancelPendingLink(oldUuid);
					runtime.getLiveStateEngine().clearPlayerState(oldUuid);
					ServerPlayer oldOnline = runtime.getServer().getPlayerList().getPlayer(oldUuid);
					if (oldOnline != null) {
						runtime.getScoreboardBadgeService().removeLiveBadge(oldOnline.getScoreboardName());
						runtime.getServer().getCommands().sendCommands(oldOnline);
					}
				}
				if (newUuid != null) {
					runtime.getConfirmationCoordinator().cancelPendingLink(newUuid);
					ServerPlayer newOnline = runtime.getServer().getPlayerList().getPlayer(newUuid);
					if (newOnline != null) {
						runtime.getServer().getCommands().sendCommands(newOnline);
						if (runtime.getAuthService().isAuthenticated(newOnline)) {
							runtime.triggerCoordinatedCheck(List.of(newOnline));
						}
					}
				}
				sendSuccess(source, runtime, lang, "command.migrate.success",
						Map.of("source", srcQuery, "target", dstQuery));
				yield 1;
			}
		};
	}

	private static int executeAdminRebind(CommandContext<CommandSourceStack> ctx) {
		CommandSourceStack source = ctx.getSource();
		StreamAnnouncementRuntime runtime = StreamAnnouncementRuntime.getActiveRuntime();
		if (runtime == null) {
			return 0;
		}
		String lang = resolveLang(runtime, source);
		if (runtime.getStreamerStore().isSafeMode()) {
			sendError(source, runtime, lang, "common.safe_mode_blocked", Map.of());
			return 0;
		}

		String query = StringArgumentType.getString(ctx, "player").trim();
		Optional<ServerPlayer> onlineMatch = findOnlinePlayer(runtime.getServer(), query);
		Optional<IdentityResolver.OnlinePlayerAuth> onlineAuth = onlineMatch
				.filter(p -> runtime.getAuthService().isAuthenticated(p))
				.map(p -> new IdentityResolver.OnlinePlayerAuth(p.getUUID(), p.getGameProfile().name(), true));

		IdentityResolver.RebindResult res = runtime.getIdentityResolver().rebindRecord(query, onlineAuth);
		return switch (res.status()) {
			case SAFE_MODE_BLOCKED -> {
				sendError(source, runtime, lang, "common.safe_mode_blocked", Map.of());
				yield 0;
			}
			case NOT_FOUND -> {
				sendError(source, runtime, lang, "common.player_not_found", Map.of("query", query));
				yield 0;
			}
			case AMBIGUOUS -> {
				sendError(source, runtime, lang, "common.ambiguous_player",
						Map.of("query", query, "uuids", String.join(", ", res.ambiguousUuids())));
				yield 0;
			}
			case UUID_CONFLICT -> {
				String conflictUuid = res.updatedRecord() != null && res.updatedRecord().uuid != null
						? res.updatedRecord().uuid.toString()
						: query;
				sendError(source, runtime, lang, "command.rebind.uuid_conflict", Map.of("uuid", conflictUuid));
				yield 0;
			}
			case REBOUND_ONLINE, RESET_TO_NULL -> {
				UUID prevUuid = res.previousRecord() != null ? res.previousRecord().uuid : null;
				if (prevUuid != null) {
					runtime.getConfirmationCoordinator().cancelPendingLink(prevUuid);
					runtime.getLiveStateEngine().clearPlayerState(prevUuid);
					ServerPlayer prevOnline = runtime.getServer().getPlayerList().getPlayer(prevUuid);
					if (prevOnline != null) {
						runtime.getScoreboardBadgeService().removeLiveBadge(prevOnline.getScoreboardName());
						runtime.getServer().getCommands().sendCommands(prevOnline);
					}
				}
				if (res.status() == IdentityResolver.RebindStatus.REBOUND_ONLINE && onlineMatch.isPresent()) {
					ServerPlayer p = onlineMatch.get();
					runtime.getConfirmationCoordinator().cancelPendingLink(p.getUUID());
					runtime.getServer().getCommands().sendCommands(p);
					runtime.triggerCoordinatedCheck(List.of(p));
					sendSuccess(source, runtime, lang, "command.rebind.online_success",
							Map.of("player", p.getGameProfile().name(), "uuid", p.getUUID().toString()));
				} else {
					sendSuccess(source, runtime, lang, "command.rebind.reset_success", Map.of("player", query));
				}
				yield 1;
			}
		};
	}

	private static int executeCheck(CommandContext<CommandSourceStack> ctx, String rawPlayer) {
		CommandSourceStack source = ctx.getSource();
		StreamAnnouncementRuntime runtime = StreamAnnouncementRuntime.getActiveRuntime();
		if (runtime == null) {
			return 0;
		}
		String lang = resolveLang(runtime, source);
		if (runtime.getConfigManager().isSafeMode() || runtime.getStreamerStore().isSafeMode()) {
			sendError(source, runtime, lang, "common.safe_mode_blocked", Map.of());
			return 0;
		}

		if (rawPlayer != null) {
			String trimmed = rawPlayer.trim();
			Optional<ServerPlayer> onlineOpt = findOnlinePlayer(runtime.getServer(), trimmed);
			if (onlineOpt.isEmpty()) {
				sendError(source, runtime, lang, "common.player_not_found", Map.of("query", trimmed));
				return 0;
			}
			ServerPlayer target = onlineOpt.get();
			long wait = runtime.getConfirmationCoordinator().tryConsumeAdminCheckTargetCooldown(target.getUUID());
			if (wait > 0) {
				sendError(source, runtime, lang, "command.check.cooldown", Map.of("seconds", Long.toString(wait)));
				return 0;
			}
			runtime.triggerCoordinatedCheck(List.of(target));
			sendSuccess(source, runtime, lang, "command.check.started_single",
					Map.of("player", target.getGameProfile().name()));
			return 1;
		}

		long wait = runtime.getConfirmationCoordinator().tryConsumeAdminCheckAllCooldown();
		if (wait > 0) {
			sendError(source, runtime, lang, "command.check.cooldown", Map.of("seconds", Long.toString(wait)));
			return 0;
		}
		List<ServerPlayer> online = runtime.getServer().getPlayerList().getPlayers();
		if (online.isEmpty()) {
			sendInfo(source, runtime, lang, "command.check.none_online", Map.of());
			return 1;
		}
		runtime.triggerCoordinatedCheck(online);
		sendSuccess(source, runtime, lang, "command.check.started_all",
				Map.of("count", Integer.toString(online.size())));
		return 1;
	}

	private static int executeReload(CommandContext<CommandSourceStack> ctx) {
		CommandSourceStack source = ctx.getSource();
		StreamAnnouncementRuntime runtime = StreamAnnouncementRuntime.getActiveRuntime();
		if (runtime == null) {
			return 0;
		}
		String lang = resolveLang(runtime, source);
		StreamAnnouncementRuntime.ReloadOutcome outcome = runtime.reloadAll();
		if (!outcome.configOk()) {
			sendError(source, runtime, lang, "command.reload.config_error",
					Map.of("error", outcome.configError() != null ? outcome.configError() : "JSON error"));
		}
		if (!outcome.streamersOk()) {
			sendError(source, runtime, lang, "command.reload.streamers_error",
					Map.of("error", outcome.streamersError() != null ? outcome.streamersError() : "JSON error"));
		}
		if (outcome.configOk() && outcome.streamersOk()) {
			sendSuccess(source, runtime, lang, "command.reload.success", Map.of());
			return 1;
		}
		return outcome.configOk() ? 1 : 0;
	}

	// ==================== Helpers ====================

	private static ServerPlayer requireAuthenticatedStreamer(
			CommandSourceStack source,
			StreamAnnouncementRuntime runtime
	) {
		String lang = resolveLang(runtime, source);
		ServerPlayer player = source.getPlayer();
		if (player == null) {
			sendError(source, runtime, lang, "common.player_only", Map.of());
			return null;
		}
		if (!runtime.getAuthService().isAuthenticated(player)) {
			sendError(source, runtime, lang, "common.not_authenticated", Map.of());
			return null;
		}
		ConfigData config = runtime.getConfigManager().getConfig();
		runtime.getIdentityResolver().resolveOrBindAuthenticatedPlayer(
				player.getUUID(), player.getGameProfile().name(), true, config.identityMode);
		if (!runtime.hasUsePermission(player)) {
			sendError(source, runtime, lang, "common.no_permission", Map.of());
			return null;
		}
		return player;
	}

	private static boolean isPlatformLookupAvailable(StreamAnnouncementRuntime runtime, Platform platform) {
		ConfigData cfg = runtime.getConfigManager().getConfig();
		ResolvedCredentials creds = runtime.getConfigManager().getCredentials();
		return switch (platform) {
			case TWITCH -> cfg.twitch != null && cfg.twitch.enabled && creds.hasTwitchCredentials();
			case KICK -> cfg.kick != null && cfg.kick.enabled && creds.hasKickCredentials();
			case YOUTUBE -> cfg.youtube != null && cfg.youtube.enabled
					&& (!"api".equalsIgnoreCase(cfg.youtube.mode) || creds.hasYouTubeApiKey());
		};
	}

	private static boolean isValidChannelSyntax(Platform platform, String trimmedChannel) {
		if (trimmedChannel == null || trimmedChannel.isEmpty() || trimmedChannel.chars().anyMatch(Character::isWhitespace)) {
			return false;
		}
		return switch (platform) {
			case TWITCH -> InputSanitizer.isValidTwitchLogin(trimmedChannel);
			case KICK -> InputSanitizer.isValidKickSlug(trimmedChannel);
			case YOUTUBE -> InputSanitizer.isValidYouTubeChannelId(trimmedChannel)
					|| InputSanitizer.normalizeYouTubeHandle(trimmedChannel).isPresent();
		};
	}

	private static Optional<ServerPlayer> findOnlinePlayer(MinecraftServer server, String query) {
		Optional<UUID> uuidOpt = InputSanitizer.tryParseUuid(query);
		if (uuidOpt.isPresent()) {
			return Optional.ofNullable(server.getPlayerList().getPlayer(uuidOpt.get()));
		}
		String norm = query.toLowerCase(Locale.ROOT);
		for (ServerPlayer player : server.getPlayerList().getPlayers()) {
			if (player.getGameProfile().name().toLowerCase(Locale.ROOT).equals(norm)) {
				return Optional.of(player);
			}
		}
		return Optional.empty();
	}

	private static String formatAccountsSummary(StreamerRecord rec, String emptyLabel) {
		List<String> parts = new ArrayList<>();
		if (rec.twitch != null) {
			parts.add("twitch:" + rec.twitch.login());
		}
		if (rec.kick != null) {
			parts.add("kick:" + rec.kick.slug());
		}
		if (rec.youtube != null) {
			String yt = rec.youtube.handle() != null && !rec.youtube.handle().isBlank()
					? rec.youtube.handle()
					: rec.youtube.channelId();
			parts.add("youtube:" + yt);
		}
		return parts.isEmpty() ? emptyLabel : String.join(", ", parts);
	}

	private static String executorKey(CommandSourceStack source) {
		ServerPlayer p = source.getPlayer();
		return p != null ? "player:" + p.getUUID() : "console:" + source.getTextName();
	}

	private static String resolveLang(StreamAnnouncementRuntime runtime, CommandSourceStack source) {
		ConfigData config = runtime.getConfigManager().getConfig();
		String clientLang = null;
		ServerPlayer player = source.getPlayer();
		if (player != null && player.clientInformation() != null) {
			clientLang = player.clientInformation().language();
		}
		return runtime.getLangManager().resolveLanguage(config.language, config.defaultLanguage, clientLang);
	}

	private static void sendInfo(
			CommandSourceStack source,
			StreamAnnouncementRuntime runtime,
			String lang,
			String key,
			Map<String, String> args
	) {
		MutableComponent msg = runtime.getLangManager().renderText(lang, key, args, INFO_STYLE);
		source.sendSuccess(() -> msg, false);
	}

	private static void sendSuccess(
			CommandSourceStack source,
			StreamAnnouncementRuntime runtime,
			String lang,
			String key,
			Map<String, String> args
	) {
		MutableComponent msg = runtime.getLangManager().renderText(lang, key, args, SUCCESS_STYLE);
		source.sendSuccess(() -> msg, false);
	}

	private static void sendError(
			CommandSourceStack source,
			StreamAnnouncementRuntime runtime,
			String lang,
			String key,
			Map<String, String> args
	) {
		source.sendFailure(runtime.getLangManager().renderText(lang, key, args, ERROR_STYLE));
	}
}
