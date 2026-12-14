package com.dazerstudios.streamannouncement.api.youtube;

import com.dazerstudios.streamannouncement.api.ChannelLookupResult;
import com.dazerstudios.streamannouncement.api.Platform;
import com.dazerstudios.streamannouncement.api.RateLimitParser;
import com.dazerstudios.streamannouncement.api.StreamCheckResult;
import com.dazerstudios.streamannouncement.api.StreamPollStatus;
import com.dazerstudios.streamannouncement.config.ConfigData;
import com.dazerstudios.streamannouncement.config.ResolvedCredentials;
import com.dazerstudios.streamannouncement.util.InputSanitizer;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.DoubleSupplier;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Hybrid YouTube client supporting zero-quota {@code /live} scraping with automatic fallback
 * to official YouTube Data API v3 ({@code UULV}/{@code UU} + {@code videos.list} without {@code search.list}),
 * pinned active {@code videoId} monitoring, Premiere exclusion, and {@code 403 quotaExceeded} recovery.
 */
public final class YouTubeClient {
	private static final Logger LOGGER = LoggerFactory.getLogger("StreamAnnouncement/YouTube");
	public static final URI DEFAULT_API_BASE = URI.create("https://www.googleapis.com/youtube/v3");
	public static final URI DEFAULT_WEB_BASE = URI.create("https://www.youtube.com");
	public static final Duration DEFAULT_SCRAPE_BACKOFF = Duration.ofMinutes(45);
	public static final ZoneId QUOTA_RESET_ZONE = ZoneId.of("America/Los_Angeles");
	private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(8);
	private static final int MAX_VIDEOS_BATCH = 50;

	private final URI apiBase;
	private final URI webBase;
	private final HttpClient httpClient;
	private final Clock clock;
	private final Supplier<ConfigData.YouTubeConfig> configSupplier;
	private final Supplier<ResolvedCredentials> credentialsSupplier;
	private final Duration scrapeBackoffDuration;
	private final DoubleSupplier jitterRandom;

	private volatile Instant scrapeBlockedUntil = Instant.EPOCH;
	private volatile Instant apiQuotaBlockedUntil = Instant.EPOCH;
	private volatile Instant apiRateLimitedUntil = Instant.EPOCH;
	private final AtomicInteger consecutiveApi429s = new AtomicInteger(0);
	private final AtomicBoolean loggedScrapeBlockWarning = new AtomicBoolean(false);
	private final AtomicBoolean loggedQuotaWarning = new AtomicBoolean(false);
	private final AtomicBoolean loggedNoKeyScrapeWarning = new AtomicBoolean(false);

	public YouTubeClient(
			HttpClient httpClient,
			Clock clock,
			Supplier<ConfigData.YouTubeConfig> configSupplier,
			Supplier<ResolvedCredentials> credentialsSupplier
	) {
		this(DEFAULT_API_BASE, DEFAULT_WEB_BASE, httpClient, clock, configSupplier, credentialsSupplier,
				DEFAULT_SCRAPE_BACKOFF, Math::random);
	}

	public YouTubeClient(
			URI apiBase,
			URI webBase,
			HttpClient httpClient,
			Clock clock,
			Supplier<ConfigData.YouTubeConfig> configSupplier,
			Supplier<ResolvedCredentials> credentialsSupplier,
			Duration scrapeBackoffDuration,
			DoubleSupplier jitterRandom
	) {
		this.apiBase = Objects.requireNonNull(apiBase, "apiBase");
		this.webBase = Objects.requireNonNull(webBase, "webBase");
		this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
		this.clock = clock != null ? clock : Clock.systemUTC();
		this.configSupplier = Objects.requireNonNull(configSupplier, "configSupplier");
		this.credentialsSupplier = Objects.requireNonNull(credentialsSupplier, "credentialsSupplier");
		this.scrapeBackoffDuration = scrapeBackoffDuration != null ? scrapeBackoffDuration : DEFAULT_SCRAPE_BACKOFF;
		this.jitterRandom = jitterRandom != null ? jitterRandom : Math::random;
	}

	public void resetState() {
		this.scrapeBlockedUntil = Instant.EPOCH;
		this.apiQuotaBlockedUntil = Instant.EPOCH;
		this.apiRateLimitedUntil = Instant.EPOCH;
		this.consecutiveApi429s.set(0);
		this.loggedScrapeBlockWarning.set(false);
		this.loggedQuotaWarning.set(false);
		this.loggedNoKeyScrapeWarning.set(false);
	}

	public boolean isScrapeInBackoff() {
		return this.clock.instant().isBefore(this.scrapeBlockedUntil);
	}

