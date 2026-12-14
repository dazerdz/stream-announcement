package com.dazerstudios.streamannouncement.api.youtube;

import com.dazerstudios.streamannouncement.api.Platform;
import com.dazerstudios.streamannouncement.api.StreamCheckResult;
import com.dazerstudios.streamannouncement.util.InputSanitizer;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Balanced-brace parser and strict bot-wall/Premiere discriminator for YouTube HTML pages.
 */
public final class YouTubeHtmlParser {
	public static final int MAX_HTML_BYTES = 3 * 1024 * 1024;

	private static final List<String> BOT_OR_CONSENT_MARKERS = List.of(
			"consent.youtube.com",
			"/sorry/index",
			"before you continue to youtube",
			"g-recaptcha",
			"our systems have detected unusual traffic",
			"sign in to confirm you're not a bot",
			"sign in to confirm you’re not a bot"
	);

	private static final Pattern CANONICAL_CHANNEL_PATTERN = Pattern.compile(
			"<link\\s+rel=\"canonical\"\\s+href=\"https://www\\.youtube\\.com/channel/(UC[A-Za-z0-9_-]{22})\""
	);
	private static final Pattern EXTERNAL_ID_PATTERN = Pattern.compile(
			"\"(?:externalId|channelId)\"\\s*:\\s*\"(UC[A-Za-z0-9_-]{22})\""
	);
	private static final Pattern HANDLE_PATTERN = Pattern.compile(
			"youtube\\.com/(@[A-Za-z0-9._-]{3,30})"
	);

	private YouTubeHtmlParser() {
	}

	public static Optional<String> extractJsonObjectAfterMarker(String html, String... markers) {
		if (html == null || html.isEmpty() || markers == null) {
			return Optional.empty();
		}
		for (String marker : markers) {
			if (marker == null || marker.isEmpty()) {
				continue;
			}
			int idx = html.indexOf(marker);
			if (idx < 0) {
				continue;
			}
			int pos = idx + marker.length();
			while (pos < html.length() && Character.isWhitespace(html.charAt(pos))) {
				pos++;
			}
			if (pos >= html.length() || html.charAt(pos) != '{') {
				continue;
			}
			Optional<String> extracted = extractBalancedJsonObject(html, pos);
			if (extracted.isPresent()) {
				return extracted;
			}
		}
		return Optional.empty();
	}

	public static Optional<String> extractBalancedJsonObject(String text, int startIndex) {
		if (text == null || startIndex < 0 || startIndex >= text.length() || text.charAt(startIndex) != '{') {
			return Optional.empty();
		}
		int depth = 0;
		boolean inString = false;
		boolean escaped = false;
		for (int i = startIndex; i < text.length(); i++) {
			char c = text.charAt(i);
			if (inString) {
				if (escaped) {
					escaped = false;
				} else if (c == '\\') {
					escaped = true;
				} else if (c == '"') {
					inString = false;
				}
				continue;
			}
			if (c == '"') {
				inString = true;
			} else if (c == '{') {
				depth++;
			} else if (c == '}') {
				depth--;
				if (depth == 0) {
					return Optional.of(text.substring(startIndex, i + 1));
				}
			}
		}
		return Optional.empty();
	}

	public static StreamCheckResult parseLivePage(String channelId, String html, boolean truncated) {
		if (html == null || html.isBlank() || containsBotOrConsentWall(html)) {
			return StreamCheckResult.unknown(Platform.YOUTUBE, channelId);
		}

		Optional<String> playerJsonOpt = extractJsonObjectAfterMarker(
				html,
				"var ytInitialPlayerResponse = ",
				"ytInitialPlayerResponse = ",
				"\"ytInitialPlayerResponse\":"
		);
		if (playerJsonOpt.isPresent()) {
			try {
				JsonElement parsed = JsonParser.parseString(playerJsonOpt.get());
				if (parsed.isJsonObject()) {
					return evaluatePlayerResponse(channelId, parsed.getAsJsonObject());
				}
			} catch (JsonParseException ignored) {
				return StreamCheckResult.unknown(Platform.YOUTUBE, channelId);
			}
		}

		if (truncated) {
			return StreamCheckResult.unknown(Platform.YOUTUBE, channelId);
		}
		boolean looksLikeChannelPage = (html.contains("ytInitialData") || html.contains("ytcfg.set"))
				&& (html.contains(channelId) || html.contains("<link rel=\"canonical\""));
		if (looksLikeChannelPage) {
			return StreamCheckResult.offline(Platform.YOUTUBE, channelId, null);
		}
		return StreamCheckResult.unknown(Platform.YOUTUBE, channelId);
	}

