package com.dazerstudios.streamannouncement.api;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;

public final class MutableTestClock extends Clock {
	private final AtomicReference<Instant> current;
	private final ZoneId zone;

	public MutableTestClock(Instant initial) {
		this(initial, ZoneOffset.UTC);
	}

	public MutableTestClock(Instant initial, ZoneId zone) {
		this.current = new AtomicReference<>(initial);
		this.zone = zone;
	}

	public void advance(Duration duration) {
		this.current.updateAndGet(t -> t.plus(duration));
	}

	public void set(Instant instant) {
		this.current.set(instant);
	}

	@Override
	public ZoneId getZone() {
		return this.zone;
	}

	@Override
	public Clock withZone(ZoneId zone) {
		return new MutableTestClock(this.current.get(), zone);
	}

	@Override
	public Instant instant() {
		return this.current.get();
	}
}
