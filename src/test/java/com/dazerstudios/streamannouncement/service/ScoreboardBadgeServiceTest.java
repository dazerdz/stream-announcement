package com.dazerstudios.streamannouncement.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.dazerstudios.streamannouncement.config.ConfigData;
import com.dazerstudios.streamannouncement.storage.RuntimeStore;
import java.nio.file.Path;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.network.chat.Component;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class ScoreboardBadgeServiceTest {
	@Test
	void sweepsOrphansUnconditionallyOnStartupEvenWhenTeamDisabledOrRuntimeFileMissing(@TempDir Path tempDir) {
		FakeScoreboardOps ops = new FakeScoreboardOps();
		ops.createTeam(ScoreboardBadgeService.LIVE_TEAM_NAME);
		ops.createTeam("vip");
		ops.addPlayerToTeam("OrphanA", ScoreboardBadgeService.LIVE_TEAM_NAME);
		ops.addPlayerToTeam("OrphanB", ScoreboardBadgeService.LIVE_TEAM_NAME);

		// Missing stream_announcement_runtime.json -> still sweeps all sa_live members unconditionally
		RuntimeStore runtimeStore = new RuntimeStore(tempDir.resolve("missing_runtime.json"));
		runtimeStore.load();
		ScoreboardBadgeService service = new ScoreboardBadgeService(ops, runtimeStore);

		ConfigData cfg = ConfigData.defaults();
		cfg.useScoreboardTeam = false;
		service.recoverAllOrphansOnStartup();

		assertTrue(ops.getTeamMembers(ScoreboardBadgeService.LIVE_TEAM_NAME).isEmpty());
		assertNull(ops.getPlayersTeamName("OrphanA"));
		assertNull(ops.getPlayersTeamName("OrphanB"));
	}

	@Test
	void restoresPreviousTeamHandlesDeletedPreviousTeamAndGuardsExternalTeamMove(@TempDir Path tempDir) {
		FakeScoreboardOps ops = new FakeScoreboardOps();
		ops.createTeam("builders");
		ops.createTeam("temp_deleted");
		ops.createTeam("datapack_override");
		ops.addPlayerToTeam("Alice", "builders");
		ops.addPlayerToTeam("Bob", "temp_deleted");
		ops.addPlayerToTeam("Charlie", "builders");

		RuntimeStore runtimeStore = new RuntimeStore(tempDir.resolve("runtime.json"));
		ScoreboardBadgeService service = new ScoreboardBadgeService(ops, runtimeStore);

		ConfigData cfg = ConfigData.defaults();
		cfg.useScoreboardTeam = true;
		cfg.preserveExistingTeams = false;

		service.applyLiveBadge(UUID.randomUUID(), "Alice", cfg);
		service.applyLiveBadge(UUID.randomUUID(), "Bob", cfg);
		service.applyLiveBadge(UUID.randomUUID(), "Charlie", cfg);

		assertEquals(ScoreboardBadgeService.LIVE_TEAM_NAME, ops.getPlayersTeamName("Alice"));
		assertEquals(ScoreboardBadgeService.LIVE_TEAM_NAME, ops.getPlayersTeamName("Bob"));

		// Delete Bob's previous team before recovery
		ops.deleteTeam("temp_deleted");
		// Admin/datapack moves Charlie to another team while Charlie is live
		ops.addPlayerToTeam("Charlie", "datapack_override");

		service.removeLiveBadge("Alice");
		service.removeLiveBadge("Bob");
		service.removeLiveBadge("Charlie");

		// Alice restored to builders; Bob removed cleanly without failing; Charlie untouched on datapack_override
		assertEquals("builders", ops.getPlayersTeamName("Alice"));
		assertNull(ops.getPlayersTeamName("Bob"));
		assertEquals("datapack_override", ops.getPlayersTeamName("Charlie"));
		assertFalse(runtimeStore.getScoreboardEntry("Charlie").isPresent());
	}

	private static final class FakeScoreboardOps implements ScoreboardBadgeService.ScoreboardOps {
		private final Map<String, Set<String>> teams = new HashMap<>();
		private final Map<String, String> playerToTeam = new HashMap<>();

		void createTeam(String name) {
			this.teams.computeIfAbsent(name, ignored -> new LinkedHashSet<>());
		}

		void deleteTeam(String name) {
			Set<String> members = this.teams.remove(name);
			if (members != null) {
				for (String member : members) {
					this.playerToTeam.remove(member, name);
				}
			}
		}

		@Override
		public void ensureLiveTeam(String teamName, Component prefix) {
			createTeam(teamName);
		}

		@Override
		public boolean teamExists(String teamName) {
			return this.teams.containsKey(teamName);
		}

		@Override
		public Collection<String> getTeamMembers(String teamName) {
			return this.teams.getOrDefault(teamName, Set.of());
		}

		@Override
		public String getPlayersTeamName(String scoreboardName) {
			return this.playerToTeam.get(scoreboardName);
		}

		@Override
		public void addPlayerToTeam(String scoreboardName, String teamName) {
			createTeam(teamName);
			String prev = this.playerToTeam.put(scoreboardName, teamName);
			if (prev != null && !prev.equals(teamName)) {
				Set<String> prevMembers = this.teams.get(prev);
				if (prevMembers != null) {
					prevMembers.remove(scoreboardName);
				}
			}
			this.teams.get(teamName).add(scoreboardName);
		}

		@Override
		public void removePlayerFromTeam(String scoreboardName, String teamName) {
			Set<String> members = this.teams.get(teamName);
			if (members != null) {
				members.remove(scoreboardName);
			}
			this.playerToTeam.remove(scoreboardName, teamName);
		}
	}
}
