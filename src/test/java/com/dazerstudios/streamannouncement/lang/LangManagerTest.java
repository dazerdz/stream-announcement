package com.dazerstudios.streamannouncement.lang;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class LangManagerTest {
	@Test
	void allTenBundledLanguagesHaveExactKeyAndPlaceholderParity(@TempDir Path tempDir) throws Exception {
		Map<String, Map<String, String>> rawMaps = new LinkedHashMap<>();
		for (String code : LangManager.BUNDLED_LANGUAGES) {
			String resource = "/data/stream-announcement/lang/" + code + ".json";
			try (InputStream is = LangManagerTest.class.getResourceAsStream(resource)) {
				assertNotNull(is, "Missing bundled resource: " + resource);
				JsonObject obj = JsonParser.parseReader(new InputStreamReader(is, StandardCharsets.UTF_8))
						.getAsJsonObject();
				Map<String, String> entries = new LinkedHashMap<>();
				for (Map.Entry<String, JsonElement> e : obj.entrySet()) {
					entries.put(e.getKey(), e.getValue().getAsString());
				}
				rawMaps.put(code, entries);
			}
		}

		Map<String, String> baseline = rawMaps.get("en_us");
		assertNotNull(baseline);
		assertFalse(baseline.isEmpty());

		for (String code : LangManager.BUNDLED_LANGUAGES) {
			Map<String, String> current = rawMaps.get(code);
			assertEquals(baseline.keySet(), current.keySet(), "Key mismatch in " + code);
			for (String key : baseline.keySet()) {
				String val = current.get(key);
				assertNotNull(val);
				assertFalse(val.isBlank(), "Blank value for key '" + key + "' in " + code);
				Set<String> expectedTokens = ComponentTemplateRenderer.extractPlaceholders(baseline.get(key));
				Set<String> actualTokens = ComponentTemplateRenderer.extractPlaceholders(val);
				assertEquals(expectedTokens, actualTokens,
						"Placeholder mismatch in " + code + " for key '" + key + "'");
			}
		}

		LangManager manager = new LangManager(tempDir);
		assertTrue(manager.getLoadedLanguages().containsAll(LangManager.BUNDLED_LANGUAGES));
	}

	@Test
	void componentTemplateRendererIsolatesPlaceholderStyles() {
		Component badge = Component.literal("[LIVE] ")
				.withStyle(Style.EMPTY.withColor(TextColor.fromRgb(0xFF2E2E)).withBold(true));
		Component player = Component.literal("DazerDz");
		Component platform = Component.literal("Twitch")
				.withStyle(Style.EMPTY.withColor(TextColor.fromRgb(0x9146FF)));
		Component link = Component.literal("[Watch stream ↗]")
				.withStyle(Style.EMPTY.withClickEvent(
						new ClickEvent.OpenUrl(java.net.URI.create("https://twitch.tv/dazerdz"))));

		MutableComponent rendered = ComponentTemplateRenderer.render(
				"{badge}{player} is now live on {platform} — {link}",
				Map.of(
						"badge", badge,
						"player", player,
						"platform", platform,
						"link", link
				),
				Style.EMPTY.withColor(TextColor.fromRgb(0xFFFFFF))
		);

		assertEquals("[LIVE] DazerDz is now live on Twitch — [Watch stream ↗]", rendered.getString());
		List<Component> siblings = rendered.getSiblings();
		assertEquals(6, siblings.size());
		assertTrue(siblings.get(0).getStyle().isBold());
		assertEquals(0xFF2E2E, siblings.get(0).getStyle().getColor().getValue());
		// Literal surrounding text must keep base style, not bold/red from {badge}
		assertFalse(siblings.get(2).getStyle().isBold());
		assertEquals(0xFFFFFF, siblings.get(2).getStyle().getColor().getValue());
	}

	@Test
	void resolvesLanguagesAndRespectsOverridePrecedenceAndBadJsonTolerance(@TempDir Path tempDir) throws Exception {
		Path langDir = tempDir.resolve("lang");
		Files.createDirectories(langDir);
		Files.writeString(langDir.resolve("es_es.json"), """
				{
				  "command.quiet.enabled": "Silencio personalizado ES"
				}
				""", StandardCharsets.UTF_8);
		Files.writeString(langDir.resolve("es_sv.json"), """
				{
				  "command.quiet.enabled": "Silencio SV"
				}
				""", StandardCharsets.UTF_8);
		Files.writeString(langDir.resolve("broken.json"), "{ not valid json", StandardCharsets.UTF_8);
		Files.writeString(tempDir.resolve("messages_override.json"), """
				{
				  "command.quiet.disabled": "Override global"
				}
				""", StandardCharsets.UTF_8);

		LangManager manager = new LangManager(tempDir);

		assertEquals("es_es", manager.resolveLanguage("auto", "en_us", "es_MX"));
		assertEquals("es_sv", manager.resolveLanguage("auto", "en_us", "es-SV"));
		assertEquals("pt_br", manager.resolveLanguage("auto", "en_us", "pt_PT"));
		assertEquals("zh_cn", manager.resolveLanguage("auto", "en_us", "zh_TW"));
		assertEquals("en_us", manager.resolveLanguage("auto", "en_us", null));
		assertEquals("es_es", manager.resolveLanguage("es_es", "en_us", "en_us"));

		assertEquals("Silencio personalizado ES", manager.getRaw("es_es", "command.quiet.enabled"));
		assertEquals("Override global", manager.getRaw("es_es", "command.quiet.disabled"));
		assertEquals("Override global", manager.getRaw("en_us", "command.quiet.disabled"));
		// Unoverridden keys still come from bundled translation
		assertFalse(manager.getRaw("es_sv", "common.no_permission").isBlank());

		// Broken messages_override.json during reload must not throw or erase valid entries
		Files.writeString(tempDir.resolve("messages_override.json"), "{ invalid", StandardCharsets.UTF_8);
		manager.reload();
		assertEquals("Silencio personalizado ES", manager.getRaw("es_es", "command.quiet.enabled"));
	}
}
