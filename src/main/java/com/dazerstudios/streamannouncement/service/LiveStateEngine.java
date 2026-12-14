package com.dazerstudios.streamannouncement.service;

import com.dazerstudios.streamannouncement.api.Platform;
import com.dazerstudios.streamannouncement.api.StreamCheckResult;
import com.dazerstudios.streamannouncement.api.StreamPollStatus;
import com.dazerstudios.streamannouncement.config.ConfigData;
import com.dazerstudios.streamannouncement.storage.RuntimeStore;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Anti-spam state machine tracking per-(player, platform) live/offline/unknown states,
 * independent offline and disallowed-game grace accumulators, synthetic Kick session IDs,
 * out-of-order HTTP rejection, and unified evaluation across polls, category changes, and {@code /stream quiet}.
 */
public final class LiveStateEngine {
	public static final Duration UNKNOWN_TTL = Duration.ofMinutes(15);

	private final Clock clock;
	private final RuntimeStore runtimeStore;
	private final Map<UUID, PlayerLiveState> playerStates = new ConcurrentHashMap<>();
	private final AtomicLong syntheticKickCounter = new AtomicLong(1L);

	public LiveStateEngine(Clock clock, RuntimeStore runtimeStore) {
		this.clock = clock != null ? clock : Clock.systemUTC();
		this.runtimeStore = Objects.requireNonNull(runtimeStore, "runtimeStore");
	}

	public synchronized boolean processPollResult(
			UUID playerUuid,
			StreamCheckResult result,
			long requestStartedAt,
			int platformPollIntervalSeconds,
			ConfigData config
	) {
		if (playerUuid == null || result == null || config == null) {
			return false;
		}
		PlayerLiveState playerState = this.playerStates.computeIfAbsent(playerUuid, ignored -> new PlayerLiveState());
		PlatformState state = playerState.platforms.computeIfAbsent(result.platform(), ignored -> new PlatformState());

		if (requestStartedAt < state.lastAppliedRequestOrder) {
			return false;
		}
		state.lastAppliedRequestOrder = requestStartedAt;

		Instant now = this.clock.instant();
		int offlineGrace = Math.max(0, config.offlineGraceSeconds);
		int pollInterval = Math.max(1, platformPollIntervalSeconds);

		switch (result.status()) {
			case UNKNOWN -> handleUnknown(state, now);
			case LIVE -> handleLive(state, result, now, offlineGrace, pollInterval, config);
			case OFFLINE -> handleOffline(state, result, now, offlineGrace, pollInterval);
		}
		return true;
	}

	public synchronized EvaluationDecision evaluatePlayer(
			UUID playerUuid,
			String playerName,
			boolean hasUsePermission,
			boolean quiet,
			ConfigData config
	) {
		if (playerUuid == null || config == null || !hasUsePermission) {
			return new EvaluationDecision(false, List.of(), Optional.empty());
		}

		PlayerLiveState playerState = this.playerStates.get(playerUuid);
		if (playerState == null) {
			return new EvaluationDecision(false, List.of(), Optional.empty());
		}

		List<Platform> orderedPlatforms = orderedPlatforms(config);
		List<LivePlatformView> eligibleLive = new ArrayList<>();
		for (Platform platform : orderedPlatforms) {
			PlatformState st = playerState.platforms.get(platform);
			if (st != null && st.detectedLive && st.gameAllowed && st.currentSessionId != null) {
				eligibleLive.add(new LivePlatformView(
						platform,
						st.currentSessionId,
						st.title,
						st.gameName,
						st.streamUrl
				));
			}
		}

		if (eligibleLive.isEmpty() || quiet) {
			// Deferred suppression when quiet == true: never consumes sessionId
			return new EvaluationDecision(false, List.of(), Optional.empty());
		}

		Instant now = this.clock.instant();
		long nowEpoch = now.getEpochSecond();

		List<LivePlatformView> alreadyAnnounced = new ArrayList<>();
		List<LivePlatformView> unannounced = new ArrayList<>();
		for (LivePlatformView view : eligibleLive) {
			if (this.runtimeStore.isSessionAnnounced(view.sessionId())) {
				alreadyAnnounced.add(view);
			} else {
				unannounced.add(view);
			}
		}

		if (unannounced.isEmpty()) {
			return new EvaluationDecision(true, List.copyOf(eligibleLive), Optional.empty());
		}

		boolean hasActiveAnnouncedPlatform = !alreadyAnnounced.isEmpty();
		boolean cooldownActive = config.announceCooldownMinutes > 0
				&& playerState.lastGlobalAnnouncementAt != null
				&& Duration.between(playerState.lastGlobalAnnouncementAt, now)
						.compareTo(Duration.ofMinutes(config.announceCooldownMinutes)) < 0;

		if (hasActiveAnnouncedPlatform || cooldownActive) {
			// Definitive suppression: consume sessionIds so no phantom announcement fires when cooldown expires
			for (LivePlatformView suppressed : unannounced) {
				this.runtimeStore.markSessionAnnounced(suppressed.sessionId(), nowEpoch);
			}
			return new EvaluationDecision(true, List.copyOf(eligibleLive), Optional.empty());
		}

		for (LivePlatformView announced : unannounced) {
			this.runtimeStore.markSessionAnnounced(announced.sessionId(), nowEpoch);
		}
		playerState.lastGlobalAnnouncementAt = now;

		AnnouncementBatch batch = new AnnouncementBatch(playerUuid, playerName, List.copyOf(unannounced));
		return new EvaluationDecision(true, List.copyOf(eligibleLive), Optional.of(batch));
	}