	public boolean isApiQuotaBlocked() {
		return this.clock.instant().isBefore(this.apiQuotaBlockedUntil);
	}

	public CompletableFuture<ChannelLookupResult> lookupChannel(String rawInput) {
		if (rawInput == null || rawInput.isBlank()) {
			return CompletableFuture.completedFuture(
					ChannelLookupResult.notFound(Platform.YOUTUBE, "Invalid YouTube channel format"));
		}
		String trimmed = rawInput.trim();
		boolean isChannelId = InputSanitizer.isValidYouTubeChannelId(trimmed);
		Optional<String> handleOpt = isChannelId
				? Optional.empty()
				: InputSanitizer.normalizeYouTubeHandle(trimmed);
		if (!isChannelId && handleOpt.isEmpty()) {
			return CompletableFuture.completedFuture(
					ChannelLookupResult.notFound(Platform.YOUTUBE, "Invalid YouTube channel ID or @handle"));
		}

		String mode = effectiveMode();
		String apiKey = currentApiKey();
		boolean canUseApi = !apiKey.isEmpty() && !"scrape".equals(mode) && !isApiQuotaBlocked() && !isApiRateLimited();

		if (canUseApi) {
			return lookupViaApi(isChannelId ? trimmed : null, handleOpt.orElse(null), apiKey);
		}
		if ("api".equals(mode)) {
			return CompletableFuture.completedFuture(
					ChannelLookupResult.apiError(Platform.YOUTUBE, "YouTube API key missing or temporarily blocked"));
		}
		return lookupViaScrape(isChannelId ? trimmed : null, handleOpt.orElse(null));
	}

	public CompletableFuture<Map<String, StreamCheckResult>> checkStreamsBatch(List<YouTubePollTarget> targets) {
		if (targets == null || targets.isEmpty()) {
			return CompletableFuture.completedFuture(Map.of());
		}

		List<YouTubePollTarget> validTargets = new ArrayList<>();
		for (YouTubePollTarget target : targets) {
			if (target != null && InputSanitizer.isValidYouTubeChannelId(target.channelId())) {
				validTargets.add(target);
			}
		}
		if (validTargets.isEmpty()) {
			return CompletableFuture.completedFuture(Map.of());
		}

		String mode = effectiveMode();
		String apiKey = currentApiKey();
		boolean hasApiKey = !apiKey.isEmpty();

		if ("scrape".equals(mode) || ("hybrid".equals(mode) && !hasApiKey)) {
			return scrapeTargets(validTargets, false);
		}
		if ("api".equals(mode)) {
			if (!hasApiKey) {
				return CompletableFuture.completedFuture(allUnknown(validTargets));
			}
			return checkStreamsViaApi(validTargets, apiKey, Set.of());
		}

		// Hybrid mode with API key configured
		if (isApiQuotaBlocked() || isApiRateLimited()) {
			if (!isScrapeInBackoff()) {
				return scrapeTargets(validTargets, false);
			}
			return CompletableFuture.completedFuture(allUnknown(validTargets));
		}

		if (isScrapeInBackoff()) {
			return checkStreamsViaApi(validTargets, apiKey, Set.of());
		}

		return scrapeTargets(validTargets, true).thenCompose(scrapeResults -> {
			List<YouTubePollTarget> degradedTargets = new ArrayList<>();
			for (YouTubePollTarget target : validTargets) {
				StreamCheckResult res = scrapeResults.get(target.channelId());
				if (res == null || res.status() == StreamPollStatus.UNKNOWN) {
					degradedTargets.add(target);
				}
			}
			if (degradedTargets.isEmpty()) {
				return CompletableFuture.completedFuture(scrapeResults);
			}

			markScrapeBlocked();
			return checkStreamsViaApi(degradedTargets, apiKey, Set.of())
					.thenApply(apiResults -> {
						Map<String, StreamCheckResult> merged = new LinkedHashMap<>(scrapeResults);
						merged.putAll(apiResults);
						return merged;
					});
		});
	}

	private CompletableFuture<ChannelLookupResult> lookupViaApi(String channelId, String handle, String apiKey) {
		String queryParam = channelId != null
				? "id=" + urlEncode(channelId)
				: "forHandle=" + urlEncode(handle.startsWith("@") ? handle.substring(1) : handle);
		URI uri = URI.create(stripTrailingSlash(this.apiBase.toString())
				+ "/channels?part=id,snippet&" + queryParam + "&key=" + urlEncode(apiKey));

		HttpRequest request = HttpRequest.newBuilder(uri)
				.timeout(REQUEST_TIMEOUT)
				.header("Accept", "application/json")
				.GET()
				.build();

		return this.httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
				.thenApply(response -> parseApiChannelLookup(response, handle))
				.exceptionally(ex -> {
					LOGGER.warn("YouTube channels.list lookup failed: {}", ex.getMessage());
					return ChannelLookupResult.apiError(Platform.YOUTUBE, "YouTube API request failed");
				});
	}

