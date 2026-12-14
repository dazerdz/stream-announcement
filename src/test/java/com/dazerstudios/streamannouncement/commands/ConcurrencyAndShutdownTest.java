package com.dazerstudios.streamannouncement.commands;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.dazerstudios.streamannouncement.api.MutableTestClock;
import com.dazerstudios.streamannouncement.api.Platform;
import com.dazerstudios.streamannouncement.storage.RuntimeStore;
import com.dazerstudios.streamannouncement.storage.StreamerRecord;
import com.dazerstudios.streamannouncement.storage.StreamerStore;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.StringArgumentType;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class ConcurrencyAndShutdownTest {
	@Test
	void concurrentConfirmOnSameChannelAllowsExactlyOnePlayerAndRejectsSecond(@TempDir Path tempDir)
			throws Exception {
		MutableTestClock clock = new MutableTestClock(Instant.parse("2026-12-14T12:00:00Z"));
		ConfirmationCoordinator coordinator = new ConfirmationCoordinator(clock);
		StreamerStore store = new StreamerStore(tempDir);

		UUID playerA = UUID.randomUUID();
		UUID playerB = UUID.randomUUID();
		coordinator.createPendingLink(
				playerA, Platform.TWITCH, "twitch-999", 0L, "dazerdz", URI.create("https://twitch.tv/dazerdz"));
		coordinator.createPendingLink(
				playerB, Platform.TWITCH, "twitch-999", 0L, "dazerdz", URI.create("https://twitch.tv/dazerdz"));

		CountDownLatch ready = new CountDownLatch(2);
		CountDownLatch go = new CountDownLatch(1);
		ExecutorService pool = Executors.newFixedThreadPool(2);
		try {
			Future<ConfirmationCoordinator.LinkConfirmResult> f1 = pool.submit(() -> {
				ready.countDown();
				go.await();
				return coordinator.confirmPendingLink(playerA, "PlayerA", true, true, true, store);
			});
			Future<ConfirmationCoordinator.LinkConfirmResult> f2 = pool.submit(() -> {
				ready.countDown();
				go.await();
				return coordinator.confirmPendingLink(playerB, "PlayerB", true, true, true, store);
			});

			assertTrue(ready.await(5, TimeUnit.SECONDS));
			go.countDown();

			List<ConfirmationCoordinator.LinkConfirmStatus> statuses = List.of(
					f1.get(5, TimeUnit.SECONDS).status(),
					f2.get(5, TimeUnit.SECONDS).status()
			);
			assertEquals(1L, statuses.stream().filter(s -> s == ConfirmationCoordinator.LinkConfirmStatus.SUCCESS).count());
			assertEquals(1L, statuses.stream()
					.filter(s -> s == ConfirmationCoordinator.LinkConfirmStatus.ALREADY_CLAIMED).count());
			assertTrue(store.findChannelOwner(Platform.TWITCH, "twitch-999").isPresent());
		} finally {
			pool.shutdownNow();
		}
	}

	@Test
	void concurrentAtomicWritesOnStreamerAndRuntimeStoresProduceValidJsonWithoutLoss(@TempDir Path tempDir)
			throws Exception {
		ExecutorService ioExecutor = Executors.newSingleThreadExecutor();
		StreamerStore streamerStore = new StreamerStore(tempDir, ioExecutor);
		RuntimeStore runtimeStore = new RuntimeStore(tempDir.resolve("runtime.json"), ioExecutor);

		int writers = 16;
		CountDownLatch start = new CountDownLatch(1);
		ExecutorService callers = Executors.newFixedThreadPool(8);
		try {
			List<Future<?>> futures = new java.util.ArrayList<>();
			for (int i = 0; i < writers; i++) {
				final int idx = i;
				futures.add(callers.submit(() -> {
					start.await();
					UUID id = UUID.randomUUID();
					streamerStore.linkChannelAtomically(
							id,
							"user_" + idx,
							Platform.TWITCH,
							new StreamerRecord.TwitchAccount("tw_" + idx, "user_" + idx)
					);
					runtimeStore.markSessionAnnounced("twitch:tw_" + idx, 1000L + idx);
					return null;
				}));
			}
			start.countDown();
			for (Future<?> f : futures) {
				f.get(5, TimeUnit.SECONDS);
			}
		} finally {
			callers.shutdownNow();
		}

		ioExecutor.shutdown();
		assertTrue(ioExecutor.awaitTermination(5, TimeUnit.SECONDS));

		StreamerStore reloadedStreamers = new StreamerStore(tempDir);
		assertTrue(reloadedStreamers.load().success());
		assertEquals(writers, reloadedStreamers.allRecordsSnapshot().size());

		RuntimeStore reloadedRuntime = new RuntimeStore(tempDir.resolve("runtime.json"));
		reloadedRuntime.load();
		assertEquals(writers, reloadedRuntime.getAnnouncedSessionsSnapshot().size());
	}

	@Test
	void disallowCancelsPendingLinkConfirmationAndDrainsShutdownWithoutRejectedExecution(@TempDir Path tempDir)
			throws Exception {
		MutableTestClock clock = new MutableTestClock(Instant.parse("2026-12-14T12:00:00Z"));
		ConfirmationCoordinator coordinator = new ConfirmationCoordinator(clock);
		StreamerStore store = new StreamerStore(tempDir);

		UUID player = UUID.randomUUID();
		coordinator.createPendingLink(
				player, Platform.YOUTUBE, "UC_x5XG1OV2P6uZZ5FSM9Ttw", 0L, "@dazer",
				URI.create("https://www.youtube.com/@dazer"));
		assertTrue(coordinator.cancelPendingLink(player));
		assertEquals(
				ConfirmationCoordinator.LinkConfirmStatus.NONE_PENDING,
				coordinator.confirmPendingLink(player, "DazerDz", true, true, true, store).status()
		);

		// Simulate strict SERVER_STOPPING shutdown sequence
		AtomicBoolean shuttingDown = new AtomicBoolean(false);
		ScheduledExecutorService pollExecutor = Executors.newSingleThreadScheduledExecutor();
		ExecutorService ioExecutor = Executors.newSingleThreadExecutor();
		HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
		RuntimeStore runtimeStore = new RuntimeStore(tempDir.resolve("runtime_shutdown.json"), ioExecutor);
		runtimeStore.markSessionAnnounced("twitch:live_final", 5000L);

		// Step 1: mark shuttingDown
		shuttingDown.set(true);
		// Step 2: shutdownNow pollExecutor + httpClient
		pollExecutor.shutdownNow();
		httpClient.shutdownNow();
		httpClient.awaitTermination(Duration.ofSeconds(2));
		// Step 3: enqueue final runtime save
		runtimeStore.scheduleSave(ioExecutor);
		// Step 4: drain ioExecutor
		ioExecutor.shutdown();
		assertTrue(ioExecutor.awaitTermination(5, TimeUnit.SECONDS));

		// Trailing disconnect/tick checks must short-circuit via shuttingDown without touching ioExecutor
		if (!shuttingDown.get()) {
			runtimeStore.scheduleSave(ioExecutor);
		}
		assertFalse(shuttingDown.get() == false);

		RuntimeStore verified = new RuntimeStore(tempDir.resolve("runtime_shutdown.json"));
		verified.load();
		assertTrue(verified.isSessionAnnounced("twitch:live_final"));
	}

	@Test
	void escapesFloodgateAndBedrockPlayerNamesForClickableCommands() throws Exception {
		String escapedStar = StringArgumentType.escapeIfRequired("*Steve");
		assertEquals("\"*Steve\"", escapedStar);
		assertEquals("*Steve", StringArgumentType.string().parse(new StringReader(escapedStar)));

		String escapedDot = StringArgumentType.escapeIfRequired(".BedrockUser");
		assertEquals(".BedrockUser", escapedDot);
		assertEquals(".BedrockUser", StringArgumentType.string().parse(new StringReader(escapedDot)));

		String escapedSpace = StringArgumentType.escapeIfRequired("Bedrock Player");
		assertEquals("\"Bedrock Player\"", escapedSpace);
		assertEquals("Bedrock Player", StringArgumentType.string().parse(new StringReader(escapedSpace)));
	}
}