	public static ScrapeChannelLookup parseChannelPage(String html, boolean truncated) {
		if (html == null || html.isBlank() || containsBotOrConsentWall(html)) {
			return ScrapeChannelLookup.blockedUnknown();
		}

		String channelId = matchFirstGroup(CANONICAL_CHANNEL_PATTERN, html);
		if (channelId == null) {
			channelId = matchFirstGroup(EXTERNAL_ID_PATTERN, html);
		}
		if (InputSanitizer.isValidYouTubeChannelId(channelId)) {
			String handle = matchFirstGroup(HANDLE_PATTERN, html);
			String validHandle = InputSanitizer.normalizeYouTubeHandle(handle).orElse(null);
			return ScrapeChannelLookup.found(channelId, validHandle);
		}

		if (truncated) {
			return ScrapeChannelLookup.blockedUnknown();
		}
		boolean looksLikeYouTubeResponse = html.contains("ytInitialData")
				|| html.contains("This page isn't available")
				|| html.contains("404 Not Found");
		return looksLikeYouTubeResponse ? ScrapeChannelLookup.notFound() : ScrapeChannelLookup.blockedUnknown();
	}

	private static StreamCheckResult evaluatePlayerResponse(String channelId, JsonObject root) {
		String playabilityStatus = "";
		if (root.has("playabilityStatus") && root.get("playabilityStatus").isJsonObject()) {
			playabilityStatus = getString(root.getAsJsonObject("playabilityStatus"), "status");
		}
		if (!"OK".equalsIgnoreCase(playabilityStatus)) {
			return StreamCheckResult.offline(Platform.YOUTUBE, channelId, null);
		}

		JsonObject videoDetails = root.has("videoDetails") && root.get("videoDetails").isJsonObject()
				? root.getAsJsonObject("videoDetails")
				: null;
		if (videoDetails == null) {
			return StreamCheckResult.offline(Platform.YOUTUBE, channelId, null);
		}

		String videoId = getString(videoDetails, "videoId");
		String lengthSeconds = getString(videoDetails, "lengthSeconds");
		boolean isUpcoming = getBoolean(videoDetails, "isUpcoming");
		String rawTitle = getString(videoDetails, "title");

		boolean isLiveNow = false;
		if (root.has("microformat") && root.get("microformat").isJsonObject()) {
			JsonObject micro = root.getAsJsonObject("microformat");
			if (micro.has("playerMicroformatRenderer") && micro.get("playerMicroformatRenderer").isJsonObject()) {
				JsonObject renderer = micro.getAsJsonObject("playerMicroformatRenderer");
				if (renderer.has("liveBroadcastDetails") && renderer.get("liveBroadcastDetails").isJsonObject()) {
					isLiveNow = getBoolean(renderer.getAsJsonObject("liveBroadcastDetails"), "isLiveNow");
				}
			}
		}

		// Premieres report non-zero lengthSeconds while true live streams report "0" (or omit lengthSeconds)
		boolean isZeroDuration = lengthSeconds.isEmpty() || "0".equals(lengthSeconds);
		if (!isLiveNow || isUpcoming || !isZeroDuration || !InputSanitizer.isValidYouTubeVideoId(videoId)) {
			return StreamCheckResult.offline(Platform.YOUTUBE, channelId, null);
		}

		URI watchUrl = InputSanitizer.buildYouTubeWatchUrl(videoId).orElse(null);
		return StreamCheckResult.live(
				Platform.YOUTUBE,
				channelId,
				null,
				"youtube:" + videoId,
				videoId,
				InputSanitizer.sanitizeTitle(rawTitle),
				"",
				watchUrl
		);
	}

	private static boolean containsBotOrConsentWall(String html) {
		String lower = html.toLowerCase(Locale.ROOT);
		for (String marker : BOT_OR_CONSENT_MARKERS) {
			if (lower.contains(marker)) {
				return true;
			}
		}
		return false;
	}

	private static String matchFirstGroup(Pattern pattern, String input) {
		Matcher matcher = pattern.matcher(input);
		return matcher.find() ? matcher.group(1) : null;
	}

	private static String getString(JsonObject obj, String key) {
		if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) {
			return "";
		}
		JsonElement el = obj.get(key);
		return el.isJsonPrimitive() ? el.getAsString().trim() : "";
	}

	private static boolean getBoolean(JsonObject obj, String key) {
		if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) {
			return false;
		}
		JsonElement el = obj.get(key);
		return el.isJsonPrimitive() && el.getAsBoolean();
	}

	public record ScrapeChannelLookup(Status status, String channelId, String handle) {
		public enum Status {
			FOUND,
			NOT_FOUND,
			BLOCKED_UNKNOWN
		}

		public static ScrapeChannelLookup found(String channelId, String handle) {
			return new ScrapeChannelLookup(Status.FOUND, channelId, handle);
		}

		public static ScrapeChannelLookup notFound() {
			return new ScrapeChannelLookup(Status.NOT_FOUND, null, null);
		}

		public static ScrapeChannelLookup blockedUnknown() {
			return new ScrapeChannelLookup(Status.BLOCKED_UNKNOWN, null, null);
		}
	}
}
