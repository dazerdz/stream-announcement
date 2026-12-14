package com.dazerstudios.streamannouncement.api.twitch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.dazerstudios.streamannouncement.api.ChannelLookupResult;
import com.dazerstudios.streamannouncement.api.MutableTestClock;
import com.dazerstudios.streamannouncement.api.Platform;
import com.dazerstudios.streamannouncement.api.StreamCheckResult;
import com.dazerstudios.streamannouncement.api.StreamPollStatus;
import com.dazerstudios.streamannouncement.config.ResolvedCredentials;
import com.dazerstudios.streamannouncement.storage.StreamerRecord;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

final class TwitchClientTest {
	private HttpServer server;
	private HttpClient httpClient;
	private MutableTestClock clock;
	private URI tokenUri;
	private URI apiBase;

	private final AtomicInteger tokenCalls = new AtomicInteger();
	private final AtomicInteger helixCalls = new AtomicInteger();
	private final AtomicBoolean forcePersistent401 = new AtomicBoolean(false);
	private final AtomicBoolean forceOne401ThenOk = new AtomicBoolean(false);
	private final AtomicBoolean force429 = new AtomicBoolean(false);

	@BeforeEach
	void setUp() throws Exception {
		this.clock = new MutableTestClock(Instant.parse("2026-12-14T12:00:00Z"));
		this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
		this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);

		this.server.createContext("/oauth2/token", exchange -> {
			int count = this.tokenCalls.incrementAndGet();
			String body = """
					{"access_token":"tok_%d","expires_in":120,"token_type":"bearer"}
					""".formatted(count);
			respond(exchange, 200, body, Map.of("Content-Type", "application/json"));
		});

		this.server.createContext("/helix/users", exchange -> {
			this.helixCalls.incrementAndGet();
			if (this.forcePersistent401.get()) {
				respond(exchange, 401, "{\"status\":401}", Map.of());
				return;
			}
			if (this.forceOne401ThenOk.compareAndSet(true, false)) {
				respond(exchange, 401, "{\"status\":401}", Map.of());
				return;
			}
			String body = """
					{"data":[{"id":"4201","login":"dazerdz"}]}
					""";
			respond(exchange, 200, body, Map.of("Content-Type", "application/json"));
		});

		this.server.createContext("/helix/streams", exchange -> {
			int call = this.helixCalls.incrementAndGet();
			if (this.force429.get()) {
				long resetEpoch = this.clock.instant().getEpochSecond() + 30;
				respond(exchange, 429, "{\"status\":429}",
						Map.of("Ratelimit-Reset", Long.toString(resetEpoch)));
				return;
			}
			String query = exchange.getRequestURI().getQuery();
			if (query != null && query.contains("user_id=1")) {
				String body = """
						{"data":[{"id":"stream_901","user_id":"1","user_login":"dazerdz_new","type":"live","title":"Minecraft \\u202EBuilding","game_name":"Minecraft"}]}
						""";
				respond(exchange, 200, body, Map.of("Content-Type", "application/json"));
			} else {
				respond(exchange, 200, "{\"data\":[]}", Map.of("Content-Type", "application/json"));
			}
		});

