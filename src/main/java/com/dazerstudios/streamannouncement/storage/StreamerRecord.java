package com.dazerstudios.streamannouncement.storage;

import com.dazerstudios.streamannouncement.api.Platform;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

/**
 * Persisted streamer entry supporting hybrid/offline identity resolution and immutable platform IDs.
 */
public final class StreamerRecord {
	public UUID uuid;
	public String username = "";
	public boolean allowed;
	public boolean quiet;

	public TwitchAccount twitch;
	public KickAccount kick;
	public YouTubeAccount youtube;

	public StreamerRecord() {
	}

	public StreamerRecord(UUID uuid, String username, boolean allowed, boolean quiet) {
		this.uuid = uuid;
		this.username = normalizeUsername(username);
		this.allowed = allowed;
		this.quiet = quiet;
	}

	public static String normalizeUsername(String username) {
		return username == null ? "" : username.trim().toLowerCase(Locale.ROOT);
	}

	public boolean hasAnyLinkedAccount() {
		return this.twitch != null || this.kick != null || this.youtube != null;
	}

	public Optional<String> getImmutableChannelId(Platform platform) {
		return switch (platform) {
			case TWITCH -> this.twitch != null && this.twitch.userId() != null
					? Optional.of(this.twitch.userId())
					: Optional.empty();
			case KICK -> this.kick != null && this.kick.broadcasterUserId() > 0
					? Optional.of(Long.toString(this.kick.broadcasterUserId()))
					: Optional.empty();
			case YOUTUBE -> this.youtube != null && this.youtube.channelId() != null
					? Optional.of(this.youtube.channelId())
					: Optional.empty();
		};
	}

	public Optional<String> getDisplayChannel(Platform platform) {
		return switch (platform) {
			case TWITCH -> this.twitch != null ? Optional.ofNullable(this.twitch.login()) : Optional.empty();
			case KICK -> this.kick != null ? Optional.ofNullable(this.kick.slug()) : Optional.empty();
			case YOUTUBE -> {
				if (this.youtube == null) {
					yield Optional.empty();
				}
				String handle = this.youtube.handle();
				yield Optional.of(handle != null && !handle.isBlank() ? handle : this.youtube.channelId());
			}
		};
	}

	public boolean clearPlatform(Platform platform) {
		return switch (platform) {
			case TWITCH -> {
				boolean had = this.twitch != null;
				this.twitch = null;
				yield had;
			}
			case KICK -> {
				boolean had = this.kick != null;
				this.kick = null;
				yield had;
			}
			case YOUTUBE -> {
				boolean had = this.youtube != null;
				this.youtube = null;
				yield had;
			}
		};
	}

	public boolean clearAllPlatforms() {
		boolean had = hasAnyLinkedAccount();
		this.twitch = null;
		this.kick = null;
		this.youtube = null;
		return had;
	}

	public StreamerRecord deepCopy() {
		StreamerRecord copy = new StreamerRecord(this.uuid, this.username, this.allowed, this.quiet);
		copy.twitch = this.twitch;
		copy.kick = this.kick;
		copy.youtube = this.youtube;
		return copy;
	}

	public record TwitchAccount(String userId, String login) {
	}

	public record KickAccount(long broadcasterUserId, String slug) {
	}

	public record YouTubeAccount(String channelId, String handle) {
	}
}
