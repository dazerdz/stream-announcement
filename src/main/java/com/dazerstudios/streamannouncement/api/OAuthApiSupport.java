package com.dazerstudios.streamannouncement.api;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.DoubleSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Shared OAuth2 HTTP GET helper providing single-retry on 401 and unified 429 rate-limit backoff.
 */
public final class OAuthApiSupport {
	private static final Logger LOGGER = LoggerFactory.getLogger("StreamAnnouncement/ApiSupport");
	private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(8);

	private final String providerName;
	private final OAuthTokenManager tokenManager;
	private final HttpClient httpClient;
	private final Clock clock;
	private final DoubleSupplier jitterRandom;
	private final AtomicInteger consecutiveRateLimits = new AtomicInteger(0);
	private volatile Instant rateLimitedUntil = Instant.EPOCH;

	public OAuthApiSupport(
			String providerName,
			OAuthTokenManager tokenManager,
			HttpClient httpClient,
			Clock clock,
			DoubleSupplier jitterRandom
	) {
		this.providerName = Objects.requireNonNull(providerName, "providerName");
		this.tokenManager = Objects.requireNonNull(tokenManager, "tokenManager");
		this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
		this.clock = clock != null ? clock : Clock.systemUTC();
		this.jitterRandom = jitterRandom != null ? jitterRandom : Math::random;
	}

	public void resetState() {
		this.tokenManager.invalidateToken();
		this.rateLimitedUntil = Instant.EPOCH;
		this.consecutiveRateLimits.set(0);
	}

	public boolean isRateLimited() {
		return this.clock.instant().isBefore(this.rateLimitedUntil);
	}

	public CompletableFuture<HttpResponse<String>> sendAuthorizedGet(
			URI uri,
			String clientId,
			String clientSecret,
			boolean sendClientIdHeader
	) {
		if (isRateLimited()) {
			return CompletableFuture.failedFuture(
					new IllegalStateException(this.providerName + " API is temporarily rate-limited"));
		}
		return executeGet(uri, clientId, clientSecret, sendClientIdHeader, true);
	}

	private CompletableFuture<HttpResponse<String>> executeGet(
			URI uri,
			String clientId,
			String clientSecret,
			boolean sendClientIdHeader,
			boolean allow401Retry
	) {
		return this.tokenManager.getAccessToken(clientId, clientSecret)
				.thenCompose(token -> {
					HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
							.timeout(REQUEST_TIMEOUT)
							.header("Accept", "application/json")
							.header("Authorization", "Bearer " + token)
							.GET();
					if (sendClientIdHeader) {
						builder.header("Client-Id", clientId);
					}
					return this.httpClient.sendAsync(
							builder.build(),
							HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)
					);
				})
				.thenCompose(response -> {
					int status = response.statusCode();
					if (status == 401 && allow401Retry) {
						LOGGER.warn("{} API returned HTTP 401; invalidating cached OAuth token and retrying once.",
								this.providerName);
						this.tokenManager.invalidateToken();
						return executeGet(uri, clientId, clientSecret, sendClientIdHeader, false);
					}
					if (status == 429) {
						int failures = this.consecutiveRateLimits.incrementAndGet();
						Duration backoff = RateLimitParser.computeBackoff(
								response.headers(), failures, this.clock, this.jitterRandom);
						this.rateLimitedUntil = this.clock.instant().plus(backoff);
						LOGGER.warn("{} API rate-limited (HTTP 429); backing off for {}s.",
								this.providerName, backoff.toSeconds());
					} else if (status >= 200 && status < 300) {
						this.consecutiveRateLimits.set(0);
					}
					return CompletableFuture.completedFuture(response);
				});
	}
}
