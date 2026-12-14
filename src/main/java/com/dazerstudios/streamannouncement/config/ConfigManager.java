package com.dazerstudios.streamannouncement.config;

import com.dazerstudios.streamannouncement.api.Platform;
import com.dazerstudios.streamannouncement.storage.AtomicFileWriter;
import com.dazerstudios.streamannouncement.util.InputSanitizer;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Loads, migrates, clamps, and safely stores {@code config.json} without ever persisting environment secrets
 * or overwriting malformed JSON files on disk.
 */
public final class ConfigManager {
	private static final Logger LOGGER = LoggerFactory.getLogger("StreamAnnouncement/Config");
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

	private static final Set<String> VALID_IDENTITY_MODES = Set.of("auto", "uuid", "username");
	private static final Set<String> VALID_YOUTUBE_MODES = Set.of("hybrid", "scrape", "api");
	private static final Set<String> VALID_BADGE_POSITIONS = Set.of("before_prefix", "after_prefix", "suffix");

	private final Path configFile;
	private final Function<String, String> envLookup;
	private final Predicate<String> soundValidator;

	private volatile ConfigData currentConfig = ConfigData.disabledSafeFallback();
	private volatile ResolvedCredentials currentCredentials = ResolvedCredentials.empty();
	private volatile boolean safeMode = false;

	public ConfigManager(Path configDir) {
		this(configDir, System::getenv, id -> id != null && !id.isBlank());
	}

	public ConfigManager(
			Path configDir,
			Function<String, String> envLookup,
			Predicate<String> soundValidator
	) {
		this.configFile = configDir.resolve("config.json");
		this.envLookup = envLookup != null ? envLookup : System::getenv;
		this.soundValidator = soundValidator != null ? soundValidator : (id -> id != null && !id.isBlank());
	}

	public Path getConfigFile() {
		return this.configFile;
	}

	public ConfigData getConfig() {
		return this.currentConfig;
	}

	public ResolvedCredentials getCredentials() {
		return this.currentCredentials;
	}

	public boolean isSafeMode() {
		return this.safeMode;
	}

	public synchronized LoadResult loadOrCreate() {
		if (!Files.exists(this.configFile)) {
			ConfigData defaults = ConfigData.defaults();
			List<String> warnings = new ArrayList<>();
			normalizeAndClamp(defaults, warnings);
			try {
				AtomicFileWriter.writeStringAtomic(this.configFile, GSON.toJson(defaults) + "\n", true);
			} catch (IOException e) {
				LOGGER.error("Failed to create default config.json at {}: {}", this.configFile, e.getMessage());
				this.currentConfig = ConfigData.disabledSafeFallback();
				this.currentCredentials = ResolvedCredentials.empty();
				this.safeMode = true;
				return LoadResult.failed("Could not write default config.json: " + e.getMessage(), warnings);
			}
			this.currentConfig = defaults;
			this.currentCredentials = ResolvedCredentials.resolve(defaults, this.envLookup);
			this.safeMode = false;
			logPlatformStartupSummary(defaults, this.currentCredentials);
			return LoadResult.ok(false, warnings);
		}

		LoadResult result = readValidateAndMigrate(true);
		if (result.success()) {
			logPlatformStartupSummary(this.currentConfig, this.currentCredentials);
		}
		return result;
	}

	public synchronized LoadResult reload() {
		if (!Files.exists(this.configFile)) {
			return loadOrCreate();
		}
		return readValidateAndMigrate(false);
	}