	public synchronized Optional<String> getPinnedYouTubeVideoId(UUID playerUuid) {
		PlayerLiveState playerState = this.playerStates.get(playerUuid);
		if (playerState == null) {
			return Optional.empty();
		}
		PlatformState yt = playerState.platforms.get(Platform.YOUTUBE);
		if (yt == null || yt.pinnedYouTubeVideoId == null || yt.pinnedYouTubeVideoId.isBlank()) {
			return Optional.empty();
		}
		return Optional.of(yt.pinnedYouTubeVideoId);
	}

	public synchronized PlatformStatusSnapshot getPlatformSnapshot(UUID playerUuid, Platform platform) {
		PlayerLiveState playerState = this.playerStates.get(playerUuid);
		if (playerState == null) {
			return PlatformStatusSnapshot.offline();
		}
		PlatformState st = playerState.platforms.get(platform);
		if (st == null) {
			return PlatformStatusSnapshot.offline();
		}
		return new PlatformStatusSnapshot(
				st.lastObservedStatus,
				st.detectedLive,
				st.gameAllowed,
				st.currentSessionId,
				st.title,
				st.gameName,
				st.streamUrl
		);
	}

	public synchronized boolean isPlayerVisiblyLive(UUID playerUuid, boolean hasUsePermission, boolean quiet) {
		if (!hasUsePermission || quiet || playerUuid == null) {
			return false;
		}
		PlayerLiveState playerState = this.playerStates.get(playerUuid);
		if (playerState == null) {
			return false;
		}
		for (PlatformState st : playerState.platforms.values()) {
			if (st.detectedLive && st.gameAllowed) {
				return true;
			}
		}
		return false;
	}

	public synchronized Set<String> getActiveLiveSessionKeys() {
		Set<String> active = new LinkedHashSet<>();
		for (PlayerLiveState ps : this.playerStates.values()) {
			for (PlatformState st : ps.platforms.values()) {
				if (st.detectedLive && st.currentSessionId != null && !st.currentSessionId.isBlank()) {
					active.add(st.currentSessionId);
				}
			}
		}
		return active;
	}

	public synchronized void clearPlatformState(UUID playerUuid, Platform platform) {
		if (playerUuid == null || platform == null) {
			return;
		}
		PlayerLiveState ps = this.playerStates.get(playerUuid);
		if (ps != null) {
			ps.platforms.remove(platform);
		}
	}

	public synchronized void clearPlayerState(UUID playerUuid) {
		if (playerUuid != null) {
			this.playerStates.remove(playerUuid);
		}
	}

