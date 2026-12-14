package com.dazerstudios.streamannouncement.mixin;

import com.dazerstudios.streamannouncement.service.LiveBadgeService;
import com.dazerstudios.streamannouncement.service.StreamAnnouncementRuntime;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(value = ServerPlayer.class, priority = 1500)
public abstract class ServerPlayerMixin {
	@Shadow
	@Final
	private MinecraftServer server;

	@WrapMethod(method = "getTabListDisplayName")
	private Component streamAnnouncement$wrapTabListDisplayName(Operation<Component> original) {
		Component originalResult;
		LiveBadgeService.enterTabListResolution();
		try {
			originalResult = original.call();
		} finally {
			LiveBadgeService.exitTabListResolution();
		}

		StreamAnnouncementRuntime runtime = StreamAnnouncementRuntime.getActiveRuntime();
		if (runtime == null || runtime.isShuttingDown() || runtime.getServer() != this.server) {
			return originalResult;
		}
		return runtime.getLiveBadgeService()
				.resolveTabListDisplayName((ServerPlayer) (Object) this, originalResult)
				.orElse(originalResult);
	}
}