	private LoadResult readValidateAndMigrate(boolean isStartup) {
		List<String> warnings = new ArrayList<>();
		String raw;
		try {
			raw = Files.readString(this.configFile, StandardCharsets.UTF_8);
		} catch (IOException e) {
			String msg = "Could not read config.json: " + e.getMessage();
			LOGGER.error(msg);
			if (isStartup) {
				this.currentConfig = ConfigData.disabledSafeFallback();
				this.currentCredentials = ResolvedCredentials.empty();
				this.safeMode = true;
			}
			return LoadResult.failed(msg, warnings);
		}

		JsonObject rootObject;
		ConfigData parsed;
		try {
			JsonElement element = JsonParser.parseString(raw);
			if (!element.isJsonObject()) {
				throw new JsonParseException("Root JSON element must be an object");
			}
			rootObject = element.getAsJsonObject();
			parsed = GSON.fromJson(rootObject, ConfigData.class);
			if (parsed == null) {
				throw new JsonParseException("Parsed ConfigData is null");
			}
		} catch (JsonParseException e) {
			String msg = e.getMessage() != null ? e.getMessage() : "Malformed JSON";
			LOGGER.error(
					"CRITICAL: config.json contains invalid JSON ({}). Leaving file untouched on disk.",
					msg
			);
			if (isStartup) {
				this.currentConfig = ConfigData.disabledSafeFallback();
				this.currentCredentials = ResolvedCredentials.empty();
				this.safeMode = true;
			}
			return LoadResult.failed(msg, warnings);
		}

		boolean needsMigration = parsed.configVersion < ConfigData.CURRENT_VERSION
				|| hasMissingKeys(rootObject, GSON.toJsonTree(ConfigData.defaults()).getAsJsonObject());

		boolean legacyScoreboardFalse = rootObject.has("useScoreboardTeam")
				&& rootObject.get("useScoreboardTeam").isJsonPrimitive()
				&& rootObject.get("useScoreboardTeam").getAsJsonPrimitive().isBoolean()
				&& !rootObject.get("useScoreboardTeam").getAsBoolean();
		boolean explicitBadgeEnabled = rootObject.has("liveBadge")
				&& rootObject.get("liveBadge").isJsonObject()
				&& rootObject.getAsJsonObject("liveBadge").has("enabled")
				&& !rootObject.getAsJsonObject("liveBadge").get("enabled").isJsonNull();
		if (parsed.configVersion < 2 && legacyScoreboardFalse && !explicitBadgeEnabled) {
			if (parsed.liveBadge == null) {
				parsed.liveBadge = new ConfigData.LiveBadgeConfig();
			}
			parsed.liveBadge.enabled = false;
		}

		normalizeAndClamp(parsed, warnings);
		for (String warning : warnings) {
			LOGGER.warn("Config validation warning: {}", warning);
		}

		if (needsMigration) {
			parsed.configVersion = ConfigData.CURRENT_VERSION;
			try {
				AtomicFileWriter.writeStringAtomic(this.configFile, GSON.toJson(parsed) + "\n", true);
				LOGGER.info("Migrated config.json to configVersion {} while preserving existing settings.",
						ConfigData.CURRENT_VERSION);
			} catch (IOException e) {
				LOGGER.warn("Could not persist migrated config.json: {}", e.getMessage());
			}
		}

		this.currentConfig = parsed;
		this.currentCredentials = ResolvedCredentials.resolve(parsed, this.envLookup);
		this.safeMode = false;
		return LoadResult.ok(needsMigration, warnings);
	}

