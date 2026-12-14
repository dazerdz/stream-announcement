package com.dazerstudios.streamannouncement;

import com.dazerstudios.streamannouncement.commands.StreamCommands;
import com.dazerstudios.streamannouncement.integration.placeholders.PlaceholderBridge;
import com.dazerstudios.streamannouncement.service.StreamAnnouncementRuntime;
import java.nio.file.Path;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Main server-side Fabric entrypoint for Stream Announcement by Dazer Studios.
 */
public final class StreamAnnouncementMod implements ModInitializer {
	public static final String MOD_ID = "stream-announcement";
	public static final Logger LOGGER = LoggerFactory.getLogger("StreamAnnouncement");

	@Override
	public void onInitialize() {
		CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
				StreamCommands.register(dispatcher));

		ServerLifecycleEvents.SERVER_STARTED.register(server -> {
			Path configDir = FabricLoader.getInstance().getConfigDir().resolve(MOD_ID);
			StreamAnnouncementRuntime runtime = new StreamAnnouncementRuntime(server, configDir);
			runtime.start();
			LOGGER.info("Stream Announcement runtime started (by Dazer Studios).");
		});

		ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
			StreamAnnouncementRuntime runtime = StreamAnnouncementRuntime.getActiveRuntime();
			if (runtime != null && runtime.getServer() == server) {
				runtime.shutdown();
				LOGGER.info("Stream Announcement runtime stopped cleanly.");
			}
		});

		ServerTickEvents.END_SERVER_TICK.register(server -> {
			StreamAnnouncementRuntime runtime = StreamAnnouncementRuntime.getActiveRuntime();
			if (runtime != null && runtime.getServer() == server) {
				runtime.onServerTick();
			}
		});

		ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
			StreamAnnouncementRuntime runtime = StreamAnnouncementRuntime.getActiveRuntime();
			if (runtime != null && runtime.getServer() == server) {
				runtime.onPlayerJoin(handler.getPlayer());
			}
		});

		ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> {
			StreamAnnouncementRuntime runtime = StreamAnnouncementRuntime.getActiveRuntime();
			if (runtime != null && runtime.getServer() == server) {
				runtime.onPlayerDisconnect(handler.getPlayer());
			}
		});

		if (FabricLoader.getInstance().isModLoaded("placeholder-api")) {
			PlaceholderBridge.registerFromActiveRuntime(StreamAnnouncementRuntime::getActiveRuntime);
			LOGGER.info("Registered Placeholder API server placeholders for stream-announcement.");
		}
	}
}
