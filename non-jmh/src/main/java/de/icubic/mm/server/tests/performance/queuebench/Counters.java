package de.icubic.mm.server.tests.performance.queuebench;

import java.util.concurrent.atomic.*;

/**
 * Per-thread counters, each on its own pair of cache lines. Only the owning thread writes its slot, with a release
 * store (no lock prefix), so counting adds no contention.
 */
final class Counters {
	private static final int STRIDE = 16; // 16 longs = 128 bytes

	private final AtomicLongArray a;
	private final int n;

	Counters( int n) {
		this.n = n;
		a = new AtomicLongArray( ( n + 2) * STRIDE);
	}

	void set( int slot, long v) {
		a.lazySet( ( slot + 1) * STRIDE, v);
	}

	long get( int slot) {
		return a.get( ( slot + 1) * STRIDE);
	}

	long sum() {
		long s = 0;
		for ( int i = 0; i < n; i++) {
			s += get( i);
		}
		return s;
	}
}
