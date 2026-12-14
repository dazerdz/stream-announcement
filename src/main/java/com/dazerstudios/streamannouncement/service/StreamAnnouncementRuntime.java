package com.dazerstudios.streamannouncement.service;

import com.dazerstudios.streamannouncement.api.Platform;
import com.dazerstudios.streamannouncement.api.StreamCheckResult;
import com.dazerstudios.streamannouncement.api.StreamPollStatus;
import com.dazerstudios.streamannouncement.api.kick.KickClient;
import com.dazerstudios.streamannouncement.api.twitch.TwitchClient;
import com.dazerstudios.streamannouncement.api.youtube.YouTubeClient;
import com.dazerstudios.streamannouncement.commands.ConfirmationCoordinator;
import com.dazerstudios.streamannouncement.config.ConfigData;
import com.dazerstudios.streamannouncement.config.ConfigManager;
import com.dazerstudios.streamannouncement.config.ResolvedCredentials;
import com.dazerstudios.streamannouncement.integration.easyauth.AuthService;
import com.dazerstudios.streamannouncement.integration.permissions.PermissionService;
import com.dazerstudios.streamannouncement.integration.placeholders.PlaceholderBridge;
import com.dazerstudios.streamannouncement.lang.LangManager;
import com.dazerstudios.streamannouncement.storage.RuntimeStore;
import com.dazerstudios.streamannouncement.storage.StreamerRecord;
import com.dazerstudios.streamannouncement.storage.StreamerStore;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Per-server isolated runtime owning all executors, HTTP clients, state machines,
 * pending confirmations, and strict shutdown sequencing.
 */
public final class StreamAnnouncementRuntime {
	private static final Logger LOGGER = LoggerFactory.getLogger("StreamAnnouncement/Runtime");
	private static volatile StreamAnnouncementRuntime activeRuntime;

	private final MinecraftServer server;
	private final Clock clock;
	private final ConfigManager configManager;
	private final LangManager langManager;
	private final StreamerStore streamerStore;
	private final RuntimeStore runtimeStore;
	private final PermissionService permissionService;
	private final AuthService authService;
	private final IdentityResolver identityResolver;
	private final LiveStateEngine liveStateEngine;
	private final ScoreboardBadgeService scoreboardBadgeService;
	private final AnnouncementService announcementService;

	private final HttpClient httpClient;
	private final ScheduledExecutorService pollExecutor;
	private final ExecutorService ioExecutor;
	private final TwitchClient twitchClient;
	private final KickClient kickClient;
	private final YouTubeClient youtubeClient;

	private final AtomicBoolean shuttingDown = new AtomicBoolean(false);
	private final AtomicLong requestSequence = new AtomicLong(1L);
	private final Map<UUID, Instant> pendingJoinChecks = new ConcurrentHashMap<>();
	private final ConfirmationCoordinator confirmationCoordinator;

	private ScheduledFuture<?> twitchKickPollTask;
	private ScheduledFuture<?> youtubePollTask;
	private ScheduledFuture<?> purgeTask;
	private int scheduledTwitchKickInterval = -1;
	private int scheduledYouTubeInterval = -1;
	private int tickCounter = 0;