	private ChannelLookupResult parseApiChannelLookup(HttpResponse<String> response, String requestedHandle) {
		int status = response.statusCode();
		if (status != 200) {
			handleApiErrorStatus(status, response);
			return ChannelLookupResult.apiError(Platform.YOUTUBE, "YouTube API HTTP " + status);
		}
		this.consecutiveApi429s.set(0);
		try {
			JsonObject root = JsonParser.parseString(response.body()).getAsJsonObject();
			JsonArray items = root.has("items") && root.get("items").isJsonArray()
					? root.getAsJsonArray("items")
					: null;
			if (items == null || items.isEmpty()) {
				return ChannelLookupResult.notFound(Platform.YOUTUBE, "Channel not found");
			}
			JsonObject item = items.get(0).getAsJsonObject();
			String resolvedId = getString(item, "id");
			if (!InputSanitizer.isValidYouTubeChannelId(resolvedId)) {
				return ChannelLookupResult.apiError(Platform.YOUTUBE, "Invalid channelId returned by API");
			}
			String resolvedHandle = null;
			if (item.has("snippet") && item.get("snippet").isJsonObject()) {
				String customUrl = getString(item.getAsJsonObject("snippet"), "customUrl");
				resolvedHandle = InputSanitizer.normalizeYouTubeHandle(customUrl).orElse(null);
			}
			if (resolvedHandle == null && requestedHandle != null) {
				resolvedHandle = InputSanitizer.normalizeYouTubeHandle(requestedHandle).orElse(null);
			}
			String display = resolvedHandle != null ? resolvedHandle : resolvedId;
			URI profileUrl = resolvedHandle != null
					? InputSanitizer.buildYouTubeHandleUrl(resolvedHandle)
							.orElse(InputSanitizer.buildYouTubeChannelUrl(resolvedId).orElse(null))
					: InputSanitizer.buildYouTubeChannelUrl(resolvedId).orElse(null);
			return ChannelLookupResult.found(Platform.YOUTUBE, resolvedId, 0L, display, profileUrl);
		} catch (JsonParseException | IllegalStateException e) {
			return ChannelLookupResult.apiError(Platform.YOUTUBE, "Malformed YouTube channels.list response");
		}
	}

	private CompletableFuture<ChannelLookupResult> lookupViaScrape(String channelId, String handle) {
		URI uri = channelId != null
				? URI.create(stripTrailingSlash(this.webBase.toString()) + "/channel/" + channelId)
				: URI.create(stripTrailingSlash(this.webBase.toString()) + "/" + handle);

		return fetchLimitedHtml(uri).thenApply(fetch -> {
			if (!fetch.ok()) {
				warnDatacenterScrapeBlockOnce();
				return ChannelLookupResult.apiError(Platform.YOUTUBE, "YouTube HTTP " + fetch.statusCode());
			}
			YouTubeHtmlParser.ScrapeChannelLookup parsed =
					YouTubeHtmlParser.parseChannelPage(fetch.body(), fetch.truncated());
			return switch (parsed.status()) {
				case FOUND -> {
					String resolvedHandle = parsed.handle() != null ? parsed.handle() : handle;
					String display = resolvedHandle != null ? resolvedHandle : parsed.channelId();
					URI profileUrl = resolvedHandle != null
							? InputSanitizer.buildYouTubeHandleUrl(resolvedHandle)
									.orElse(InputSanitizer.buildYouTubeChannelUrl(parsed.channelId()).orElse(null))
							: InputSanitizer.buildYouTubeChannelUrl(parsed.channelId()).orElse(null);
					yield ChannelLookupResult.found(Platform.YOUTUBE, parsed.channelId(), 0L, display, profileUrl);
				}
				case NOT_FOUND -> ChannelLookupResult.notFound(Platform.YOUTUBE, "Channel not found");
				case BLOCKED_UNKNOWN -> {
					warnDatacenterScrapeBlockOnce();
					yield ChannelLookupResult.apiError(Platform.YOUTUBE, "YouTube scraping blocked or unreadable");
				}
			};
		}).exceptionally(ex -> {
			warnDatacenterScrapeBlockOnce();
			return ChannelLookupResult.apiError(Platform.YOUTUBE, "YouTube scrape failed");
		});
	}

