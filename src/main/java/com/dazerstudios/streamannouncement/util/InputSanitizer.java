package com.dazerstudios.streamannouncement.util;

import java.net.URI;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Strict validation, URL construction, and text sanitization helpers.
 */
public final class InputSanitizer {
	public static final int DEFAULT_TITLE_MAX_LENGTH = 90;
	public static final int MAX_LIVE_BADGE_LENGTH = 32;

	private static final Pattern TWITCH_LOGIN_PATTERN = Pattern.compile("^[A-Za-z0-9_]{3,25}$");
	private static final Pattern KICK_SLUG_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{2,50}$");
	private static final Pattern YOUTUBE_CHANNEL_ID_PATTERN = Pattern.compile("^UC[A-Za-z0-9_-]{22}$");
	private static final Pattern YOUTUBE_HANDLE_PATTERN = Pattern.compile("^@[A-Za-z0-9._-]{3,30}$");
	private static final Pattern YOUTUBE_VIDEO_ID_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{11}$");
	private static final Pattern UUID_PATTERN = Pattern.compile(
			"^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$"
	);
	private static final Pattern HEX_COLOR_PATTERN = Pattern.compile("^#[0-9A-Fa-f]{6}$");
	private static final Pattern LEGACY_COLOR_CODES = Pattern.compile("§.");
	private static final Pattern CONTROL_AND_FORMAT_CHARS = Pattern.compile("[\\p{Cc}\\p{Cf}]");
	private static final Pattern MULTI_WHITESPACE = Pattern.compile("\\s+");

	private InputSanitizer() {
	}

	public static boolean isValidTwitchLogin(String raw) {
		return raw != null && TWITCH_LOGIN_PATTERN.matcher(raw).matches();
	}

	public static Optional<String> normalizeTwitchLogin(String raw) {
		if (raw == null) {
			return Optional.empty();
		}
		String trimmed = raw.trim();
		if (!TWITCH_LOGIN_PATTERN.matcher(trimmed).matches()) {
			return Optional.empty();
		}
		return Optional.of(trimmed.toLowerCase(Locale.ROOT));
	}

	public static boolean isValidKickSlug(String raw) {
		return raw != null && KICK_SLUG_PATTERN.matcher(raw).matches();
	}

	public static Optional<String> normalizeKickSlug(String raw) {
		if (raw == null) {
			return Optional.empty();
		}
		String trimmed = raw.trim();
		if (!KICK_SLUG_PATTERN.matcher(trimmed).matches()) {
			return Optional.empty();
		}
		return Optional.of(trimmed.toLowerCase(Locale.ROOT));
	}

	public static boolean isValidYouTubeChannelId(String raw) {
		return raw != null && YOUTUBE_CHANNEL_ID_PATTERN.matcher(raw).matches();
	}

	public static boolean isValidYouTubeHandle(String raw) {
		return raw != null && YOUTUBE_HANDLE_PATTERN.matcher(raw).matches();
	}

	public static Optional<String> normalizeYouTubeHandle(String raw) {
		if (raw == null) {
			return Optional.empty();
		}
		String trimmed = raw.trim();
		if (trimmed.isEmpty() || isValidYouTubeChannelId(trimmed)) {
			return Optional.empty();
		}
		String candidate = trimmed.startsWith("@") ? trimmed : "@" + trimmed;
		if (!YOUTUBE_HANDLE_PATTERN.matcher(candidate).matches()) {
			return Optional.empty();
		}
		return Optional.of(candidate);
	}

	public static boolean isValidYouTubeVideoId(String raw) {
		return raw != null && YOUTUBE_VIDEO_ID_PATTERN.matcher(raw).matches();
	}

	public static Optional<UUID> tryParseUuid(String raw) {
		if (raw == null) {
			return Optional.empty();
		}
		String trimmed = raw.trim();
		if (!UUID_PATTERN.matcher(trimmed).matches()) {
			return Optional.empty();
		}
		try {
			return Optional.of(UUID.fromString(trimmed));
		} catch (IllegalArgumentException e) {
			return Optional.empty();
		}
	}

	public static Optional<URI> buildTwitchUrl(String login) {
		return normalizeTwitchLogin(login)
				.map(valid -> URI.create("https://twitch.tv/" + valid));
	}

	public static Optional<URI> buildKickUrl(String slug) {
		return normalizeKickSlug(slug)
				.map(valid -> URI.create("https://kick.com/" + valid));
	}

	public static Optional<URI> buildYouTubeWatchUrl(String videoId) {
		if (!isValidYouTubeVideoId(videoId)) {
			return Optional.empty();
		}
		return Optional.of(URI.create("https://www.youtube.com/watch?v=" + videoId));
	}

	public static Optional<URI> buildYouTubeChannelUrl(String channelId) {
		if (!isValidYouTubeChannelId(channelId)) {
			return Optional.empty();
		}
		return Optional.of(URI.create("https://www.youtube.com/channel/" + channelId));
	}

	public static Optional<URI> buildYouTubeHandleUrl(String handle) {
		return normalizeYouTubeHandle(handle)
				.map(valid -> URI.create("https://www.youtube.com/" + valid));
	}

	public static String sanitizeTitle(String raw) {
		return sanitizeTitle(raw, DEFAULT_TITLE_MAX_LENGTH);
	}

	public static String sanitizeTitle(String raw, int maxLength) {
		if (raw == null || raw.isEmpty() || maxLength <= 0) {
			return "";
		}
		String cleaned = CONTROL_AND_FORMAT_CHARS.matcher(raw).replaceAll(" ");
		cleaned = LEGACY_COLOR_CODES.matcher(cleaned).replaceAll("");
		cleaned = cleaned.replace("§", "");
		cleaned = MULTI_WHITESPACE.matcher(cleaned).replaceAll(" ").trim();
		if (cleaned.length() <= maxLength) {
			return cleaned;
		}
		if (maxLength == 1) {
			return "…";
		}
		String truncated = cleaned.substring(0, maxLength - 1).trim();
		return truncated + "…";
	}

	public static boolean isValidHexColor(String hex) {
		return hex != null && HEX_COLOR_PATTERN.matcher(hex.trim()).matches();
	}

	public static int parseHexColor(String hex, int fallbackRgb) {
		if (!isValidHexColor(hex)) {
			return fallbackRgb & 0xFFFFFF;
		}
		return Integer.parseInt(hex.trim().substring(1), 16) & 0xFFFFFF;
	}

	public static String sanitizeLiveBadgeText(String raw, String fallback) {
		if (raw == null) {
			return fallback;
		}
		String cleaned = CONTROL_AND_FORMAT_CHARS.matcher(raw).replaceAll("");
		cleaned = LEGACY_COLOR_CODES.matcher(cleaned).replaceAll("");
		cleaned = cleaned.replace("§", "");
		if (cleaned.isBlank()) {
			return fallback;
		}
		if (cleaned.length() > MAX_LIVE_BADGE_LENGTH) {
			return cleaned.substring(0, MAX_LIVE_BADGE_LENGTH);
		}
		return cleaned;
	}
}
