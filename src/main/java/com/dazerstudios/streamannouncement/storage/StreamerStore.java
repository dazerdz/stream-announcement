package com.dazerstudios.streamannouncement.storage;

import com.dazerstudios.streamannouncement.api.Platform;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Thread-safe, fail-safe repository for {@code streamers.json}.
 * Never overwrites malformed JSON on disk and blocks mutations while in safe mode.
 */
public final class StreamerStore {
	private static final Logger LOGGER = LoggerFactory.getLogger("StreamAnnouncement/Streamers");
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

	private final Path streamersFile;
	private final Object lock = new Object();
	private final List<StreamerRecord> records = new ArrayList<>();
	private volatile Executor ioExecutor;
	private volatile boolean safeMode = false;

	public StreamerStore(Path configDir) {
		this(configDir, null);
	}

	public StreamerStore(Path configDir, Executor ioExecutor) {
		this.streamersFile = configDir.resolve("streamers.json");
		this.ioExecutor = ioExecutor;
	}

	public void setIoExecutor(Executor ioExecutor) {
		this.ioExecutor = ioExecutor;
	}

	public Path getStreamersFile() {
		return this.streamersFile;
	}

	public boolean isSafeMode() {
		return this.safeMode;
	}

	public LoadResult load() {
		synchronized (this.lock) {
			if (!Files.exists(this.streamersFile)) {
				this.records.clear();
				this.safeMode = false;
				return LoadResult.ok();
			}
			String raw;
			try {
				raw = Files.readString(this.streamersFile, StandardCharsets.UTF_8);
			} catch (IOException e) {
				String msg = "Could not read streamers.json: " + e.getMessage();
				LOGGER.error(msg);
				this.safeMode = true;
				return LoadResult.failed(msg);
			}

			try {
				List<StreamerRecord> parsed = parseRecords(raw);
				this.records.clear();
				this.records.addAll(parsed);
				this.safeMode = false;
				return LoadResult.ok();
			} catch (JsonParseException e) {
				String msg = e.getMessage() != null ? e.getMessage() : "Malformed JSON";
				LOGGER.error(
						"CRITICAL: streamers.json contains invalid JSON ({}). Entering safe mode; leaving file untouched.",
						msg
				);
				this.safeMode = true;
				return LoadResult.failed(msg);
			}
		}
	}

	public LoadResult reload() {
		return load();
	}

	public Optional<StreamerRecord> findByUuid(UUID uuid) {
		if (uuid == null) {
			return Optional.empty();
		}
		synchronized (this.lock) {
			for (StreamerRecord record : this.records) {
				if (uuid.equals(record.uuid)) {
					return Optional.of(record.deepCopy());
				}
			}
			return Optional.empty();
		}
	}

	public List<StreamerRecord> findAllByUsername(String username) {
		String norm = StreamerRecord.normalizeUsername(username);
		if (norm.isEmpty()) {
			return List.of();
		}
		synchronized (this.lock) {
			List<StreamerRecord> matches = new ArrayList<>();
			for (StreamerRecord record : this.records) {
				if (norm.equals(record.username)) {
					matches.add(record.deepCopy());
				}
			}
			return List.copyOf(matches);
		}
	}

	public Optional<StreamerRecord> findChannelOwner(Platform platform, String immutableId) {
		if (platform == null || immutableId == null || immutableId.isBlank()) {
			return Optional.empty();
		}
		synchronized (this.lock) {
			for (StreamerRecord record : this.records) {
				Optional<String> existing = record.getImmutableChannelId(platform);
				if (existing.isPresent() && existing.get().equals(immutableId)) {
					return Optional.of(record.deepCopy());
				}
			}
			return Optional.empty();
		}
	}

	public List<StreamerRecord> listVisibleStreamers() {
		synchronized (this.lock) {
			List<StreamerRecord> result = new ArrayList<>();
			for (StreamerRecord record : this.records) {
				if (record.allowed || record.hasAnyLinkedAccount()) {
					result.add(record.deepCopy());
				}
			}
			return List.copyOf(result);
		}
	}

	public List<StreamerRecord> allRecordsSnapshot() {
		synchronized (this.lock) {
			return this.records.stream().map(StreamerRecord::deepCopy).toList();
		}
	}

	/**
	 * Atomically links or replaces a platform account for a player UUID while guaranteeing channel uniqueness.
	 */
	public LinkMutationResult linkChannelAtomically(
			UUID playerUuid,
			String username,
			Platform platform,
			Object account
	) {
		Objects.requireNonNull(playerUuid, "playerUuid");
		Objects.requireNonNull(platform, "platform");
		Objects.requireNonNull(account, "account");

		String immutableId = extractImmutableId(platform, account);
		synchronized (this.lock) {
			if (this.safeMode) {
				return LinkMutationResult.SAFE_MODE_BLOCKED;
			}
			for (StreamerRecord other : this.records) {
				if (!playerUuid.equals(other.uuid)) {
					Optional<String> existingId = other.getImmutableChannelId(platform);
					if (existingId.isPresent() && existingId.get().equals(immutableId)) {
						return LinkMutationResult.ALREADY_CLAIMED;
					}
				}
			}
			StreamerRecord target = findMutableByUuid(playerUuid);
			if (target == null) {
				target = new StreamerRecord(playerUuid, username, false, false);
				this.records.add(target);
			} else if (username != null && !username.isBlank()) {
				target.username = StreamerRecord.normalizeUsername(username);
			}
			applyAccount(target, platform, account);
			scheduleWriteLocked();
			return LinkMutationResult.SUCCESS;
		}
	}