	public StreamAnnouncementRuntime(MinecraftServer server, Path configDir) {
		this.server = Objects.requireNonNull(server, "server");
		this.clock = Clock.systemUTC();

		this.configManager = new ConfigManager(
				configDir,
				System::getenv,
				soundId -> {
					Identifier parsed = Identifier.tryParse(soundId);
					return parsed != null && BuiltInRegistries.SOUND_EVENT.getOptional(parsed).isPresent();
				}
		);
		this.langManager = new LangManager(configDir);
		this.ioExecutor = Executors.newSingleThreadExecutor(r -> {
			Thread t = new Thread(r, "StreamAnnouncement-IO");
			t.setDaemon(true);
			return t;
		});
		this.streamerStore = new StreamerStore(configDir, this.ioExecutor);
		Path runtimeFile = server.getWorldPath(LevelResource.DATA).resolve("stream_announcement_runtime.json");
		this.runtimeStore = new RuntimeStore(runtimeFile, this.ioExecutor);

		this.permissionService = new PermissionService();
		this.authService = new AuthService();
		this.identityResolver = new IdentityResolver(this.streamerStore);
		this.liveStateEngine = new LiveStateEngine(this.clock, this.runtimeStore);
		this.scoreboardBadgeService = new ScoreboardBadgeService(server.getScoreboard(), this.runtimeStore);
		this.announcementService = new AnnouncementService();
		this.confirmationCoordinator = new ConfirmationCoordinator(this.clock);

		this.httpClient = HttpClient.newBuilder()
				.connectTimeout(Duration.ofSeconds(5))
				.build();
		this.pollExecutor = Executors.newScheduledThreadPool(2, r -> {
			Thread t = new Thread(r, "StreamAnnouncement-Poll");
			t.setDaemon(true);
			return t;
		});

		this.twitchClient = new TwitchClient(this.httpClient, this.clock, this.configManager::getCredentials);
		this.kickClient = new KickClient(this.httpClient, this.clock, this.configManager::getCredentials);
		this.youtubeClient = new YouTubeClient(
				this.httpClient,
				this.clock,
				() -> this.configManager.getConfig().youtube,
				this.configManager::getCredentials
		);
	}

	public static StreamAnnouncementRuntime getActiveRuntime() {
		return activeRuntime;
	}

	public static void setActiveRuntime(StreamAnnouncementRuntime runtime) {
		activeRuntime = runtime;
	}

	public void start() {
		this.configManager.loadOrCreate();
		this.streamerStore.load();
		this.runtimeStore.load();
		this.scoreboardBadgeService.recoverAllOrphansOnStartup();
		activeRuntime = this;
		reschedulePollTasks();
	}

