package com.dazerstudios.streamannouncement.api.twitch;

import com.dazerstudios.streamannouncement.api.ChannelLookupResult;
import com.dazerstudios.streamannouncement.api.OAuthApiSupport;
import com.dazerstudios.streamannouncement.api.OAuthTokenManager;
import com.dazerstudios.streamannouncement.api.Platform;
import com.dazerstudios.streamannouncement.api.StreamCheckResult;
import com.dazerstudios.streamannouncement.config.ResolvedCredentials;
import com.dazerstudios.streamannouncement.storage.StreamerRecord;
import com.dazerstudios.streamannouncement.util.InputSanitizer;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.DoubleSupplier;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Asynchronous Twitch Helix API client with OAuth Client Credentials, batch stream polling (up to 100/call),
 * single-retry on HTTP 401, and {@code Ratelimit-Reset} backoff on HTTP 429.
 */
public final class TwitchClient {
	private static final Logger LOGGER = LoggerFactory.getLogger("StreamAnnouncement/Twitch");
	public static final URI DEFAULT_TOKEN_ENDPOINT = URI.create("https://id.twitch.tv/oauth2/token");
	public static final URI DEFAULT_API_BASE = URI.create("https://api.twitch.tv/helix");
	public static final int MAX_BATCH_SIZE = 100;

	private final URI apiBase;
	private final OAuthApiSupport apiSupport;
	private final Supplier<ResolvedCredentials> credentialsSupplier;

	public TwitchClient(HttpClient httpClient, Clock clock, Supplier<ResolvedCredentials> credentialsSupplier) {
		this(DEFAULT_TOKEN_ENDPOINT, DEFAULT_API_BASE, httpClient, clock, credentialsSupplier, Math::random);
	}

	public TwitchClient(
			URI tokenEndpoint,
			URI apiBase,
			HttpClient httpClient,
			Clock clock,
			Supplier<ResolvedCredentials> credentialsSupplier,
			DoubleSupplier jitterRandom
	) {
		this.apiBase = Objects.requireNonNull(apiBase, "apiBase");
		this.credentialsSupplier = Objects.requireNonNull(credentialsSupplier, "credentialsSupplier");
		OAuthTokenManager tokenManager = new OAuthTokenManager("Twitch", tokenEndpoint, httpClient, clock);
		this.apiSupport = new OAuthApiSupport("Twitch", tokenManager, httpClient, clock, jitterRandom);
	}

	public void resetState() {
		this.apiSupport.resetState();
	}

	public CompletableFuture<ChannelLookupResult> lookupChannel(String rawLogin) {
		Optional<String> normalized = InputSanitizer.normalizeTwitchLogin(rawLogin);
		if (normalized.isEmpty()) {
			return CompletableFuture.completedFuture(
					ChannelLookupResult.notFound(Platform.TWITCH, "Invalid Twitch channel format"));
		}
		ResolvedCredentials creds = this.credentialsSupplier.get();
		if (creds == null || !creds.hasTwitchCredentials()) {
			return CompletableFuture.completedFuture(
					ChannelLookupResult.apiError(Platform.TWITCH, "Twitch credentials not configured"));
		}

		String login = normalized.get();
		URI uri = URI.create(stripTrailingSlash(this.apiBase.toString())
				+ "/users?login=" + URLEncoder.encode(login, StandardCharsets.UTF_8));

		return this.apiSupport
				.sendAuthorizedGet(uri, creds.twitchClientId(), creds.twitchClientSecret(), true)
				.thenApply(this::parseLookupResponse)
				.exceptionally(ex -> {
					LOGGER.warn("Twitch channel lookup failed for '{}': {}", login, ex.getMessage());
					return ChannelLookupResult.apiError(Platform.TWITCH, "Twitch lookup request failed");
				});
	}

	public CompletableFuture<Map<String, StreamCheckResult>> checkStreamsBatch(
			List<StreamerRecord.TwitchAccount> accounts
	) {
		if (accounts == null || accounts.isEmpty()) {
			return CompletableFuture.completedFuture(Map.of());
		}
		ResolvedCredentials creds = this.credentialsSupplier.get();
		if (creds == null || !creds.hasTwitchCredentials()) {
			return CompletableFuture.completedFuture(allUnknown(accounts));
		}

		List<StreamerRecord.TwitchAccount> validAccounts = new ArrayList<>();
		for (StreamerRecord.TwitchAccount account : accounts) {
			if (account != null && account.userId() != null && !account.userId().isBlank()) {
				validAccounts.add(account);
			}
		}
		if (validAccounts.isEmpty()) {
			return CompletableFuture.completedFuture(Map.of());
		}

		List<CompletableFuture<Map<String, StreamCheckResult>>> chunkFutures = new ArrayList<>();
		for (int i = 0; i < validAccounts.size(); i += MAX_BATCH_SIZE) {
			List<StreamerRecord.TwitchAccount> chunk = validAccounts.subList(
					i, Math.min(i + MAX_BATCH_SIZE, validAccounts.size()));
			chunkFutures.add(pollChunk(chunk, creds));
		}

		return CompletableFuture.allOf(chunkFutures.toArray(CompletableFuture[]::new))
				.thenApply(ignored -> {
					Map<String, StreamCheckResult> merged = new LinkedHashMap<>();
					for (CompletableFuture<Map<String, StreamCheckResult>> future : chunkFutures) {
						merged.putAll(future.join());
					}
					return merged;
				});
	}

