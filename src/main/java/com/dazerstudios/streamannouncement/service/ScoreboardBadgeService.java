package com.dazerstudios.streamannouncement.service;

import com.dazerstudios.streamannouncement.config.ConfigData;
import com.dazerstudios.streamannouncement.storage.RuntimeStateData;
import com.dazerstudios.streamannouncement.storage.RuntimeStore;
import com.dazerstudios.streamannouncement.util.InputSanitizer;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;
import net.minecraft.world.scores.PlayerTeam;
import net.minecraft.world.scores.Scoreboard;

/**
 * Manages the dedicated {@code sa_live} Scoreboard Team with strict integrity guards
 * and unconditional startup/shutdown orphan recovery.
 */
public final class ScoreboardBadgeService {
	public static final String LIVE_TEAM_NAME = "sa_live";

	private final ScoreboardOps scoreboardOps;
	private final RuntimeStore runtimeStore;

	public ScoreboardBadgeService(Scoreboard scoreboard, RuntimeStore runtimeStore) {
		this(new MinecraftScoreboardOps(scoreboard), runtimeStore);
	}

	public ScoreboardBadgeService(ScoreboardOps scoreboardOps, RuntimeStore runtimeStore) {
		this.scoreboardOps = Objects.requireNonNull(scoreboardOps, "scoreboardOps");
		this.runtimeStore = Objects.requireNonNull(runtimeStore, "runtimeStore");
	}

	public static Component buildBadgeComponent(ConfigData config) {
		String text = config != null && config.liveBadge != null
				? InputSanitizer.sanitizeLiveBadgeText(config.liveBadge.text, "[LIVE] ")
				: "[LIVE] ";
		int rgb = config != null && config.liveBadge != null
				? InputSanitizer.parseHexColor(config.liveBadge.color, 0xFF2E2E)
				: 0xFF2E2E;
		boolean bold = config == null || config.liveBadge == null || config.liveBadge.bold;

		return Component.literal(text).withStyle(
				Style.EMPTY.withColor(TextColor.fromRgb(rgb)).withBold(bold)
		);
	}

	public void applyLiveBadge(UUID playerUuid, String scoreboardName, ConfigData config) {
		if (scoreboardName == null || scoreboardName.isBlank() || config == null) {
			return;
		}
		if (!config.useScoreboardTeam) {
			removeLiveBadge(scoreboardName);
			return;
		}

		Component prefix = buildBadgeComponent(config);
		this.scoreboardOps.ensureLiveTeam(LIVE_TEAM_NAME, prefix);

		String currentTeam = this.scoreboardOps.getPlayersTeamName(scoreboardName);
		if (LIVE_TEAM_NAME.equals(currentTeam)) {
			return;
		}
		if (currentTeam != null && config.preserveExistingTeams) {
			return;
		}

		this.runtimeStore.putScoreboardEntry(playerUuid, scoreboardName, currentTeam);
		this.scoreboardOps.addPlayerToTeam(scoreboardName, LIVE_TEAM_NAME);
	}

	public void removeLiveBadge(String scoreboardName) {
		if (scoreboardName == null || scoreboardName.isBlank()) {
			return;
		}
		String currentTeam = this.scoreboardOps.getPlayersTeamName(scoreboardName);
		Optional<RuntimeStateData.ScoreboardEntry> savedEntry = this.runtimeStore.removeScoreboardEntry(scoreboardName);

		// Integrity guard: never overwrite if an admin or datapack moved the player out of sa_live
		if (!LIVE_TEAM_NAME.equals(currentTeam)) {
			return;
		}

		this.scoreboardOps.removePlayerFromTeam(scoreboardName, LIVE_TEAM_NAME);
		if (savedEntry.isPresent()) {
			String prevTeam = savedEntry.get().previousTeamName();
			if (prevTeam != null && !prevTeam.isBlank() && !LIVE_TEAM_NAME.equals(prevTeam)
					&& this.scoreboardOps.teamExists(prevTeam)) {
				this.scoreboardOps.addPlayerToTeam(scoreboardName, prevTeam);
			}
		}
	}

	/**
	 * Unconditionally clears all members from {@code sa_live} on startup (even if {@code useScoreboardTeam}
	 * is false or {@code stream_announcement_runtime.json} is missing) and restores saved previous teams.
	 */
	public void recoverAllOrphansOnStartup() {
		clearAllLiveTeamMembers();
	}

	public void clearAllLiveBadgesOnShutdown() {
		clearAllLiveTeamMembers();
	}

	public void recoverPlayerOnAuth(String scoreboardName, boolean isCurrentlyLiveInMemory) {
		if (!isCurrentlyLiveInMemory) {
			removeLiveBadge(scoreboardName);
		}
	}

	public void updateBadgeStyle(ConfigData config) {
		if (config == null) {
			return;
		}
		if (!config.useScoreboardTeam) {
			clearAllLiveTeamMembers();
			return;
		}
		if (this.scoreboardOps.teamExists(LIVE_TEAM_NAME)) {
			this.scoreboardOps.ensureLiveTeam(LIVE_TEAM_NAME, buildBadgeComponent(config));
		}
	}

	private void clearAllLiveTeamMembers() {
		if (!this.scoreboardOps.teamExists(LIVE_TEAM_NAME)) {
			return;
		}
		List<String> members = List.copyOf(this.scoreboardOps.getTeamMembers(LIVE_TEAM_NAME));
		for (String scoreboardName : members) {
			removeLiveBadge(scoreboardName);
		}
	}

	public interface ScoreboardOps {
		void ensureLiveTeam(String teamName, Component prefix);

		boolean teamExists(String teamName);

		Collection<String> getTeamMembers(String teamName);

		String getPlayersTeamName(String scoreboardName);

		void addPlayerToTeam(String scoreboardName, String teamName);

		void removePlayerFromTeam(String scoreboardName, String teamName);
	}

	public static final class MinecraftScoreboardOps implements ScoreboardOps {
		private final Scoreboard scoreboard;

		public MinecraftScoreboardOps(Scoreboard scoreboard) {
			this.scoreboard = Objects.requireNonNull(scoreboard, "scoreboard");
		}

		@Override
		public void ensureLiveTeam(String teamName, Component prefix) {
			PlayerTeam team = this.scoreboard.getPlayerTeam(teamName);
			if (team == null) {
				team = this.scoreboard.addPlayerTeam(teamName);
			}
			team.setPlayerPrefix(prefix);
			team.setColor(Optional.empty());
		}

		@Override
		public boolean teamExists(String teamName) {
			return this.scoreboard.getPlayerTeam(teamName) != null;
		}

		@Override
		public Collection<String> getTeamMembers(String teamName) {
			PlayerTeam team = this.scoreboard.getPlayerTeam(teamName);
			return team != null ? team.getPlayers() : List.of();
		}

		@Override
		public String getPlayersTeamName(String scoreboardName) {
			PlayerTeam team = this.scoreboard.getPlayersTeam(scoreboardName);
			return team != null ? team.getName() : null;
		}

		@Override
		public void addPlayerToTeam(String scoreboardName, String teamName) {
			PlayerTeam team = this.scoreboard.getPlayerTeam(teamName);
			if (team != null) {
				this.scoreboard.addPlayerToTeam(scoreboardName, team);
			}
		}

		@Override
		public void removePlayerFromTeam(String scoreboardName, String teamName) {
			PlayerTeam team = this.scoreboard.getPlayerTeam(teamName);
			if (team != null) {
				this.scoreboard.removePlayerFromTeam(scoreboardName, team);
			}
		}
	}
}
