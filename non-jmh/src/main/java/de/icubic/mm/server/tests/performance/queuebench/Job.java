package de.icubic.mm.server.tests.performance.queuebench;

import java.util.*;

/**
 * A unit of work of calibrated duration. The producer writes {@link #seq} before it enqueues the job and the worker
 * writes {@link #result}, so the job's cache line moves from producer to worker as with a freshly built task.
 * <p>
 * Work kinds:
 * <ul>
 * <li>spin: one dependent multiply-add chain. Latency bound: two such threads on one core's SMT siblings hardly
 * slow each other down.</li>
 * <li>ilp: four independent chains. Throughput bound: SMT siblings compete for the multipliers.</li>
 * </ul>
 */
class Job implements Runnable {

	static final long MUL = 6364136223846793005L;
	static final long ADD = 1442695040888963407L;

	final int iters;
	final boolean ilp;
	long seq;
	long result;

	Job( int iters, boolean ilp) {
		this.iters = iters;
		this.ilp = ilp;
	}

	@Override
	public void run() {
		result = ilp ? ilp( iters, seq) : spin( iters, seq);
	}

	// The rotation keeps the JIT from folding unrolled iterations into one multiply-add (x*M+A)*M+A = x*M²+(A*M+A).

	static long spin( int iters, long x) {
		for ( int i = 0; i < iters; i++) {
			x = Long.rotateLeft( x * MUL + ADD, 23);
		}
		return x;
	}

	static long ilp( int iters, long x) {
		long a = x, b = x ^ 0x9E3779B97F4A7C15L, c = x + 1, d = x - 1;
		for ( int i = 0; i < iters; i++) {
			a = Long.rotateLeft( a * MUL + ADD, 23);
			b = Long.rotateLeft( b * MUL + ADD, 29);
			c = Long.rotateLeft( c * MUL + ADD, 31);
			d = Long.rotateLeft( d * MUL + ADD, 37);
		}
		return a ^ b ^ c ^ d;
	}

	/**
	 * ns per iteration in the current thread: the fastest of runs of 20 M iterations, repeated until there was no
	 * improvement for 2 s. The first runs may still be slow: the JIT compiles in the background, and in power saving modes
	 * the CPU keeps a low clock for more than a second after it was idle (a Ryzen 9700X with EPP "power": 3.0 GHz for up
	 * to 1.2 s, then 3.8 GHz). A few equal runs in a row therefore don't mean that the final speed is reached. Other load
	 * can only make a run slower, never faster.
	 */
	static double calibrate( boolean ilp) {
		long sink = 0;
		for ( int i = 0; i < 20_000; i++) {
			sink += ilp ? ilp( 1_000, i) : spin( 1_000, i);
		}
		final int iters = 20_000_000;
		double best = Double.MAX_VALUE;
		final long start = System.nanoTime();
		long improvedAt = start;
		long now = start;
		for ( int k = 0; now - improvedAt < 2_000_000_000L && now - start < 15_000_000_000L; k++) {
			long t0 = System.nanoTime();
			sink += ilp ? ilp( iters, k) : spin( iters, k);
			now = System.nanoTime();
			double ns = ( double) ( now - t0) / iters;
			if ( ns < best * 0.995) {
				improvedAt = now;
			}
			best = Math.min( best, ns);
		}
		if ( sink == 42) {
			System.out.print( "");
		}
		return best;
	}


	/**
	 * a pool of jobs with mean duration meanNs, cycled through by one producer
	 *
	 * @param exp exponentially distributed durations instead of constant ones
	 */
	static Job[] pool( int size, double meanNs, double nsPerIter, boolean ilp, boolean exp, long seed, JobFactory f) {
		Job[] pool = new Job[ size];
		Random rnd = new Random( seed);
		double meanIters = meanNs / nsPerIter;
		for ( int i = 0; i < size; i++) {
			double it = exp ? - Math.log( 1.0 - rnd.nextDouble()) * meanIters : meanIters;
			pool[ i] = f.create( ( int) Math.min( Integer.MAX_VALUE, Math.round( it)), ilp);
		}
		return pool;
	}

	interface JobFactory {
		Job create( int iters, boolean ilp);
	}
}
