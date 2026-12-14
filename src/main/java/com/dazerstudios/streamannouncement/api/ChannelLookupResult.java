package com.dazerstudios.streamannouncement.api;

import java.net.URI;

/**
 * Result of resolving and validating a channel during {@code /stream link}.
 */
public record ChannelLookupResult(
		Status status,
		Platform platform,
		String immutableId,
		long numericId,
		String displayName,
		URI profileUrl,
		String diagnosticMessage
) {
	public enum Status {
		FOUND,
		NOT_FOUND,
		API_ERROR
	}

	public static ChannelLookupResult found(
			Platform platform,
			String immutableId,
			long numericId,
			String displayName,
			URI profileUrl
	) {
		return new ChannelLookupResult(Status.FOUND, platform, immutableId, numericId, displayName, profileUrl, "");
	}

	public static ChannelLookupResult notFound(Platform platform, String diagnosticMessage) {
		return new ChannelLookupResult(Status.NOT_FOUND, platform, null, 0L, null, null,
				diagnosticMessage != null ? diagnosticMessage : "");
	}

	public static ChannelLookupResult apiError(Platform platform, String diagnosticMessage) {
		return new ChannelLookupResult(Status.API_ERROR, platform, null, 0L, null, null,
				diagnosticMessage != null ? diagnosticMessage : "");
	}
}
