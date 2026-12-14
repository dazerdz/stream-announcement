package com.dazerstudios.streamannouncement.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

final class InputSanitizerTest {
	@Test
	void validatesAndNormalizesTwitchLogins() {
		assertEquals(Optional.of("dazer_dz"), InputSanitizer.normalizeTwitchLogin("  Dazer_Dz "));
		assertFalse(InputSanitizer.isValidTwitchLogin("ab"));
		assertFalse(InputSanitizer.isValidTwitchLogin("bad login"));
		assertFalse(InputSanitizer.isValidTwitchLogin("evil?user_id=1"));
		assertFalse(InputSanitizer.isValidTwitchLogin("evil/path"));
	}

	@Test
	void validatesAndNormalizesKickSlugs() {
		assertEquals(Optional.of("dazer-dz_1"), InputSanitizer.normalizeKickSlug(" Dazer-Dz_1 "));
		assertFalse(InputSanitizer.isValidKickSlug("a"));
		assertFalse(InputSanitizer.isValidKickSlug("bad slug"));
		assertFalse(InputSanitizer.isValidKickSlug("slug&x=1"));
	}

	@Test
	void validatesYouTubeIdsHandlesAndVideoIds() {
		String validChannelId = "UC_x5XG1OV2P6uZZ5FSM9Ttw";
		assertTrue(InputSanitizer.isValidYouTubeChannelId(validChannelId));
		assertFalse(InputSanitizer.isValidYouTubeChannelId("UCshort"));
		assertFalse(InputSanitizer.isValidYouTubeChannelId("AB_x5XG1OV2P6uZZ5FSM9Ttw"));

		assertEquals(Optional.of("@DazerDz"), InputSanitizer.normalizeYouTubeHandle("@DazerDz"));
		assertEquals(Optional.of("@DazerDz"), InputSanitizer.normalizeYouTubeHandle("DazerDz"));
		assertEquals(Optional.empty(), InputSanitizer.normalizeYouTubeHandle(validChannelId));
		assertEquals(Optional.empty(), InputSanitizer.normalizeYouTubeHandle("@bad handle"));
		assertEquals(Optional.empty(), InputSanitizer.normalizeYouTubeHandle("@bad?x=1"));

		assertTrue(InputSanitizer.isValidYouTubeVideoId("dQw4w9WgXcQ"));
		assertFalse(InputSanitizer.isValidYouTubeVideoId("short"));
		assertFalse(InputSanitizer.isValidYouTubeVideoId("dQw4w9WgXcQ&t=1"));
	}

	@Test
	void buildsTrustedUrlsOnlyForValidIdentifiers() {
		assertEquals(Optional.of(URI.create("https://twitch.tv/dazerdz")), InputSanitizer.buildTwitchUrl("DazerDz"));
		assertEquals(Optional.empty(), InputSanitizer.buildTwitchUrl("dazer?a=b"));

		assertEquals(Optional.of(URI.create("https://kick.com/dazer-dz")), InputSanitizer.buildKickUrl("Dazer-Dz"));
		assertEquals(Optional.empty(), InputSanitizer.buildKickUrl("bad/slug"));

		assertEquals(
				Optional.of(URI.create("https://www.youtube.com/watch?v=dQw4w9WgXcQ")),
				InputSanitizer.buildYouTubeWatchUrl("dQw4w9WgXcQ")
		);
		assertEquals(Optional.empty(), InputSanitizer.buildYouTubeWatchUrl("invalid!"));
	}

	@Test
	void sanitizesTitlesAgainstControlCharsBidiAndLegacyFormatting() {
		String dirty = "§c§lHello\r\n\t\u202EWorld   from   MC§r!";
		assertEquals("Hello World from MC!", InputSanitizer.sanitizeTitle(dirty));

		String longTitle = "A".repeat(120);
		String truncated = InputSanitizer.sanitizeTitle(longTitle);
		assertEquals(90, truncated.length());
		assertTrue(truncated.endsWith("…"));
	}

	@Test
	void validatesHexColorsBadgesAndUuids() {
		assertTrue(InputSanitizer.isValidHexColor("#FF2E2E"));
		assertFalse(InputSanitizer.isValidHexColor("FF2E2E"));
		assertFalse(InputSanitizer.isValidHexColor("#12345"));
		assertEquals(0x9146FF, InputSanitizer.parseHexColor("#9146FF", 0xFF2E2E));
		assertEquals(0xFF2E2E, InputSanitizer.parseHexColor("bad", 0xFF2E2E));

		String longBadge = "§a" + "X".repeat(40);
		String cleanedBadge = InputSanitizer.sanitizeLiveBadgeText(longBadge, "[LIVE] ");
		assertEquals(32, cleanedBadge.length());
		assertFalse(cleanedBadge.contains("§"));

		UUID id = UUID.randomUUID();
		assertEquals(Optional.of(id), InputSanitizer.tryParseUuid(id.toString().toUpperCase()));
		assertEquals(Optional.empty(), InputSanitizer.tryParseUuid("not-a-uuid"));
	}
}
