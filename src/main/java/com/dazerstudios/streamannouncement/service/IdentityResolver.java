package com.dazerstudios.streamannouncement.service;

import com.dazerstudios.streamannouncement.storage.StreamerRecord;
import com.dazerstudios.streamannouncement.storage.StreamerStore;
import com.dazerstudios.streamannouncement.util.InputSanitizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Hybrid/offline-safe identity resolution, EasyAuth transition observer,
 * and safe administrative migration/rebind operations.
 */
public final class IdentityResolver {
	private final StreamerStore store;
	private final Map<UUID, Boolean> lastAuthState = new HashMap<>();

	public IdentityResolver(StreamerStore store) {
		this.store = Objects.requireNonNull(store, "store");
	}

	/**
	 * Resolves and binds an authenticated online player according to {@code identityMode}.
	 * Never binds or modifies records when {@code authenticated == false}, and never crosses two distinct UUIDs.
	 */
	public Optional<StreamerRecord> resolveOrBindAuthenticatedPlayer(
			UUID uuid,
			String username,
			boolean authenticated,
			String identityMode
	) {
		if (!authenticated || uuid == null) {
			return Optional.empty();
		}
		String normName = StreamerRecord.normalizeUsername(username);
		String mode = identityMode == null ? "auto" : identityMode.trim().toLowerCase();

		if ("username".equals(mode)) {
			StreamerStore.MutationOutcome<Optional<StreamerRecord>> outcome = this.store.mutate(view -> {
				List<StreamerRecord> matches = findAllByUsername(view.records(), normName);
				if (matches.size() != 1) {
					return Optional.empty();
				}
				StreamerRecord match = matches.get(0);
				if (match.uuid == null) {
					match.uuid = uuid;
					view.markDirty();
				}
				return Optional.of(match.deepCopy());
			});
			return outcome.safeModeBlocked() || outcome.value() == null ? Optional.empty() : outcome.value();
		}

		// "auto" and "uuid" modes
		StreamerStore.MutationOutcome<Optional<StreamerRecord>> outcome = this.store.mutate(view -> {
			StreamerRecord byUuid = findByUuid(view.records(), uuid);
			if (byUuid != null) {
				if (!normName.isEmpty() && !normName.equals(byUuid.username)) {
					byUuid.username = normName;
					view.markDirty();
				}
				return Optional.of(byUuid.deepCopy());
			}

			if (!normName.isEmpty()) {
				List<StreamerRecord> pendingMatches = new ArrayList<>();
				for (StreamerRecord rec : view.records()) {
					if (rec.uuid == null && normName.equals(rec.username)) {
						pendingMatches.add(rec);
					}
				}
				if (pendingMatches.size() == 1) {
					StreamerRecord pending = pendingMatches.get(0);
					pending.uuid = uuid;
					view.markDirty();
					return Optional.of(pending.deepCopy());
				}
			}
			return Optional.empty();
		});
		return outcome.safeModeBlocked() || outcome.value() == null ? Optional.empty() : outcome.value();
	}

	/**
	 * Read-only whitelist lookup for a player (without creating or mutating records).
	 */
	public boolean isWhitelisted(UUID uuid, String username, String identityMode) {
		if (uuid == null) {
			return false;
		}
		String mode = identityMode == null ? "auto" : identityMode.trim().toLowerCase();
		if ("username".equals(mode)) {
			List<StreamerRecord> matches = this.store.findAllByUsername(username);
			return matches.size() == 1 && matches.get(0).allowed;
		}
		return this.store.findByUuid(uuid).map(r -> r.allowed).orElse(false);
	}

