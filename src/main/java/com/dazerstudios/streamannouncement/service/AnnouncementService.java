package com.dazerstudios.streamannouncement.service;

import com.dazerstudios.streamannouncement.api.Platform;
import com.dazerstudios.streamannouncement.config.ConfigData;
import com.dazerstudios.streamannouncement.lang.LangManager;
import com.dazerstudios.streamannouncement.util.InputSanitizer;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Formats and delivers localized single-line stream announcements with click/hover interactivity
 * and per-recipient sound packets.
 */
public final class AnnouncementService {
	private static final Logger LOGGER = LoggerFactory.getLogger("StreamAnnouncement/Announce");
	private static final Style BASE_TEXT_STYLE = Style.EMPTY.withColor(TextColor.fromRgb(0xF5F5F5));
	private static final Style PLAYER_NAME_STYLE = Style.EMPTY.withColor(TextColor.fromRgb(0xFFFFFF)).withBold(true);

	public void broadcastAnnouncement(
			MinecraftServer server,
			LiveStateEngine.AnnouncementBatch batch,
			ConfigData config,
			LangManager langManager
	) {
		if (server == null || batch == null || batch.platforms().isEmpty() || config == null || langManager == null) {
			return;
		}

		Component badge = ScoreboardBadgeService.buildBadgeComponent(config);
		Optional<Holder<SoundEvent>> soundHolder = resolveSoundHolder(config);

		String consoleLang = langManager.resolveLanguage(config.language, config.defaultLanguage, null);
		Component consoleLine = buildAnnouncementLine(consoleLang, batch, badge, langManager);
		LOGGER.info("{}", consoleLine.getString());

		for (ServerPlayer recipient : server.getPlayerList().getPlayers()) {
			String clientLang = recipient.clientInformation() != null
					? recipient.clientInformation().language()
					: null;
			String resolvedLang = langManager.resolveLanguage(config.language, config.defaultLanguage, clientLang);
			Component line = buildAnnouncementLine(resolvedLang, batch, badge, langManager);
			recipient.sendSystemMessage(line);

			if (soundHolder.isPresent() && recipient.connection != null) {
				recipient.connection.send(new ClientboundSoundPacket(
						soundHolder.get(),
						SoundSource.MASTER,
						recipient.getX(),
						recipient.getY(),
						recipient.getZ(),
						config.announceSound.volume,
						config.announceSound.pitch,
						ThreadLocalRandom.current().nextLong()
				));
			}
		}
	}

	public Component buildAnnouncementLine(
			String langCode,
			LiveStateEngine.AnnouncementBatch batch,
			Component badge,
			LangManager langManager
	) {
		Component playerComp = Component.literal(batch.playerName()).withStyle(PLAYER_NAME_STYLE);
		List<LiveStateEngine.LivePlatformView> platforms = batch.platforms();

		if (platforms.size() == 1) {
			LiveStateEngine.LivePlatformView single = platforms.get(0);
			Component platformComp = Component.literal(single.platform().displayName())
					.withStyle(Style.EMPTY.withColor(TextColor.fromRgb(single.platform().colorRgb())).withBold(true));
			String buttonLabel = langManager.getRaw(langCode, "announce.watch_button");
			Component linkComp = buildInteractiveButton(buttonLabel, single, langCode, langManager);
			return langManager.render(
					langCode,
					"announce.single",
					Map.of(
							"badge", badge,
							"player", playerComp,
							"platform", platformComp,
							"link", linkComp
					),
					BASE_TEXT_STYLE
			);
		}

		MutableComponent linksComp = Component.empty();
		for (int i = 0; i < platforms.size(); i++) {
			if (i > 0) {
				linksComp.append(Component.literal(" ").withStyle(BASE_TEXT_STYLE));
			}
			LiveStateEngine.LivePlatformView view = platforms.get(i);
			String buttonLabel = langManager.renderText(
					langCode,
					"announce.platform_button",
					Map.of("platform", view.platform().displayName())
			).getString();
			linksComp.append(buildInteractiveButton(buttonLabel, view, langCode, langManager));
		}

		return langManager.render(
				langCode,
				"announce.multi",
				Map.of(
						"badge", badge,
						"player", playerComp,
						"links", linksComp
				),
				BASE_TEXT_STYLE
		);
	}

	private static Component buildInteractiveButton(
			String label,
			LiveStateEngine.LivePlatformView view,
			String langCode,
			LangManager langManager
	) {
		Platform platform = view.platform();
		Style style = Style.EMPTY
				.withColor(TextColor.fromRgb(platform.colorRgb()))
				.withBold(true);

		URI url = view.streamUrl();
		if (url != null) {
			style = style.withClickEvent(new ClickEvent.OpenUrl(url));
			String safeTitle = InputSanitizer.sanitizeTitle(view.title());
			Component hoverComp;
			if (!safeTitle.isEmpty()) {
				hoverComp = langManager.renderText(
						langCode,
						"announce.hover.with_title",
						Map.of("title", safeTitle, "url", url.toString()),
						Style.EMPTY.withColor(TextColor.fromRgb(0xDCDCDC))
				);
			} else {
				hoverComp = langManager.renderText(
						langCode,
						"announce.hover.no_title",
						Map.of("url", url.toString()),
						Style.EMPTY.withColor(TextColor.fromRgb(0xDCDCDC))
				);
			}
			style = style.withHoverEvent(new HoverEvent.ShowText(hoverComp));
		}
		return Component.literal(label).withStyle(style);
	}

	private static Optional<Holder<SoundEvent>> resolveSoundHolder(ConfigData config) {
		if (config.announceSound == null || !config.announceSound.enabled || config.announceSound.sound == null) {
			return Optional.empty();
		}
		Identifier id = Identifier.tryParse(config.announceSound.sound);
		if (id == null) {
			return Optional.empty();
		}
		return BuiltInRegistries.SOUND_EVENT.getOptional(id)
				.map(BuiltInRegistries.SOUND_EVENT::wrapAsHolder);
	}
}
