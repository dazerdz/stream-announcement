package com.dazerstudios.streamannouncement.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.dazerstudios.streamannouncement.api.MutableTestClock;
import com.dazerstudios.streamannouncement.api.Platform;
import com.dazerstudios.streamannouncement.api.StreamCheckResult;
import com.dazerstudios.streamannouncement.api.StreamPollStatus;
import com.dazerstudios.streamannouncement.config.ConfigData;
import com.dazerstudios.streamannouncement.storage.RuntimeStore;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class LiveStateEngineTest {
	@Test
	void pausesOfflineGraceDuringUnknownAndExpiresUnknownAfter15Minutes(@TempDir Path tempDir) {
		MutableTestClock clock = new MutableTestClock(Instant.parse("2026-12-14T12:00:00Z"));
		RuntimeStore runtimeStore = new RuntimeStore(tempDir.resolve("runtime.json"));
		LiveStateEngine engine = new LiveStateEngine(clock, runtimeStore);
		ConfigData cfg = ConfigData.defaults();
		cfg.offlineGraceSeconds = 180;
		UUID player = UUID.randomUUID();

		// Goes LIVE at T=0
		engine.processPollResult(player, twitchLive("s1", "Minecraft"), 1L, 60, cfg);
		LiveStateEngine.EvaluationDecision initial = engine.evaluatePlayer(player, "DazerDz", true, false, cfg);
		assertTrue(initial.shouldHaveBadge());
		assertTrue(initial.announcement().isPresent());

		// T=60: 1st confirmed OFFLINE (accumulated = 60s)
		clock.advance(Duration.ofSeconds(60));
		engine.processPollResult(player, StreamCheckResult.offline(Platform.TWITCH, "1", "dazer"), 2L, 60, cfg);
		assertTrue(engine.isPlayerVisiblyLive(player, true, false));

		// T=120 & T=600: UNKNOWN for 8 minutes -> accumulator must stay paused
		clock.advance(Duration.ofSeconds(60));
		engine.processPollResult(player, StreamCheckResult.unknown(Platform.TWITCH, "1"), 3L, 60, cfg);
		clock.advance(Duration.ofMinutes(8));
		engine.processPollResult(player, StreamCheckResult.unknown(Platform.TWITCH, "1"), 4L, 60, cfg);
		assertTrue(engine.isPlayerVisiblyLive(player, true, false));

		// T=660: 2nd confirmed OFFLINE -> still < 180s total confirmed offline
		clock.advance(Duration.ofSeconds(60));
		engine.processPollResult(player, StreamCheckResult.offline(Platform.TWITCH, "1", "dazer"), 5L, 60, cfg);
		assertTrue(engine.isPlayerVisiblyLive(player, true, false));

		// T=720: 3rd confirmed OFFLINE -> reaches 180s -> transitions to OFFLINE
		clock.advance(Duration.ofSeconds(60));
		engine.processPollResult(player, StreamCheckResult.offline(Platform.TWITCH, "1", "dazer"), 6L, 60, cfg);
		assertFalse(engine.isPlayerVisiblyLive(player, true, false));

		// Continuous UNKNOWN TTL (15 min) forces clean OFFLINE recovery
		engine.processPollResult(player, twitchLive("s2", "Minecraft"), 7L, 60, cfg);
		assertTrue(engine.isPlayerVisiblyLive(player, true, false));
		engine.processPollResult(player, StreamCheckResult.unknown(Platform.TWITCH, "1"), 8L, 60, cfg);
		clock.advance(Duration.ofMinutes(15));
		engine.processPollResult(player, StreamCheckResult.unknown(Platform.TWITCH, "1"), 9L, 60, cfg);
		assertFalse(engine.isPlayerVisiblyLive(player, true, false));
	}

	@Test
	void enforcesTwoOfflineCyclesWhenIntervalExceedsGraceAndOneCycleWhenGraceIsZero(@TempDir Path tempDir) {
		MutableTestClock clock = new MutableTestClock(Instant.parse("2026-12-14T12:00:00Z"));
		RuntimeStore runtimeStore = new RuntimeStore(tempDir.resolve("runtime.json"));
		LiveStateEngine engine = new LiveStateEngine(clock, runtimeStore);
		ConfigData cfg = ConfigData.defaults();
		cfg.offlineGraceSeconds = 60;
		UUID player = UUID.randomUUID();

		// YouTube pollInterval (180s) >= offlineGraceSeconds (60s) -> requires >= 2 confirmed OFFLINE cycles
		engine.processPollResult(player, youtubeLive("vid11111111"), 1L, 180, cfg);
		assertTrue(engine.isPlayerVisiblyLive(player, true, false));

		clock.advance(Duration.ofSeconds(180));
		engine.processPollResult(player, StreamCheckResult.offlineEndedVideo(Platform.YOUTUBE, "UC1"), 2L, 180, cfg);
		assertTrue(engine.isPlayerVisiblyLive(player, true, false), "1st OFFLINE cycle must not end stream");
		assertTrue(engine.getPinnedYouTubeVideoId(player).isEmpty(), "Pinned videoId must be released immediately");

		clock.advance(Duration.ofSeconds(180));
		engine.processPollResult(player, StreamCheckResult.offline(Platform.YOUTUBE, "UC1", null), 3L, 180, cfg);
		assertFalse(engine.isPlayerVisiblyLive(player, true, false), "2nd OFFLINE cycle completes transition");

		// When offlineGraceSeconds == 0, transitions on the very first confirmed OFFLINE
		cfg.offlineGraceSeconds = 0;
		engine.processPollResult(player, twitchLive("s3", "Minecraft"), 4L, 60, cfg);
		assertTrue(engine.isPlayerVisiblyLive(player, true, false));
		clock.advance(Duration.ofSeconds(60));
		engine.processPollResult(player, StreamCheckResult.offline(Platform.TWITCH, "1", "dazer"), 5L, 60, cfg);
		assertFalse(engine.isPlayerVisiblyLive(player, true, false));
	}

	@Test
	void handlesDefinitiveVsDeferredSuppressionQuietStaggeredMultistreamAndOutOfOrderRejection(@TempDir Path tempDir) {
		MutableTestClock clock = new MutableTestClock(Instant.parse("2026-12-14T12:00:00Z"));
		RuntimeStore runtimeStore = new RuntimeStore(tempDir.resolve("runtime.json"));
		LiveStateEngine engine = new LiveStateEngine(clock, runtimeStore);
		ConfigData cfg = ConfigData.defaults();
		cfg.announceCooldownMinutes = 30;
		cfg.allowedGames = List.of("Minecraft");
		UUID player = UUID.randomUUID();

		// 1. Starts with quiet=true -> deferred suppression (does NOT consume sessionId)
		engine.processPollResult(player, twitchLive("tw_1", "Minecraft"), 10L, 60, cfg);
		LiveStateEngine.EvaluationDecision quietDecision = engine.evaluatePlayer(player, "DazerDz", true, true, cfg);
		assertFalse(quietDecision.shouldHaveBadge());
		assertTrue(quietDecision.announcement().isEmpty());
		assertFalse(runtimeStore.isSessionAnnounced("twitch:tw_1"));

		// Disabling quiet announces ONCE; toggling quiet again never re-announces
		LiveStateEngine.EvaluationDecision unquietDecision = engine.evaluatePlayer(player, "DazerDz", true, false, cfg);
		assertTrue(unquietDecision.shouldHaveBadge());
		assertTrue(unquietDecision.announcement().isPresent());
		assertTrue(runtimeStore.isSessionAnnounced("twitch:tw_1"));
		assertTrue(engine.evaluatePlayer(player, "DazerDz", true, false, cfg).announcement().isEmpty());

		// 2. Staggered multistream: Kick goes live while Twitch is active & eligible -> consumes Kick sessionId silently
		clock.advance(Duration.ofMinutes(5));
		engine.processPollResult(player, kickLiveNoStartTime("100"), 11L, 60, cfg);
		String syntheticKickId = engine.getPlatformSnapshot(player, Platform.KICK).sessionId();
		assertNotNull(syntheticKickId);
		// Consecutive Kick poll with start_time == null MUST reuse the exact same synthetic sessionId
		clock.advance(Duration.ofSeconds(60));
		engine.processPollResult(player, kickLiveNoStartTime("100"), 12L, 60, cfg);
		assertEquals(syntheticKickId, engine.getPlatformSnapshot(player, Platform.KICK).sessionId());

		LiveStateEngine.EvaluationDecision multi = engine.evaluatePlayer(player, "DazerDz", true, false, cfg);
		assertTrue(multi.announcement().isEmpty(), "Staggered multistream must not emit a second announcement");
		assertTrue(runtimeStore.isSessionAnnounced(syntheticKickId), "Definitive suppression must consume sessionId");
		assertEquals(2, multi.visiblePlatforms().size());

		// 3. Out-of-order HTTP response (requestStartedAt < lastApplied) must be discarded
		assertFalse(engine.processPollResult(
				player, StreamCheckResult.offline(Platform.TWITCH, "1", "dazer"), 5L, 60, cfg));
		assertEquals(StreamPollStatus.LIVE, engine.getPlatformSnapshot(player, Platform.TWITCH).status());

		// 4. Cooldown suppression is definitive (consumes new sessionId so no phantom announcement occurs after 30m)
		cfg.offlineGraceSeconds = 0;
		engine.processPollResult(player, StreamCheckResult.offline(Platform.TWITCH, "1", "dazer"), 13L, 60, cfg);
		engine.processPollResult(player, StreamCheckResult.offline(Platform.KICK, "100", "dazer"), 13L, 60, cfg);
		clock.advance(Duration.ofMinutes(2));
		engine.processPollResult(player, twitchLive("tw_restart", "Minecraft"), 14L, 60, cfg);
		LiveStateEngine.EvaluationDecision suppressedByCooldown =
				engine.evaluatePlayer(player, "DazerDz", true, false, cfg);
		assertTrue(suppressedByCooldown.shouldHaveBadge());
		assertTrue(suppressedByCooldown.announcement().isEmpty());
		assertTrue(runtimeStore.isSessionAnnounced("twitch:tw_restart"));

		clock.advance(Duration.ofMinutes(35));
		assertTrue(engine.evaluatePlayer(player, "DazerDz", true, false, cfg).announcement().isEmpty(),
				"Must NOT fire phantom announcement after cooldown expires");

		// 5. Marathon >24h active session preserved during TTL purge
		runtimeStore.markSessionAnnounced("twitch:tw_restart", 10L);
		Set<String> active = engine.getActiveLiveSessionKeys();
		assertTrue(active.contains("twitch:tw_restart"));
		assertEquals(0, runtimeStore.purgeExpiredSessions(200_000L, RuntimeStore.DEFAULT_SESSION_TTL_SECONDS, active));
		assertTrue(runtimeStore.isSessionAnnounced("twitch:tw_restart"));
	}

	@Test
	void handlesMidStreamDisallowedGameChangeAndDeferredAllowedGameAnnouncement(@TempDir Path tempDir) {
		MutableTestClock clock = new MutableTestClock(Instant.parse("2026-12-14T12:00:00Z"));
		RuntimeStore runtimeStore = new RuntimeStore(tempDir.resolve("runtime.json"));
		LiveStateEngine engine = new LiveStateEngine(clock, runtimeStore);
		ConfigData cfg = ConfigData.defaults();
		cfg.allowedGames = List.of("Minecraft");
		cfg.offlineGraceSeconds = 120;
		UUID player = UUID.randomUUID();

		// Starts in disallowed game -> deferred (not announced, sessionId not consumed)
		engine.processPollResult(player, twitchLive("tw_game", "Just Chatting"), 1L, 60, cfg);
		LiveStateEngine.EvaluationDecision filteredStart = engine.evaluatePlayer(player, "DazerDz", true, false, cfg);
		assertFalse(filteredStart.shouldHaveBadge());
		assertTrue(filteredStart.announcement().isEmpty());
		assertFalse(runtimeStore.isSessionAnnounced("twitch:tw_game"));

		// Switches to Minecraft -> announces once and applies badge
		clock.advance(Duration.ofSeconds(60));
		engine.processPollResult(player, twitchLive("tw_game", "Minecraft"), 2L, 60, cfg);
		LiveStateEngine.EvaluationDecision allowedSwitch = engine.evaluatePlayer(player, "DazerDz", true, false, cfg);
		assertTrue(allowedSwitch.shouldHaveBadge());
		assertTrue(allowedSwitch.announcement().isPresent());

		// Mid-stream switch to disallowed game -> keeps badge during grace, removes after 120s
		clock.advance(Duration.ofSeconds(60));
		engine.processPollResult(player, twitchLive("tw_game", "Valorant"), 3L, 60, cfg);
		assertTrue(engine.isPlayerVisiblyLive(player, true, false));

		clock.advance(Duration.ofSeconds(60));
		engine.processPollResult(player, twitchLive("tw_game", "Valorant"), 4L, 60, cfg);
		assertFalse(engine.isPlayerVisiblyLive(player, true, false));

		// Returning to Minecraft with same sessionId restores badge WITHOUT re-announcing
		clock.advance(Duration.ofSeconds(60));
		engine.processPollResult(player, twitchLive("tw_game", "Minecraft"), 5L, 60, cfg);
		LiveStateEngine.EvaluationDecision backToMc = engine.evaluatePlayer(player, "DazerDz", true, false, cfg);
		assertTrue(backToMc.shouldHaveBadge());
		assertTrue(backToMc.announcement().isEmpty());
	}

	private static StreamCheckResult twitchLive(String streamId, String game) {
		return StreamCheckResult.live(
				Platform.TWITCH, "1", "dazer", "twitch:" + streamId, null,
				"Stream Title", game, URI.create("https://twitch.tv/dazer"));
	}

	private static StreamCheckResult kickLiveNoStartTime(String id) {
		return StreamCheckResult.live(
				Platform.KICK, id, "dazer", null, null,
				"Kick Title", "Minecraft", URI.create("https://kick.com/dazer"));
	}

	private static StreamCheckResult youtubeLive(String videoId) {
		return StreamCheckResult.live(
				Platform.YOUTUBE, "UC1", "@dazer", "youtube:" + videoId, videoId,
				"YT Title", "", URI.create("https://www.youtube.com/watch?v=" + videoId));
	}
}
