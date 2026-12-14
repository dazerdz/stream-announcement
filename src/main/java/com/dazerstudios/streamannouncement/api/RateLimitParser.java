package com.dazerstudios.streamannouncement.api;

import java.net.http.HttpHeaders;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Optional;
import java.util.function.DoubleSupplier;

/**
 * Unified HTTP 429 rate-limit parser supporting Twitch {@code Ratelimit-Reset},
 * standard {@code Retry-After} (relative seconds and RFC 9110 dates), and exponential backoff + jitter.
 */
public final class RateLimitParser {
	public static final Duration MAX_BACKOFF = Duration.ofMinutes(10);
	private static final long BASE_EXPONENTIAL_SECONDS = 5L;

	private RateLimitParser() {
	}

	public static Duration computeBackoff(
			HttpHeaders headers,
			int consecutiveFailures,
			Clock clock,
			DoubleSupplier randomSupplier
	) {
		Clock safeClock = clock != null ? clock : Clock.systemUTC();
		double rand = clampUnit(randomSupplier != null ? randomSupplier.getAsDouble() : Math.random());
		long headerJitterMillis = Math.round(rand * 3000.0);

		if (headers != null) {
			Optional<String> rateLimitReset = headers.firstValue("Ratelimit-Reset");
			if (rateLimitReset.isPresent()) {
				Optional<Long> delaySeconds = parseEpochResetSeconds(rateLimitReset.get(), safeClock.instant());
				if (delaySeconds.isPresent()) {
					return clampDuration(Duration.ofSeconds(delaySeconds.get()).plusMillis(headerJitterMillis));
				}
			}

			Optional<String> retryAfter = headers.firstValue("Retry-After");
			if (retryAfter.isPresent()) {
				Optional<Long> delaySeconds = parseRetryAfterSeconds(retryAfter.get(), safeClock.instant());
				if (delaySeconds.isPresent()) {
					return clampDuration(Duration.ofSeconds(delaySeconds.get()).plusMillis(headerJitterMillis));
				}
			}
		}

		int attempt = Math.max(1, consecutiveFailures);
		int shift = Math.min(attempt - 1, 8);
		long baseSeconds = BASE_EXPONENTIAL_SECONDS * (1L << shift);
		long jitterMillis = Math.round(baseSeconds * 1000.0 * 0.25 * rand);
		return clampDuration(Duration.ofSeconds(baseSeconds).plusMillis(jitterMillis));
	}

	private static Optional<Long> parseEpochResetSeconds(String raw, Instant now) {
		if (raw == null || raw.isBlank()) {
			return Optional.empty();
		}
		try {
			long resetEpoch = Long.parseLong(raw.trim());
			long delta = resetEpoch - now.getEpochSecond();
			return Optional.of(Math.max(1L, delta));
		} catch (NumberFormatException e) {
			return Optional.empty();
		}
	}

	private static Optional<Long> parseRetryAfterSeconds(String raw, Instant now) {
		if (raw == null || raw.isBlank()) {
			return Optional.empty();
		}
		String trimmed = raw.trim();
		try {
			long seconds = Long.parseLong(trimmed);
			return Optional.of(Math.max(1L, seconds));
		} catch (NumberFormatException ignored) {
			// Fall through to HTTP-date parsing (RFC 9110 / IMF-fixdate)
		}
		try {
			Instant target = ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
			long delta = target.getEpochSecond() - now.getEpochSecond();
			return Optional.of(Math.max(1L, delta));
		} catch (DateTimeParseException e) {
			return Optional.empty();
		}
	}

	private static Duration clampDuration(Duration candidate) {
		if (candidate.compareTo(Duration.ofSeconds(1)) < 0) {
			return Duration.ofSeconds(1);
		}
		if (candidate.compareTo(MAX_BACKOFF) > 0) {
			return MAX_BACKOFF;
		}
		return candidate;
	}

	private static double clampUnit(double value) {
		if (Double.isNaN(value) || value < 0.0) {
			return 0.0;
		}
		if (value >= 1.0) {
			return Math.nextDown(1.0);
		}
		return value;
	}
}
