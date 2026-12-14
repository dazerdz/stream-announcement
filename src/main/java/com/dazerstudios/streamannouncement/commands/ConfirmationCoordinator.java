package com.dazerstudios.streamannouncement.commands;

import com.dazerstudios.streamannouncement.api.Platform;
import com.dazerstudios.streamannouncement.storage.StreamerRecord;
import com.dazerstudios.streamannouncement.storage.StreamerStore;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thread-safe anti-TOCTOU coordinator for {@code /stream link}/{@code confirm}/{@code cancel},
 * {@code /stream disallow} confirmations, and {@code /stream check} rate limits.
 */
public final class ConfirmationCoordinator {
	public static final Duration LINK_COOLDOWN = Duration.ofSeconds(5);
	public static final Duration LINK_CONFIRM_TTL = Duration.ofMinutes(2);
	public static final Duration DISALLOW_CONFIRM_TTL = Duration.ofSeconds(60);
	public static final Duration ADMIN_CHECK_COOLDOWN = Duration.ofSeconds(10);

	private final Clock clock;
	private final Set<UUID> inFlightLookups = ConcurrentHashMap.newKeySet();
	private final Map<UUID, Instant> linkCooldowns = new ConcurrentHashMap<>();
	private final Map<UUID, PendingLinkRequest> pendingLinks = new ConcurrentHashMap<>();
	private final Map<String, PendingDisallowRequest> pendingDisallows = new ConcurrentHashMap<>();
	private final Map<UUID, Instant> checkTargetCooldowns = new ConcurrentHashMap<>();
	private volatile Instant lastCheckAllAt = Instant.EPOCH;

	public ConfirmationCoordinator(Clock clock) {
		this.clock = clock != null ? clock : Clock.systemUTC();
	}

	public LookupAcquireResult tryAcquireLookupSlot(UUID playerUuid) {
		if (playerUuid == null) {
			return LookupAcquireResult.inFlight();
		}
		Instant now = this.clock.instant();
		if (!this.inFlightLookups.add(playerUuid)) {
			return LookupAcquireResult.inFlight();
		}
		Instant last = this.linkCooldowns.get(playerUuid);
		if (last != null) {
			Instant allowedAt = last.plus(LINK_COOLDOWN);
			if (now.isBefore(allowedAt)) {
				this.inFlightLookups.remove(playerUuid);
				long remaining = Math.max(1L, Duration.between(now, allowedAt).toSeconds() + 1L);
				return LookupAcquireResult.cooldown(remaining);
			}
		}
		this.linkCooldowns.put(playerUuid, now);
		return LookupAcquireResult.allowed();
	}

	public void releaseLookupSlot(UUID playerUuid) {
		if (playerUuid != null) {
			this.inFlightLookups.remove(playerUuid);
		}
	}

	public PendingLinkRequest createPendingLink(
			UUID playerUuid,
			Platform platform,
			String immutableId,
			long numericId,
			String displayName,
			URI profileUrl
	) {
		Instant expiresAt = this.clock.instant().plus(LINK_CONFIRM_TTL);
		PendingLinkRequest req = new PendingLinkRequest(
				playerUuid, platform, immutableId, numericId, displayName, profileUrl, expiresAt);
		this.pendingLinks.put(playerUuid, req);
		return req;
	}

	public boolean cancelPendingLink(UUID playerUuid) {
		return playerUuid != null && this.pendingLinks.remove(playerUuid) != null;
	}

	public Optional<PendingLinkRequest> getPendingLink(UUID playerUuid) {
		return playerUuid == null ? Optional.empty() : Optional.ofNullable(this.pendingLinks.get(playerUuid));
	}