	/**
	 * Observes authentication state transitions for all currently connected players,
	 * detecting both {@code false -> true} (login) and {@code true -> false} ({@code /logout})
	 * even when 100% of connected players were previously authenticated.
	 */
	public synchronized List<AuthTransition> observeAuthTransitions(List<OnlinePlayerAuth> onlinePlayers) {
		List<AuthTransition> transitions = new ArrayList<>();
		Set<UUID> currentlyOnline = new HashSet<>();

		if (onlinePlayers != null) {
			for (OnlinePlayerAuth player : onlinePlayers) {
				if (player == null || player.uuid() == null) {
					continue;
				}
				currentlyOnline.add(player.uuid());
				Boolean prev = this.lastAuthState.get(player.uuid());
				boolean curr = player.authenticated();
				this.lastAuthState.put(player.uuid(), curr);

				if (curr && (prev == null || !prev)) {
					transitions.add(new AuthTransition(player.uuid(), player.username(), true));
				} else if (!curr && Boolean.TRUE.equals(prev)) {
					transitions.add(new AuthTransition(player.uuid(), player.username(), false));
				}
			}
		}

		this.lastAuthState.keySet().retainAll(currentlyOnline);
		return transitions;
	}

	public synchronized void clearAuthState(UUID uuid) {
		if (uuid != null) {
			this.lastAuthState.remove(uuid);
		}
	}

	public synchronized void clearAllAuthStates() {
		this.lastAuthState.clear();
	}

	public TargetLookupResult resolveAdminTarget(String rawQuery) {
		if (rawQuery == null || rawQuery.isBlank()) {
			return TargetLookupResult.notFound();
		}
		String trimmed = rawQuery.trim();
		Optional<UUID> parsedUuid = InputSanitizer.tryParseUuid(trimmed);
		if (parsedUuid.isPresent()) {
			return this.store.findByUuid(parsedUuid.get())
					.map(TargetLookupResult::found)
					.orElseGet(TargetLookupResult::notFound);
		}

		List<StreamerRecord> matches = this.store.findAllByUsername(trimmed);
		if (matches.isEmpty()) {
			return TargetLookupResult.notFound();
		}
		if (matches.size() == 1) {
			return TargetLookupResult.found(matches.get(0));
		}
		List<String> uuids = matches.stream()
				.map(r -> r.uuid != null ? r.uuid.toString() : "<unbound:" + r.username + ">")
				.toList();
		return TargetLookupResult.ambiguous(uuids);
	}

