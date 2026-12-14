package com.dazerstudios.streamannouncement.config;

import com.dazerstudios.streamannouncement.api.Platform;
import java.util.ArrayList;
import java.util.List;

/**
 * Persisted configuration model for {@code config/stream-announcement/config.json}.
 */
public final class ConfigData {
	public static final int CURRENT_VERSION = 2;

	public int configVersion = CURRENT_VERSION;
	public String language = "auto";
	public String defaultLanguage = "en_us";
	public String identityMode = "auto";
	public int joinCheckDelaySeconds = 5;

	public OAuthPlatformConfig twitch = new OAuthPlatformConfig();
	public OAuthPlatformConfig kick = new OAuthPlatformConfig();
	public YouTubeConfig youtube = new YouTubeConfig();

	public int pollIntervalSeconds = 60;
	public int offlineGraceSeconds = 180;
	public int announceCooldownMinutes = 30;
	public List<String> allowedGames = new ArrayList<>();
	public List<String> platformPriority = new ArrayList<>(Platform.defaultPriorityIds());
	public boolean requireWhitelist = true;

	public LiveBadgeConfig liveBadge = new LiveBadgeConfig();
	public AnnounceSoundConfig announceSound = new AnnounceSoundConfig();

	public static ConfigData defaults() {
		return new ConfigData();
	}

	public static ConfigData disabledSafeFallback() {
		ConfigData data = new ConfigData();
		data.twitch.enabled = false;
		data.kick.enabled = false;
		data.youtube.enabled = false;
		data.liveBadge.enabled = false;
		return data;
	}

	public ConfigData deepCopy() {
		ConfigData copy = new ConfigData();
		copy.configVersion = this.configVersion;
		copy.language = this.language;
		copy.defaultLanguage = this.defaultLanguage;
		copy.identityMode = this.identityMode;
		copy.joinCheckDelaySeconds = this.joinCheckDelaySeconds;
		copy.twitch = this.twitch != null ? this.twitch.deepCopy() : new OAuthPlatformConfig();
		copy.kick = this.kick != null ? this.kick.deepCopy() : new OAuthPlatformConfig();
		copy.youtube = this.youtube != null ? this.youtube.deepCopy() : new YouTubeConfig();
		copy.pollIntervalSeconds = this.pollIntervalSeconds;
		copy.offlineGraceSeconds = this.offlineGraceSeconds;
		copy.announceCooldownMinutes = this.announceCooldownMinutes;
		copy.allowedGames = this.allowedGames != null ? new ArrayList<>(this.allowedGames) : new ArrayList<>();
		copy.platformPriority = this.platformPriority != null
				? new ArrayList<>(this.platformPriority)
				: new ArrayList<>(Platform.defaultPriorityIds());
		copy.requireWhitelist = this.requireWhitelist;
		copy.liveBadge = this.liveBadge != null ? this.liveBadge.deepCopy() : new LiveBadgeConfig();
		copy.announceSound = this.announceSound != null ? this.announceSound.deepCopy() : new AnnounceSoundConfig();
		return copy;
	}

	public static final class OAuthPlatformConfig {
		public boolean enabled = true;
		public String clientId = "";
		public String clientSecret = "";

		public OAuthPlatformConfig deepCopy() {
			OAuthPlatformConfig copy = new OAuthPlatformConfig();
			copy.enabled = this.enabled;
			copy.clientId = this.clientId;
			copy.clientSecret = this.clientSecret;
			return copy;
		}
	}

	public static final class YouTubeConfig {
		public boolean enabled = true;
		public String mode = "hybrid";
		public String apiKey = "";
		public int pollIntervalSeconds = 180;
		public boolean ignoreGameFilter = true;

		public YouTubeConfig deepCopy() {
			YouTubeConfig copy = new YouTubeConfig();
			copy.enabled = this.enabled;
			copy.mode = this.mode;
			copy.apiKey = this.apiKey;
			copy.pollIntervalSeconds = this.pollIntervalSeconds;
			copy.ignoreGameFilter = this.ignoreGameFilter;
			return copy;
		}
	}

	public static final class LiveBadgeConfig {
		public boolean enabled = true;
		public boolean showInChat = true;
		public boolean showInTabList = true;
		public String position = "before_prefix";
		public String text = "[LIVE] ";
		public String color = "#FF2E2E";
		public boolean bold = true;

		public LiveBadgeConfig deepCopy() {
			LiveBadgeConfig copy = new LiveBadgeConfig();
			copy.enabled = this.enabled;
			copy.showInChat = this.showInChat;
			copy.showInTabList = this.showInTabList;
			copy.position = this.position;
			copy.text = this.text;
			copy.color = this.color;
			copy.bold = this.bold;
			return copy;
		}
	}

	public static final class AnnounceSoundConfig {
		public boolean enabled = false;
		public String sound = "minecraft:entity.experience_orb.pickup";
		public float volume = 0.4f;
		public float pitch = 1.2f;

		public AnnounceSoundConfig deepCopy() {
			AnnounceSoundConfig copy = new AnnounceSoundConfig();
			copy.enabled = this.enabled;
			copy.sound = this.sound;
			copy.volume = this.volume;
			copy.pitch = this.pitch;
			return copy;
		}
	}
}
