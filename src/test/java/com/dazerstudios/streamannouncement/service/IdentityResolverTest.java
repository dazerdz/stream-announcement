package com.dazerstudios.streamannouncement.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.dazerstudios.streamannouncement.api.Platform;
import com.dazerstudios.streamannouncement.storage.StreamerRecord;
import com.dazerstudios.streamannouncement.storage.StreamerStore;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class IdentityResolverTest {
	@Test
	void bindsPendingRecordOnlyWhenAuthenticatedSyncsRenamedNickAndBlocksCrossUuidHijack(@TempDir Path tempDir) {
		StreamerStore store = new StreamerStore(tempDir);
		IdentityResolver resolver = new IdentityResolver(store);

		// /stream allow *FloodgateUser (offline/unauthenticated -> uuid: null)
		IdentityResolver.AllowResult allow = resolver.allowPlayer("*FloodgateUser", Optional.empty());
		assertEquals(IdentityResolver.AllowStatus.ALLOWED_NEW, allow.status());
		assertNull(allow.record().uuid);
		assertEquals("*floodgateuser", allow.record().username);

		UUID realUuid = UUID.randomUUID();
		// Unauthenticated player during EasyAuth kick-timeout must NOT bind or resolve
		assertTrue(resolver.resolveOrBindAuthenticatedPlayer(realUuid, "*FloodgateUser", false, "auto").isEmpty());
		assertNull(store.findAllByUsername("*floodgateuser").get(0).uuid);

		// Deferred binding upon completing login
		Optional<StreamerRecord> bound = resolver.resolveOrBindAuthenticatedPlayer(
				realUuid, "*FloodgateUser", true, "auto");
		assertTrue(bound.isPresent());
		assertEquals(realUuid, bound.get().uuid);

		// Nick rename with same UUID automatically updates username
		Optional<StreamerRecord> renamed = resolver.resolveOrBindAuthenticatedPlayer(
				realUuid, "*RenamedUser", true, "auto");
		assertTrue(renamed.isPresent());
		assertEquals("*renameduser", renamed.get().username);

		// Different UUID claiming the same nick must NOT hijack the existing record
		UUID impostorUuid = UUID.randomUUID();
		assertTrue(resolver.resolveOrBindAuthenticatedPlayer(
				impostorUuid, "*RenamedUser", true, "auto").isEmpty());
		assertEquals(realUuid, store.findAllByUsername("*renameduser").get(0).uuid);
	}

	@Test
	void observesLoginAndLogoutEvenWhenAllOnlinePlayersWerePreviouslyAuthenticated(@TempDir Path tempDir) {
		StreamerStore store = new StreamerStore(tempDir);
		IdentityResolver resolver = new IdentityResolver(store);

		UUID u1 = UUID.randomUUID();
		UUID u2 = UUID.randomUUID();

		// 100% authenticated on first poll -> login transitions emitted
		List<IdentityResolver.AuthTransition> first = resolver.observeAuthTransitions(List.of(
				new IdentityResolver.OnlinePlayerAuth(u1, "Alice", true),
				new IdentityResolver.OnlinePlayerAuth(u2, "Bob", true)
		));
		assertEquals(2, first.size());
		assertTrue(first.stream().allMatch(IdentityResolver.AuthTransition::becameAuthenticated));

		// Steady state -> no transitions
		assertTrue(resolver.observeAuthTransitions(List.of(
				new IdentityResolver.OnlinePlayerAuth(u1, "Alice", true),
				new IdentityResolver.OnlinePlayerAuth(u2, "Bob", true)
		)).isEmpty());

		// Bob runs /logout (true -> false) while Alice remains authenticated
		List<IdentityResolver.AuthTransition> logout = resolver.observeAuthTransitions(List.of(
				new IdentityResolver.OnlinePlayerAuth(u1, "Alice", true),
				new IdentityResolver.OnlinePlayerAuth(u2, "Bob", false)
		));
		assertEquals(1, logout.size());
		assertEquals(u2, logout.get(0).uuid());
		assertFalse(logout.get(0).becameAuthenticated());
	}

	@Test
	void handlesAmbiguousUsernamesMigrationCollisionsAndRebind(@TempDir Path tempDir) {
		StreamerStore store = new StreamerStore(tempDir);
		IdentityResolver resolver = new IdentityResolver(store);

		UUID uuidA = UUID.randomUUID();
		UUID uuidB = UUID.randomUUID();
		UUID uuidC = UUID.randomUUID();

		store.mutate(view -> {
			StreamerRecord a = new StreamerRecord(uuidA, "DazerDz", true, false);
			a.twitch = new StreamerRecord.TwitchAccount("101", "dazerdz");
			StreamerRecord b = new StreamerRecord(uuidB, "DazerDz", true, false);
			StreamerRecord c = new StreamerRecord(uuidC, "OtherNick", true, false);
			c.kick = new StreamerRecord.KickAccount(202L, "other-kick");
			view.records().addAll(List.of(a, b, c));
			view.markDirty();
			return null;
		});

		// Repeated username rejects ambiguously listing UUIDs
		IdentityResolver.TargetLookupResult amb = resolver.resolveAdminTarget("DazerDz");
		assertEquals(IdentityResolver.LookupStatus.AMBIGUOUS, amb.status());
		assertEquals(2, amb.ambiguousUuids().size());

		// Migrating A -> C fails because C already has linked accounts
		IdentityResolver.MigrateResult blocked = resolver.migrateRecord(uuidA.toString(), uuidC.toString());
		assertEquals(IdentityResolver.MigrateStatus.DEST_HAS_ACCOUNTS, blocked.status());

		// Migrating A -> B succeeds because B has no linked accounts
		IdentityResolver.MigrateResult merged = resolver.migrateRecord(uuidA.toString(), uuidB.toString());
		assertEquals(IdentityResolver.MigrateStatus.SUCCESS, merged.status());
		assertTrue(store.findByUuid(uuidA).isEmpty());
		assertEquals("101", store.findByUuid(uuidB).orElseThrow().twitch.userId());

		// Rebinding B onto online uuidC fails with UUID_CONFLICT because C has Kick linked
		IdentityResolver.RebindResult conflict = resolver.rebindRecord(
				uuidB.toString(),
				Optional.of(new IdentityResolver.OnlinePlayerAuth(uuidC, "OtherNick", true))
		);
		assertEquals(IdentityResolver.RebindStatus.UUID_CONFLICT, conflict.status());

		// Rebinding offline resets UUID to null
		IdentityResolver.RebindResult reset = resolver.rebindRecord(uuidB.toString(), Optional.empty());
		assertEquals(IdentityResolver.RebindStatus.RESET_TO_NULL, reset.status());
		assertNull(reset.updatedRecord().uuid);
	}
}
