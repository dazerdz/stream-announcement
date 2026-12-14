package com.dazerstudios.streamannouncement.service;

import com.dazerstudios.streamannouncement.config.ConfigData;
import com.dazerstudios.streamannouncement.storage.RuntimeStateData;
import com.dazerstudios.streamannouncement.storage.RuntimeStore;
import com.dazerstudios.streamannouncement.util.InputSanitizer;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;
import net.minecraft.network.chat.contents.PlainTextContents;
import net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.scores.PlayerTeam;
import net.minecraft.world.scores.Scoreboard;

/**
 * Manages live badge rendering in vanilla Chat/DisplayName and Tab List without mutating Scoreboard teams.
 */
public final class LiveBadgeService {
	public static final String LEGACY_LIVE_TEAM_NAME = "sa_live";
	public static final String POSITION_BEFORE_PREFIX = "before_prefix";
	public static final String POSITION_AFTER_PREFIX = "after_prefix";
	public static final String POSITION_SUFFIX = "suffix";

	private static final ThreadLocal<Integer> TAB_LIST_RESOLUTION_DEPTH = ThreadLocal.withInitial(() -> 0);

	private final TabSyncOps tabSyncOps;
	private final Set<UUID> livePlayerIds = ConcurrentHashMap.newKeySet();
	private final Map<UUID, Component> lastSentTabNames = new ConcurrentHashMap<>();
	private volatile BadgeSettings currentSettings = BadgeSettings.fromConfig(ConfigData.defaults());

	public LiveBadgeService(MinecraftServer server) {
		this(new MinecraftTabSyncOps(server));
	}

	public LiveBadgeService(TabSyncOps tabSyncOps) {
		this.tabSyncOps = Objects.requireNonNull(tabSyncOps, "tabSyncOps");
	}

	public static void enterTabListResolution() {
		TAB_LIST_RESOLUTION_DEPTH.set(TAB_LIST_RESOLUTION_DEPTH.get() + 1);
	}

	public static void exitTabListResolution() {
		int next = TAB_LIST_RESOLUTION_DEPTH.get() - 1;
		if (next <= 0) {
			TAB_LIST_RESOLUTION_DEPTH.remove();
		} else {
			TAB_LIST_RESOLUTION_DEPTH.set(next);
		}
	}

	public static boolean isResolvingTabList() {
		return TAB_LIST_RESOLUTION_DEPTH.get() > 0;
	}

	public static Component buildBadgeComponent(ConfigData config) {
		return buildBadgeComponent(BadgeSettings.fromConfig(config));
	}

	public static Component buildBadgeComponent(BadgeSettings settings) {
		BadgeSettings effective = settings != null ? settings : BadgeSettings.fromConfig(ConfigData.defaults());
		return Component.literal(effective.sanitizedText()).withStyle(
				Style.EMPTY.withColor(TextColor.fromRgb(effective.colorRgb())).withBold(effective.bold())
		);
	}

	public static Optional<Component> buildSuffixBadgeComponent(ConfigData config) {
		return buildSuffixBadgeComponent(BadgeSettings.fromConfig(config));
	}

	public static Optional<Component> buildSuffixBadgeComponent(BadgeSettings settings) {
		BadgeSettings effective = settings != null ? settings : BadgeSettings.fromConfig(ConfigData.defaults());
		String trimmedTrailing = stripTrailingWhitespace(effective.sanitizedText());
		if (trimmedTrailing.isEmpty()) {
			return Optional.empty();
		}
		Style badgeStyle = Style.EMPTY.withColor(TextColor.fromRgb(effective.colorRgb())).withBold(effective.bold());
		if (Character.isWhitespace(trimmedTrailing.charAt(0))) {
			return Optional.of(Component.literal(trimmedTrailing).withStyle(badgeStyle));
		}
		// Keep separator unbolded so the leading space does not render wider than normal text.
		return Optional.of(Component.empty()
				.append(Component.literal(" "))
				.append(Component.literal(trimmedTrailing).withStyle(badgeStyle)));
	}