	public void shutdown() {
		// 1. Atomic shutdown flag + detach active reference so trailing PLAYER_DISCONNECT / SERVER_TICK are no-ops
		this.shuttingDown.set(true);
		if (activeRuntime == this) {
			activeRuntime = null;
		}

		// 2. Cancel pollers & bound-wait HTTP client shutdown
		this.pollExecutor.shutdownNow();
		try {
			this.httpClient.shutdownNow();
			this.httpClient.awaitTermination(Duration.ofSeconds(2));
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		} catch (Exception e) {
			LOGGER.warn("Error shutting down HttpClient: {}", e.getMessage());
		}

		// 3. Clean sa_live members on main thread and enqueue final runtime state save
		this.scoreboardBadgeService.clearAllLiveBadgesOnShutdown();
		this.runtimeStore.scheduleSave(this.ioExecutor);

		// 4. Drain single-thread IO executor cleanly
		this.ioExecutor.shutdown();
		try {
			if (!this.ioExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
				LOGGER.warn("Timed out waiting for StreamAnnouncement-IO executor to drain.");
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	public boolean isShuttingDown() {
		return this.shuttingDown.get();
	}

	public void onServerTick() {
		if (this.shuttingDown.get()) {
			return;
		}
		this.tickCounter++;
		if (this.tickCounter % 20 != 0) {
			return;
		}

		List<ServerPlayer> online = this.server.getPlayerList().getPlayers();
		if (online.isEmpty()) {
			this.identityResolver.observeAuthTransitions(List.of());
			this.pendingJoinChecks.clear();
			return;
		}

		if (this.authService.isEasyAuthLoaded()) {
			List<IdentityResolver.OnlinePlayerAuth> states = online.stream()
					.map(p -> new IdentityResolver.OnlinePlayerAuth(
							p.getUUID(), p.getGameProfile().name(), this.authService.isAuthenticated(p)))
					.toList();
			List<IdentityResolver.AuthTransition> transitions = this.identityResolver.observeAuthTransitions(states);
			if (!transitions.isEmpty()) {
				Map<UUID, ServerPlayer> byUuid = new LinkedHashMap<>();
				for (ServerPlayer p : online) {
					byUuid.put(p.getUUID(), p);
				}
				List<ServerPlayer> newlyAuthenticated = new ArrayList<>();
				for (IdentityResolver.AuthTransition tr : transitions) {
					ServerPlayer p = byUuid.get(tr.uuid());
					if (p == null) {
						continue;
					}
					if (tr.becameAuthenticated()) {
						handleAuthenticatedJoinOrLogin(p);
						newlyAuthenticated.add(p);
					} else {
						// /logout detected -> pause polling & withdraw badge while keeping cooldown
						this.liveStateEngine.clearPlayerLiveStatusKeepCooldown(p.getUUID());
						this.scoreboardBadgeService.removeLiveBadge(p.getScoreboardName());
						this.server.getCommands().sendCommands(p);
					}
				}
				if (!newlyAuthenticated.isEmpty()) {
					triggerCoordinatedCheck(newlyAuthenticated);
				}
			}
		}

		if (!this.pendingJoinChecks.isEmpty()) {
			Instant now = this.clock.instant();
			List<ServerPlayer> ready = new ArrayList<>();
			for (ServerPlayer p : online) {
				Instant due = this.pendingJoinChecks.get(p.getUUID());
				if (due != null && !now.isBefore(due)) {
					this.pendingJoinChecks.remove(p.getUUID());
					if (this.authService.isAuthenticated(p)) {
						handleAuthenticatedJoinOrLogin(p);
						ready.add(p);
					}
				}
			}
			if (!ready.isEmpty()) {
				triggerCoordinatedCheck(ready);
			}
		}
	}

	public void onPlayerJoin(ServerPlayer player) {
		if (this.shuttingDown.get() || player == null) {
			return;
		}
		if (this.authService.isEasyAuthLoaded()) {
			if (this.authService.isAuthenticated(player)) {
				this.identityResolver.observeAuthTransitions(this.server.getPlayerList().getPlayers().stream()
						.map(p -> new IdentityResolver.OnlinePlayerAuth(
								p.getUUID(), p.getGameProfile().name(), this.authService.isAuthenticated(p)))
						.toList());
				handleAuthenticatedJoinOrLogin(player);
				triggerCoordinatedCheck(List.of(player));
			}
			return;
		}

		int delay = Math.max(0, this.configManager.getConfig().joinCheckDelaySeconds);
		if (delay == 0) {
			handleAuthenticatedJoinOrLogin(player);
			triggerCoordinatedCheck(List.of(player));
		} else {
			this.pendingJoinChecks.put(player.getUUID(), this.clock.instant().plusSeconds(delay));
		}
	}

	public void onPlayerDisconnect(ServerPlayer player) {
		if (this.shuttingDown.get() || player == null) {
			return;
		}
		UUID uuid = player.getUUID();
		this.pendingJoinChecks.remove(uuid);
		this.confirmationCoordinator.cancelPendingLink(uuid);
		this.identityResolver.clearAuthState(uuid);
		this.liveStateEngine.clearPlayerLiveStatusKeepCooldown(uuid);
		this.scoreboardBadgeService.removeLiveBadge(player.getScoreboardName());
	}

	public void handleAuthenticatedJoinOrLogin(ServerPlayer player) {
		if (this.shuttingDown.get() || player == null) {
			return;
		}
		ConfigData config = this.configManager.getConfig();
		this.identityResolver.resolveOrBindAuthenticatedPlayer(
				player.getUUID(), player.getGameProfile().name(), true, config.identityMode);
		boolean currentlyLive = this.liveStateEngine.isPlayerVisiblyLive(
				player.getUUID(), hasUsePermission(player), isPlayerQuiet(player.getUUID()));
		this.scoreboardBadgeService.recoverPlayerOnAuth(player.getScoreboardName(), currentlyLive);
		this.server.getCommands().sendCommands(player);
	}

	public boolean hasUsePermission(ServerPlayer player) {
		if (player == null) {
			return false;
		}
		ConfigData config = this.configManager.getConfig();
		boolean whitelisted = this.identityResolver.isWhitelisted(
				player.getUUID(), player.getGameProfile().name(), config.identityMode);
		return this.permissionService.hasUsePermission(player, config.requireWhitelist, whitelisted);
	}

	public void triggerCoordinatedCheck(Collection<ServerPlayer> players) {
		if (this.shuttingDown.get() || players == null || players.isEmpty() || this.configManager.isSafeMode()) {
			return;
		}
		ConfigData config = this.configManager.getConfig().deepCopy();
		ResolvedCredentials creds = this.configManager.getCredentials();
		List<PollTargetSnapshot> snapshots = captureEligibleSnapshots(players, config);
		if (snapshots.isEmpty()) {
			return;
		}

		long requestOrder = this.requestSequence.getAndIncrement();
		CompletableFuture<Map<String, StreamCheckResult>> twitchFuture = pollTwitchForSnapshots(
				snapshots, config, creds);
		CompletableFuture<Map<String, StreamCheckResult>> kickFuture = pollKickForSnapshots(
				snapshots, config, creds);
		CompletableFuture<Map<String, StreamCheckResult>> youtubeFuture = pollYouTubeForSnapshots(
				snapshots, config);

		CompletableFuture.allOf(twitchFuture, kickFuture, youtubeFuture).whenComplete((ignored, error) -> {
			if (this.shuttingDown.get()) {
				return;
			}
			Map<String, StreamCheckResult> twitchRes = twitchFuture.isCompletedExceptionally()
					? Map.of() : twitchFuture.join();
			Map<String, StreamCheckResult> kickRes = kickFuture.isCompletedExceptionally()
					? Map.of() : kickFuture.join();
			Map<String, StreamCheckResult> youtubeRes = youtubeFuture.isCompletedExceptionally()
					? Map.of() : youtubeFuture.join();

			this.server.execute(() -> applyBatchResults(
					snapshots, twitchRes, kickRes, youtubeRes, requestOrder, config, Set.of(Platform.TWITCH, Platform.KICK, Platform.YOUTUBE)));
		});
	}

	public ReloadOutcome reloadAll() {
		ConfigManager.LoadResult cfgResult = this.configManager.reload();
		StreamerStore.LoadResult strResult = this.streamerStore.reload();
		this.langManager.reload();

		this.twitchClient.resetState();
		this.kickClient.resetState();
		this.youtubeClient.resetState();

		ConfigData config = this.configManager.getConfig();
		this.scoreboardBadgeService.updateBadgeStyle(config);
		reschedulePollTasks();

		for (ServerPlayer player : this.server.getPlayerList().getPlayers()) {
			this.server.getCommands().sendCommands(player);
			if (this.authService.isAuthenticated(player)) {
				evaluateAndSyncOnlinePlayer(player, config);
			}
		}

		return new ReloadOutcome(
				cfgResult.success(),
				cfgResult.errorMessage(),
				strResult.success(),
				strResult.errorMessage()
		);
	}

	public void evaluateAndSyncOnlinePlayer(ServerPlayer player, ConfigData config) {
		if (player == null || config == null || this.shuttingDown.get()) {
			return;
		}
		if (!this.authService.isAuthenticated(player)) {
			this.scoreboardBadgeService.removeLiveBadge(player.getScoreboardName());
			return;
		}
		boolean useAllowed = hasUsePermission(player);
		boolean quiet = isPlayerQuiet(player.getUUID());
		LiveStateEngine.EvaluationDecision decision = this.liveStateEngine.evaluatePlayer(
				player.getUUID(), player.getGameProfile().name(), useAllowed, quiet, config);

		if (decision.shouldHaveBadge()) {
			this.scoreboardBadgeService.applyLiveBadge(player.getUUID(), player.getScoreboardName(), config);
		} else {
			this.scoreboardBadgeService.removeLiveBadge(player.getScoreboardName());
		}

		decision.announcement().ifPresent(batch ->
				this.announcementService.broadcastAnnouncement(this.server, batch, config, this.langManager));
	}

	public PlaceholderBridge.PlayerStreamSnapshot buildPlaceholderSnapshot(ServerPlayer player) {
		if (this.shuttingDown.get() || player == null || !this.authService.isAuthenticated(player)
				|| !hasUsePermission(player) || isPlayerQuiet(player.getUUID())) {
			return PlaceholderBridge.PlayerStreamSnapshot.offline();
		}

		ConfigData config = this.configManager.getConfig();
		LiveStateEngine.EvaluationDecision decision = this.liveStateEngine.evaluatePlayer(
				player.getUUID(), player.getGameProfile().name(), true, false, config);
		if (decision.visiblePlatforms().isEmpty()) {
			return PlaceholderBridge.PlayerStreamSnapshot.offline();
		}

		List<LiveStateEngine.LivePlatformView> platforms = decision.visiblePlatforms();
		LiveStateEngine.LivePlatformView primary = platforms.get(0);
		String platformList = platforms.stream()
				.map(v -> v.platform().displayName())
				.collect(Collectors.joining(", "));
		String url = primary.streamUrl() != null ? primary.streamUrl().toString() : "";
		String title = primary.title() != null ? primary.title() : "";
		Component badge = ScoreboardBadgeService.buildBadgeComponent(config);

		return new PlaceholderBridge.PlayerStreamSnapshot(true, badge, platformList, url, title);
	}

	private synchronized void reschedulePollTasks() {
		if (this.shuttingDown.get()) {
			return;
		}
		ConfigData config = this.configManager.getConfig();
		int tkInterval = Math.max(15, config.pollIntervalSeconds);
		int ytInterval = config.youtube != null ? Math.max(60, config.youtube.pollIntervalSeconds) : 180;

		if (this.twitchKickPollTask == null || this.scheduledTwitchKickInterval != tkInterval) {
			if (this.twitchKickPollTask != null) {
				this.twitchKickPollTask.cancel(false);
			}
			this.scheduledTwitchKickInterval = tkInterval;
			this.twitchKickPollTask = this.pollExecutor.scheduleWithFixedDelay(
					this::runTwitchKickPollCycle, tkInterval, tkInterval, TimeUnit.SECONDS);
		}

		if (this.youtubePollTask == null || this.scheduledYouTubeInterval != ytInterval) {
			if (this.youtubePollTask != null) {
				this.youtubePollTask.cancel(false);
			}
			this.scheduledYouTubeInterval = ytInterval;
			this.youtubePollTask = this.pollExecutor.scheduleWithFixedDelay(
					this::runYouTubePollCycle, ytInterval, ytInterval, TimeUnit.SECONDS);
		}

		if (this.purgeTask == null) {
			this.purgeTask = this.pollExecutor.scheduleWithFixedDelay(
					this::runSessionPurgeCycle, 1, 1, TimeUnit.HOURS);
		}
	}

	private void runTwitchKickPollCycle() {
		if (this.shuttingDown.get() || this.configManager.isSafeMode()) {
			return;
		}
		CompletableFuture<List<PollTargetSnapshot>> snapshotFuture = new CompletableFuture<>();
		this.server.execute(() -> {
			if (this.shuttingDown.get()) {
				snapshotFuture.complete(List.of());
				return;
			}
			ConfigData cfg = this.configManager.getConfig().deepCopy();
			snapshotFuture.complete(captureEligibleSnapshots(this.server.getPlayerList().getPlayers(), cfg));
		});

		List<PollTargetSnapshot> snapshots;
		try {
			snapshots = snapshotFuture.get(3, TimeUnit.SECONDS);
		} catch (Exception e) {
			return;
		}
		if (snapshots.isEmpty() || this.shuttingDown.get()) {
			return;
		}

		ConfigData config = this.configManager.getConfig().deepCopy();
		ResolvedCredentials creds = this.configManager.getCredentials();
		long requestOrder = this.requestSequence.getAndIncrement();

		CompletableFuture<Map<String, StreamCheckResult>> twitchFuture = pollTwitchForSnapshots(
				snapshots, config, creds);
		CompletableFuture<Map<String, StreamCheckResult>> kickFuture = pollKickForSnapshots(
				snapshots, config, creds);

		CompletableFuture.allOf(twitchFuture, kickFuture).whenComplete((ignored, error) -> {
			if (this.shuttingDown.get()) {
				return;
			}
			Map<String, StreamCheckResult> twitchRes = twitchFuture.isCompletedExceptionally()
					? Map.of() : twitchFuture.join();
			Map<String, StreamCheckResult> kickRes = kickFuture.isCompletedExceptionally()
					? Map.of() : kickFuture.join();

			this.server.execute(() -> applyBatchResults(
					snapshots, twitchRes, kickRes, Map.of(), requestOrder, config, Set.of(Platform.TWITCH, Platform.KICK)));
		});
	}

	private void runYouTubePollCycle() {
		if (this.shuttingDown.get() || this.configManager.isSafeMode()) {
			return;
		}
		CompletableFuture<List<PollTargetSnapshot>> snapshotFuture = new CompletableFuture<>();
		this.server.execute(() -> {
			if (this.shuttingDown.get()) {
				snapshotFuture.complete(List.of());
				return;
			}
			ConfigData cfg = this.configManager.getConfig().deepCopy();
			snapshotFuture.complete(captureEligibleSnapshots(this.server.getPlayerList().getPlayers(), cfg));
		});

		List<PollTargetSnapshot> snapshots;
		try {
			snapshots = snapshotFuture.get(3, TimeUnit.SECONDS);
		} catch (Exception e) {
			return;
		}
		if (snapshots.isEmpty() || this.shuttingDown.get()) {
			return;
		}

		ConfigData config = this.configManager.getConfig().deepCopy();
		long requestOrder = this.requestSequence.getAndIncrement();

		pollYouTubeForSnapshots(snapshots, config).whenComplete((ytRes, error) -> {
			if (this.shuttingDown.get() || error != null) {
				return;
			}
			this.server.execute(() -> applyBatchResults(
					snapshots, Map.of(), Map.of(), ytRes, requestOrder, config, Set.of(Platform.YOUTUBE)));
		});
	}

	private void runSessionPurgeCycle() {
		if (this.shuttingDown.get()) {
			return;
		}
		Set<String> activeLiveKeys = this.liveStateEngine.getActiveLiveSessionKeys();
		this.runtimeStore.purgeExpiredSessions(
				this.clock.instant().getEpochSecond(),
				RuntimeStore.DEFAULT_SESSION_TTL_SECONDS,
				activeLiveKeys
		);
	}

	private List<PollTargetSnapshot> captureEligibleSnapshots(Collection<ServerPlayer> players, ConfigData config) {
		List<PollTargetSnapshot> list = new ArrayList<>();
		for (ServerPlayer player : players) {
			if (player == null || !this.authService.isAuthenticated(player)) {
				continue;
			}
			boolean allowed = hasUsePermission(player);
			if (!allowed) {
				this.liveStateEngine.clearPlayerLiveStatusKeepCooldown(player.getUUID());
				this.scoreboardBadgeService.removeLiveBadge(player.getScoreboardName());
				continue;
			}
			Optional<StreamerRecord> recOpt = resolveSnapshotRecord(player, config);
			if (recOpt.isEmpty() || !recOpt.get().hasAnyLinkedAccount()) {
				continue;
			}
			StreamerRecord rec = recOpt.get();
			String pinnedYt = this.liveStateEngine.getPinnedYouTubeVideoId(player.getUUID()).orElse(null);
			list.add(new PollTargetSnapshot(
					player.getUUID(),
					player.getGameProfile().name(),
					player.getScoreboardName(),
					rec,
					pinnedYt
			));
		}
		return list;
	}

	private Optional<StreamerRecord> resolveSnapshotRecord(ServerPlayer player, ConfigData config) {
		if ("username".equalsIgnoreCase(config.identityMode)) {
			List<StreamerRecord> matches = this.streamerStore.findAllByUsername(player.getGameProfile().name());
			return matches.size() == 1 ? Optional.of(matches.get(0)) : Optional.empty();
		}
		return this.streamerStore.findByUuid(player.getUUID());
	}

	private CompletableFuture<Map<String, StreamCheckResult>> pollTwitchForSnapshots(
			List<PollTargetSnapshot> snapshots,
			ConfigData config,
			ResolvedCredentials creds
	) {
		if (config.twitch == null || !config.twitch.enabled || !creds.hasTwitchCredentials()) {
			return CompletableFuture.completedFuture(Map.of());
		}
		Map<String, StreamerRecord.TwitchAccount> unique = new LinkedHashMap<>();
		for (PollTargetSnapshot s : snapshots) {
			if (s.record().twitch != null && s.record().twitch.userId() != null) {
				unique.putIfAbsent(s.record().twitch.userId(), s.record().twitch);
			}
		}
		if (unique.isEmpty()) {
			return CompletableFuture.completedFuture(Map.of());
		}
		return this.twitchClient.checkStreamsBatch(new ArrayList<>(unique.values()));
	}

	private CompletableFuture<Map<String, StreamCheckResult>> pollKickForSnapshots(
			List<PollTargetSnapshot> snapshots,
			ConfigData config,
			ResolvedCredentials creds
	) {
		if (config.kick == null || !config.kick.enabled || !creds.hasKickCredentials()) {
			return CompletableFuture.completedFuture(Map.of());
		}
		Map<Long, StreamerRecord.KickAccount> unique = new LinkedHashMap<>();
		for (PollTargetSnapshot s : snapshots) {
			if (s.record().kick != null && s.record().kick.broadcasterUserId() > 0) {
				unique.putIfAbsent(s.record().kick.broadcasterUserId(), s.record().kick);
			}
		}
		if (unique.isEmpty()) {
			return CompletableFuture.completedFuture(Map.of());
		}
		return this.kickClient.checkStreamsBatch(new ArrayList<>(unique.values()));
	}

	private CompletableFuture<Map<String, StreamCheckResult>> pollYouTubeForSnapshots(
			List<PollTargetSnapshot> snapshots,
			ConfigData config
	) {
		if (config.youtube == null || !config.youtube.enabled) {
			return CompletableFuture.completedFuture(Map.of());
		}
		Map<String, YouTubeClient.YouTubePollTarget> unique = new LinkedHashMap<>();
		for (PollTargetSnapshot s : snapshots) {
			if (s.record().youtube != null && s.record().youtube.channelId() != null) {
				unique.putIfAbsent(
						s.record().youtube.channelId(),
						new YouTubeClient.YouTubePollTarget(
								s.record().youtube.channelId(),
								s.record().youtube.handle(),
								s.pinnedYouTubeVideoId()
						)
				);
			}
		}
		if (unique.isEmpty()) {
			return CompletableFuture.completedFuture(Map.of());
		}
		return this.youtubeClient.checkStreamsBatch(new ArrayList<>(unique.values()));
	}

	private void applyBatchResults(
			List<PollTargetSnapshot> snapshots,
			Map<String, StreamCheckResult> twitchResults,
			Map<String, StreamCheckResult> kickResults,
			Map<String, StreamCheckResult> youtubeResults,
			long requestOrder,
			ConfigData config,
			Set<Platform> polledPlatforms
	) {
		if (this.shuttingDown.get()) {
			return;
		}
		int tkInterval = Math.max(15, config.pollIntervalSeconds);
		int ytInterval = config.youtube != null ? Math.max(60, config.youtube.pollIntervalSeconds) : 180;

		for (PollTargetSnapshot snap : snapshots) {
			ServerPlayer player = this.server.getPlayerList().getPlayer(snap.uuid());
			if (player == null || !this.authService.isAuthenticated(player)) {
				continue;
			}

			if (polledPlatforms.contains(Platform.TWITCH) && snap.record().twitch != null) {
				StreamCheckResult res = twitchResults.get(snap.record().twitch.userId());
				if (res != null) {
					this.liveStateEngine.processPollResult(snap.uuid(), res, requestOrder, tkInterval, config);
					syncDisplayHandleIfChanged(snap.uuid(), Platform.TWITCH, res);
				}
			}
			if (polledPlatforms.contains(Platform.KICK) && snap.record().kick != null) {
				StreamCheckResult res = kickResults.get(Long.toString(snap.record().kick.broadcasterUserId()));
				if (res != null) {
					this.liveStateEngine.processPollResult(snap.uuid(), res, requestOrder, tkInterval, config);
					syncDisplayHandleIfChanged(snap.uuid(), Platform.KICK, res);
				}
			}
			if (polledPlatforms.contains(Platform.YOUTUBE) && snap.record().youtube != null) {
				StreamCheckResult res = youtubeResults.get(snap.record().youtube.channelId());
				if (res != null) {
					this.liveStateEngine.processPollResult(snap.uuid(), res, requestOrder, ytInterval, config);
				}
			}

			evaluateAndSyncOnlinePlayer(player, config);
		}
	}

	private void syncDisplayHandleIfChanged(UUID uuid, Platform platform, StreamCheckResult result) {
		if (result.status() == StreamPollStatus.UNKNOWN || result.updatedDisplayHandle() == null
				|| result.updatedDisplayHandle().isBlank()) {
			return;
		}
		this.streamerStore.mutate(view -> {
			for (StreamerRecord rec : view.records()) {
				if (!uuid.equals(rec.uuid)) {
					continue;
				}
				if (platform == Platform.TWITCH && rec.twitch != null
						&& !result.updatedDisplayHandle().equals(rec.twitch.login())) {
					rec.twitch = new StreamerRecord.TwitchAccount(rec.twitch.userId(), result.updatedDisplayHandle());
					view.markDirty();
				} else if (platform == Platform.KICK && rec.kick != null
						&& !result.updatedDisplayHandle().equals(rec.kick.slug())) {
					rec.kick = new StreamerRecord.KickAccount(rec.kick.broadcasterUserId(), result.updatedDisplayHandle());
					view.markDirty();
				}
				break;
			}
			return null;
		});
	}

	private boolean isPlayerQuiet(UUID uuid) {
		return this.streamerStore.findByUuid(uuid).map(r -> r.quiet).orElse(false);
	}

	public MinecraftServer getServer() {
		return this.server;
	}

	public Clock getClock() {
		return this.clock;
	}

	public ConfigManager getConfigManager() {
		return this.configManager;
	}

	public LangManager getLangManager() {
		return this.langManager;
	}

	public StreamerStore getStreamerStore() {
		return this.streamerStore;
	}

	public RuntimeStore getRuntimeStore() {
		return this.runtimeStore;
	}

	public PermissionService getPermissionService() {
		return this.permissionService;
	}

	public AuthService getAuthService() {
		return this.authService;
	}

	public IdentityResolver getIdentityResolver() {
		return this.identityResolver;
	}

	public LiveStateEngine getLiveStateEngine() {
		return this.liveStateEngine;
	}

	public ScoreboardBadgeService getScoreboardBadgeService() {
		return this.scoreboardBadgeService;
	}

	public TwitchClient getTwitchClient() {
		return this.twitchClient;
	}

	public KickClient getKickClient() {
		return this.kickClient;
	}

	public YouTubeClient getYoutubeClient() {
		return this.youtubeClient;
	}

	public ConfirmationCoordinator getConfirmationCoordinator() {
		return this.confirmationCoordinator;
	}

	public record ReloadOutcome(
			boolean configOk,
			String configError,
			boolean streamersOk,
			String streamersError
	) {
	}

	private record PollTargetSnapshot(
			UUID uuid,
			String username,
			String scoreboardName,
			StreamerRecord record,
			String pinnedYouTubeVideoId
	) {
	}
}
