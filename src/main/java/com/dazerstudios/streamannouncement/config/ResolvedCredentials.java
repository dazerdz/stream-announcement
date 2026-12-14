package com.dazerstudios.streamannouncement.config;

import java.util.function.Function;

/**
 * Runtime-only resolved credentials combining {@link ConfigData} with optional environment variables.
 * Never persisted to disk or printed in logs.
 */
public record ResolvedCredentials(
		String twitchClientId,
		String twitchClientSecret,
		String kickClientId,
		String kickClientSecret,
		String youtubeApiKey
) {
	public static final String ENV_TWITCH_CLIENT_ID = "STREAM_ANNOUNCEMENT_TWITCH_CLIENT_ID";
	public static final String ENV_TWITCH_CLIENT_SECRET = "STREAM_ANNOUNCEMENT_TWITCH_CLIENT_SECRET";
	public static final String ENV_KICK_CLIENT_ID = "STREAM_ANNOUNCEMENT_KICK_CLIENT_ID";
	public static final String ENV_KICK_CLIENT_SECRET = "STREAM_ANNOUNCEMENT_KICK_CLIENT_SECRET";
	public static final String ENV_YOUTUBE_API_KEY = "STREAM_ANNOUNCEMENT_YOUTUBE_API_KEY";

	public static ResolvedCredentials empty() {
		return new ResolvedCredentials("", "", "", "", "");
	}

	public static ResolvedCredentials resolve(ConfigData config, Function<String, String> envLookup) {
		Function<String, String> lookup = envLookup != null ? envLookup : System::getenv;
		ConfigData.OAuthPlatformConfig twitch = config != null && config.twitch != null
				? config.twitch
				: new ConfigData.OAuthPlatformConfig();
		ConfigData.OAuthPlatformConfig kick = config != null && config.kick != null
				? config.kick
				: new ConfigData.OAuthPlatformConfig();
		ConfigData.YouTubeConfig youtube = config != null && config.youtube != null
				? config.youtube
				: new ConfigData.YouTubeConfig();

		return new ResolvedCredentials(
				pick(twitch.clientId, lookup.apply(ENV_TWITCH_CLIENT_ID)),
				pick(twitch.clientSecret, lookup.apply(ENV_TWITCH_CLIENT_SECRET)),
				pick(kick.clientId, lookup.apply(ENV_KICK_CLIENT_ID)),
				pick(kick.clientSecret, lookup.apply(ENV_KICK_CLIENT_SECRET)),
				pick(youtube.apiKey, lookup.apply(ENV_YOUTUBE_API_KEY))
		);
	}

	public boolean hasTwitchCredentials() {
		return !twitchClientId.isEmpty() && !twitchClientSecret.isEmpty();
	}

	public boolean hasKickCredentials() {
		return !kickClientId.isEmpty() && !kickClientSecret.isEmpty();
	}

	public boolean hasYouTubeApiKey() {
		return !youtubeApiKey.isEmpty();
	}

	@Override
	public String toString() {
		return "ResolvedCredentials["
				+ "twitchConfigured=" + hasTwitchCredentials()
				+ ", kickConfigured=" + hasKickCredentials()
				+ ", youtubeApiKeyConfigured=" + hasYouTubeApiKey()
				+ ", secrets=[REDACTED]]";
	}

	private static String pick(String configured, String envFallback) {
		if (configured != null && !configured.isBlank()) {
			return configured.trim();
		}
		if (envFallback != null && !envFallback.isBlank()) {
			return envFallback.trim();
		}
		return "";
	}
}
