package com.dazerstudios.streamannouncement.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.dazerstudios.streamannouncement.api.Platform;
import com.dazerstudios.streamannouncement.storage.RuntimeStore;
import com.dazerstudios.streamannouncement.storage.StreamerRecord;
import com.dazerstudios.streamannouncement.storage.StreamerStore;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class ConfigAndStorageTest {
	@Test
	void createsConfigWithPosix600AndMigratesWithoutOverwritingSecretsOrPersistingEnvVars(@TempDir Path tempDir)
			throws Exception {
		Path configFile = tempDir.resolve("config.json");
		// Simulate older configVersion=0 missing newer keys while having existing Twitch secret
		Files.writeString(configFile, """
				{
				  "configVersion": 0,
				  "language": "es_es",
				  "twitch": {
				    "enabled": true,
				    "clientId": "existing-twitch-id",
				    "clientSecret": "existing-twitch-secret"
				  }
				}
				""", StandardCharsets.UTF_8);

		Map<String, String> env = Map.of(
				ResolvedCredentials.ENV_KICK_CLIENT_ID, "env-kick-id",
				ResolvedCredentials.ENV_KICK_CLIENT_SECRET, "env-kick-secret",
				ResolvedCredentials.ENV_TWITCH_CLIENT_ID, "should-not-override-existing"
		);

		ConfigManager manager = new ConfigManager(tempDir, env::get, id -> !"minecraft:invalid".equals(id));
		ConfigManager.LoadResult result = manager.loadOrCreate();

		assertTrue(result.success());
		assertTrue(result.migrated());
		assertFalse(manager.isSafeMode());
		assertEquals(ConfigData.CURRENT_VERSION, manager.getConfig().configVersion);
		assertEquals("es_es", manager.getConfig().language);
		assertEquals("existing-twitch-id", manager.getCredentials().twitchClientId());
		assertEquals("existing-twitch-secret", manager.getCredentials().twitchClientSecret());
		assertEquals("env-kick-id", manager.getCredentials().kickClientId());
		assertEquals("env-kick-secret", manager.getCredentials().kickClientSecret());
		assertFalse(manager.getCredentials().toString().contains("existing-twitch-secret"));
		assertFalse(manager.getCredentials().toString().contains("env-kick-secret"));

		String persisted = Files.readString(configFile, StandardCharsets.UTF_8);
		assertTrue(persisted.contains("existing-twitch-id"));
		assertFalse(persisted.contains("env-kick-id"));
		assertFalse(persisted.contains("env-kick-secret"));

		if (Files.getFileStore(configFile).supportsFileAttributeView("posix")) {
			assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(configFile)));
		}
	}

	@Test
	void clampsOutOfRangeValuesAndProtectsInvalidJsonOnStartupAndReload(@TempDir Path tempDir) throws Exception {
		Path configFile = tempDir.resolve("config.json");
		String brokenJson = "{ \"language\": \"es_es\", ";
		Files.writeString(configFile, brokenJson, StandardCharsets.UTF_8);

		ConfigManager startupManager = new ConfigManager(tempDir, k -> null, id -> true);
		ConfigManager.LoadResult startupResult = startupManager.loadOrCreate();
		assertFalse(startupResult.success());
		assertTrue(startupManager.isSafeMode());
		assertEquals(brokenJson, Files.readString(configFile, StandardCharsets.UTF_8));

		// Write valid config with out-of-range values
		Files.writeString(configFile, """
				{
				  "configVersion": 1,
				  "identityMode": "weird",
				  "pollIntervalSeconds": 2,
				  "offlineGraceSeconds": -5,
				  "announceCooldownMinutes": -1,
				  "platformPriority": ["youtube", "invalid", "youtube"],
				  "youtube": {
				    "enabled": true,
				    "mode": "invalid_mode",
				    "pollIntervalSeconds": 10
				  },
				  "liveBadge": {
				    "text": "§4[LIVE]",
				    "color": "not_hex",
				    "bold": true
				  },
				  "announceSound": {
				    "enabled": true,
				    "sound": "minecraft:invalid_sound",
				    "volume": 5.0,
				    "pitch": 0.1
				  }
				}
				""", StandardCharsets.UTF_8);

		ConfigManager manager = new ConfigManager(tempDir, k -> null, id -> !"minecraft:invalid_sound".equals(id));
		assertTrue(manager.loadOrCreate().success());
		ConfigData cfg = manager.getConfig();
		assertEquals("auto", cfg.identityMode);
		assertEquals(15, cfg.pollIntervalSeconds);
		assertEquals(0, cfg.offlineGraceSeconds);
		assertEquals(0, cfg.announceCooldownMinutes);
		assertEquals(List.of("youtube", "twitch", "kick"), cfg.platformPriority);
		assertEquals("hybrid", cfg.youtube.mode);
		assertEquals(60, cfg.youtube.pollIntervalSeconds);
		assertEquals("[LIVE]", cfg.liveBadge.text);
		assertEquals("#FF2E2E", cfg.liveBadge.color);
		assertEquals(2.0f, cfg.announceSound.volume);
		assertEquals(0.5f, cfg.announceSound.pitch);
		assertFalse(cfg.announceSound.enabled);

		// Reload with invalid JSON must preserve previous valid in-memory config and leave disk file intact
		Files.writeString(configFile, "{ invalid reload", StandardCharsets.UTF_8);
		ConfigManager.LoadResult reloadRes = manager.reload();
		assertFalse(reloadRes.success());
		assertEquals(15, manager.getConfig().pollIntervalSeconds);
		assertEquals("{ invalid reload", Files.readString(configFile, StandardCharsets.UTF_8));
	}

	@Test
	void streamerStoreEnforcesSafeModeOnInvalidJsonAndChannelUniqueness(@TempDir Path tempDir) throws Exception {
		Path streamersFile = tempDir.resolve("streamers.json");
		String invalidJson = "{ \"streamers\": [ ";
		Files.writeString(streamersFile, invalidJson, StandardCharsets.UTF_8);

		StreamerStore brokenStore = new StreamerStore(tempDir);
		assertFalse(brokenStore.load().success());
		assertTrue(brokenStore.isSafeMode());
		assertEquals(invalidJson, Files.readString(streamersFile, StandardCharsets.UTF_8));
		assertEquals(
				StreamerStore.LinkMutationResult.SAFE_MODE_BLOCKED,
				brokenStore.linkChannelAtomically(UUID.randomUUID(), "alice", Platform.TWITCH,
						new StreamerRecord.TwitchAccount("123", "alice_tv"))
		);
		assertTrue(brokenStore.mutate(view -> {
			view.markDirty();
			return true;
		}).safeModeBlocked());
		assertEquals(invalidJson, Files.readString(streamersFile, StandardCharsets.UTF_8));

		// Repair streamers.json and reload
		Files.writeString(streamersFile, "{ \"streamers\": [] }", StandardCharsets.UTF_8);
		assertTrue(brokenStore.reload().success());
		assertFalse(brokenStore.isSafeMode());

		UUID alice = UUID.randomUUID();
		UUID bob = UUID.randomUUID();
		assertEquals(
				StreamerStore.LinkMutationResult.SUCCESS,
				brokenStore.linkChannelAtomically(alice, "Alice", Platform.TWITCH,
						new StreamerRecord.TwitchAccount("999", "alice_live"))
		);
		assertEquals(
				StreamerStore.LinkMutationResult.ALREADY_CLAIMED,
				brokenStore.linkChannelAtomically(bob, "Bob", Platform.TWITCH,
						new StreamerRecord.TwitchAccount("999", "alice_live"))
		);

		StreamerStore reloaded = new StreamerStore(tempDir);
		assertTrue(reloaded.load().success());
		assertTrue(reloaded.findByUuid(alice).isPresent());
		assertEquals("alice", reloaded.findByUuid(alice).get().username);
	}

	@Test
	void runtimeStorePreservesActiveMarathonSessionsDuringTtlPurge(@TempDir Path tempDir) {
		Path runtimeFile = tempDir.resolve("stream_announcement_runtime.json");
		RuntimeStore store = new RuntimeStore(runtimeFile);
		UUID playerId = UUID.randomUUID();

		store.putScoreboardEntry(playerId, "DazerDz", "admins");
		store.markSessionAnnounced("twitch:old_ended", 100L);
		store.markSessionAnnounced("twitch:still_live_marathon", 100L);
		store.markSessionAnnounced("kick:recent", 90_000L);

		int removed = store.purgeExpiredSessions(
				90_500L,
				RuntimeStore.DEFAULT_SESSION_TTL_SECONDS,
				Set.of("twitch:still_live_marathon")
		);
		assertEquals(1, removed);
		assertFalse(store.isSessionAnnounced("twitch:old_ended"));
		assertTrue(store.isSessionAnnounced("twitch:still_live_marathon"));
		assertTrue(store.isSessionAnnounced("kick:recent"));

		RuntimeStore reloaded = new RuntimeStore(runtimeFile);
		reloaded.load();
		assertTrue(reloaded.getScoreboardEntry("DazerDz").isPresent());
		assertEquals("admins", reloaded.getScoreboardEntry("DazerDz").get().previousTeamName());
		assertTrue(reloaded.isSessionAnnounced("twitch:still_live_marathon"));

		assertEquals(1, reloaded.clearScoreboardEntries());
		assertEquals(0, reloaded.clearScoreboardEntries());
		RuntimeStore afterClear = new RuntimeStore(runtimeFile);
		afterClear.load();
		assertTrue(afterClear.getScoreboardEntriesSnapshot().isEmpty());
		assertTrue(afterClear.isSessionAnnounced("twitch:still_live_marathon"));
	}

	@Test
	void migratesV1ToV2PreservingDisabledBadgeBehaviorAndValidatingPosition(@TempDir Path tempDir) throws Exception {
		Path legacyFalseFile = tempDir.resolve("legacy_false").resolve("config.json");
		Files.createDirectories(legacyFalseFile.getParent());
		Files.writeString(legacyFalseFile, """
				{
				  "configVersion": 1,
				  "useScoreboardTeam": false,
				  "preserveExistingTeams": true,
				  "liveBadge": null
				}
				""", StandardCharsets.UTF_8);

		ConfigManager falseManager = new ConfigManager(legacyFalseFile.getParent(), k -> null, id -> true);
		ConfigManager.LoadResult falseRes = falseManager.loadOrCreate();
		assertTrue(falseRes.success());
		assertTrue(falseRes.migrated());
		assertEquals(2, falseManager.getConfig().configVersion);
		assertFalse(falseManager.getConfig().liveBadge.enabled);
		assertEquals("before_prefix", falseManager.getConfig().liveBadge.position);

		String migratedFalseJson = Files.readString(legacyFalseFile, StandardCharsets.UTF_8);
		assertFalse(migratedFalseJson.contains("useScoreboardTeam"));
		assertFalse(migratedFalseJson.contains("preserveExistingTeams"));

		Path legacyDefaultFile = tempDir.resolve("legacy_default").resolve("config.json");
		Files.createDirectories(legacyDefaultFile.getParent());
		Files.writeString(legacyDefaultFile, """
				{
				  "configVersion": 1,
				  "useScoreboardTeam": null,
				  "preserveExistingTeams": true,
				  "liveBadge": {
				    "position": "invalid_pos",
				    "text": "[LIVE] ",
				    "color": "#FF2E2E",
				    "bold": true
				  }
				}
				""", StandardCharsets.UTF_8);

		ConfigManager defaultManager = new ConfigManager(legacyDefaultFile.getParent(), k -> null, id -> true);
		ConfigManager.LoadResult defaultRes = defaultManager.loadOrCreate();
		assertTrue(defaultRes.success());
		assertTrue(defaultRes.migrated());
		assertEquals(2, defaultManager.getConfig().configVersion);
		assertTrue(defaultManager.getConfig().liveBadge.enabled);
		assertTrue(defaultManager.getConfig().liveBadge.showInChat);
		assertTrue(defaultManager.getConfig().liveBadge.showInTabList);
		assertEquals("before_prefix", defaultManager.getConfig().liveBadge.position);
		assertTrue(defaultRes.warnings().stream().anyMatch(w -> w.contains("liveBadge.position")));
	}
}