	public synchronized void clearPlayerLiveStatusKeepCooldown(UUID playerUuid) {
		if (playerUuid == null) {
			return;
		}
		PlayerLiveState ps = this.playerStates.get(playerUuid);
		if (ps != null) {
			ps.platforms.clear();
		}
	}

	private void handleUnknown(PlatformState state, Instant now) {
		state.lastObservedStatus = StreamPollStatus.UNKNOWN;
		if (state.unknownSince == null) {
			state.unknownSince = now;
		}
		// Pause offline and disallowed-game grace accumulators while UNKNOWN.
		// Only expire to OFFLINE once continuous UNKNOWN exceeds UNKNOWN_TTL (15 min).
		if (!Duration.between(state.unknownSince, now).minus(UNKNOWN_TTL).isNegative()) {
			transitionToOffline(state);
		}
	}

	private void handleLive(
			PlatformState state,
			StreamCheckResult result,
			Instant now,
			int offlineGraceSeconds,
			int pollIntervalSeconds,
			ConfigData config
	) {
		long elapsedSeconds = computeConfirmedElapsedSeconds(state, now, pollIntervalSeconds);
		state.unknownSince = null;
		state.lastKnownObservationAt = now;
		state.lastObservedStatus = StreamPollStatus.LIVE;
		state.accumulatedConfirmedOfflineSeconds = 0L;
		state.consecutiveConfirmedOfflineCycles = 0;

		boolean wasDetectedLive = state.detectedLive;
		state.detectedLive = true;

		if (result.sessionId() != null && !result.sessionId().isBlank()) {
			state.currentSessionId = result.sessionId();
		} else if (!wasDetectedLive || state.currentSessionId == null || state.currentSessionId.isBlank()) {
			// Kick start_time == null fallback: single stable synthetic ID generated only on OFFLINE -> LIVE
			state.currentSessionId = result.platform().id() + ":" + result.immutableChannelId()
					+ ":synthetic-" + this.syntheticKickCounter.getAndIncrement();
		}

		if (result.platform() == Platform.YOUTUBE && result.videoId() != null && !result.videoId().isBlank()) {
			state.pinnedYouTubeVideoId = result.videoId();
		}

		state.title = result.title() != null ? result.title() : "";
		state.gameName = result.gameName() != null ? result.gameName() : "";
		state.streamUrl = result.streamUrl();

		boolean allowedNow = isGameAllowed(result.platform(), state.gameName, config);
		if (allowedNow) {
			state.gameAllowed = true;
			state.accumulatedDisallowedGameSeconds = 0L;
		} else if (!wasDetectedLive) {
			// Stream started in a disallowed game -> immediately filtered
			state.gameAllowed = false;
			state.accumulatedDisallowedGameSeconds = 0L;
		} else if (state.gameAllowed) {
			// Mid-stream category change to disallowed game -> independent grace timer
			state.accumulatedDisallowedGameSeconds += elapsedSeconds;
			if (offlineGraceSeconds == 0 || state.accumulatedDisallowedGameSeconds >= offlineGraceSeconds) {
				state.gameAllowed = false;
			}
		}
	}

	private void handleOffline(
			PlatformState state,
			StreamCheckResult result,
			Instant now,
			int offlineGraceSeconds,
			int pollIntervalSeconds
	) {
		long elapsedSeconds = computeConfirmedElapsedSeconds(state, now, pollIntervalSeconds);
		state.unknownSince = null;
		state.lastKnownObservationAt = now;
		state.lastObservedStatus = StreamPollStatus.OFFLINE;

		if (result.platform() == Platform.YOUTUBE && result.videoExplicitlyEnded()) {
			state.pinnedYouTubeVideoId = null;
		}

		if (!state.detectedLive) {
			transitionToOffline(state);
			return;
		}

		state.consecutiveConfirmedOfflineCycles++;
		state.accumulatedConfirmedOfflineSeconds += elapsedSeconds;

		if (offlineGraceSeconds == 0) {
			transitionToOffline(state);
			return;
		}

		int requiredCycles = pollIntervalSeconds >= offlineGraceSeconds ? 2 : 1;
		if (state.consecutiveConfirmedOfflineCycles >= requiredCycles
				&& state.accumulatedConfirmedOfflineSeconds >= offlineGraceSeconds) {
			transitionToOffline(state);
		}
	}

