package com.dazerstudios.streamannouncement.api.youtube;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.dazerstudios.streamannouncement.api.ChannelLookupResult;
import com.dazerstudios.streamannouncement.api.MutableTestClock;
import com.dazerstudios.streamannouncement.api.StreamCheckResult;
import com.dazerstudios.streamannouncement.api.StreamPollStatus;
import com.dazerstudios.streamannouncement.config.ConfigData;
import com.dazerstudios.streamannouncement.config.ResolvedCredentials;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

final class YouTubeClientTest {
	private static final String CH1 = "UC_x5XG1OV2P6uZZ5FSM9Ttw";
	private static final String CH1_SUFFIX = CH1.substring(2);
	private static final String VID_LIVE = "dQw4w9WgXcQ";
	private static final String VID_LIVE_2 = "abc123XYZ89";
	private static final String VID_PREMIERE = "prem1234567";

	private HttpServer server;
	private HttpClient httpClient;
	private MutableTestClock clock;
	private URI apiBase;
	private URI webBase;

	private final AtomicReference<String> scrapeResponseMode = new AtomicReference<>("live");
	private final AtomicInteger scrapeCalls = new AtomicInteger();
	private final AtomicInteger playlistCalls = new AtomicInteger();
	private final AtomicInteger videosCalls = new AtomicInteger();
	private final AtomicBoolean force404OnUulv = new AtomicBoolean(false);
	private final AtomicBoolean pinnedVideoEnded = new AtomicBoolean(false);
	private final AtomicBoolean forceQuota403 = new AtomicBoolean(false);

	@BeforeEach
	void setUp() throws Exception {
		this.clock = new MutableTestClock(Instant.parse("2026-12-14T20:00:00Z")); // 12:00 PST
		this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
		this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);

		this.server.createContext("/channel/", exchange -> {
			this.scrapeCalls.incrementAndGet();
			String mode = this.scrapeResponseMode.get();
			switch (mode) {
				case "live" -> respond(exchange, 200,
						"<html><script>var ytInitialPlayerResponse = {\"playabilityStatus\":{\"status\":\"OK\"},"
								+ "\"videoDetails\":{\"videoId\":\"" + VID_LIVE + "\",\"title\":\"Test {Braces} \\\"Title\\\"\",\"lengthSeconds\":\"0\",\"isUpcoming\":false},"
								+ "\"microformat\":{\"playerMicroformatRenderer\":{\"liveBroadcastDetails\":{\"isLiveNow\":true}}}};</script></html>");
				case "premiere" -> respond(exchange, 200,
						"<html><script>var ytInitialPlayerResponse = {\"playabilityStatus\":{\"status\":\"OK\"},"
								+ "\"videoDetails\":{\"videoId\":\"" + VID_PREMIERE + "\",\"title\":\"Premiere\",\"lengthSeconds\":\"320\",\"isUpcoming\":false},"
								+ "\"microformat\":{\"playerMicroformatRenderer\":{\"liveBroadcastDetails\":{\"isLiveNow\":true}}}};</script></html>");
				case "offline" -> respond(exchange, 200,
						"<html><link rel=\"canonical\" href=\"https://www.youtube.com/channel/" + CH1 + "\">"
								+ "<script>var ytInitialData = {\"contents\":{}};</script></html>");
				case "consent" -> respond(exchange, 200,
						"<html><body>Before you continue to YouTube consent.youtube.com</body></html>");
				case "429" -> respond(exchange, 429, "Too Many Requests");
				default -> respond(exchange, 500, "Error");
			}
		});

		this.server.createContext("/youtube/v3/channels", exchange -> {
			String body = """
					{"items":[{"id":"%s","snippet":{"customUrl":"@DazerDz"}}]}
					""".formatted(CH1);
			respond(exchange, 200, body);
		});

		this.server.createContext("/youtube/v3/playlistItems", exchange -> {
			this.playlistCalls.incrementAndGet();
			if (this.forceQuota403.get()) {
				respond(exchange, 403, "{\"error\":{\"errors\":[{\"reason\":\"quotaExceeded\"}]}}");
				return;
			}
			String query = exchange.getRequestURI().getQuery();
			if (this.force404OnUulv.get() && query != null && query.contains("playlistId=UULV" + CH1_SUFFIX)) {
				respond(exchange, 404, "{\"error\":{\"code\":404,\"message\":\"playlistNotFound\"}}");
				return;
			}
			String vid = this.pinnedVideoEnded.get() ? VID_LIVE_2 : VID_LIVE;
			String body = """
					{"items":[{"contentDetails":{"videoId":"%s"}},{"contentDetails":{"videoId":"%s"}}]}
					""".formatted(VID_PREMIERE, vid);
			respond(exchange, 200, body);
		});