	/**
	 * Executes an atomic mutation under the store lock and persists if the action requests saving.
	 */
	public <T> MutationOutcome<T> mutate(Function<MutableView, T> action) {
		synchronized (this.lock) {
			if (this.safeMode) {
				return MutationOutcome.blocked();
			}
			MutableView view = new MutableView(this.records);
			T result = action.apply(view);
			if (view.dirty) {
				scheduleWriteLocked();
			}
			return MutationOutcome.applied(result);
		}
	}

	public boolean saveSnapshotNow() {
		String json;
		synchronized (this.lock) {
			if (this.safeMode) {
				return false;
			}
			json = serializeLocked();
		}
		return writeJsonSync(json);
	}

	private StreamerRecord findMutableByUuid(UUID uuid) {
		for (StreamerRecord record : this.records) {
			if (uuid.equals(record.uuid)) {
				return record;
			}
		}
		return null;
	}

	private void scheduleWriteLocked() {
		String json = serializeLocked();
		Executor exec = this.ioExecutor;
		if (exec != null) {
			exec.execute(() -> writeJsonSync(json));
		} else {
			writeJsonSync(json);
		}
	}

	private String serializeLocked() {
		PersistedFile wrapper = new PersistedFile();
		wrapper.streamers = this.records.stream().map(StreamerRecord::deepCopy).toList();
		return GSON.toJson(wrapper) + "\n";
	}

	private boolean writeJsonSync(String json) {
		try {
			AtomicFileWriter.writeStringAtomic(this.streamersFile, json, false);
			return true;
		} catch (IOException e) {
			LOGGER.error("Failed to write streamers.json at {}: {}", this.streamersFile, e.getMessage());
			return false;
		}
	}

	private static List<StreamerRecord> parseRecords(String raw) {
		JsonElement element = JsonParser.parseString(raw);
		JsonArray array;
		if (element.isJsonObject()) {
			JsonObject obj = element.getAsJsonObject();
			JsonElement listEl = obj.get("streamers");
			if (listEl == null || !listEl.isJsonArray()) {
				throw new JsonParseException("Expected 'streamers' array in streamers.json");
			}
			array = listEl.getAsJsonArray();
		} else if (element.isJsonArray()) {
			array = element.getAsJsonArray();
		} else {
			throw new JsonParseException("Root element of streamers.json must be an object or array");
		}

		List<StreamerRecord> parsed = new ArrayList<>();
		for (JsonElement item : array) {
			if (!item.isJsonObject()) {
				throw new JsonParseException("Each streamer entry must be a JSON object");
			}
			StreamerRecord record = GSON.fromJson(item, StreamerRecord.class);
			if (record == null) {
				throw new JsonParseException("Null streamer entry");
			}
			record.username = StreamerRecord.normalizeUsername(record.username);
			parsed.add(record);
		}
		return parsed;
	}

	private static String extractImmutableId(Platform platform, Object account) {
		return switch (platform) {
			case TWITCH -> ((StreamerRecord.TwitchAccount) account).userId();
			case KICK -> Long.toString(((StreamerRecord.KickAccount) account).broadcasterUserId());
			case YOUTUBE -> ((StreamerRecord.YouTubeAccount) account).channelId();
		};
	}

	private static void applyAccount(StreamerRecord record, Platform platform, Object account) {
		switch (platform) {
			case TWITCH -> record.twitch = (StreamerRecord.TwitchAccount) account;
			case KICK -> record.kick = (StreamerRecord.KickAccount) account;
			case YOUTUBE -> record.youtube = (StreamerRecord.YouTubeAccount) account;
		}
	}

	private static final class PersistedFile {
		List<StreamerRecord> streamers = List.of();
	}

	public static final class MutableView {
		private final List<StreamerRecord> records;
		private boolean dirty = false;

		private MutableView(List<StreamerRecord> records) {
			this.records = records;
		}

		public List<StreamerRecord> records() {
			return this.records;
		}

		public void markDirty() {
			this.dirty = true;
		}
	}

	public enum LinkMutationResult {
		SUCCESS,
		ALREADY_CLAIMED,
		SAFE_MODE_BLOCKED
	}

	public record LoadResult(boolean success, String errorMessage) {
		public static LoadResult ok() {
			return new LoadResult(true, null);
		}

		public static LoadResult failed(String errorMessage) {
			return new LoadResult(false, errorMessage);
		}
	}

	public record MutationOutcome<T>(boolean safeModeBlocked, T value) {
		public static <T> MutationOutcome<T> blocked() {
			return new MutationOutcome<>(true, null);
		}

		public static <T> MutationOutcome<T> applied(T value) {
			return new MutationOutcome<>(false, value);
		}
	}
}
