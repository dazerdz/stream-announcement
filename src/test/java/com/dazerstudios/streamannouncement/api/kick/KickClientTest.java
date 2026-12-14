package com.dazerstudios.streamannouncement.api.kick;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.dazerstudios.streamannouncement.api.ChannelLookupResult;
import com.dazerstudios.streamannouncement.api.MutableTestClock;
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

final class KickClientTest {
	private HttpServer server;
	private HttpClient httpClient;
	private MutableTestClock clock;
	private URI tokenUri;
	private URI apiBase;

	private final AtomicInteger channelCalls = new AtomicInteger();
	private final AtomicBoolean force429 = new AtomicBoolean(false);

	@BeforeEach
	void setUp() throws Exception {
		this.clock = new MutableTestClock(Instant.parse("2026-12-14T12:00:00Z"));
		this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
		this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);

		this.server.createContext("/oauth/token", exchange -> {
			String body = "{\"access_token\":\"kick_tok\",\"expires_in\":3600,\"token_type\":\"bearer\"}";
			respond(exchange, 200, body, Map.of("Content-Type", "application/json"));
		});

		this.server.createContext("/public/v1/channels", exchange -> {
			this.channelCalls.incrementAndGet();
			if (this.force429.get()) {
				respond(exchange, 429, "{}", Map.of("Retry-After", "45"));
				return;
			}
			String query = exchange.getRequestURI().getQuery();
			if (query != null && query.contains("slug=dazer_dz")) {
				respond(exchange, 200, "{\"data\":[]}", Map.of("Content-Type", "application/json"));
				return;
			}
			if (query != null && query.contains("slug=dazer-dz")) {
				String body = "{\"data\":[{\"broadcaster_user_id\":55501,\"slug\":\"dazer-dz\"}]}";
				respond(exchange, 200, body, Map.of("Content-Type", "application/json"));
				return;
			}
			if (query != null && query.contains("broadcaster_user_id=1")) {
				String body = """
						{"data":[
						  {"broadcaster_user_id":1,"slug":"streamer-one","stream_title":"Chill MC","category":{"name":"Minecraft"},"stream":{"is_live":true,"start_time":"2026-12-14T11:50:00Z"}},
						  {"broadcaster_user_id":2,"slug":"no-start-time","stream_title":"Null Start","category":null,"stream":{"is_live":true,"start_time":null}},
						  {"broadcaster_user_id":3,"slug":"offline-guy","stream":{"is_live":false}}
						]}
						""";
				respond(exchange, 200, body, Map.of("Content-Type", "application/json"));
				return;
			}
			respond(exchange, 200, "{\"data\":[]}", Map.of("Content-Type", "application/json"));
		});

		this.server.start();
		int port = this.server.getAddress().getPort();
		this.tokenUri = URI.create("http://127.0.0.1:" + port + "/oauth/token");
		this.apiBase = URI.create("http://127.0.0.1:" + port + "/public/v1");
	}

	@AfterEach
	void tearDown() {
		this.server.stop(0);
		this.httpClient.shutdownNow();
	}

	@Test
	void lookupFallsBackFromUnderscoreToHyphenOnlyWhenNeeded() {
		ResolvedCredentials creds = new ResolvedCredentials("", "", "kid", "ksec", "");
		KickClient client = new KickClient(
				this.tokenUri, this.apiBase, 20, this.httpClient, this.clock, () -> creds, () -> 0.0);

		ChannelLookupResult found = client.lookupChannel("dazer_dz").join();
		assertEquals(ChannelLookupResult.Status.FOUND, found.status());
		assertEquals(55501L, found.numericId());
		assertEquals("dazer-dz", found.displayName());
		assertEquals(2, this.channelCalls.get());

		ChannelLookupResult missing = client.lookupChannel("unknown_user").join();
		assertEquals(ChannelLookupResult.Status.NOT_FOUND, missing.status());
	}

	@Test
	void chunksBatchesHandlesNullStartTimeSafelyAndHonorsRetryAfter429() {
		ResolvedCredentials creds = new ResolvedCredentials("", "", "kid", "ksec", "");
		KickClient client = new KickClient(
				this.tokenUri, this.apiBase, 20, this.httpClient, this.clock, () -> creds, () -> 0.0);

		List<StreamerRecord.KickAccount> accounts = new ArrayList<>();
		for (int i = 1; i <= 25; i++) {
			accounts.add(new StreamerRecord.KickAccount(i, "s_" + i));
		}

		Map<String, StreamCheckResult> batch = client.checkStreamsBatch(accounts).join();
		assertEquals(25, batch.size());
		assertEquals(2, this.channelCalls.get());

		StreamCheckResult liveWithStart = batch.get("1");
		assertEquals(StreamPollStatus.LIVE, liveWithStart.status());
		assertEquals("kick:1:2026-12-14T11:50:00Z", liveWithStart.sessionId());
		assertEquals("Minecraft", liveWithStart.gameName());
		assertEquals("streamer-one", liveWithStart.updatedDisplayHandle());

		StreamCheckResult liveWithoutStart = batch.get("2");
		assertEquals(StreamPollStatus.LIVE, liveWithoutStart.status());
		assertNull(liveWithoutStart.sessionId(), "Missing start_time must yield null so state engine synthesizes one");

		assertEquals(StreamPollStatus.OFFLINE, batch.get("3").status());
		assertEquals(StreamPollStatus.OFFLINE, batch.get("25").status());

		// Retry-After backoff
		this.force429.set(true);
		this.channelCalls.set(0);
		Map<String, StreamCheckResult> limited = client.checkStreamsBatch(
				List.of(new StreamerRecord.KickAccount(1, "s_1"))).join();
		assertEquals(StreamPollStatus.UNKNOWN, limited.get("1").status());
		assertEquals(1, this.channelCalls.get());

		// Immediate second call skipped by backoff
		client.checkStreamsBatch(List.of(new StreamerRecord.KickAccount(1, "s_1"))).join();
		assertEquals(1, this.channelCalls.get());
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