	private CompletableFuture<Map<String, StreamCheckResult>> scrapeTargets(
			List<YouTubePollTarget> targets,
			boolean suppressNoKeyWarning
	) {
		List<CompletableFuture<Map.Entry<String, StreamCheckResult>>> futures = new ArrayList<>(targets.size());
		for (YouTubePollTarget target : targets) {
			URI liveUri = URI.create(stripTrailingSlash(this.webBase.toString())
					+ "/channel/" + target.channelId() + "/live");
			CompletableFuture<Map.Entry<String, StreamCheckResult>> f = fetchLimitedHtml(liveUri)
					.thenApply(fetch -> {
						if (!fetch.ok()) {
							if (!suppressNoKeyWarning) {
								warnDatacenterScrapeBlockOnce();
							}
							return Map.entry(target.channelId(),
									StreamCheckResult.unknown(Platform.YOUTUBE, target.channelId()));
						}
						StreamCheckResult result = YouTubeHtmlParser.parseLivePage(
								target.channelId(), fetch.body(), fetch.truncated());
						if (result.status() == StreamPollStatus.UNKNOWN && !suppressNoKeyWarning) {
							warnDatacenterScrapeBlockOnce();
						}
						return Map.entry(target.channelId(), result);
					})
					.exceptionally(ex -> {
						if (!suppressNoKeyWarning) {
							warnDatacenterScrapeBlockOnce();
						}
						return Map.entry(target.channelId(),
								StreamCheckResult.unknown(Platform.YOUTUBE, target.channelId()));
					});
			futures.add(f);
		}
		return CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new))
				.thenApply(ignored -> {
					Map<String, StreamCheckResult> map = new LinkedHashMap<>();
					for (CompletableFuture<Map.Entry<String, StreamCheckResult>> f : futures) {
						Map.Entry<String, StreamCheckResult> entry = f.join();
						map.put(entry.getKey(), entry.getValue());
					}
					return map;
				});
	}

	private CompletableFuture<Map<String, StreamCheckResult>> checkStreamsViaApi(
			List<YouTubePollTarget> targets,
			String apiKey,
			Set<String> alreadyEndedVideoChannels
	) {
		if (isApiQuotaBlocked() || isApiRateLimited()) {
			return CompletableFuture.completedFuture(allUnknown(targets));
		}

		List<YouTubePollTarget> pinnedTargets = new ArrayList<>();
		List<YouTubePollTarget> discoveryTargets = new ArrayList<>();
		for (YouTubePollTarget target : targets) {
			if (InputSanitizer.isValidYouTubeVideoId(target.pinnedActiveVideoId())) {
				pinnedTargets.add(target);
			} else {
				discoveryTargets.add(target);
			}
		}

		if (pinnedTargets.isEmpty()) {
			return discoverStreamsViaPlaylists(discoveryTargets, apiKey, alreadyEndedVideoChannels);
		}

		List<String> pinnedVideoIds = pinnedTargets.stream()
				.map(YouTubePollTarget::pinnedActiveVideoId)
				.distinct()
				.toList();

		return fetchVideosDetailsBatch(pinnedVideoIds, apiKey).thenCompose(batchOutcome -> {
			if (!batchOutcome.ok()) {
				return CompletableFuture.completedFuture(allUnknown(targets));
			}

			Map<String, StreamCheckResult> resolved = new LinkedHashMap<>();
			List<YouTubePollTarget> releasedToDiscovery = new ArrayList<>(discoveryTargets);
			Set<String> endedVideoChannels = new LinkedHashSet<>(alreadyEndedVideoChannels);

			for (YouTubePollTarget target : pinnedTargets) {
				VideoDetails details = batchOutcome.videos().get(target.pinnedActiveVideoId());
				if (details != null && details.isLiveNonPremiere()) {
					resolved.put(target.channelId(), toLiveResult(target.channelId(), details));
				} else {
					// Pinned video ended (or is missing/not live): release pin and rediscover via UULV/UU now
					releasedToDiscovery.add(new YouTubePollTarget(target.channelId(), target.handle(), null));
					endedVideoChannels.add(target.channelId());
				}
			}

			if (releasedToDiscovery.isEmpty()) {
				return CompletableFuture.completedFuture(resolved);
			}

			return discoverStreamsViaPlaylists(releasedToDiscovery, apiKey, endedVideoChannels)
					.thenApply(discovered -> {
						resolved.putAll(discovered);
						return resolved;
					});
		});
	}

	private CompletableFuture<Map<String, StreamCheckResult>> discoverStreamsViaPlaylists(
			List<YouTubePollTarget> targets,
			String apiKey,
			Set<String> endedVideoChannels
	) {
		if (targets.isEmpty()) {
			return CompletableFuture.completedFuture(Map.of());
		}
		if (isApiQuotaBlocked() || isApiRateLimited()) {
			return CompletableFuture.completedFuture(allUnknown(targets));
		}

		List<CompletableFuture<PlaylistLookupOutcome>> playlistFutures = new ArrayList<>(targets.size());
		for (YouTubePollTarget target : targets) {
			playlistFutures.add(fetchChannelCandidateVideoIds(target.channelId(), apiKey));
		}

		return CompletableFuture.allOf(playlistFutures.toArray(CompletableFuture[]::new)).thenCompose(ignored -> {
			Map<String, StreamCheckResult> finalResults = new LinkedHashMap<>();
			Map<String, List<String>> candidatesByChannel = new LinkedHashMap<>();
			Set<String> allCandidateVideoIds = new LinkedHashSet<>();

			for (PlaylistLookupOutcome outcome : playlistFutures.stream().map(CompletableFuture::join).toList()) {
				if (!outcome.ok()) {
					finalResults.put(outcome.channelId(),
							StreamCheckResult.unknown(Platform.YOUTUBE, outcome.channelId()));
				} else if (outcome.videoIds().isEmpty()) {
					finalResults.put(outcome.channelId(), offlineResult(outcome.channelId(), endedVideoChannels));
				} else {
					candidatesByChannel.put(outcome.channelId(), outcome.videoIds());
					allCandidateVideoIds.addAll(outcome.videoIds());
				}
			}

			if (allCandidateVideoIds.isEmpty()) {
				return CompletableFuture.completedFuture(finalResults);
			}

			return fetchVideosDetailsBatch(new ArrayList<>(allCandidateVideoIds), apiKey).thenApply(batchOutcome -> {
				if (!batchOutcome.ok()) {
					for (String channelId : candidatesByChannel.keySet()) {
						finalResults.put(channelId, StreamCheckResult.unknown(Platform.YOUTUBE, channelId));
					}
					return finalResults;
				}
				for (Map.Entry<String, List<String>> entry : candidatesByChannel.entrySet()) {
					String channelId = entry.getKey();
					StreamCheckResult liveMatch = null;
					for (String videoId : entry.getValue()) {
						VideoDetails details = batchOutcome.videos().get(videoId);
						if (details != null && details.isLiveNonPremiere()) {
							liveMatch = toLiveResult(channelId, details);
							break;
						}
					}
					finalResults.put(channelId,
							liveMatch != null ? liveMatch : offlineResult(channelId, endedVideoChannels));
				}
				return finalResults;
			});
		});
	}

	private CompletableFuture<PlaylistLookupOutcome> fetchChannelCandidateVideoIds(String channelId, String apiKey) {
		String suffix = channelId.startsWith("UC") ? channelId.substring(2) : channelId;
		String uulvPlaylist = "UULV" + suffix;
		String uuPlaylist = "UU" + suffix;

		return fetchPlaylistItems(uulvPlaylist, apiKey).thenCompose(first -> {
			if (first.playlistNotFound()) {
				return fetchPlaylistItems(uuPlaylist, apiKey)
						.thenApply(second -> toPlaylistOutcome(channelId, second));
			}
			return CompletableFuture.completedFuture(toPlaylistOutcome(channelId, first));
		});
	}

	private CompletableFuture<PlaylistFetchResult> fetchPlaylistItems(String playlistId, String apiKey) {
		if (isApiQuotaBlocked() || isApiRateLimited()) {
			return CompletableFuture.completedFuture(PlaylistFetchResult.error());
		}
		URI uri = URI.create(stripTrailingSlash(this.apiBase.toString())
				+ "/playlistItems?part=contentDetails&playlistId=" + urlEncode(playlistId)
				+ "&maxResults=10&key=" + urlEncode(apiKey));
		HttpRequest request = HttpRequest.newBuilder(uri)
				.timeout(REQUEST_TIMEOUT)
				.header("Accept", "application/json")
				.GET()
				.build();

		return this.httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
				.thenApply(response -> {
					int status = response.statusCode();
					if (status == 404) {
						return PlaylistFetchResult.notFound();
					}
					if (status != 200) {
						handleApiErrorStatus(status, response);
						return PlaylistFetchResult.error();
					}
					this.consecutiveApi429s.set(0);
					try {
						JsonObject root = JsonParser.parseString(response.body()).getAsJsonObject();
						JsonArray items = root.has("items") && root.get("items").isJsonArray()
								? root.getAsJsonArray("items")
								: new JsonArray();
						List<String> videoIds = new ArrayList<>();
						for (JsonElement element : items) {
							if (!element.isJsonObject()) {
								continue;
							}
							JsonObject item = element.getAsJsonObject();
							if (item.has("contentDetails") && item.get("contentDetails").isJsonObject()) {
								String vid = getString(item.getAsJsonObject("contentDetails"), "videoId");
								if (InputSanitizer.isValidYouTubeVideoId(vid)) {
									videoIds.add(vid);
								}
							}
						}
						return PlaylistFetchResult.ok(videoIds);
					} catch (JsonParseException | IllegalStateException e) {
						return PlaylistFetchResult.error();
					}
				})
				.exceptionally(ex -> PlaylistFetchResult.error());
	}

	private CompletableFuture<VideosBatchOutcome> fetchVideosDetailsBatch(List<String> videoIds, String apiKey) {
		if (videoIds.isEmpty()) {
			return CompletableFuture.completedFuture(VideosBatchOutcome.ok(Map.of()));
		}
		List<CompletableFuture<VideosBatchOutcome>> chunkFutures = new ArrayList<>();
		for (int i = 0; i < videoIds.size(); i += MAX_VIDEOS_BATCH) {
			List<String> chunk = videoIds.subList(i, Math.min(i + MAX_VIDEOS_BATCH, videoIds.size()));
			chunkFutures.add(fetchVideosChunk(chunk, apiKey));
		}
		return CompletableFuture.allOf(chunkFutures.toArray(CompletableFuture[]::new)).thenApply(ignored -> {
			Map<String, VideoDetails> merged = new LinkedHashMap<>();
			for (CompletableFuture<VideosBatchOutcome> f : chunkFutures) {
				VideosBatchOutcome chunkOutcome = f.join();
				if (!chunkOutcome.ok()) {
					return VideosBatchOutcome.error();
				}
				merged.putAll(chunkOutcome.videos());
			}
			return VideosBatchOutcome.ok(merged);
		});
	}

	private CompletableFuture<VideosBatchOutcome> fetchVideosChunk(List<String> chunk, String apiKey) {
		if (isApiQuotaBlocked() || isApiRateLimited()) {
			return CompletableFuture.completedFuture(VideosBatchOutcome.error());
		}
		String joinedIds = String.join(",", chunk);
		URI uri = URI.create(stripTrailingSlash(this.apiBase.toString())
				+ "/videos?part=snippet,contentDetails,liveStreamingDetails&id="
				+ urlEncode(joinedIds)
				+ "&key=" + urlEncode(apiKey));
		HttpRequest request = HttpRequest.newBuilder(uri)
				.timeout(REQUEST_TIMEOUT)
				.header("Accept", "application/json")
				.GET()
				.build();

		return this.httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
				.thenApply(response -> {
					int status = response.statusCode();
					if (status != 200) {
						handleApiErrorStatus(status, response);
						return VideosBatchOutcome.error();
					}
					this.consecutiveApi429s.set(0);
					try {
						JsonObject root = JsonParser.parseString(response.body()).getAsJsonObject();
						JsonArray items = root.has("items") && root.get("items").isJsonArray()
								? root.getAsJsonArray("items")
								: new JsonArray();
						Map<String, VideoDetails> videos = new LinkedHashMap<>();
						for (JsonElement element : items) {
							if (!element.isJsonObject()) {
								continue;
							}
							JsonObject item = element.getAsJsonObject();
							String id = getString(item, "id");
							if (!InputSanitizer.isValidYouTubeVideoId(id)) {
								continue;
							}
							String title = "";
							String liveBroadcastContent = "";
							if (item.has("snippet") && item.get("snippet").isJsonObject()) {
								JsonObject snippet = item.getAsJsonObject("snippet");
								title = getString(snippet, "title");
								liveBroadcastContent = getString(snippet, "liveBroadcastContent");
							}
							String duration = "";
							if (item.has("contentDetails") && item.get("contentDetails").isJsonObject()) {
								duration = getString(item.getAsJsonObject("contentDetails"), "duration");
							}
							String actualStartTime = "";
							String actualEndTime = "";
							if (item.has("liveStreamingDetails") && item.get("liveStreamingDetails").isJsonObject()) {
								JsonObject lsd = item.getAsJsonObject("liveStreamingDetails");
								actualStartTime = getString(lsd, "actualStartTime");
								actualEndTime = getString(lsd, "actualEndTime");
							}
							videos.put(id, new VideoDetails(
									id, title, liveBroadcastContent, duration, actualStartTime, actualEndTime));
						}
						return VideosBatchOutcome.ok(videos);
					} catch (JsonParseException | IllegalStateException e) {
						return VideosBatchOutcome.error();
					}
				})
				.exceptionally(ex -> VideosBatchOutcome.error());
	}

	private CompletableFuture<HtmlFetchResult> fetchLimitedHtml(URI uri) {
		HttpRequest request = HttpRequest.newBuilder(uri)
				.timeout(REQUEST_TIMEOUT)
				.header("Accept", "text/html,application/xhtml+xml")
				.header("Accept-Language", "en-US,en;q=0.9")
				.header("Cookie", "SOCS=CAI")
				.header("User-Agent", "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 "
						+ "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36")
				.GET()
				.build();

		return this.httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream())
				.thenApply(response -> {
					int status = response.statusCode();
					try (InputStream in = response.body()) {
						if (status != 200) {
							return new HtmlFetchResult(false, status, "", false);
						}
						ByteArrayOutputStream buffer = new ByteArrayOutputStream();
						byte[] chunk = new byte[8192];
						int total = 0;
						boolean truncated = false;
						int read;
						while ((read = in.read(chunk)) != -1) {
							int remaining = YouTubeHtmlParser.MAX_HTML_BYTES - total;
							if (remaining <= 0) {
								truncated = true;
								break;
							}
							int toWrite = Math.min(read, remaining);
							buffer.write(chunk, 0, toWrite);
							total += toWrite;
							if (read > remaining) {
								truncated = true;
								break;
							}
						}
						return new HtmlFetchResult(
								true,
								status,
								buffer.toString(StandardCharsets.UTF_8),
								truncated
						);
					} catch (IOException e) {
						return new HtmlFetchResult(false, status, "", true);
					}
				});
	}

	private void handleApiErrorStatus(int status, HttpResponse<String> response) {
		if (status == 429) {
			int failures = this.consecutiveApi429s.incrementAndGet();
			Duration backoff = RateLimitParser.computeBackoff(
					response.headers(), failures, this.clock, this.jitterRandom);
			this.apiRateLimitedUntil = this.clock.instant().plus(backoff);
			LOGGER.warn("YouTube Data API returned HTTP 429; backing off for {}s.", backoff.toSeconds());
			return;
		}
		if (status == 403 && isQuotaExceededBody(response.body())) {
			Instant until = computeNextQuotaReset(this.clock.instant(), this.jitterRandom);
			this.apiQuotaBlockedUntil = until;
			if (this.loggedQuotaWarning.compareAndSet(false, true)) {
				LOGGER.warn("YouTube Data API quota exceeded (HTTP 403). Pausing API calls until {}.", until);
			}
		}
	}

	static Instant computeNextQuotaReset(Instant now, DoubleSupplier randomSupplier) {
		ZonedDateTime laNow = now.atZone(QUOTA_RESET_ZONE);
		ZonedDateTime nextReset = laNow.toLocalDate().atTime(LocalTime.of(0, 5)).atZone(QUOTA_RESET_ZONE);
		if (!nextReset.isAfter(laNow)) {
			nextReset = nextReset.plusDays(1);
		}
		double rand = randomSupplier != null ? Math.max(0.0, Math.min(0.9999, randomSupplier.getAsDouble())) : 0.0;
		long jitterSeconds = Math.round(rand * 300.0);
		return nextReset.toInstant().plusSeconds(jitterSeconds);
	}

	private static boolean isQuotaExceededBody(String body) {
		if (body == null || body.isBlank()) {
			return false;
		}
		String lower = body.toLowerCase(Locale.ROOT);
		return lower.contains("quotaexceeded") || lower.contains("dailylimitexceeded");
	}

	private void markScrapeBlocked() {
		this.scrapeBlockedUntil = this.clock.instant().plus(this.scrapeBackoffDuration);
		if (this.loggedScrapeBlockWarning.compareAndSet(false, true)) {
			LOGGER.warn("YouTube /live scraping returned UNKNOWN (bot-wall/consent/rate-limit). "
					+ "Routing to official API until {} (or /stream reload).", this.scrapeBlockedUntil);
		}
	}

	private void warnDatacenterScrapeBlockOnce() {
		if (this.loggedNoKeyScrapeWarning.compareAndSet(false, true)) {
			LOGGER.warn("YouTube web scraping appears blocked on this server IP. "
					+ "Configure youtube.apiKey in config.json (or STREAM_ANNOUNCEMENT_YOUTUBE_API_KEY) "
					+ "for reliable YouTube detection.");
		}
	}

	private boolean isApiRateLimited() {
		return this.clock.instant().isBefore(this.apiRateLimitedUntil);
	}

	private String effectiveMode() {
		ConfigData.YouTubeConfig cfg = this.configSupplier.get();
		if (cfg == null || cfg.mode == null || cfg.mode.isBlank()) {
			return "hybrid";
		}
		return cfg.mode.trim().toLowerCase(Locale.ROOT);
	}

	private String currentApiKey() {
		ResolvedCredentials creds = this.credentialsSupplier.get();
		return creds != null && creds.youtubeApiKey() != null ? creds.youtubeApiKey().trim() : "";
	}

	private static StreamCheckResult toLiveResult(String channelId, VideoDetails details) {
		URI watchUrl = InputSanitizer.buildYouTubeWatchUrl(details.videoId()).orElse(null);
		return StreamCheckResult.live(
				Platform.YOUTUBE,
				channelId,
				null,
				"youtube:" + details.videoId(),
				details.videoId(),
				InputSanitizer.sanitizeTitle(details.title()),
				"",
				watchUrl
		);
	}

	private static StreamCheckResult offlineResult(String channelId, Set<String> endedVideoChannels) {
		return endedVideoChannels.contains(channelId)
				? StreamCheckResult.offlineEndedVideo(Platform.YOUTUBE, channelId)
				: StreamCheckResult.offline(Platform.YOUTUBE, channelId, null);
	}

	private static Map<String, StreamCheckResult> allUnknown(List<YouTubePollTarget> targets) {
		Map<String, StreamCheckResult> map = new LinkedHashMap<>();
		for (YouTubePollTarget target : targets) {
			map.put(target.channelId(), StreamCheckResult.unknown(Platform.YOUTUBE, target.channelId()));
		}
		return map;
	}

	private static PlaylistLookupOutcome toPlaylistOutcome(String channelId, PlaylistFetchResult fetch) {
		if (fetch.ok()) {
			return new PlaylistLookupOutcome(true, channelId, fetch.videoIds());
		}
		if (fetch.playlistNotFound()) {
			return new PlaylistLookupOutcome(true, channelId, List.of());
		}
		return new PlaylistLookupOutcome(false, channelId, List.of());
	}

	private static String getString(JsonObject obj, String key) {
		if (obj == null || !obj.has(key) || obj.get(key).isJsonNull()) {
			return "";
		}
		JsonElement el = obj.get(key);
		return el.isJsonPrimitive() ? el.getAsString().trim() : "";
	}

	private static String urlEncode(String value) {
		return URLEncoder.encode(value, StandardCharsets.UTF_8);
	}

	private static String stripTrailingSlash(String base) {
		return base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
	}

	public record YouTubePollTarget(String channelId, String handle, String pinnedActiveVideoId) {
	}

	private record HtmlFetchResult(boolean ok, int statusCode, String body, boolean truncated) {
	}

	private record PlaylistFetchResult(boolean ok, boolean playlistNotFound, List<String> videoIds) {
		static PlaylistFetchResult ok(List<String> videoIds) {
			return new PlaylistFetchResult(true, false, videoIds);
		}

		static PlaylistFetchResult notFound() {
			return new PlaylistFetchResult(false, true, List.of());
		}

		static PlaylistFetchResult error() {
			return new PlaylistFetchResult(false, false, List.of());
		}
	}

	private record PlaylistLookupOutcome(boolean ok, String channelId, List<String> videoIds) {
	}

	private record VideosBatchOutcome(boolean ok, Map<String, VideoDetails> videos) {
		static VideosBatchOutcome ok(Map<String, VideoDetails> videos) {
			return new VideosBatchOutcome(true, videos);
		}

		static VideosBatchOutcome error() {
			return new VideosBatchOutcome(false, Map.of());
		}
	}

	private record VideoDetails(
			String videoId,
			String title,
			String liveBroadcastContent,
			String duration,
			String actualStartTime,
			String actualEndTime
	) {
		boolean isLiveNonPremiere() {
			boolean durationAllowed = this.duration == null
					|| this.duration.isBlank()
					|| "P0D".equalsIgnoreCase(this.duration);
			return "live".equalsIgnoreCase(this.liveBroadcastContent)
					&& this.actualStartTime != null && !this.actualStartTime.isBlank()
					&& (this.actualEndTime == null || this.actualEndTime.isBlank())
					&& durationAllowed;
		}
	}
}
