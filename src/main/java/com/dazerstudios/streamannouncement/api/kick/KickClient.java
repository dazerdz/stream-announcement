package com.dazerstudios.streamannouncement.api.kick;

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
 * Asynchronous Kick Public API v1 client with OAuth Client Credentials, conservative batch chunking (20-25),
 * underscore-to-hyphen lookup fallback, and null-safe handling of {@code stream.start_time}.
 */
public final class KickClient {
	private static final Logger LOGGER = LoggerFactory.getLogger("StreamAnnouncement/Kick");
	public static final URI DEFAULT_TOKEN_ENDPOINT = URI.create("https://id.kick.com/oauth/token");
	public static final URI DEFAULT_API_BASE = URI.create("https://api.kick.com/public/v1");
	public static final int DEFAULT_BATCH_SIZE = 20;
	public static final int MAX_BATCH_SIZE = 25;

	private final URI apiBase;
	private final int batchSize;
	private final OAuthApiSupport apiSupport;
	private final Supplier<ResolvedCredentials> credentialsSupplier;

	public KickClient(HttpClient httpClient, Clock clock, Supplier<ResolvedCredentials> credentialsSupplier) {
		this(DEFAULT_TOKEN_ENDPOINT, DEFAULT_API_BASE, DEFAULT_BATCH_SIZE, httpClient, clock, credentialsSupplier,
				Math::random);
	}

	public KickClient(
			URI tokenEndpoint,
			URI apiBase,
			int batchSize,
			HttpClient httpClient,
			Clock clock,
			Supplier<ResolvedCredentials> credentialsSupplier,
			DoubleSupplier jitterRandom
	) {
		this.apiBase = Objects.requireNonNull(apiBase, "apiBase");
		this.batchSize = Math.max(1, Math.min(MAX_BATCH_SIZE, batchSize));
		this.credentialsSupplier = Objects.requireNonNull(credentialsSupplier, "credentialsSupplier");
		OAuthTokenManager tokenManager = new OAuthTokenManager("Kick", tokenEndpoint, httpClient, clock);
		this.apiSupport = new OAuthApiSupport("Kick", tokenManager, httpClient, clock, jitterRandom);
	}

	public void resetState() {
		this.apiSupport.resetState();
	}

	public CompletableFuture<ChannelLookupResult> lookupChannel(String rawSlug) {
		Optional<String> normalized = InputSanitizer.normalizeKickSlug(rawSlug);
		if (normalized.isEmpty()) {
			return CompletableFuture.completedFuture(
					ChannelLookupResult.notFound(Platform.KICK, "Invalid Kick channel slug format"));
		}
		ResolvedCredentials creds = this.credentialsSupplier.get();
		if (creds == null || !creds.hasKickCredentials()) {
			return CompletableFuture.completedFuture(
					ChannelLookupResult.apiError(Platform.KICK, "Kick credentials not configured"));
		}

		String slug = normalized.get();
		return lookupSlug(slug, creds).thenCompose(firstResult -> {
			if (firstResult.status() == ChannelLookupResult.Status.NOT_FOUND && slug.contains("_")) {
				String hyphenSlug = slug.replace('_', '-');
				return lookupSlug(hyphenSlug, creds);
			}
			return CompletableFuture.completedFuture(firstResult);
		});
	}

	private CompletableFuture<ChannelLookupResult> lookupSlug(String slug, ResolvedCredentials creds) {
		URI uri = URI.create(stripTrailingSlash(this.apiBase.toString())
				+ "/channels?slug=" + URLEncoder.encode(slug, StandardCharsets.UTF_8));
		return this.apiSupport
				.sendAuthorizedGet(uri, creds.kickClientId(), creds.kickClientSecret(), false)
				.thenApply(this::parseLookupResponse)
				.exceptionally(ex -> {
					LOGGER.warn("Kick channel lookup failed for '{}': {}", slug, ex.getMessage());
					return ChannelLookupResult.apiError(Platform.KICK, "Kick lookup request failed");
				});
	}

