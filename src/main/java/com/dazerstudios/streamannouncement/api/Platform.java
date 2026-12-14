package com.dazerstudios.streamannouncement.api;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Supported streaming platforms and their display metadata.
 */
public enum Platform {
	TWITCH("twitch", "Twitch", 0x9146FF),
	KICK("kick", "Kick", 0x53FC18),
	YOUTUBE("youtube", "YouTube", 0xFF0000);

	private final String id;
	private final String displayName;
	private final int colorRgb;

	Platform(String id, String displayName, int colorRgb) {
		this.id = id;
		this.displayName = displayName;
		this.colorRgb = colorRgb;
	}

	public String id() {
		return this.id;
	}

	public String displayName() {
		return this.displayName;
	}

	public int colorRgb() {
		return this.colorRgb;
	}

	public static Optional<Platform> fromId(String raw) {
		if (raw == null || raw.isBlank()) {
			return Optional.empty();
		}
		String normalized = raw.trim().toLowerCase(Locale.ROOT);
		for (Platform platform : values()) {
			if (platform.id.equals(normalized)) {
				return Optional.of(platform);
			}
		}
		return Optional.empty();
	}

	public static List<String> defaultPriorityIds() {
		return Arrays.stream(values()).map(Platform::id).toList();
	}
}
