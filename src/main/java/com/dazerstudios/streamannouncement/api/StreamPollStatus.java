package com.dazerstudios.streamannouncement.api;

/**
 * Tri-state polling outcome for a channel on a streaming platform.
 */
public enum StreamPollStatus {
	LIVE,
	OFFLINE,
	UNKNOWN
}
