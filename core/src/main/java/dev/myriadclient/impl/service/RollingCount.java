package dev.myriadclient.impl.service;

import dev.myriadclient.impl.util.Clock;

/**
 * How many things happened in the last {@code windowMs}, for counts too big for {@link SendWindow}'s walk: the times kept
 * in order, the old ones dropped as it's asked, so each call costs about nothing however many there are. Past
 * {@code capacity} in one window the oldest go early. Any thread.
 */
final class RollingCount {
	private final long[] times;
	private final int windowMs;
	private int head, size;

	RollingCount(int windowMs, int capacity) {
		this.windowMs = windowMs;
		this.times = new long[capacity];
	}

	synchronized void record() {
		long now = Clock.millis();
		drop(now);
		if (size == times.length) {
			head = (head + 1) % times.length;
			size--;
		}
		times[(head + size) % times.length] = now;
		size++;
	}

	synchronized int count() {
		drop(Clock.millis());
		return size;
	}

	private void drop(long now) {
		while (size > 0) {
			long age = now - times[head];
			// (One stamped ahead of now, the wall clock having gone back, stays until it's a window ahead.)
			if (age < windowMs && age > -windowMs) break;
			head = (head + 1) % times.length;
			size--;
		}
	}
}
