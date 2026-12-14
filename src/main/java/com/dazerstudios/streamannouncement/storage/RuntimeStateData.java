package com.dazerstudios.streamannouncement.storage;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Per-world runtime persistence model ({@code <world>/data/stream_announcement_runtime.json}).
 */
public final class RuntimeStateData {
	@Deprecated
	public Map<String, ScoreboardEntry> scoreboardEntries = new LinkedHashMap<>();
	public Map<String, Long> announcedSessions = new LinkedHashMap<>();

	public RuntimeStateData deepCopy() {
		RuntimeStateData copy = new RuntimeStateData();
		if (this.scoreboardEntries != null) {
			copy.scoreboardEntries = new LinkedHashMap<>(this.scoreboardEntries);
		}
		if (this.announcedSessions != null) {
			copy.announcedSessions = new LinkedHashMap<>(this.announcedSessions);
		}
		return copy;
	}

	@Deprecated
	public record ScoreboardEntry(UUID uuid, String scoreboardName, String previousTeamName) {
	}
}