	private static long computeConfirmedElapsedSeconds(PlatformState state, Instant now, int pollIntervalSeconds) {
		if (state.lastKnownObservationAt == null) {
			return pollIntervalSeconds;
		}
		if (state.unknownSince != null) {
			// Recovering from UNKNOWN: count at most one poll interval so UNKNOWN gaps never inflate accumulators
			return pollIntervalSeconds;
		}
		long delta = Duration.between(state.lastKnownObservationAt, now).toSeconds();
		return Math.max(0L, delta);
	}

	private static void transitionToOffline(PlatformState state) {
		state.detectedLive = false;
		state.gameAllowed = false;
		state.currentSessionId = null;
		state.pinnedYouTubeVideoId = null;
		state.title = "";
		state.gameName = "";
		state.streamUrl = null;
		state.accumulatedConfirmedOfflineSeconds = 0L;
		state.consecutiveConfirmedOfflineCycles = 0;
		state.accumulatedDisallowedGameSeconds = 0L;
		state.unknownSince = null;
		state.lastObservedStatus = StreamPollStatus.OFFLINE;
	}

	private static boolean isGameAllowed(Platform platform, String gameName, ConfigData config) {
		if (platform == Platform.YOUTUBE && config.youtube != null && config.youtube.ignoreGameFilter) {
			return true;
		}
		List<String> allowed = config.allowedGames;
		if (allowed == null || allowed.isEmpty()) {
			return true;
		}
		if (gameName == null || gameName.isBlank()) {
			return false;
		}
		String normGame = gameName.trim().toLowerCase(Locale.ROOT);
		for (String entry : allowed) {
			if (entry != null && entry.trim().toLowerCase(Locale.ROOT).equals(normGame)) {
				return true;
			}
		}
		return false;
	}

	private static List<Platform> orderedPlatforms(ConfigData config) {
		List<Platform> ordered = new ArrayList<>();
		if (config.platformPriority != null) {
			for (String id : config.platformPriority) {
				Platform.fromId(id).ifPresent(p -> {
					if (!ordered.contains(p)) {
						ordered.add(p);
					}
				});
			}
		}
		for (Platform p : Platform.values()) {
			if (!ordered.contains(p)) {
				ordered.add(p);
			}
		}
		return ordered;
	}

	private static final class PlayerLiveState {
		final Map<Platform, PlatformState> platforms = new EnumMap<>(Platform.class);
		Instant lastGlobalAnnouncementAt;
	}

	private static final class PlatformState {
		long lastAppliedRequestOrder = Long.MIN_VALUE;
		StreamPollStatus lastObservedStatus = StreamPollStatus.OFFLINE;
		boolean detectedLive = false;
		boolean gameAllowed = false;
		String currentSessionId;
		String pinnedYouTubeVideoId;
		String title = "";
		String gameName = "";
		URI streamUrl;
		Instant lastKnownObservationAt;
		Instant unknownSince;
		long accumulatedConfirmedOfflineSeconds = 0L;
		int consecutiveConfirmedOfflineCycles = 0;
		long accumulatedDisallowedGameSeconds = 0L;
	}

	public record LivePlatformView(
			Platform platform,
			String sessionId,
			String title,
			String gameName,
			URI streamUrl
	) {
	}

	public record AnnouncementBatch(
			UUID playerUuid,
			String playerName,
			List<LivePlatformView> platforms
	) {
	}

	public record EvaluationDecision(
			boolean shouldHaveBadge,
			List<LivePlatformView> visiblePlatforms,
			Optional<AnnouncementBatch> announcement
	) {
	}

	public record PlatformStatusSnapshot(
			StreamPollStatus status,
			boolean detectedLive,
			boolean gameAllowed,
			String sessionId,
			String title,
			String gameName,
			URI streamUrl
	) {
		public static PlatformStatusSnapshot offline() {
			return new PlatformStatusSnapshot(StreamPollStatus.OFFLINE, false, false, null, "", "", null);
		}
	}
}
