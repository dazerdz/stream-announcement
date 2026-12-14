package com.dazerstudios.streamannouncement.lang;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Server-side multi-language catalog supporting bundled translations, custom language files,
 * and partial key overrides with strict precedence.
 */
public final class LangManager {
	private static final Logger LOGGER = LoggerFactory.getLogger("StreamAnnouncement/Lang");

	public static final String DEFAULT_FALLBACK = "en_us";
	public static final List<String> BUNDLED_LANGUAGES = List.of(
			"en_us", "es_es", "pt_br", "fr_fr", "de_de",
			"it_it", "ru_ru", "zh_cn", "ja_jp", "ko_kr"
	);

	private static final Map<String, String> REGIONAL_FALLBACKS = Map.of(
			"en", "en_us",
			"es", "es_es",
			"pt", "pt_br",
			"fr", "fr_fr",
			"de", "de_de",
			"it", "it_it",
			"ru", "ru_ru",
			"zh", "zh_cn",
			"ja", "ja_jp",
			"ko", "ko_kr"
	);

	private final Path configDir;
	private volatile Map<String, Map<String, String>> catalogs = Map.of();

	public LangManager(Path configDir) {
		this.configDir = configDir;
		reload();
	}

	public synchronized void reload() {
		Map<String, Map<String, String>> next = new LinkedHashMap<>();

		Map<String, String> enUs = loadBundledLanguage(DEFAULT_FALLBACK);
		next.put(DEFAULT_FALLBACK, new LinkedHashMap<>(enUs));

		for (String code : BUNDLED_LANGUAGES) {
			if (DEFAULT_FALLBACK.equals(code)) {
				continue;
			}
			Map<String, String> merged = new LinkedHashMap<>(enUs);
			merged.putAll(loadBundledLanguage(code));
			next.put(code, merged);
		}

		Path langOverrideDir = configDir.resolve("lang");
		if (Files.isDirectory(langOverrideDir)) {
			try (Stream<Path> files = Files.list(langOverrideDir)) {
				List<Path> sorted = files
						.filter(Files::isRegularFile)
						.filter(p -> p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".json"))
						.sorted()
						.toList();
				for (Path file : sorted) {
					String rawName = file.getFileName().toString();
					String code = normalizeCode(rawName.substring(0, rawName.length() - 5));
					if (code.isEmpty()) {
						continue;
					}
					Map<String, String> overrideEntries = readJsonStringMap(file);
					if (overrideEntries != null) {
						Map<String, String> target = next.computeIfAbsent(code, k -> new LinkedHashMap<>(enUs));
						target.putAll(overrideEntries);
					}
				}
			} catch (IOException e) {
				LOGGER.warn("Failed to scan language override directory {}: {}", langOverrideDir, e.getMessage());
			}
		}

		Path globalOverride = configDir.resolve("messages_override.json");
		if (Files.isRegularFile(globalOverride)) {
			Map<String, String> globalEntries = readJsonStringMap(globalOverride);
			if (globalEntries != null && !globalEntries.isEmpty()) {
				for (Map<String, String> langMap : next.values()) {
					langMap.putAll(globalEntries);
				}
			}
		}

