package com.dazerstudios.streamannouncement.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.dazerstudios.streamannouncement.config.ConfigData;
import com.dazerstudios.streamannouncement.storage.RuntimeStore;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;
import net.minecraft.world.scores.PlayerTeam;
import net.minecraft.world.scores.Scoreboard;
import net.minecraft.world.scores.TeamColor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class LiveBadgeServiceTest {
	@Test
	void formatsAllPositionsWithoutTeamWithFullTeamAndWithColorOnlyTeam() {
		Scoreboard scoreboard = new Scoreboard();
		PlayerTeam vipTeam = scoreboard.addPlayerTeam("vip");
		vipTeam.setPlayerPrefix(Component.literal("[VIP] ").withStyle(ChatFormatting.GOLD));
		vipTeam.setPlayerSuffix(Component.literal(" ★").withStyle(ChatFormatting.YELLOW));
		vipTeam.setColor(Optional.of(TeamColor.AQUA));

		PlayerTeam colorOnlyTeam = scoreboard.addPlayerTeam("aqua_only");
		colorOnlyTeam.setColor(Optional.of(TeamColor.AQUA));

		Component rawName = Component.literal("DazerDz");
		Component interactiveNoTeam = rawName.copy().withStyle(style -> style
				.withClickEvent(new ClickEvent.SuggestCommand("/tell DazerDz "))
				.withHoverEvent(new HoverEvent.ShowText(Component.literal("Player")))
				.withInsertion("DazerDz"));
		Component interactiveVip = vipTeam.getFormattedName(rawName).withStyle(style -> style
				.withClickEvent(new ClickEvent.SuggestCommand("/tell DazerDz "))
				.withHoverEvent(new HoverEvent.ShowText(Component.literal("VIP")))
				.withInsertion("DazerDz"));
		Component interactiveColorOnly = colorOnlyTeam.getFormattedName(rawName);

		// before_prefix
		LiveBadgeService.BadgeSettings beforeSettings = settings("before_prefix", "[LIVE] ", "#FF2E2E", true);
		Component beforeNoTeam = LiveBadgeService.formatDisplayName(interactiveNoTeam, null, beforeSettings);
		Component beforeVip = LiveBadgeService.formatDisplayName(interactiveVip, vipTeam, beforeSettings);
		Component beforeColorOnly = LiveBadgeService.formatDisplayName(interactiveColorOnly, colorOnlyTeam, beforeSettings);

		assertEquals("[LIVE] DazerDz", beforeNoTeam.getString());
		assertEquals("[LIVE] [VIP] DazerDz ★", beforeVip.getString());
		assertEquals("[LIVE] DazerDz", beforeColorOnly.getString());
		assertBadgeIsolated(beforeVip.getSiblings().get(0));
		assertEquals(TeamColor.AQUA.textColor(), beforeVip.getSiblings().get(1).getStyle().getColor());
		assertNotNull(beforeVip.getStyle().getClickEvent());
		assertNotNull(beforeVip.getStyle().getHoverEvent());
		assertEquals("DazerDz", beforeVip.getStyle().getInsertion());

		// after_prefix
		LiveBadgeService.BadgeSettings afterSettings = settings("after_prefix", "[LIVE] ", "#FF2E2E", true);
		Component afterNoTeam = LiveBadgeService.formatDisplayName(interactiveNoTeam, null, afterSettings);
		Component afterVip = LiveBadgeService.formatDisplayName(interactiveVip, vipTeam, afterSettings);
		Component afterColorOnly = LiveBadgeService.formatDisplayName(interactiveColorOnly, colorOnlyTeam, afterSettings);

		assertEquals("[LIVE] DazerDz", afterNoTeam.getString());
		assertEquals("[VIP] [LIVE] DazerDz ★", afterVip.getString());
		assertEquals("[LIVE] DazerDz", afterColorOnly.getString());
		assertEquals(4, afterVip.getSiblings().size());
		assertEquals(TextColor.fromLegacyFormat(ChatFormatting.GOLD), afterVip.getSiblings().get(0).getStyle().getColor());
		assertBadgeIsolated(afterVip.getSiblings().get(1));
		assertEquals(TeamColor.AQUA.textColor(), afterVip.getStyle().getColor());
		assertNotNull(afterVip.getStyle().getClickEvent());
		assertNotNull(afterVip.getStyle().getHoverEvent());
		assertEquals("DazerDz", afterVip.getStyle().getInsertion());
		assertEquals(TeamColor.AQUA.textColor(), afterColorOnly.getStyle().getColor());
		assertBadgeIsolated(afterColorOnly.getSiblings().get(1));

		// suffix
		LiveBadgeService.BadgeSettings suffixSettings = settings("suffix", "[LIVE] ", "#FF2E2E", true);
		Component suffixNoTeam = LiveBadgeService.formatDisplayName(interactiveNoTeam, null, suffixSettings);
		Component suffixVip = LiveBadgeService.formatDisplayName(interactiveVip, vipTeam, suffixSettings);
		Component suffixColorOnly = LiveBadgeService.formatDisplayName(interactiveColorOnly, colorOnlyTeam, suffixSettings);

		assertEquals("DazerDz [LIVE]", suffixNoTeam.getString());
		assertEquals("[VIP] DazerDz ★ [LIVE]", suffixVip.getString());
		assertEquals("DazerDz [LIVE]", suffixColorOnly.getString());
		assertNotNull(suffixVip.getStyle().getClickEvent());
		assertNotNull(suffixVip.getStyle().getHoverEvent());
		assertEquals("DazerDz", suffixVip.getStyle().getInsertion());
	}

	@Test
	void normalizesSuffixBadgeSpacingAndAvoidsBoldSpace() {
		Component defaultSuffix = LiveBadgeService.buildSuffixBadgeComponent(
				settings("suffix", "[LIVE] ", "#FF2E2E", true)).orElseThrow();
		assertEquals(" [LIVE]", defaultSuffix.getString());
		assertEquals(2, defaultSuffix.getSiblings().size());
		assertEquals(" ", defaultSuffix.getSiblings().get(0).getString());
		assertFalse(defaultSuffix.getSiblings().get(0).getStyle().isBold());
		assertBadgeIsolated(defaultSuffix.getSiblings().get(1));

		Component starSuffix = LiveBadgeService.buildSuffixBadgeComponent(
				settings("suffix", "*", "#FF2E2E", true)).orElseThrow();
		assertEquals(" *", starSuffix.getString());
		assertEquals(2, starSuffix.getSiblings().size());
		assertFalse(starSuffix.getSiblings().get(0).getStyle().isBold());
		assertEquals("*", starSuffix.getSiblings().get(1).getString());

		Component leadingSpaceSuffix = LiveBadgeService.buildSuffixBadgeComponent(
				settings("suffix", " [LIVE]", "#FF2E2E", true)).orElseThrow();
		assertEquals(" [LIVE]", leadingSpaceSuffix.getString());
		assertTrue(leadingSpaceSuffix.getSiblings().isEmpty());
		assertBadgeIsolated(leadingSpaceSuffix);
	}

	@Test
	void formatsExistingExternalTabNamesPreventsDuplicatesAndFallsBackPredictably() {
		Scoreboard scoreboard = new Scoreboard();
		PlayerTeam team = scoreboard.addPlayerTeam("mods");
		team.setPlayerPrefix(Component.literal("[Mod] ").withStyle(ChatFormatting.GREEN));
		team.setPlayerSuffix(Component.literal(" +").withStyle(ChatFormatting.GRAY));
		team.setColor(Optional.of(TeamColor.WHITE));

		Component rawName = Component.literal("Alex");
		Component customModTab = Component.literal("★ Alex [Custom]");
		Component alreadyHasBadge = Component.literal("[LIVE] Alex");
		Component threeSiblingTab = team.getFormattedName(rawName);

		// Anti-duplication when external tab name already includes badge text
		assertTrue(LiveBadgeService.formatTabListName(
				rawName, team, alreadyHasBadge, settings("before_prefix", "[LIVE] ", "#FF2E2E", true)).isEmpty());

		// External non-3-sibling component in after_prefix falls back cleanly to before_prefix
		Component fallbackResult = LiveBadgeService.formatTabListName(
				rawName, team, customModTab, settings("after_prefix", "[LIVE] ", "#FF2E2E", true)).orElseThrow();
		assertEquals("[LIVE] ★ Alex [Custom]", fallbackResult.getString());

		// External component in suffix
		Component suffixResult = LiveBadgeService.formatTabListName(
				rawName, team, customModTab, settings("suffix", "[LIVE] ", "#FF2E2E", true)).orElseThrow();
		assertEquals("★ Alex [Custom] [LIVE]", suffixResult.getString());

		// 3-sibling vanilla team component in after_prefix puts badge after prefix
		Component teamAfterPrefix = LiveBadgeService.formatTabListName(
				rawName, team, threeSiblingTab, settings("after_prefix", "[LIVE] ", "#FF2E2E", true)).orElseThrow();
		assertEquals("[Mod] [LIVE] Alex +", teamAfterPrefix.getString());
	}

	@Test
	void respectsFlagsAvoidsPacketsWhenTabDisabledAndBroadcastsOnlyOnChange() {
		FakeTabSyncOps ops = new FakeTabSyncOps();
		LiveBadgeService service = new LiveBadgeService(ops);
		UUID playerId = UUID.randomUUID();
		ops.putReadyPlayer(playerId, Component.literal("Steve"));

		// showInChat=true, showInTabList=false -> zero packets and zero computeCurrentTabName calls
		ConfigData chatOnlyCfg = ConfigData.defaults();
		chatOnlyCfg.liveBadge.enabled = true;
		chatOnlyCfg.liveBadge.showInChat = true;
		chatOnlyCfg.liveBadge.showInTabList = false;

		service.updateSettings(chatOnlyCfg);
		service.applyLiveBadge(playerId);
		service.refreshChangedTabNames();
		assertTrue(service.isPlayerLive(playerId));
		assertEquals(0, ops.computeCalls);
		assertEquals(0, ops.broadcastedPlayers.size());

		// Enable tab list -> computes and sends 1 packet; second refresh with same name sends 0
		ConfigData bothCfg = ConfigData.defaults();
		bothCfg.liveBadge.enabled = true;
		bothCfg.liveBadge.showInChat = true;
		bothCfg.liveBadge.showInTabList = true;
		service.onConfigReloaded(bothCfg);
		assertEquals(1, ops.computeCalls);
		assertEquals(List.of(playerId), ops.broadcastedPlayers);

		service.refreshChangedTabNames();
		assertEquals(2, ops.computeCalls);
		assertEquals(1, ops.broadcastedPlayers.size());

		// External /team change alters tab display name -> triggers 1 update
		ops.tabNames.put(playerId, Component.literal("[Admin] Steve"));
		service.refreshChangedTabNames();
		assertEquals(2, ops.broadcastedPlayers.size());

		// Reload with showInTabList=false -> sends 1 cleanup packet, then 0 on subsequent ticks
		service.onConfigReloaded(chatOnlyCfg);
		assertEquals(3, ops.broadcastedPlayers.size());
		service.refreshChangedTabNames();
		assertEquals(3, ops.broadcastedPlayers.size());
		assertEquals(3, ops.computeCalls);

		// Re-enable tab and verify removeLiveBadge sends 1 restore packet
		service.onConfigReloaded(bothCfg);
		assertEquals(4, ops.broadcastedPlayers.size());
		service.removeLiveBadge(playerId);
		assertFalse(service.isPlayerLive(playerId));
		assertEquals(5, ops.broadcastedPlayers.size());
	}

	@Test
	void enforcesReentrantTabListResolutionGuard() {
		assertFalse(LiveBadgeService.isResolvingTabList());
		LiveBadgeService.enterTabListResolution();
		assertTrue(LiveBadgeService.isResolvingTabList());
		LiveBadgeService.enterTabListResolution();
		assertTrue(LiveBadgeService.isResolvingTabList());
		LiveBadgeService.exitTabListResolution();
		assertTrue(LiveBadgeService.isResolvingTabList());
		LiveBadgeService.exitTabListResolution();
		assertFalse(LiveBadgeService.isResolvingTabList());
		// Extra exit must stay safely false
		LiveBadgeService.exitTabListResolution();
		assertFalse(LiveBadgeService.isResolvingTabList());
	}

	@Test
	void cleansUpLegacySaLiveTeamAndBatchClearsRuntimeEntries(@TempDir Path tempDir) {
		Scoreboard scoreboard = new Scoreboard();
		PlayerTeam saLive = scoreboard.addPlayerTeam(LiveBadgeService.LEGACY_LIVE_TEAM_NAME);
		PlayerTeam builders = scoreboard.addPlayerTeam("builders");
		scoreboard.addPlayerToTeam("Alice", saLive);
		scoreboard.addPlayerToTeam("Bob", saLive);

		RuntimeStore runtimeStore = new RuntimeStore(tempDir.resolve("runtime.json"));
		runtimeStore.putScoreboardEntry(UUID.randomUUID(), "Alice", "builders");
		runtimeStore.putScoreboardEntry(UUID.randomUUID(), "Bob", "deleted_team");
		runtimeStore.markSessionAnnounced("twitch:live1", 100L);

		LiveBadgeService service = new LiveBadgeService(new FakeTabSyncOps());
		service.cleanupLegacyScoreboardTeamOnStartup(scoreboard, runtimeStore);

		assertNull(scoreboard.getPlayerTeam(LiveBadgeService.LEGACY_LIVE_TEAM_NAME));
		assertEquals(builders, scoreboard.getPlayersTeam("Alice"));
		assertNull(scoreboard.getPlayersTeam("Bob"));
		assertTrue(runtimeStore.getScoreboardEntriesSnapshot().isEmpty());
		assertTrue(runtimeStore.isSessionAnnounced("twitch:live1"));

		RuntimeStore reloaded = new RuntimeStore(tempDir.resolve("runtime.json"));
		reloaded.load();
		assertTrue(reloaded.getScoreboardEntriesSnapshot().isEmpty());
		assertTrue(reloaded.isSessionAnnounced("twitch:live1"));
	}

	@Test
	void clearsOrphanRuntimeEntriesEvenWhenSaLiveTeamAlreadyRemoved(@TempDir Path tempDir) {
		Scoreboard scoreboard = new Scoreboard();
		RuntimeStore runtimeStore = new RuntimeStore(tempDir.resolve("runtime_no_team.json"));
		runtimeStore.putScoreboardEntry(UUID.randomUUID(), "Orphan", "builders");

		LiveBadgeService service = new LiveBadgeService(new FakeTabSyncOps());
		service.cleanupLegacyScoreboardTeamOnStartup(scoreboard, runtimeStore);

		assertTrue(runtimeStore.getScoreboardEntriesSnapshot().isEmpty());
	}

	private static LiveBadgeService.BadgeSettings settings(String position, String text, String hex, boolean bold) {
		ConfigData cfg = ConfigData.defaults();
		cfg.liveBadge.position = position;
		cfg.liveBadge.text = text;
		cfg.liveBadge.color = hex;
		cfg.liveBadge.bold = bold;
		return LiveBadgeService.BadgeSettings.fromConfig(cfg);
	}

	private static void assertBadgeIsolated(Component badgeComponent) {
		Style style = badgeComponent.getStyle();
		assertEquals(TextColor.fromRgb(0xFF2E2E), style.getColor());
		assertTrue(style.isBold());
	}

	private static final class FakeTabSyncOps implements LiveBadgeService.TabSyncOps {
		private final Map<UUID, Component> tabNames = new HashMap<>();
		private final List<UUID> broadcastedPlayers = new ArrayList<>();
		private int computeCalls = 0;

		void putReadyPlayer(UUID uuid, Component tabName) {
			this.tabNames.put(uuid, tabName);
		}

		@Override
		public boolean isPlayerReady(UUID playerUuid) {
			return this.tabNames.containsKey(playerUuid);
		}

		@Override
		public Component computeCurrentTabName(UUID playerUuid) {
			this.computeCalls++;
			return this.tabNames.get(playerUuid);
		}

		@Override
		public void broadcastTabNameUpdate(UUID playerUuid) {
			this.broadcastedPlayers.add(playerUuid);
		}
	}
}
