package com.dazerstudios.streamannouncement.mixin;

import com.dazerstudios.streamannouncement.service.LiveBadgeService;
import com.dazerstudios.streamannouncement.service.StreamAnnouncementRuntime;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(value = Player.class, priority = 1500)
public abstract class PlayerMixin {
	@WrapMethod(method = "getDisplayName")
	private Component streamAnnouncement$wrapDisplayName(Operation<Component> original) {
		if (LiveBadgeService.isResolvingTabList()) {
			return original.call();
		}

		Component originalResult = original.call();
		if (!((Object) this instanceof ServerPlayer serverPlayer)) {
			return originalResult;
		}

		StreamAnnouncementRuntime runtime = StreamAnnouncementRuntime.getActiveRuntime();
		if (runtime == null
				|| runtime.isShuttingDown()
				|| serverPlayer.level() == null
				|| runtime.getServer() != serverPlayer.level().getServer()) {
			return originalResult;
		}

		return runtime.getLiveBadgeService().formatChatDisplayNameIfLive(serverPlayer, originalResult);
	}
}