	private void normalizeAndClamp(ConfigData cfg, List<String> warnings) {
		if (cfg.language == null || cfg.language.isBlank()) {
			cfg.language = "auto";
		} else {
			cfg.language = cfg.language.trim().toLowerCase(Locale.ROOT).replace('-', '_');
		}
		if (cfg.defaultLanguage == null || cfg.defaultLanguage.isBlank()) {
			cfg.defaultLanguage = "en_us";
		} else {
			cfg.defaultLanguage = cfg.defaultLanguage.trim().toLowerCase(Locale.ROOT).replace('-', '_');
		}

		String idMode = cfg.identityMode == null ? "" : cfg.identityMode.trim().toLowerCase(Locale.ROOT);
		if (!VALID_IDENTITY_MODES.contains(idMode)) {
			warnings.add("Invalid identityMode '" + cfg.identityMode + "', falling back to 'auto'.");
			cfg.identityMode = "auto";
		} else {
			cfg.identityMode = idMode;
		}

		if (cfg.joinCheckDelaySeconds < 0) {
			warnings.add("joinCheckDelaySeconds clamped from " + cfg.joinCheckDelaySeconds + " to 0.");
			cfg.joinCheckDelaySeconds = 0;
		}

		if (cfg.twitch == null) {
			cfg.twitch = new ConfigData.OAuthPlatformConfig();
		}
		cfg.twitch.clientId = safeTrim(cfg.twitch.clientId);
		cfg.twitch.clientSecret = safeTrim(cfg.twitch.clientSecret);

		if (cfg.kick == null) {
			cfg.kick = new ConfigData.OAuthPlatformConfig();
		}
		cfg.kick.clientId = safeTrim(cfg.kick.clientId);
		cfg.kick.clientSecret = safeTrim(cfg.kick.clientSecret);

		if (cfg.youtube == null) {
			cfg.youtube = new ConfigData.YouTubeConfig();
		}
		cfg.youtube.apiKey = safeTrim(cfg.youtube.apiKey);
		String ytMode = cfg.youtube.mode == null ? "" : cfg.youtube.mode.trim().toLowerCase(Locale.ROOT);
		if (!VALID_YOUTUBE_MODES.contains(ytMode)) {
			warnings.add("Invalid youtube.mode '" + cfg.youtube.mode + "', falling back to 'hybrid'.");
			cfg.youtube.mode = "hybrid";
		} else {
			cfg.youtube.mode = ytMode;
		}
		if (cfg.youtube.pollIntervalSeconds < 60) {
			warnings.add("youtube.pollIntervalSeconds clamped from " + cfg.youtube.pollIntervalSeconds + " to 60.");
			cfg.youtube.pollIntervalSeconds = 60;
		}

		if (cfg.pollIntervalSeconds < 15) {
			warnings.add("pollIntervalSeconds clamped from " + cfg.pollIntervalSeconds + " to 15.");
			cfg.pollIntervalSeconds = 15;
		}
		if (cfg.offlineGraceSeconds < 0) {
			warnings.add("offlineGraceSeconds clamped from " + cfg.offlineGraceSeconds + " to 0.");
			cfg.offlineGraceSeconds = 0;
		}
		if (cfg.announceCooldownMinutes < 0) {
			warnings.add("announceCooldownMinutes clamped from " + cfg.announceCooldownMinutes + " to 0.");
			cfg.announceCooldownMinutes = 0;
		}

		if (cfg.allowedGames == null) {
			cfg.allowedGames = new ArrayList<>();
		} else {
			List<String> cleanedGames = new ArrayList<>();
			for (String game : cfg.allowedGames) {
				if (game != null && !game.isBlank()) {
					cleanedGames.add(game.trim());
				}
			}
			cfg.allowedGames = cleanedGames;
		}

		cfg.platformPriority = normalizePlatformPriority(cfg.platformPriority);

		if (cfg.liveBadge == null) {
			cfg.liveBadge = new ConfigData.LiveBadgeConfig();
		}
		String badgePosition = cfg.liveBadge.position == null
				? ""
				: cfg.liveBadge.position.trim().toLowerCase(Locale.ROOT);
		if (!VALID_BADGE_POSITIONS.contains(badgePosition)) {
			warnings.add("Invalid liveBadge.position '" + cfg.liveBadge.position + "', falling back to 'before_prefix'.");
			cfg.liveBadge.position = "before_prefix";
		} else {
			cfg.liveBadge.position = badgePosition;
		}
		String sanitizedBadge = InputSanitizer.sanitizeLiveBadgeText(cfg.liveBadge.text, "[LIVE] ");
		if (!sanitizedBadge.equals(cfg.liveBadge.text)) {
			warnings.add("liveBadge.text sanitized/truncated to '" + sanitizedBadge + "'.");
			cfg.liveBadge.text = sanitizedBadge;
		}
		if (!InputSanitizer.isValidHexColor(cfg.liveBadge.color)) {
			warnings.add("Invalid liveBadge.color '" + cfg.liveBadge.color + "', falling back to '#FF2E2E'.");
			cfg.liveBadge.color = "#FF2E2E";
		} else {
			cfg.liveBadge.color = cfg.liveBadge.color.trim().toUpperCase(Locale.ROOT);
		}

		if (cfg.announceSound == null) {
			cfg.announceSound = new ConfigData.AnnounceSoundConfig();
		}
		cfg.announceSound.sound = safeTrim(cfg.announceSound.sound);
		if (cfg.announceSound.sound.isEmpty()) {
			cfg.announceSound.sound = "minecraft:entity.experience_orb.pickup";
		}
		if (cfg.announceSound.volume < 0.0f || cfg.announceSound.volume > 2.0f || Float.isNaN(cfg.announceSound.volume)) {
			float clamped = Float.isNaN(cfg.announceSound.volume)
					? 0.4f
					: Math.max(0.0f, Math.min(2.0f, cfg.announceSound.volume));
			warnings.add("announceSound.volume clamped to " + clamped + ".");
			cfg.announceSound.volume = clamped;
		}
		if (cfg.announceSound.pitch < 0.5f || cfg.announceSound.pitch > 2.0f || Float.isNaN(cfg.announceSound.pitch)) {
			float clamped = Float.isNaN(cfg.announceSound.pitch)
					? 1.2f
					: Math.max(0.5f, Math.min(2.0f, cfg.announceSound.pitch));
			warnings.add("announceSound.pitch clamped to " + clamped + ".");
			cfg.announceSound.pitch = clamped;
		}
		if (!this.soundValidator.test(cfg.announceSound.sound)) {
			warnings.add("Unknown announceSound.sound '" + cfg.announceSound.sound + "'; disabling sound notifications.");
			cfg.announceSound.enabled = false;
		}
	}