	public AllowResult allowPlayer(String rawQuery, Optional<OnlinePlayerAuth> onlinePlayer) {
		if (rawQuery == null || rawQuery.isBlank()) {
			return new AllowResult(AllowStatus.INVALID_INPUT, null, List.of(), false);
		}
		if (onlinePlayer.isPresent() && onlinePlayer.get().authenticated()) {
			OnlinePlayerAuth online = onlinePlayer.get();
			StreamerStore.MutationOutcome<AllowResult> outcome = this.store.mutate(view -> {
				StreamerRecord rec = findByUuid(view.records(), online.uuid());
				if (rec != null) {
					boolean changed = !rec.allowed;
					String norm = StreamerRecord.normalizeUsername(online.username());
					if (!norm.isEmpty() && !norm.equals(rec.username)) {
						rec.username = norm;
						changed = true;
					}
					if (!rec.allowed) {
						rec.allowed = true;
						view.markDirty();
						return new AllowResult(AllowStatus.ALLOWED_NEW, rec.deepCopy(), List.of(), true);
					}
					if (changed) {
						view.markDirty();
					}
					return new AllowResult(AllowStatus.ALREADY_ALLOWED, rec.deepCopy(), List.of(), false);
				}

				List<StreamerRecord> pending = findPendingByUsername(view.records(), online.username());
				if (pending.size() == 1) {
					StreamerRecord p = pending.get(0);
					p.uuid = online.uuid();
					boolean wasAllowed = p.allowed;
					p.allowed = true;
					view.markDirty();
					return new AllowResult(
							wasAllowed ? AllowStatus.ALREADY_ALLOWED : AllowStatus.ALLOWED_NEW,
							p.deepCopy(),
							List.of(),
							!wasAllowed
					);
				}

				StreamerRecord created = new StreamerRecord(online.uuid(), online.username(), true, false);
				view.records().add(created);
				view.markDirty();
				return new AllowResult(AllowStatus.ALLOWED_NEW, created.deepCopy(), List.of(), true);
			});
			return outcome.safeModeBlocked()
					? new AllowResult(AllowStatus.SAFE_MODE_BLOCKED, null, List.of(), false)
					: outcome.value();
		}

		// Offline or unauthenticated target -> look up existing record or create pending uuid:null entry
		Optional<UUID> queryUuid = InputSanitizer.tryParseUuid(rawQuery.trim());
		String normName = StreamerRecord.normalizeUsername(rawQuery);
		StreamerStore.MutationOutcome<AllowResult> outcome = this.store.mutate(view -> {
			if (queryUuid.isPresent()) {
				StreamerRecord rec = findByUuid(view.records(), queryUuid.get());
				if (rec == null) {
					StreamerRecord created = new StreamerRecord(queryUuid.get(), "", true, false);
					view.records().add(created);
					view.markDirty();
					return new AllowResult(AllowStatus.ALLOWED_NEW, created.deepCopy(), List.of(), false);
				}
				if (rec.allowed) {
					return new AllowResult(AllowStatus.ALREADY_ALLOWED, rec.deepCopy(), List.of(), false);
				}
				rec.allowed = true;
				view.markDirty();
				return new AllowResult(AllowStatus.ALLOWED_NEW, rec.deepCopy(), List.of(), false);
			}

			List<StreamerRecord> matches = findAllByUsername(view.records(), normName);
			if (matches.size() > 1) {
				List<String> uuids = matches.stream()
						.map(r -> r.uuid != null ? r.uuid.toString() : "<unbound>")
						.toList();
				return new AllowResult(AllowStatus.AMBIGUOUS, null, uuids, false);
			}
			if (matches.size() == 1) {
				StreamerRecord rec = matches.get(0);
				if (rec.allowed) {
					return new AllowResult(AllowStatus.ALREADY_ALLOWED, rec.deepCopy(), List.of(), false);
				}
				rec.allowed = true;
				view.markDirty();
				return new AllowResult(AllowStatus.ALLOWED_NEW, rec.deepCopy(), List.of(), false);
			}

			StreamerRecord created = new StreamerRecord(null, normName, true, false);
			view.records().add(created);
			view.markDirty();
			return new AllowResult(AllowStatus.ALLOWED_NEW, created.deepCopy(), List.of(), false);
		});
		return outcome.safeModeBlocked()
				? new AllowResult(AllowStatus.SAFE_MODE_BLOCKED, null, List.of(), false)
				: outcome.value();
	}

	public MigrateResult migrateRecord(String sourceQuery, String destQuery) {
		if (sourceQuery == null || sourceQuery.isBlank() || destQuery == null || destQuery.isBlank()) {
			return new MigrateResult(MigrateStatus.SOURCE_NOT_FOUND, null, null, List.of());
		}
		Optional<UUID> sourceUuidOpt = InputSanitizer.tryParseUuid(sourceQuery.trim());
		Optional<UUID> destUuidOpt = InputSanitizer.tryParseUuid(destQuery.trim());

		StreamerStore.MutationOutcome<MigrateResult> outcome = this.store.mutate(view -> {
			List<StreamerRecord> srcMatches = sourceUuidOpt.isPresent()
					? optionalList(findByUuid(view.records(), sourceUuidOpt.get()))
					: findAllByUsername(view.records(), StreamerRecord.normalizeUsername(sourceQuery));
			if (srcMatches.isEmpty()) {
				return new MigrateResult(MigrateStatus.SOURCE_NOT_FOUND, null, null, List.of());
			}
			if (srcMatches.size() > 1) {
				return new MigrateResult(MigrateStatus.SOURCE_AMBIGUOUS, null, null, formatUuids(srcMatches));
			}
			StreamerRecord src = srcMatches.get(0);

			List<StreamerRecord> dstMatches = destUuidOpt.isPresent()
					? optionalList(findByUuid(view.records(), destUuidOpt.get()))
					: findAllByUsername(view.records(), StreamerRecord.normalizeUsername(destQuery));
			if (dstMatches.size() > 1) {
				return new MigrateResult(MigrateStatus.DEST_AMBIGUOUS, null, null, formatUuids(dstMatches));
			}

			if (dstMatches.size() == 1) {
				StreamerRecord dst = dstMatches.get(0);
				if (dst == src) {
					return new MigrateResult(MigrateStatus.SAME_RECORD, src.deepCopy(), dst.deepCopy(), List.of());
				}
				if (dst.hasAnyLinkedAccount()) {
					return new MigrateResult(MigrateStatus.DEST_HAS_ACCOUNTS, src.deepCopy(), dst.deepCopy(), List.of());
				}
				UUID oldSourceUuid = src.uuid;
				dst.allowed = dst.allowed || src.allowed;
				dst.quiet = src.quiet;
				dst.twitch = src.twitch;
				dst.kick = src.kick;
				dst.youtube = src.youtube;
				view.records().remove(src);
				view.markDirty();
				StreamerRecord oldCopy = src.deepCopy();
				oldCopy.uuid = oldSourceUuid;
				return new MigrateResult(MigrateStatus.SUCCESS, oldCopy, dst.deepCopy(), List.of());
			}

			// Destination does not exist yet
			StreamerRecord oldCopy = src.deepCopy();
			if (destUuidOpt.isPresent()) {
				src.uuid = destUuidOpt.get();
			} else {
				src.uuid = null;
				src.username = StreamerRecord.normalizeUsername(destQuery);
			}
			view.markDirty();
			return new MigrateResult(MigrateStatus.SUCCESS, oldCopy, src.deepCopy(), List.of());
		});

		return outcome.safeModeBlocked()
				? new MigrateResult(MigrateStatus.SAFE_MODE_BLOCKED, null, null, List.of())
				: outcome.value();
	}