	public CompletableFuture<Map<String, StreamCheckResult>> checkStreamsBatch(
			List<StreamerRecord.KickAccount> accounts
	) {
		if (accounts == null || accounts.isEmpty()) {
			return CompletableFuture.completedFuture(Map.of());
		}
		ResolvedCredentials creds = this.credentialsSupplier.get();
		if (creds == null || !creds.hasKickCredentials()) {
			return CompletableFuture.completedFuture(allUnknown(accounts));
		}

		List<StreamerRecord.KickAccount> validAccounts = new ArrayList<>();
		for (StreamerRecord.KickAccount account : accounts) {
			if (account != null && account.broadcasterUserId() > 0) {
				validAccounts.add(account);
			}
		}
		if (validAccounts.isEmpty()) {
			return CompletableFuture.completedFuture(Map.of());
		}

		List<CompletableFuture<Map<String, StreamCheckResult>>> chunkFutures = new ArrayList<>();
		for (int i = 0; i < validAccounts.size(); i += this.batchSize) {
			List<StreamerRecord.KickAccount> chunk = validAccounts.subList(
					i, Math.min(i + this.batchSize, validAccounts.size()));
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
			List<StreamerRecord.KickAccount> chunk,
			ResolvedCredentials creds
	) {
		StringBuilder query = new StringBuilder(stripTrailingSlash(this.apiBase.toString())).append("/channels?");
		for (int i = 0; i < chunk.size(); i++) {
			if (i > 0) {
				query.append('&');
			}
			query.append("broadcaster_user_id=").append(chunk.get(i).broadcasterUserId());
		}

		URI uri = URI.create(query.toString());
		return this.apiSupport
				.sendAuthorizedGet(uri, creds.kickClientId(), creds.kickClientSecret(), false)
				.thenApply(response -> parseBatchResponse(chunk, response))
				.exceptionally(ex -> {
					LOGGER.warn("Kick batch poll failed for {} channel(s): {}", chunk.size(), ex.getMessage());
					return allUnknown(chunk);
				});
	}

	private ChannelLookupResult parseLookupResponse(HttpResponse<String> response) {
		int status = response.statusCode();
		if (status != 200) {
			LOGGER.warn("Kick channel lookup returned HTTP {}", status);
			return ChannelLookupResult.apiError(Platform.KICK, "HTTP " + status);
		}
		try {
			JsonObject root = JsonParser.parseString(response.body()).getAsJsonObject();
			JsonArray data = root.has("data") && root.get("data").isJsonArray()
					? root.getAsJsonArray("data")
					: null;
			if (data == null || data.isEmpty()) {
				return ChannelLookupResult.notFound(Platform.KICK, "Channel not found");
			}
			JsonObject channel = data.get(0).getAsJsonObject();
			long broadcasterId = getLong(channel, "broadcaster_user_id");
			String slug = InputSanitizer.normalizeKickSlug(getString(channel, "slug")).orElse("");
			URI profileUrl = InputSanitizer.buildKickUrl(slug).orElse(null);
			if (broadcasterId <= 0 || slug.isEmpty() || profileUrl == null) {
				return ChannelLookupResult.apiError(Platform.KICK, "Incomplete Kick channel payload");
			}
			return ChannelLookupResult.found(Platform.KICK, Long.toString(broadcasterId), broadcasterId, slug, profileUrl);
		} catch (JsonParseException | IllegalStateException e) {
			return ChannelLookupResult.apiError(Platform.KICK, "Malformed Kick lookup response");
		}
	}

	private Map<String, StreamCheckResult> parseBatchResponse(
			List<StreamerRecord.KickAccount> chunk,
			HttpResponse<String> response
	) {
		int status = response.statusCode();
		if (status != 200) {
			LOGGER.warn("Kick batch poll returned HTTP {}", status);
			return allUnknown(chunk);
		}
		try {
			JsonObject root = JsonParser.parseString(response.body()).getAsJsonObject();
			JsonArray data = root.has("data") && root.get("data").isJsonArray()
					? root.getAsJsonArray("data")
					: new JsonArray();

			Map<String, StreamCheckResult> results = new LinkedHashMap<>();
			for (StreamerRecord.KickAccount account : chunk) {
				String key = Long.toString(account.broadcasterUserId());
				results.put(key, StreamCheckResult.offline(Platform.KICK, key, account.slug()));
			}

			for (JsonElement element : data) {
				if (!element.isJsonObject()) {
					continue;
				}
				JsonObject channel = element.getAsJsonObject();
				long broadcasterId = getLong(channel, "broadcaster_user_id");
				if (broadcasterId <= 0) {
					continue;
				}
				String idKey = Long.toString(broadcasterId);
				String slug = InputSanitizer.normalizeKickSlug(getString(channel, "slug")).orElse("");
				String handleOrNull = slug.isEmpty() ? null : slug;

				JsonObject stream = channel.has("stream") && channel.get("stream").isJsonObject()
						? channel.getAsJsonObject("stream")
						: null;
				boolean isLive = stream != null
						&& stream.has("is_live")
						&& !stream.get("is_live").isJsonNull()
						&& stream.get("is_live").getAsBoolean();
				if (!isLive) {
					results.put(idKey, StreamCheckResult.offline(Platform.KICK, idKey, handleOrNull));
					continue;
				}

				String streamSessionId = resolveKickSessionId(idKey, stream);
				String title = InputSanitizer.sanitizeTitle(getString(channel, "stream_title"));
				String categoryName = extractCategoryName(channel);
				URI url = InputSanitizer.buildKickUrl(slug).orElse(null);

				results.put(idKey, StreamCheckResult.live(
						Platform.KICK,
						idKey,
						handleOrNull,
						streamSessionId,
						null,
						title,
						categoryName,
						url
				));
			}
			return results;
		} catch (JsonParseException | IllegalStateException e) {
			LOGGER.warn("Failed to parse Kick batch response: {}", e.getMessage());
			return allUnknown(chunk);
		}
	}

	private static String resolveKickSessionId(String broadcasterId, JsonObject stream) {
		String sessionField = getString(stream, "session_id");
		if (sessionField.isEmpty()) {
			sessionField = getString(stream, "id");
		}
		if (!sessionField.isEmpty()) {
			return "kick:" + broadcasterId + ":" + sessionField;
		}
		String startTime = getString(stream, "start_time");
		if (!startTime.isEmpty()) {
			return "kick:" + broadcasterId + ":" + startTime;
		}
		// Null when start_time is missing so the state machine creates a single stable synthetic ID
		return null;
	}

	private static String extractCategoryName(JsonObject channel) {
		if (channel.has("category") && channel.get("category").isJsonObject()) {
			return getString(channel.getAsJsonObject("category"), "name");
		}
		return "";
	}

	private static Map<String, StreamCheckResult> allUnknown(List<StreamerRecord.KickAccount> accounts) {
		Map<String, StreamCheckResult> map = new LinkedHashMap<>();
		for (StreamerRecord.KickAccount account : accounts) {
			if (account != null && account.broadcasterUserId() > 0) {
				String key = Long.toString(account.broadcasterUserId());
				map.put(key, StreamCheckResult.unknown(Platform.KICK, key));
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

	private static long getLong(JsonObject obj, String key) {
		if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) {
			return -1L;
		}
		JsonElement el = obj.get(key);
		if (!el.isJsonPrimitive()) {
			return -1L;
		}
		try {
			return el.getAsLong();
		} catch (NumberFormatException e) {
			return -1L;
		}
	}

	private static String stripTrailingSlash(String base) {
		return base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
	}
}