		this.server.createContext("/youtube/v3/videos", exchange -> {
			this.videosCalls.incrementAndGet();
			if (this.forceQuota403.get()) {
				respond(exchange, 403, "{\"error\":{\"errors\":[{\"reason\":\"quotaExceeded\"}]}}");
				return;
			}
			String query = exchange.getRequestURI().getQuery();
			if (query != null && query.contains(VID_LIVE) && !query.contains(VID_LIVE_2)) {
				String endField = this.pinnedVideoEnded.get() ? "\"actualEndTime\":\"2026-12-14T19:59:00Z\"" : "";
				String liveContent = this.pinnedVideoEnded.get() ? "none" : "live";
				String comma = endField.isEmpty() ? "" : ",";
				String body = """
						{"items":[
						  {"id":"%s","snippet":{"title":"API Live","liveBroadcastContent":"%s"},"contentDetails":{"duration":"P0D"},"liveStreamingDetails":{"actualStartTime":"2026-12-14T18:00:00Z"%s%s}},
						  {"id":"%s","snippet":{"title":"Recorded Premiere","liveBroadcastContent":"live"},"contentDetails":{"duration":"PT15M"},"liveStreamingDetails":{"actualStartTime":"2026-12-14T18:00:00Z"}}
						]}
						""".formatted(VID_LIVE, liveContent, comma, endField, VID_PREMIERE);
				respond(exchange, 200, body);
				return;
			}
			if (query != null && query.contains(VID_LIVE_2)) {
				String body = """
						{"items":[
						  {"id":"%s","snippet":{"title":"Second Stream","liveBroadcastContent":"live"},"contentDetails":{"duration":"P0D"},"liveStreamingDetails":{"actualStartTime":"2026-12-14T20:00:00Z"}}
						]}
						""".formatted(VID_LIVE_2);
				respond(exchange, 200, body);
				return;
			}
			respond(exchange, 200, "{\"items\":[]}");
		});