		Map<String, Map<String, String>> immutable = new ConcurrentHashMap<>();
		for (Map.Entry<String, Map<String, String>> entry : next.entrySet()) {
			immutable.put(entry.getKey(), Collections.unmodifiableMap(new LinkedHashMap<>(entry.getValue())));
		}
		this.catalogs = Collections.unmodifiableMap(immutable);
	}

	public Set<String> getLoadedLanguages() {
		return this.catalogs.keySet();
	}

	public String resolveLanguage(String configuredLang, String defaultLang, String clientLang) {
		Map<String, Map<String, String>> current = this.catalogs;
		String safeDefault = normalizeCode(defaultLang);
		if (!current.containsKey(safeDefault)) {
			safeDefault = DEFAULT_FALLBACK;
		}

		String normConfigured = normalizeCode(configuredLang);
		if (!normConfigured.isEmpty() && !"auto".equals(normConfigured)) {
			return current.containsKey(normConfigured) ? normConfigured : safeDefault;
		}

		String normClient = normalizeCode(clientLang);
		if (normClient.isEmpty()) {
			return safeDefault;
		}
		if (current.containsKey(normClient)) {
			return normClient;
		}

		int sep = normClient.indexOf('_');
		String prefix = sep > 0 ? normClient.substring(0, sep) : normClient;
		String mapped = REGIONAL_FALLBACKS.get(prefix);
		if (mapped != null && current.containsKey(mapped)) {
			return mapped;
		}
		for (String code : current.keySet()) {
			if (code.equals(prefix) || code.startsWith(prefix + "_")) {
				return code;
			}
		}
		return safeDefault;
	}

	public String getRaw(String langCode, String key) {
		Map<String, Map<String, String>> current = this.catalogs;
		String norm = normalizeCode(langCode);
		Map<String, String> langMap = current.getOrDefault(norm, current.getOrDefault(DEFAULT_FALLBACK, Map.of()));
		String value = langMap.get(key);
		if (value != null) {
			return value;
		}
		Map<String, String> fallbackMap = current.getOrDefault(DEFAULT_FALLBACK, Map.of());
		return fallbackMap.getOrDefault(key, key);
	}

	public MutableComponent render(String langCode, String key, Map<String, Component> placeholders) {
		return render(langCode, key, placeholders, Style.EMPTY);
	}

	public MutableComponent render(String langCode, String key, Map<String, Component> placeholders, Style baseStyle) {
		String template = getRaw(langCode, key);
		return ComponentTemplateRenderer.render(template, placeholders, baseStyle);
	}

	public MutableComponent renderText(String langCode, String key, Map<String, String> textPlaceholders) {
		return renderText(langCode, key, textPlaceholders, Style.EMPTY);
	}

	public MutableComponent renderText(
			String langCode,
			String key,
			Map<String, String> textPlaceholders,
			Style baseStyle
	) {
		if (textPlaceholders == null || textPlaceholders.isEmpty()) {
			return render(langCode, key, Map.of(), baseStyle);
		}
		Map<String, Component> converted = new LinkedHashMap<>();
		Style safeBase = baseStyle == null ? Style.EMPTY : baseStyle;
		for (Map.Entry<String, String> entry : textPlaceholders.entrySet()) {
			String val = entry.getValue() == null ? "" : entry.getValue();
			converted.put(entry.getKey(), Component.literal(val).withStyle(safeBase));
		}
		return render(langCode, key, converted, safeBase);
	}

	public static String normalizeCode(String raw) {
		if (raw == null) {
			return "";
		}
		return raw.trim().toLowerCase(Locale.ROOT).replace('-', '_');
	}

	private static Map<String, String> loadBundledLanguage(String code) {
		String resourcePath = "/data/stream-announcement/lang/" + code + ".json";
		try (InputStream stream = LangManager.class.getResourceAsStream(resourcePath)) {
			if (stream == null) {
				LOGGER.error("Missing bundled language file {}", resourcePath);
				return Map.of();
			}
			try (InputStreamReader reader = new InputStreamReader(stream, StandardCharsets.UTF_8)) {
				JsonElement parsed = JsonParser.parseReader(reader);
				if (!parsed.isJsonObject()) {
					LOGGER.error("Bundled language file {} is not a JSON object", resourcePath);
					return Map.of();
				}
				return extractStringEntries(parsed.getAsJsonObject());
			}
		} catch (IOException | JsonParseException e) {
			LOGGER.error("Failed to load bundled language file {}: {}", resourcePath, e.getMessage());
			return Map.of();
		}
	}

	private static Map<String, String> readJsonStringMap(Path path) {
		try {
			String raw = Files.readString(path, StandardCharsets.UTF_8);
			JsonElement parsed = JsonParser.parseString(raw);
			if (!parsed.isJsonObject()) {
				LOGGER.warn("Ignoring language override {}: root element is not a JSON object", path);
				return null;
			}
			return extractStringEntries(parsed.getAsJsonObject());
		} catch (IOException | JsonParseException e) {
			LOGGER.warn("Ignoring invalid language override {}: {}", path, e.getMessage());
			return null;
		}
	}

	private static Map<String, String> extractStringEntries(JsonObject object) {
		Map<String, String> map = new LinkedHashMap<>();
		for (Map.Entry<String, JsonElement> entry : object.entrySet()) {
			JsonElement value = entry.getValue();
			if (value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
				map.put(entry.getKey(), value.getAsString());
			}
		}
		return map;
	}
}