	public static Component formatDisplayName(Component baseFormattedName, PlayerTeam team, BadgeSettings settings) {
		if (baseFormattedName == null) {
			return null;
		}
		BadgeSettings effective = settings != null ? settings : BadgeSettings.fromConfig(ConfigData.defaults());
		String position = effective.position();

		if (POSITION_AFTER_PREFIX.equals(position)
				&& team != null
				&& matchesVanillaTeamStructure(baseFormattedName, team)) {
			List<Component> siblings = baseFormattedName.getSiblings();
			MutableComponent inner = Component.empty()
					.append(siblings.get(0).copy())
					.append(buildBadgeComponent(effective))
					.append(siblings.get(1).copy())
					.append(siblings.get(2).copy());
			team.getColor().ifPresent(tc -> inner.withColor(tc.textColor()));
			copyInteractiveStyle(baseFormattedName.getStyle(), inner);
			return inner;
		}

		if (POSITION_SUFFIX.equals(position)) {
			Optional<Component> suffixBadge = buildSuffixBadgeComponent(effective);
			if (suffixBadge.isEmpty()) {
				return baseFormattedName;
			}
			MutableComponent wrapped = Component.empty()
					.append(baseFormattedName)
					.append(suffixBadge.get());
			copyInteractiveStyle(baseFormattedName.getStyle(), wrapped);
			return wrapped;
		}

		MutableComponent wrapped = Component.empty()
				.append(buildBadgeComponent(effective))
				.append(baseFormattedName);
		copyInteractiveStyle(baseFormattedName.getStyle(), wrapped);
		return wrapped;
	}

	public static Optional<Component> formatTabListName(
			Component rawPlayerName,
			PlayerTeam team,
			Component existingTabName,
			BadgeSettings settings
	) {
		BadgeSettings effective = settings != null ? settings : BadgeSettings.fromConfig(ConfigData.defaults());
		if (existingTabName != null) {
			String trimmedBadge = effective.sanitizedText().trim();
			if (!trimmedBadge.isEmpty() && existingTabName.getString().contains(trimmedBadge)) {
				return Optional.empty();
			}
			if (POSITION_SUFFIX.equals(effective.position()) && buildSuffixBadgeComponent(effective).isEmpty()) {
				return Optional.empty();
			}
			return Optional.of(formatDisplayName(existingTabName.copy(), team, effective));
		}

		Component baseName = PlayerTeam.formatNameForTeam(team, rawPlayerName);
		return Optional.of(formatDisplayName(baseName, team, effective));
	}

	public Component formatChatDisplayNameIfLive(ServerPlayer player, Component originalDisplayName) {
		if (player == null || originalDisplayName == null) {
			return originalDisplayName;
		}
		BadgeSettings settings = this.currentSettings;
		if (!settings.enabled() || !settings.showInChat() || !this.livePlayerIds.contains(player.getUUID())) {
			return originalDisplayName;
		}
		return formatDisplayName(originalDisplayName, player.getTeam(), settings);
	}

	public Optional<Component> resolveTabListDisplayName(ServerPlayer player, Component existingTabName) {
		if (player == null) {
			return Optional.empty();
		}
		BadgeSettings settings = this.currentSettings;
		if (!settings.enabled() || !settings.showInTabList() || !this.livePlayerIds.contains(player.getUUID())) {
			return Optional.empty();
		}
		return formatTabListName(player.getName(), player.getTeam(), existingTabName, settings);
	}

	public void updateSettings(ConfigData config) {
		this.currentSettings = BadgeSettings.fromConfig(config);
	}

	public BadgeSettings getCurrentSettings() {
		return this.currentSettings;
	}

	public boolean isPlayerLive(UUID playerUuid) {
		return playerUuid != null && this.livePlayerIds.contains(playerUuid);
	}

	public void onConfigReloaded(ConfigData config) {
		updateSettings(config);
		refreshChangedTabNames();
	}

	public void applyLiveBadge(ServerPlayer player, ConfigData config) {
		if (player == null) {
			return;
		}
		if (config != null) {
			updateSettings(config);
		}
		applyLiveBadge(player.getUUID());
	}

	public void applyLiveBadge(UUID playerUuid) {
		if (playerUuid == null) {
			return;
		}
		this.livePlayerIds.add(playerUuid);
		syncPlayerTabName(playerUuid, this.currentSettings);
	}