	private static List<String> normalizePlatformPriority(List<String> input) {
		Set<String> seen = new LinkedHashSet<>();
		if (input != null) {
			for (String item : input) {
				Platform.fromId(item).ifPresent(p -> seen.add(p.id()));
			}
		}
		for (String def : Platform.defaultPriorityIds()) {
			seen.add(def);
		}
		return new ArrayList<>(seen);
	}

	private static boolean hasMissingKeys(JsonObject actual, JsonObject expected) {
		for (Map.Entry<String, JsonElement> entry : expected.entrySet()) {
			String key = entry.getKey();
			if (!actual.has(key) || actual.get(key).isJsonNull()) {
				return true;
			}
			if (entry.getValue().isJsonObject()) {
				JsonElement actualChild = actual.get(key);
				if (!actualChild.isJsonObject() || hasMissingKeys(actualChild.getAsJsonObject(), entry.getValue().getAsJsonObject())) {
					return true;
				}
			}
		}
		return false;
	}

	private static String safeTrim(String s) {
		return s == null ? "" : s.trim();
	}

	private static void logPlatformStartupSummary(ConfigData cfg, ResolvedCredentials creds) {
		String twitchState = !cfg.twitch.enabled
				? "disabled"
				: (creds.hasTwitchCredentials() ? "active" : "inactive (missing credentials)");
		String kickState = !cfg.kick.enabled
				? "disabled"
				: (creds.hasKickCredentials() ? "active" : "inactive (missing credentials)");
		String ytState = !cfg.youtube.enabled
				? "disabled"
				: ("mode=" + cfg.youtube.mode + (creds.hasYouTubeApiKey() ? " with API key" : " without API key (scrape-only)"));
		LOGGER.info("Platforms initialized -> Twitch: {}, Kick: {}, YouTube: {}", twitchState, kickState, ytState);
	}

	public record LoadResult(boolean success, boolean migrated, String errorMessage, List<String> warnings) {
		public static LoadResult ok(boolean migrated, List<String> warnings) {
			return new LoadResult(true, migrated, null, List.copyOf(warnings));
		}

		public static LoadResult failed(String errorMessage, List<String> warnings) {
			return new LoadResult(false, false, errorMessage, List.copyOf(warnings));
		}
	}
}