	/**
	 * Atomically confirms a pending channel link after re-verifying online status, authentication,
	 * active permission, expiration, and channel uniqueness inside {@link StreamerStore}.
	 */
	public LinkConfirmResult confirmPendingLink(
			UUID playerUuid,
			String username,
			boolean online,
			boolean authenticated,
			boolean hasUsePermission,
			StreamerStore store
	) {
		Objects.requireNonNull(store, "store");
		if (!online) {
			return LinkConfirmResult.of(LinkConfirmStatus.NOT_ONLINE, null, false);
		}
		if (!authenticated) {
			return LinkConfirmResult.of(LinkConfirmStatus.NOT_AUTHENTICATED, null, false);
		}
		if (!hasUsePermission) {
			return LinkConfirmResult.of(LinkConfirmStatus.NO_PERMISSION, null, false);
		}
		if (store.isSafeMode()) {
			return LinkConfirmResult.of(LinkConfirmStatus.SAFE_MODE_BLOCKED, null, false);
		}

		PendingLinkRequest pending = this.pendingLinks.remove(playerUuid);
		if (pending == null) {
			return LinkConfirmResult.of(LinkConfirmStatus.NONE_PENDING, null, false);
		}
		if (!this.clock.instant().isBefore(pending.expiresAt())) {
			return LinkConfirmResult.of(LinkConfirmStatus.EXPIRED, pending, false);
		}

		boolean hadPreviousSamePlatform = store.findByUuid(playerUuid)
				.flatMap(r -> r.getImmutableChannelId(pending.platform()))
				.isPresent();

		Object account = switch (pending.platform()) {
			case TWITCH -> new StreamerRecord.TwitchAccount(pending.immutableId(), pending.displayName());
			case KICK -> new StreamerRecord.KickAccount(pending.numericId(), pending.displayName());
			case YOUTUBE -> new StreamerRecord.YouTubeAccount(
					pending.immutableId(),
					pending.displayName() != null && pending.displayName().startsWith("@")
							? pending.displayName()
							: null
			);
		};

		StreamerStore.LinkMutationResult mutationResult =
				store.linkChannelAtomically(playerUuid, username, pending.platform(), account);

		return switch (mutationResult) {
			case SUCCESS -> LinkConfirmResult.of(LinkConfirmStatus.SUCCESS, pending, hadPreviousSamePlatform);
			case ALREADY_CLAIMED -> LinkConfirmResult.of(LinkConfirmStatus.ALREADY_CLAIMED, pending, false);
			case SAFE_MODE_BLOCKED -> LinkConfirmResult.of(LinkConfirmStatus.SAFE_MODE_BLOCKED, pending, false);
		};
	}

	public PendingDisallowRequest createPendingDisallow(
			String executorKey,
			String rawTargetQuery,
			UUID targetUuid,
			String targetUsername
	) {
		String canonicalTarget = canonicalDisallowTarget(targetUuid, targetUsername, rawTargetQuery);
		String key = disallowKey(executorKey, canonicalTarget);
		PendingDisallowRequest req = new PendingDisallowRequest(
				executorKey,
				canonicalTarget,
				rawTargetQuery,
				targetUuid,
				targetUsername,
				this.clock.instant().plus(DISALLOW_CONFIRM_TTL)
		);
		this.pendingDisallows.put(key, req);
		return req;
	}

	public boolean cancelPendingDisallow(String executorKey, UUID targetUuid, String targetUsername, String rawQuery) {
		String key = disallowKey(executorKey, canonicalDisallowTarget(targetUuid, targetUsername, rawQuery));
		return this.pendingDisallows.remove(key) != null;
	}

	public DisallowConsumeResult consumePendingDisallow(
			String executorKey,
			UUID targetUuid,
			String targetUsername,
			String rawQuery
	) {
		String key = disallowKey(executorKey, canonicalDisallowTarget(targetUuid, targetUsername, rawQuery));
		PendingDisallowRequest req = this.pendingDisallows.remove(key);
		if (req == null) {
			return new DisallowConsumeResult(DisallowConsumeStatus.NONE_PENDING, null);
		}
		if (!this.clock.instant().isBefore(req.expiresAt())) {
			return new DisallowConsumeResult(DisallowConsumeStatus.EXPIRED, req);
		}
		return new DisallowConsumeResult(DisallowConsumeStatus.READY, req);
	}