	public RebindResult rebindRecord(String targetQuery, Optional<OnlinePlayerAuth> onlineAuthenticatedTarget) {
		if (targetQuery == null || targetQuery.isBlank()) {
			return new RebindResult(RebindStatus.NOT_FOUND, null, null, List.of());
		}
		Optional<UUID> targetUuidOpt = InputSanitizer.tryParseUuid(targetQuery.trim());

		StreamerStore.MutationOutcome<RebindResult> outcome = this.store.mutate(view -> {
			List<StreamerRecord> matches = targetUuidOpt.isPresent()
					? optionalList(findByUuid(view.records(), targetUuidOpt.get()))
					: findAllByUsername(view.records(), StreamerRecord.normalizeUsername(targetQuery));
			if (matches.isEmpty()) {
				return new RebindResult(RebindStatus.NOT_FOUND, null, null, List.of());
			}
			if (matches.size() > 1) {
				return new RebindResult(RebindStatus.AMBIGUOUS, null, null, formatUuids(matches));
			}

			StreamerRecord target = matches.get(0);
			UUID previousUuid = target.uuid;

			if (onlineAuthenticatedTarget.isPresent() && onlineAuthenticatedTarget.get().authenticated()) {
				OnlinePlayerAuth online = onlineAuthenticatedTarget.get();
				StreamerRecord collision = findByUuid(view.records(), online.uuid());
				if (collision != null && collision != target) {
					if (collision.hasAnyLinkedAccount()) {
						return new RebindResult(RebindStatus.UUID_CONFLICT, target.deepCopy(), collision.deepCopy(), List.of());
					}
					// Empty collision record can be safely merged into
					collision.allowed = collision.allowed || target.allowed;
					collision.quiet = target.quiet;
					collision.twitch = target.twitch;
					collision.kick = target.kick;
					collision.youtube = target.youtube;
					String norm = StreamerRecord.normalizeUsername(online.username());
					if (!norm.isEmpty()) {
						collision.username = norm;
					}
					view.records().remove(target);
					view.markDirty();
					StreamerRecord oldCopy = target.deepCopy();
					oldCopy.uuid = previousUuid;
					return new RebindResult(RebindStatus.REBOUND_ONLINE, oldCopy, collision.deepCopy(), List.of());
				}

				StreamerRecord oldCopy = target.deepCopy();
				target.uuid = online.uuid();
				String norm = StreamerRecord.normalizeUsername(online.username());
				if (!norm.isEmpty()) {
					target.username = norm;
				}
				view.markDirty();
				return new RebindResult(RebindStatus.REBOUND_ONLINE, oldCopy, target.deepCopy(), List.of());
			}

			// Offline or unauthenticated -> reset uuid to null so next authenticated login binds cleanly
			StreamerRecord oldCopy = target.deepCopy();
			target.uuid = null;
			view.markDirty();
			return new RebindResult(RebindStatus.RESET_TO_NULL, oldCopy, target.deepCopy(), List.of());
		});

		return outcome.safeModeBlocked()
				? new RebindResult(RebindStatus.SAFE_MODE_BLOCKED, null, null, List.of())
				: outcome.value();
	}

