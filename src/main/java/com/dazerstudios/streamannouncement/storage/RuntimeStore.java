package com.dazerstudios.streamannouncement.storage;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Thread-safe storage for per-world scoreboard recovery entries and announced session deduplication.
 */
public final class RuntimeStore {
	private static final Logger LOGGER = LoggerFactory.getLogger("StreamAnnouncement/RuntimeStore");
	private static final Gson GSON = new GsonBuilder()
			.setPrettyPrinting()
			.serializeNulls()
			.disableHtmlEscaping()
			.create();

	public static final long DEFAULT_SESSION_TTL_SECONDS = 24L * 60L * 60L;

	private final Path runtimeFile;
	private final Object lock = new Object();
	private final RuntimeStateData state = new RuntimeStateData();
	private volatile Executor ioExecutor;

	public RuntimeStore(Path runtimeFile) {
		this(runtimeFile, null);
	}

	public RuntimeStore(Path runtimeFile, Executor ioExecutor) {
		this.runtimeFile = runtimeFile;
		this.ioExecutor = ioExecutor;
	}

	public void setIoExecutor(Executor ioExecutor) {
		this.ioExecutor = ioExecutor;
	}

	public Path getRuntimeFile() {
		return this.runtimeFile;
	}

	public void load() {
		synchronized (this.lock) {
			this.state.scoreboardEntries.clear();
			this.state.announcedSessions.clear();
			if (!Files.exists(this.runtimeFile)) {
				return;
			}
			try {
				String raw = Files.readString(this.runtimeFile, StandardCharsets.UTF_8);
				RuntimeStateData loaded = GSON.fromJson(raw, RuntimeStateData.class);
				if (loaded != null) {
					if (loaded.scoreboardEntries != null) {
						this.state.scoreboardEntries.putAll(loaded.scoreboardEntries);
					}
					if (loaded.announcedSessions != null) {
						this.state.announcedSessions.putAll(loaded.announcedSessions);
					}
				}
			} catch (IOException | JsonParseException e) {
				LOGGER.warn("Could not read runtime state {}: {}; starting with clean runtime state.",
						this.runtimeFile, e.getMessage());
			}
		}
	}

	@Deprecated
	public void putScoreboardEntry(UUID uuid, String scoreboardName, String previousTeamName) {
		if (scoreboardName == null || scoreboardName.isBlank()) {
			return;
		}
		synchronized (this.lock) {
			this.state.scoreboardEntries.put(
					scoreboardName,
					new RuntimeStateData.ScoreboardEntry(uuid, scoreboardName, previousTeamName)
			);
			scheduleSaveLocked();
		}
	}

	@Deprecated
	public Optional<RuntimeStateData.ScoreboardEntry> getScoreboardEntry(String scoreboardName) {
		if (scoreboardName == null) {
			return Optional.empty();
		}
		synchronized (this.lock) {
			return Optional.ofNullable(this.state.scoreboardEntries.get(scoreboardName));
		}
	}

	@Deprecated
	public Optional<RuntimeStateData.ScoreboardEntry> removeScoreboardEntry(String scoreboardName) {
		if (scoreboardName == null) {
			return Optional.empty();
		}
		synchronized (this.lock) {
			RuntimeStateData.ScoreboardEntry removed = this.state.scoreboardEntries.remove(scoreboardName);
			if (removed != null) {
				scheduleSaveLocked();
			}
			return Optional.ofNullable(removed);
		}
	}

	@Deprecated
	public Map<String, RuntimeStateData.ScoreboardEntry> getScoreboardEntriesSnapshot() {
		synchronized (this.lock) {
			return Collections.unmodifiableMap(new LinkedHashMap<>(this.state.scoreboardEntries));
		}
	}

	@Deprecated
	public int clearScoreboardEntries() {
		synchronized (this.lock) {
			if (this.state.scoreboardEntries.isEmpty()) {
				return 0;
			}
			int count = this.state.scoreboardEntries.size();
			this.state.scoreboardEntries.clear();
			scheduleSaveLocked();
			return count;
		}
	}

	public boolean isSessionAnnounced(String sessionKey) {
		if (sessionKey == null || sessionKey.isEmpty()) {
			return false;
		}
		synchronized (this.lock) {
			return this.state.announcedSessions.containsKey(sessionKey);
		}
	}

	public void markSessionAnnounced(String sessionKey, long epochSeconds) {
		if (sessionKey == null || sessionKey.isEmpty()) {
			return;
		}
		synchronized (this.lock) {
			this.state.announcedSessions.put(sessionKey, epochSeconds);
			scheduleSaveLocked();
		}
	}

	public Map<String, Long> getAnnouncedSessionsSnapshot() {
		synchronized (this.lock) {
			return Collections.unmodifiableMap(new LinkedHashMap<>(this.state.announcedSessions));
		}
	}

	/**
	 * Purges expired announced sessions while preserving any key that is still actively LIVE in memory.
	 */
	public int purgeExpiredSessions(long nowEpochSeconds, long ttlSeconds, Set<String> activeLiveSessionKeys) {
		Set<String> active = activeLiveSessionKeys != null ? activeLiveSessionKeys : Set.of();
		int removedCount = 0;
		synchronized (this.lock) {
			Iterator<Map.Entry<String, Long>> it = this.state.announcedSessions.entrySet().iterator();
			while (it.hasNext()) {
				Map.Entry<String, Long> entry = it.next();
				if (active.contains(entry.getKey())) {
					continue;
				}
				long announcedAt = entry.getValue() != null ? entry.getValue() : 0L;
				if ((nowEpochSeconds - announcedAt) >= ttlSeconds) {
					it.remove();
					removedCount++;
				}
			}
			if (removedCount > 0) {
				scheduleSaveLocked();
			}
		}
		return removedCount;
	}

	public boolean saveNow() {
		String json;
		synchronized (this.lock) {
			json = GSON.toJson(this.state.deepCopy()) + "\n";
		}
		return writeJsonSync(json);
	}

	public void scheduleSave(Executor executor) {
		String json;
		synchronized (this.lock) {
			json = GSON.toJson(this.state.deepCopy()) + "\n";
		}
		if (executor != null) {
			executor.execute(() -> writeJsonSync(json));
		} else {
			writeJsonSync(json);
		}
	}

	private void scheduleSaveLocked() {
		String json = GSON.toJson(this.state.deepCopy()) + "\n";
		Executor exec = this.ioExecutor;
		if (exec != null) {
			exec.execute(() -> writeJsonSync(json));
		} else {
			writeJsonSync(json);
		}
	}

	private boolean writeJsonSync(String json) {
		try {
			AtomicFileWriter.writeStringAtomic(this.runtimeFile, json, false);
			return true;
		} catch (IOException e) {
			LOGGER.error("Failed to write runtime state {}: {}", this.runtimeFile, e.getMessage());
			return false;
		}
	}
}