	public long tryConsumeAdminCheckAllCooldown() {
		Instant now = this.clock.instant();
		synchronized (this) {
			Instant allowedAt = this.lastCheckAllAt.plus(ADMIN_CHECK_COOLDOWN);
			if (now.isBefore(allowedAt)) {
				return Math.max(1L, Duration.between(now, allowedAt).toSeconds() + 1L);
			}
			this.lastCheckAllAt = now;
			return 0L;
		}
	}

	public long tryConsumeAdminCheckTargetCooldown(UUID targetUuid) {
		if (targetUuid == null) {
			return 0L;
		}
		Instant now = this.clock.instant();
		Instant prev = this.checkTargetCooldowns.get(targetUuid);
		if (prev != null) {
			Instant allowedAt = prev.plus(ADMIN_CHECK_COOLDOWN);
			if (now.isBefore(allowedAt)) {
				return Math.max(1L, Duration.between(now, allowedAt).toSeconds() + 1L);
			}
		}
		this.checkTargetCooldowns.put(targetUuid, now);
		return 0L;
	}

	private static String disallowKey(String executorKey, String canonicalTarget) {
		return (executorKey != null ? executorKey : "console") + "::" + canonicalTarget;
	}

	private static String canonicalDisallowTarget(UUID targetUuid, String targetUsername, String rawQuery) {
		if (targetUuid != null) {
			return "uuid:" + targetUuid;
		}
		String norm = StreamerRecord.normalizeUsername(targetUsername);
		if (!norm.isEmpty()) {
			return "name:" + norm;
		}
		return "raw:" + (rawQuery == null ? "" : rawQuery.trim().toLowerCase(Locale.ROOT));
	}

	public record PendingLinkRequest(
			UUID playerUuid,
			Platform platform,
			String immutableId,
			long numericId,
			String displayName,
			URI profileUrl,
			Instant expiresAt
	) {
	}

	public record PendingDisallowRequest(
			String executorKey,
			String canonicalTarget,
			String rawTargetQuery,
			UUID targetUuid,
			String targetUsername,
			Instant expiresAt
	) {
	}

	public enum LookupAcquireStatus {
		ALLOWED,
		COOLDOWN,
		IN_FLIGHT
	}

	public record LookupAcquireResult(LookupAcquireStatus status, long remainingSeconds) {
		static LookupAcquireResult allowed() {
			return new LookupAcquireResult(LookupAcquireStatus.ALLOWED, 0L);
		}

		static LookupAcquireResult cooldown(long remainingSeconds) {
			return new LookupAcquireResult(LookupAcquireStatus.COOLDOWN, remainingSeconds);
		}

		static LookupAcquireResult inFlight() {
			return new LookupAcquireResult(LookupAcquireStatus.IN_FLIGHT, 0L);
		}
	}

	public enum LinkConfirmStatus {
		SUCCESS,
		NONE_PENDING,
		EXPIRED,
		ALREADY_CLAIMED,
		NOT_ONLINE,
		NOT_AUTHENTICATED,
		NO_PERMISSION,
		SAFE_MODE_BLOCKED
	}

	public record LinkConfirmResult(
			LinkConfirmStatus status,
			PendingLinkRequest request,
			boolean replacedPreviousSamePlatform
	) {
		static LinkConfirmResult of(LinkConfirmStatus status, PendingLinkRequest request, boolean replaced) {
			return new LinkConfirmResult(status, request, replaced);
		}
	}

	public enum DisallowConsumeStatus {
		READY,
		NONE_PENDING,
		EXPIRED
	}

	public record DisallowConsumeResult(DisallowConsumeStatus status, PendingDisallowRequest request) {
	}
}
