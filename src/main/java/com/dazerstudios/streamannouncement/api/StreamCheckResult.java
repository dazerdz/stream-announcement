package com.dazerstudios.streamannouncement.api;

import java.net.URI;

/**
 * Normalized result of polling a single channel on a streaming platform.
 */
public record StreamCheckResult(
		Platform platform,
		StreamPollStatus status,
		String immutableChannelId,
		String updatedDisplayHandle,
		String sessionId,
		String videoId,
		String title,
		String gameName,
		URI streamUrl,
		boolean videoExplicitlyEnded
) {
	public static StreamCheckResult live(
			Platform platform,
			String immutableChannelId,
			String updatedDisplayHandle,
			String sessionId,
			String videoId,
			String title,
			String gameName,
			URI streamUrl
	) {
		return new StreamCheckResult(
				platform,
				StreamPollStatus.LIVE,
				immutableChannelId,
				updatedDisplayHandle,
				sessionId,
				videoId,
				title != null ? title : "",
				gameName != null ? gameName : "",
				streamUrl,
				false
		);
	}

	public static StreamCheckResult offline(
			Platform platform,
			String immutableChannelId,
			String updatedDisplayHandle
	) {
		return new StreamCheckResult(
				platform,
				StreamPollStatus.OFFLINE,
				immutableChannelId,
				updatedDisplayHandle,
				null,
				null,
				"",
				"",
				null,
				false
		);
	}

	public static StreamCheckResult offlineEndedVideo(Platform platform, String immutableChannelId) {
		return new StreamCheckResult(
				platform,
				StreamPollStatus.OFFLINE,
				immutableChannelId,
				null,
				null,
				null,
				"",
				"",
				null,
				true
		);
	}

	public static StreamCheckResult unknown(Platform platform, String immutableChannelId) {
		return new StreamCheckResult(
				platform,
				StreamPollStatus.UNKNOWN,
				immutableChannelId,
				null,
				null,
				null,
				"",
				"",
				null,
				false
		);
	}
}