	public void removeLiveBadge(ServerPlayer player) {
		if (player == null) {
			return;
		}
		removeLiveBadge(player.getUUID());
	}

	public void removeLiveBadge(UUID playerUuid) {
		if (playerUuid == null) {
			return;
		}
		this.livePlayerIds.remove(playerUuid);
		if (this.lastSentTabNames.remove(playerUuid) != null && this.tabSyncOps.isPlayerReady(playerUuid)) {
			this.tabSyncOps.broadcastTabNameUpdate(playerUuid);
		}
	}

	public void clearPlayerOnDisconnect(UUID playerUuid) {
		if (playerUuid == null) {
			return;
		}
		this.livePlayerIds.remove(playerUuid);
		this.lastSentTabNames.remove(playerUuid);
	}

	public void clearAllLiveStatesInMemory() {
		this.livePlayerIds.clear();
		this.lastSentTabNames.clear();
	}

	public void clearAllOnShutdown() {
		clearAllLiveStatesInMemory();
	}

	public void refreshChangedTabNames() {
		BadgeSettings settings = this.currentSettings;
		if (!settings.enabled() || !settings.showInTabList()) {
			if (this.lastSentTabNames.isEmpty()) {
				return;
			}
			List<UUID> staleIds = List.copyOf(this.lastSentTabNames.keySet());
			for (UUID uuid : staleIds) {
				if (this.lastSentTabNames.remove(uuid) != null && this.tabSyncOps.isPlayerReady(uuid)) {
					this.tabSyncOps.broadcastTabNameUpdate(uuid);
				}
			}
			return;
		}

		for (UUID uuid : List.copyOf(this.livePlayerIds)) {
			syncPlayerTabName(uuid, settings);
		}
	}

	public void cleanupLegacyScoreboardTeamOnStartup(Scoreboard scoreboard, RuntimeStore runtimeStore) {
		if (scoreboard != null) {
			PlayerTeam saLiveTeam = scoreboard.getPlayerTeam(LEGACY_LIVE_TEAM_NAME);
			if (saLiveTeam != null) {
				List<String> members = List.copyOf(saLiveTeam.getPlayers());
				for (String scoreboardName : members) {
					scoreboard.removePlayerFromTeam(scoreboardName, saLiveTeam);
					if (runtimeStore != null) {
						Optional<RuntimeStateData.ScoreboardEntry> savedEntry = runtimeStore.getScoreboardEntry(scoreboardName);
						if (savedEntry.isPresent()) {
							String prevTeamName = savedEntry.get().previousTeamName();
							if (prevTeamName != null
									&& !prevTeamName.isBlank()
									&& !LEGACY_LIVE_TEAM_NAME.equals(prevTeamName)) {
								PlayerTeam prevTeam = scoreboard.getPlayerTeam(prevTeamName);
								if (prevTeam != null) {
									scoreboard.addPlayerToTeam(scoreboardName, prevTeam);
								}
							}
						}
					}
				}
				scoreboard.removePlayerTeam(saLiveTeam);
			}
		}
		if (runtimeStore != null) {
			runtimeStore.clearScoreboardEntries();
		}
	}

	private void syncPlayerTabName(UUID uuid, BadgeSettings settings) {
		if (!settings.enabled() || !settings.showInTabList()) {
			if (this.lastSentTabNames.remove(uuid) != null && this.tabSyncOps.isPlayerReady(uuid)) {
				this.tabSyncOps.broadcastTabNameUpdate(uuid);
			}
			return;
		}
		if (!this.tabSyncOps.isPlayerReady(uuid)) {
			return;
		}
		Component current = this.tabSyncOps.computeCurrentTabName(uuid);
		Component previous = this.lastSentTabNames.get(uuid);
		if (!Objects.equals(current, previous)) {
			if (current == null) {
				this.lastSentTabNames.remove(uuid);
			} else {
				this.lastSentTabNames.put(uuid, current);
			}
			this.tabSyncOps.broadcastTabNameUpdate(uuid);
		}
	}

