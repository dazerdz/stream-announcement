package com.dazerstudios.streamannouncement.api;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Thread-safe OAuth2 Client Credentials token manager with preventive refresh and request coalescing.
 * Never logs secrets or access tokens.
 */
public final class OAuthTokenManager {
	private static final Logger LOGGER = LoggerFactory.getLogger("StreamAnnouncement/OAuth");
	private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(8);
	private static final Duration REFRESH_MARGIN = Duration.ofSeconds(60);

	private final String providerName;
	private final URI tokenEndpoint;
	private final HttpClient httpClient;
	private final Clock clock;
	private final Object lock = new Object();

	private CachedToken cachedToken;
	private CompletableFuture<String> inFlightRefresh;
	private String lastCredentialKey = "";

	public OAuthTokenManager(String providerName, URI tokenEndpoint, HttpClient httpClient, Clock clock) {
		this.providerName = Objects.requireNonNull(providerName, "providerName");
		this.tokenEndpoint = Objects.requireNonNull(tokenEndpoint, "tokenEndpoint");
		this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
		this.clock = clock != null ? clock : Clock.systemUTC();
	}

	public CompletableFuture<String> getAccessToken(String clientId, String clientSecret) {
		if (clientId == null || clientId.isBlank() || clientSecret == null || clientSecret.isBlank()) {
			return CompletableFuture.failedFuture(
					new IllegalStateException(this.providerName + " OAuth credentials are not configured"));
		}
		String credentialKey = clientId + "\0" + Integer.toHexString(clientSecret.hashCode());
		Instant now = this.clock.instant();

		synchronized (this.lock) {
			if (!credentialKey.equals(this.lastCredentialKey)) {
				this.cachedToken = null;
				this.inFlightRefresh = null;
				this.lastCredentialKey = credentialKey;
			}
			if (this.cachedToken != null && now.isBefore(this.cachedToken.refreshAfter())) {
				return CompletableFuture.completedFuture(this.cachedToken.accessToken());
			}
			if (this.inFlightRefresh != null && !this.inFlightRefresh.isDone()) {
				return this.inFlightRefresh;
			}

			String formBody = "client_id=" + urlEncode(clientId)
					+ "&client_secret=" + urlEncode(clientSecret)
					+ "&grant_type=client_credentials";

			HttpRequest request = HttpRequest.newBuilder(this.tokenEndpoint)
					.timeout(REQUEST_TIMEOUT)
					.header("Content-Type", "application/x-www-form-urlencoded")
					.header("Accept", "application/json")
					.POST(HttpRequest.BodyPublishers.ofString(formBody, StandardCharsets.UTF_8))
					.build();

			CompletableFuture<String> future = this.httpClient
					.sendAsync(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
					.thenApply(response -> parseTokenResponse(response, credentialKey))
					.whenComplete((token, error) -> {
						synchronized (this.lock) {
							if (this.inFlightRefresh != null && this.inFlightRefresh.isDone()) {
								this.inFlightRefresh = null;
							}
						}
					});
			this.inFlightRefresh = future;
			return future;
		}
	}

	public void invalidateToken() {
		synchronized (this.lock) {
			this.cachedToken = null;
			this.inFlightRefresh = null;
		}
	}

	private String parseTokenResponse(HttpResponse<String> response, String expectedCredentialKey) {
		int status = response.statusCode();
		if (status < 200 || status >= 300) {
			LOGGER.warn("{} OAuth token request failed with HTTP {}", this.providerName, status);
			throw new IllegalStateException(this.providerName + " OAuth HTTP " + status);
		}
		try {
			JsonElement element = JsonParser.parseString(response.body());
			if (!element.isJsonObject()) {
				throw new JsonParseException("OAuth response is not a JSON object");
			}
			JsonObject obj = element.getAsJsonObject();
			String accessToken = obj.has("access_token") && !obj.get("access_token").isJsonNull()
					? obj.get("access_token").getAsString()
					: "";
			long expiresInSeconds = obj.has("expires_in") && !obj.get("expires_in").isJsonNull()
					? obj.get("expires_in").getAsLong()
					: 3600L;
			if (accessToken.isBlank()) {
				throw new IllegalStateException(this.providerName + " OAuth response missing access_token");
			}
			Instant now = this.clock.instant();
			long safeExpires = Math.max(1L, expiresInSeconds);
			Instant expiresAt = now.plusSeconds(safeExpires);
			Instant refreshAfter = safeExpires > REFRESH_MARGIN.getSeconds()
					? expiresAt.minus(REFRESH_MARGIN)
					: now.plusSeconds(Math.max(1L, safeExpires / 2L));

			synchronized (this.lock) {
				if (expectedCredentialKey.equals(this.lastCredentialKey)) {
					this.cachedToken = new CachedToken(accessToken, refreshAfter);
				}
			}
			return accessToken;
		} catch (JsonParseException | IllegalStateException e) {
			LOGGER.warn("{} OAuth response parsing failed: {}", this.providerName, e.getMessage());
			throw new IllegalStateException(this.providerName + " OAuth invalid response", e);
		}
	}

	private static String urlEncode(String value) {
		return URLEncoder.encode(value, StandardCharsets.UTF_8);
	}

	private record CachedToken(String accessToken, Instant refreshAfter) {
	}
}
