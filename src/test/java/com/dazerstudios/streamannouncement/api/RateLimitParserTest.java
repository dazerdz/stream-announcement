package com.dazerstudios.streamannouncement.api;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.net.http.HttpHeaders;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

final class RateLimitParserTest {
	@Test
	void parsesTwitchRatelimitResetAndRetryAfterSecondsAndRfc1123Dates() {
		Instant now = Instant.parse("2026-12-14T12:00:00Z");
		MutableTestClock clock = new MutableTestClock(now);

		HttpHeaders twitchHeaders = HttpHeaders.of(
				Map.of("Ratelimit-Reset", List.of(Long.toString(now.getEpochSecond() + 42))),
				(k, v) -> true
		);
		assertEquals(Duration.ofSeconds(42), RateLimitParser.computeBackoff(twitchHeaders, 1, clock, () -> 0.0));

		HttpHeaders retrySecondsHeaders = HttpHeaders.of(
				Map.of("Retry-After", List.of("25")),
				(k, v) -> true
		);
		assertEquals(Duration.ofSeconds(25), RateLimitParser.computeBackoff(retrySecondsHeaders, 1, clock, () -> 0.0));

		String httpDate = DateTimeFormatter.RFC_1123_DATE_TIME.format(
				ZonedDateTime.ofInstant(now.plusSeconds(90), ZoneOffset.UTC));
		HttpHeaders retryDateHeaders = HttpHeaders.of(
				Map.of("Retry-After", List.of(httpDate)),
				(k, v) -> true
		);
		assertEquals(Duration.ofSeconds(90), RateLimitParser.computeBackoff(retryDateHeaders, 1, clock, () -> 0.0));
	}

	@Test
	void appliesExponentialBackoffWithJitterAndCapsAtTenMinutes() {
		MutableTestClock clock = new MutableTestClock(Instant.parse("2026-12-14T12:00:00Z"));
		HttpHeaders emptyHeaders = HttpHeaders.of(Map.of(), (k, v) -> true);

		assertEquals(Duration.ofSeconds(5), RateLimitParser.computeBackoff(emptyHeaders, 1, clock, () -> 0.0));
		assertEquals(Duration.ofSeconds(20), RateLimitParser.computeBackoff(emptyHeaders, 3, clock, () -> 0.0));
		assertEquals(Duration.ofMinutes(10), RateLimitParser.computeBackoff(emptyHeaders, 10, clock, () -> 0.99));

		HttpHeaders hugeRetryAfter = HttpHeaders.of(
				Map.of("Retry-After", List.of("9999")),
				(k, v) -> true
		);
		assertEquals(Duration.ofMinutes(10), RateLimitParser.computeBackoff(hugeRetryAfter, 1, clock, () -> 0.5));
	}
}