		this.server.start();
		int port = this.server.getAddress().getPort();
		this.tokenUri = URI.create("http://127.0.0.1:" + port + "/oauth2/token");
		this.apiBase = URI.create("http://127.0.0.1:" + port + "/helix");
	}

	@AfterEach
	void tearDown() {
		this.server.stop(0);
		this.httpClient.shutdownNow();
	}

	@Test
	void handlesOAuthPreventiveRefreshAndSingle401RetryWithoutInfiniteLoop() {
		ResolvedCredentials creds = new ResolvedCredentials("cid", "csec", "", "", "");
		TwitchClient client = new TwitchClient(
				this.tokenUri, this.apiBase, this.httpClient, this.clock, () -> creds, () -> 0.0);

		ChannelLookupResult ok = client.lookupChannel("DazerDz").join();
		assertEquals(ChannelLookupResult.Status.FOUND, ok.status());
		assertEquals("4201", ok.immutableId());
		assertEquals("dazerdz", ok.displayName());
		assertEquals(1, this.tokenCalls.get());

		// Token valid before preventive refresh window -> reuses cached token
		this.clock.advance(Duration.ofSeconds(30));
		assertEquals(ChannelLookupResult.Status.FOUND, client.lookupChannel("DazerDz").join().status());
		assertEquals(1, this.tokenCalls.get());

		// Advance past refresh margin (expires_in=120, margin=60 -> refresh at +60s)
		this.clock.advance(Duration.ofSeconds(40));
		assertEquals(ChannelLookupResult.Status.FOUND, client.lookupChannel("DazerDz").join().status());
		assertEquals(2, this.tokenCalls.get());

		// Single 401 -> invalidates and retries exactly once
		this.forceOne401ThenOk.set(true);
		assertEquals(ChannelLookupResult.Status.FOUND, client.lookupChannel("DazerDz").join().status());
		assertEquals(3, this.tokenCalls.get());

		// Persistent 401 -> stops after 1 retry (does not loop infinitely)
		this.helixCalls.set(0);
		this.forcePersistent401.set(true);
		ChannelLookupResult denied = client.lookupChannel("DazerDz").join();
		assertEquals(ChannelLookupResult.Status.API_ERROR, denied.status());
		assertEquals(2, this.helixCalls.get());
	}

	@Test
	void chunksBatchesOver100AndRespectsRatelimitResetBackoff() {
		ResolvedCredentials creds = new ResolvedCredentials("cid", "csec", "", "", "");
		TwitchClient client = new TwitchClient(
				this.tokenUri, this.apiBase, this.httpClient, this.clock, () -> creds, () -> 0.0);

		List<StreamerRecord.TwitchAccount> accounts = new ArrayList<>();
		for (int i = 1; i <= 105; i++) {
			accounts.add(new StreamerRecord.TwitchAccount(Integer.toString(i), "user_" + i));
		}

		Map<String, StreamCheckResult> batch = client.checkStreamsBatch(accounts).join();
		assertEquals(105, batch.size());
		assertEquals(2, this.helixCalls.get());
		StreamCheckResult live = batch.get("1");
		assertEquals(StreamPollStatus.LIVE, live.status());
		assertEquals("twitch:stream_901", live.sessionId());
		assertEquals("dazerdz_new", live.updatedDisplayHandle());
		assertEquals("Minecraft Building", live.title());
		assertEquals("Minecraft", live.gameName());
		assertEquals(StreamPollStatus.OFFLINE, batch.get("105").status());

		// Trigger 429 -> subsequent immediate call is blocked locally without hitting HTTP server
		this.force429.set(true);
		this.helixCalls.set(0);
		Map<String, StreamCheckResult> rateLimited = client.checkStreamsBatch(
				List.of(new StreamerRecord.TwitchAccount("1", "u1"))).join();
		assertEquals(StreamPollStatus.UNKNOWN, rateLimited.get("1").status());
		assertEquals(1, this.helixCalls.get());

		Map<String, StreamCheckResult> skipped = client.checkStreamsBatch(
				List.of(new StreamerRecord.TwitchAccount("1", "u1"))).join();
		assertEquals(StreamPollStatus.UNKNOWN, skipped.get("1").status());
		assertEquals(1, this.helixCalls.get());

		// Advance past 30s Ratelimit-Reset -> resumes HTTP calls
		this.force429.set(false);
		this.clock.advance(Duration.ofSeconds(31));
		Map<String, StreamCheckResult> recovered = client.checkStreamsBatch(
				List.of(new StreamerRecord.TwitchAccount("1", "u1"))).join();
		assertEquals(StreamPollStatus.LIVE, recovered.get("1").status());
		assertEquals(2, this.helixCalls.get());
	}

	private static void respond(HttpExchange exchange, int code, String body, Map<String, String> headers)
			throws IOException {
		for (Map.Entry<String, String> h : headers.entrySet()) {
			exchange.getResponseHeaders().add(h.getKey(), h.getValue());
		}
		byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
		exchange.sendResponseHeaders(code, bytes.length);
		exchange.getResponseBody().write(bytes);
		exchange.close();
	}
}