	private static StreamerRecord findByUuid(List<StreamerRecord> records, UUID uuid) {
		for (StreamerRecord rec : records) {
			if (uuid.equals(rec.uuid)) {
				return rec;
			}
		}
		return null;
	}

	private static List<StreamerRecord> findAllByUsername(List<StreamerRecord> records, String normName) {
		List<StreamerRecord> matches = new ArrayList<>();
		if (normName == null || normName.isEmpty()) {
			return matches;
		}
		for (StreamerRecord rec : records) {
			if (normName.equals(rec.username)) {
				matches.add(rec);
			}
		}
		return matches;
	}

	private static List<StreamerRecord> findPendingByUsername(List<StreamerRecord> records, String username) {
		String normName = StreamerRecord.normalizeUsername(username);
		List<StreamerRecord> matches = new ArrayList<>();
		if (normName.isEmpty()) {
			return matches;
		}
		for (StreamerRecord rec : records) {
			if (rec.uuid == null && normName.equals(rec.username)) {
				matches.add(rec);
			}
		}
		return matches;
	}

	private static List<StreamerRecord> optionalList(StreamerRecord rec) {
		return rec == null ? List.of() : List.of(rec);
	}

	private static List<String> formatUuids(List<StreamerRecord> matches) {
		return matches.stream()
				.map(r -> r.uuid != null ? r.uuid.toString() : "<unbound:" + r.username + ">")
				.toList();
	}

	public record OnlinePlayerAuth(UUID uuid, String username, boolean authenticated) {
	}

	public record AuthTransition(UUID uuid, String username, boolean becameAuthenticated) {
	}

	public enum LookupStatus {
		FOUND,
		NOT_FOUND,
		AMBIGUOUS
	}

	public record TargetLookupResult(LookupStatus status, StreamerRecord record, List<String> ambiguousUuids) {
		public static TargetLookupResult found(StreamerRecord record) {
			return new TargetLookupResult(LookupStatus.FOUND, record, List.of());
		}

		public static TargetLookupResult notFound() {
			return new TargetLookupResult(LookupStatus.NOT_FOUND, null, List.of());
		}

		public static TargetLookupResult ambiguous(List<String> uuids) {
			return new TargetLookupResult(LookupStatus.AMBIGUOUS, null, List.copyOf(uuids));
		}
	}

	public enum AllowStatus {
		ALLOWED_NEW,
		ALREADY_ALLOWED,
		AMBIGUOUS,
		INVALID_INPUT,
		SAFE_MODE_BLOCKED
	}

	public record AllowResult(
			AllowStatus status,
			StreamerRecord record,
			List<String> ambiguousUuids,
			boolean boundOnlineUuid
	) {
	}

	public enum MigrateStatus {
		SUCCESS,
		SOURCE_NOT_FOUND,
		SOURCE_AMBIGUOUS,
		DEST_AMBIGUOUS,
		SAME_RECORD,
		DEST_HAS_ACCOUNTS,
		SAFE_MODE_BLOCKED
	}

	public record MigrateResult(
			MigrateStatus status,
			StreamerRecord previousSource,
			StreamerRecord updatedDestination,
			List<String> ambiguousUuids
	) {
	}

	public enum RebindStatus {
		REBOUND_ONLINE,
		RESET_TO_NULL,
		NOT_FOUND,
		AMBIGUOUS,
		UUID_CONFLICT,
		SAFE_MODE_BLOCKED
	}

	public record RebindResult(
			RebindStatus status,
			StreamerRecord previousRecord,
			StreamerRecord updatedRecord,
			List<String> ambiguousUuids
	) {
	}
}