	private static boolean matchesVanillaTeamStructure(Component component, PlayerTeam team) {
		if (!PlainTextContents.EMPTY.equals(component.getContents())) {
			return false;
		}
		List<Component> siblings = component.getSiblings();
		if (siblings.size() != 3) {
			return false;
		}
		return Objects.equals(siblings.get(0), team.getPlayerPrefix())
				&& Objects.equals(siblings.get(2), team.getPlayerSuffix());
	}

	private static void copyInteractiveStyle(Style sourceStyle, MutableComponent target) {
		if (sourceStyle == null) {
			return;
		}
		if (sourceStyle.getClickEvent() != null
				|| sourceStyle.getHoverEvent() != null
				|| sourceStyle.getInsertion() != null) {
			target.setStyle(target.getStyle()
					.withClickEvent(sourceStyle.getClickEvent())
					.withHoverEvent(sourceStyle.getHoverEvent())
					.withInsertion(sourceStyle.getInsertion()));
		}
	}

	private static String stripTrailingWhitespace(String input) {
		if (input == null || input.isEmpty()) {
			return "";
		}
		int end = input.length();
		while (end > 0 && Character.isWhitespace(input.charAt(end - 1))) {
			end--;
		}
		return input.substring(0, end);
	}

	public record BadgeSettings(
			boolean enabled,
			boolean showInChat,
			boolean showInTabList,
			String position,
			String sanitizedText,
			int colorRgb,
			boolean bold
	) {
		public static BadgeSettings fromConfig(ConfigData config) {
			ConfigData.LiveBadgeConfig cfg = config != null && config.liveBadge != null
					? config.liveBadge
					: new ConfigData.LiveBadgeConfig();
			String normalizedPos = cfg.position == null ? "" : cfg.position.trim().toLowerCase(Locale.ROOT);
			if (!POSITION_BEFORE_PREFIX.equals(normalizedPos)
					&& !POSITION_AFTER_PREFIX.equals(normalizedPos)
					&& !POSITION_SUFFIX.equals(normalizedPos)) {
				normalizedPos = POSITION_BEFORE_PREFIX;
			}
			String text = InputSanitizer.sanitizeLiveBadgeText(cfg.text, "[LIVE] ");
			int rgb = InputSanitizer.parseHexColor(cfg.color, 0xFF2E2E);
			return new BadgeSettings(cfg.enabled, cfg.showInChat, cfg.showInTabList, normalizedPos, text, rgb, cfg.bold);
		}
	}

	public interface TabSyncOps {
		boolean isPlayerReady(UUID playerUuid);

		Component computeCurrentTabName(UUID playerUuid);

		void broadcastTabNameUpdate(UUID playerUuid);
	}

	public static final class MinecraftTabSyncOps implements TabSyncOps {
		private final MinecraftServer server;

		public MinecraftTabSyncOps(MinecraftServer server) {
			this.server = Objects.requireNonNull(server, "server");
		}

		@Override
		public boolean isPlayerReady(UUID playerUuid) {
			ServerPlayer player = this.server.getPlayerList().getPlayer(playerUuid);
			return isConnectionReady(player);
		}

		@Override
		public Component computeCurrentTabName(UUID playerUuid) {
			ServerPlayer player = this.server.getPlayerList().getPlayer(playerUuid);
			if (!isConnectionReady(player)) {
				return null;
			}
			return player.getTabListDisplayName();
		}

		@Override
		public void broadcastTabNameUpdate(UUID playerUuid) {
			ServerPlayer target = this.server.getPlayerList().getPlayer(playerUuid);
			if (!isConnectionReady(target)) {
				return;
			}
			ClientboundPlayerInfoUpdatePacket packet = new ClientboundPlayerInfoUpdatePacket(
					ClientboundPlayerInfoUpdatePacket.Action.UPDATE_DISPLAY_NAME,
					target
			);
			for (ServerPlayer recipient : this.server.getPlayerList().getPlayers()) {
				if (isConnectionReady(recipient)) {
					recipient.connection.send(packet);
				}
			}
		}

		private static boolean isConnectionReady(ServerPlayer player) {
			return player != null && player.connection != null && !player.hasDisconnected();
		}
	}
}