	private CompletableFuture<Map<String, StreamCheckResult>> pollChunk(
			List<StreamerRecord.TwitchAccount> chunk,
			ResolvedCredentials creds
	) {
		StringBuilder query = new StringBuilder(stripTrailingSlash(this.apiBase.toString())).append("/streams?");
		for (int i = 0; i < chunk.size(); i++) {
			if (i > 0) {
				query.append('&');
			}
			query.append("user_id=").append(URLEncoder.encode(chunk.get(i).userId().trim(), StandardCharsets.UTF_8));
		}

		URI uri = URI.create(query.toString());
		return this.apiSupport
				.sendAuthorizedGet(uri, creds.twitchClientId(), creds.twitchClientSecret(), true)
				.thenApply(response -> parseBatchResponse(chunk, response))
				.exceptionally(ex -> {
					LOGGER.warn("Twitch batch poll failed for {} channel(s): {}", chunk.size(), ex.getMessage());
					return allUnknown(chunk);
				});
	}

	private ChannelLookupResult parseLookupResponse(HttpResponse<String> response) {
		int status = response.statusCode();
		if (status != 200) {
			LOGGER.warn("Twitch user lookup returned HTTP {}", status);
			return ChannelLookupResult.apiError(Platform.TWITCH, "HTTP " + status);
		}
		try {
			JsonObject root = JsonParser.parseString(response.body()).getAsJsonObject();
			JsonArray data = root.has("data") && root.get("data").isJsonArray()
					? root.getAsJsonArray("data")
					: null;
			if (data == null || data.isEmpty()) {
				return ChannelLookupResult.notFound(Platform.TWITCH, "Channel not found");
			}
			JsonObject user = data.get(0).getAsJsonObject();
			String userId = getString(user, "id");
			String login = InputSanitizer.normalizeTwitchLogin(getString(user, "login")).orElse("");
			URI profileUrl = InputSanitizer.buildTwitchUrl(login).orElse(null);
			if (userId.isEmpty() || login.isEmpty() || profileUrl == null) {
				return ChannelLookupResult.apiError(Platform.TWITCH, "Incomplete Twitch user payload");
			}
			return ChannelLookupResult.found(Platform.TWITCH, userId, 0L, login, profileUrl);
		} catch (JsonParseException | IllegalStateException e) {
			return ChannelLookupResult.apiError(Platform.TWITCH, "Malformed Twitch user response");
		}
	}

	private Map<String, StreamCheckResult> parseBatchResponse(
			List<StreamerRecord.TwitchAccount> chunk,
			HttpResponse<String> response
	) {
		int status = response.statusCode();
		if (status != 200) {
			LOGGER.warn("Twitch streams poll returned HTTP {}", status);
			return allUnknown(chunk);
		}

		try {
			JsonObject root = JsonParser.parseString(response.body()).getAsJsonObject();
			JsonArray data = root.has("data") && root.get("data").isJsonArray()
					? root.getAsJsonArray("data")
					: new JsonArray();

			Map<String, StreamCheckResult> results = new LinkedHashMap<>();
			for (StreamerRecord.TwitchAccount account : chunk) {
				results.put(account.userId(), StreamCheckResult.offline(
						Platform.TWITCH, account.userId(), account.login()));
			}

			for (JsonElement element : data) {
				if (!element.isJsonObject()) {
					continue;
				}
				JsonObject stream = element.getAsJsonObject();
				String type = getString(stream, "type");
				String userId = getString(stream, "user_id");
				String streamId = getString(stream, "id");
				if (!"live".equalsIgnoreCase(type) || userId.isEmpty() || streamId.isEmpty()) {
					continue;
				}
				String userLogin = InputSanitizer.normalizeTwitchLogin(getString(stream, "user_login")).orElse("");
				String title = InputSanitizer.sanitizeTitle(getString(stream, "title"));
				String gameName = getString(stream, "game_name");
				URI url = InputSanitizer.buildTwitchUrl(userLogin).orElse(null);

				results.put(userId, StreamCheckResult.live(
						Platform.TWITCH,
						userId,
						userLogin.isEmpty() ? null : userLogin,
						"twitch:" + streamId,
						null,
						title,
						gameName,
						url
				));
			}
			return results;
		} catch (JsonParseException | IllegalStateException e) {
			LOGGER.warn("Failed to parse Twitch streams payload: {}", e.getMessage());
			return allUnknown(chunk);
		}
	}

	private static Map<String, StreamCheckResult> allUnknown(List<StreamerRecord.TwitchAccount> accounts) {
		Map<String, StreamCheckResult> map = new LinkedHashMap<>();
		for (StreamerRecord.TwitchAccount account : accounts) {
			if (account != null && account.userId() != null) {
				map.put(account.userId(), StreamCheckResult.unknown(Platform.TWITCH, account.userId()));
			}
		}
		return map;
	}

	private static String getString(JsonObject obj, String key) {
		if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) {
			return "";
		}
		JsonElement el = obj.get(key);
		return el.isJsonPrimitive() ? el.getAsString().trim() : "";
	}

	private static String stripTrailingSlash(String base) {
		return base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
	}
}