		this.server.start();
		int port = this.server.getAddress().getPort();
		this.apiBase = URI.create("http://127.0.0.1:" + port + "/youtube/v3");
		this.webBase = URI.create("http://127.0.0.1:" + port);
	}

	@AfterEach
	void tearDown() {
		this.server.stop(0);
		this.httpClient.shutdownNow();
	}

	@Test
	void htmlParserExtractsBalancedJsonFiltersPremieresAndDetectsConsentWalls() {
		String html = "<script>var ytInitialPlayerResponse = {\"playabilityStatus\":{\"status\":\"OK\"},"
				+ "\"videoDetails\":{\"videoId\":\"" + VID_LIVE + "\",\"title\":\"Fun }; {Stream\",\"lengthSeconds\":\"0\",\"isUpcoming\":false},"
				+ "\"microformat\":{\"playerMicroformatRenderer\":{\"liveBroadcastDetails\":{\"isLiveNow\":true}}}};</script>";
		StreamCheckResult live = YouTubeHtmlParser.parseLivePage(CH1, html, false);
		assertEquals(StreamPollStatus.LIVE, live.status());
		assertEquals("youtube:" + VID_LIVE, live.sessionId());
		assertEquals("Fun }; {Stream", live.title());

		String premiereHtml = "<script>var ytInitialPlayerResponse = {\"playabilityStatus\":{\"status\":\"OK\"},"
				+ "\"videoDetails\":{\"videoId\":\"" + VID_PREMIERE + "\",\"title\":\"Premiere\",\"lengthSeconds\":\"600\",\"isUpcoming\":false},"
				+ "\"microformat\":{\"playerMicroformatRenderer\":{\"liveBroadcastDetails\":{\"isLiveNow\":true}}}};</script>";
		assertEquals(StreamPollStatus.OFFLINE, YouTubeHtmlParser.parseLivePage(CH1, premiereHtml, false).status());

		String truncated = "<html><script>var ytInitialPlayerResponse = {\"playabilityStatus\":";
		assertEquals(StreamPollStatus.UNKNOWN, YouTubeHtmlParser.parseLivePage(CH1, truncated, true).status());

		String consent = "<html>Before you continue to YouTube https://consent.youtube.com/m</html>";
		assertEquals(StreamPollStatus.UNKNOWN, YouTubeHtmlParser.parseLivePage(CH1, consent, false).status());
	}

	@Test
	void hybridModeResolvesHandleScrapesPrimaryDegradesToApiAndResetsOnReload() {
		ConfigData.YouTubeConfig ytCfg = new ConfigData.YouTubeConfig();
		ytCfg.mode = "hybrid";
		ResolvedCredentials creds = new ResolvedCredentials("", "", "", "", "yt-test-key");

		YouTubeClient client = new YouTubeClient(
				this.apiBase, this.webBase, this.httpClient, this.clock,
				() -> ytCfg, () -> creds, Duration.ofMinutes(45), () -> 0.0);

		ChannelLookupResult lookup = client.lookupChannel("@DazerDz").join();
		assertEquals(ChannelLookupResult.Status.FOUND, lookup.status());
		assertEquals(CH1, lookup.immutableId());
		assertEquals("@DazerDz", lookup.displayName());

		// Scraping succeeds with 0 API calls
		Map<String, StreamCheckResult> first = client.checkStreamsBatch(
				List.of(new YouTubeClient.YouTubePollTarget(CH1, "@DazerDz", null))).join();
		assertEquals(StreamPollStatus.LIVE, first.get(CH1).status());
		assertEquals(0, this.playlistCalls.get());
		assertEquals(0, this.videosCalls.get());

		// Scraping hits consent wall -> immediately degrades to UULV + videos.list in same cycle
		this.scrapeResponseMode.set("consent");
		this.force404OnUulv.set(true); // Also tests UULV 404 -> UU fallback and Premiere exclusion
		Map<String, StreamCheckResult> degraded = client.checkStreamsBatch(
				List.of(new YouTubeClient.YouTubePollTarget(CH1, "@DazerDz", null))).join();
		assertEquals(StreamPollStatus.LIVE, degraded.get(CH1).status());
		assertEquals(VID_LIVE, degraded.get(CH1).videoId());
		assertTrue(client.isScrapeInBackoff());
		assertEquals(2, this.playlistCalls.get()); // UULV (404) + UU (200)
		assertEquals(1, this.videosCalls.get());

		// During scrape backoff window, routes straight to API without hitting web scrape
		int scrapesBefore = this.scrapeCalls.get();
		client.checkStreamsBatch(List.of(new YouTubeClient.YouTubePollTarget(CH1, "@DazerDz", null))).join();
		assertEquals(scrapesBefore, this.scrapeCalls.get());

		// resetState() (called on /stream reload) clears scrape backoff
		client.resetState();
		assertFalse(client.isScrapeInBackoff());
	}

	@Test
	void apiMonitorsPinnedVideoDirectlyAndRediscoversNewStreamWhenPinnedEnds() {
		ConfigData.YouTubeConfig ytCfg = new ConfigData.YouTubeConfig();
		ytCfg.mode = "api";
		ResolvedCredentials creds = new ResolvedCredentials("", "", "", "", "yt-test-key");

		YouTubeClient client = new YouTubeClient(
				this.apiBase, this.webBase, this.httpClient, this.clock,
				() -> ytCfg, () -> creds, Duration.ofMinutes(45), () -> 0.0);

		// While pinned video is still live, playlistItems.list must NOT be called
		Map<String, StreamCheckResult> pinnedAlive = client.checkStreamsBatch(
				List.of(new YouTubeClient.YouTubePollTarget(CH1, "@DazerDz", VID_LIVE))).join();
		assertEquals(StreamPollStatus.LIVE, pinnedAlive.get(CH1).status());
		assertEquals(VID_LIVE, pinnedAlive.get(CH1).videoId());
		assertEquals(0, this.playlistCalls.get());
		assertEquals(1, this.videosCalls.get());

		// When pinned video has actualEndTime != null, client releases pin & rediscovers VID_LIVE_2 via UULV
		this.pinnedVideoEnded.set(true);
		Map<String, StreamCheckResult> rediscovered = client.checkStreamsBatch(
				List.of(new YouTubeClient.YouTubePollTarget(CH1, "@DazerDz", VID_LIVE))).join();
		assertEquals(StreamPollStatus.LIVE, rediscovered.get(CH1).status());
		assertEquals(VID_LIVE_2, rediscovered.get(CH1).videoId());
		assertEquals(1, this.playlistCalls.get());
	}

	@Test
	void quotaExceededCircuitBreakerBlocksUntilNextLosAngelesMidnightAndRecovers() {
		ConfigData.YouTubeConfig ytCfg = new ConfigData.YouTubeConfig();
		ytCfg.mode = "api";
		ResolvedCredentials creds = new ResolvedCredentials("", "", "", "", "yt-test-key");

		YouTubeClient client = new YouTubeClient(
				this.apiBase, this.webBase, this.httpClient, this.clock,
				() -> ytCfg, () -> creds, Duration.ofMinutes(45), () -> 0.0);

		this.forceQuota403.set(true);
		Map<String, StreamCheckResult> blocked = client.checkStreamsBatch(
				List.of(new YouTubeClient.YouTubePollTarget(CH1, "@DazerDz", null))).join();
		assertEquals(StreamPollStatus.UNKNOWN, blocked.get(CH1).status());
		assertTrue(client.isApiQuotaBlocked());
		int callsAfter403 = this.playlistCalls.get();

		// Immediate second call is short-circuited
		client.checkStreamsBatch(List.of(new YouTubeClient.YouTubePollTarget(CH1, "@DazerDz", null))).join();
		assertEquals(callsAfter403, this.playlistCalls.get());

		// Advance past 00:05 America/Los_Angeles next day (12:00 PST + 12h10m = 00:10 PST next day)
		this.forceQuota403.set(false);
		this.clock.advance(Duration.ofHours(12).plusMinutes(10));
		assertFalse(client.isApiQuotaBlocked());

		Map<String, StreamCheckResult> recovered = client.checkStreamsBatch(
				List.of(new YouTubeClient.YouTubePollTarget(CH1, "@DazerDz", null))).join();
		assertEquals(StreamPollStatus.LIVE, recovered.get(CH1).status());
	}

	private static void respond(HttpExchange exchange, int code, String body) throws IOException {
		byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
		exchange.sendResponseHeaders(code, bytes.length);
		exchange.getResponseBody().write(bytes);
		exchange.close();
	}
}
