package de.icubic.mm.server.tests.performance.queuebench;

import com.lmax.disruptor.BlockingWaitStrategy;
import com.lmax.disruptor.EventFactory;
import com.lmax.disruptor.FatalExceptionHandler;
import com.lmax.disruptor.RingBuffer;
import com.lmax.disruptor.WaitStrategy;
import com.lmax.disruptor.WorkHandler;
import com.lmax.disruptor.WorkerPool;
import com.lmax.disruptor.YieldingWaitStrategy;
import com.lmax.disruptor.dsl.ProducerType;
import de.icubic.mm.server.utils.ConcurrentLinkedBlockingQueue;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * Hands jobs from P producer threads to W worker threads. One instance per run.
 */
abstract class Pipeline {

	/** the hand-off mechanisms under test */
	enum Kind {
		NONE( "no queue: every worker runs jobs from its own array (baseline)"),
		ABQ( "ArrayBlockingQueue: one lock for put and take"),
		LBQ( "LinkedBlockingQueue: separate put and take locks (the ThreadPoolExecutor default)"),
		LTQ( "LinkedTransferQueue: lock-free, spins briefly before parking"),
		CLBQ( "ConcurrentLinkedBlockingQueue: lock-free CLQ plus shared size counter, take polls 1 ms then sleeps 1..10 ms"),
		ABQ_B( "ArrayBlockingQueue, worker takes one job then drainTo(batch-1)"),
		LBQ_B( "LinkedBlockingQueue, worker takes one job then drainTo(batch-1)"),
		LTQ_B( "LinkedTransferQueue, worker takes one job then drainTo(batch-1)"),
		ABQ_M( "one ArrayBlockingQueue per shard (default: per worker), producers deal round robin"),
		LBQ_M( "one LinkedBlockingQueue per shard (default: per worker), producers deal round robin"),
		LTQ_M( "one LinkedTransferQueue per shard (default: per worker), producers deal round robin"),
		CLBQ_M( "one ConcurrentLinkedBlockingQueue per shard (default: per worker), producers deal round robin"),
		DIS_Y( "LMAX Disruptor 3 WorkerPool, YieldingWaitStrategy (idle workers spin and yield)"),
		DIS_B( "LMAX Disruptor 3 WorkerPool, BlockingWaitStrategy (idle workers wait on a lock)"),
		FJP( "ForkJoinPool (asyncMode) with external execute()");

		final String description;

		Kind( String description) {
			this.description = description;
		}

		boolean batched() {
			return name().endsWith( "_B");
		}

		boolean sharded() {
			return name().endsWith( "_M");
		}

		String base() {
			int i = name().indexOf( '_');
			return i < 0 ? name() : name().substring( 0, i);
		}
	}

	/** settings that are the same for every run of a child JVM */
	static final class Config {
		int backlog;
		int batch;
		/** 0 = one shard per worker */
		int shards;
		int chunk;
	}

	final int nWorkers;
	final int nProducers;

	Pipeline( int nWorkers, int nProducers) {
		this.nWorkers = nWorkers;
		this.nProducers = nProducers;
	}

	static Pipeline create( Kind kind, int nWorkers, int nProducers, Config cfg) {
		switch ( kind) {
		case DIS_Y:
			return new DisruptorPipeline( nWorkers, nProducers, cfg, new YieldingWaitStrategy());
		case DIS_B:
			return new DisruptorPipeline( nWorkers, nProducers, cfg, new BlockingWaitStrategy());
		case FJP:
			return new ForkJoinPipeline( nWorkers, nProducers);
		case NONE:
			throw new IllegalArgumentException( "NONE has no pipeline");
		default:
			return new QueuePipeline( kind, nWorkers, nProducers, cfg);
		}
	}

	/** starts the workers, pinned to cpus[i] (-1: not pinned), and returns when they all run */
	abstract void start( int[] cpus) throws InterruptedException;

	/** called by producer p */
	abstract void submit( Job job, int p) throws InterruptedException;

	/** jobs completed so far */
	abstract long completed();

	/** stops and joins the workers; all jobs have completed before this is called */
	abstract void stop() throws InterruptedException;

	Job newJob( int iters, boolean ilp) {
		return new Job( iters, ilp);
	}

	static Thread daemon( Runnable r, String name) {
		Thread t = new Thread( r, name);
		t.setDaemon( true);
		return t;
	}

	static int nextPow2( int n) {
		int p = 1;
		while ( p < n) {
			p <<= 1;
		}
		return p;
	}

	// ------------------------------------------------------------------------------------------------------------

	/** BlockingQueue based: single shared queue, batched take, or one queue per shard */
	static final class QueuePipeline extends Pipeline {
		private final BlockingQueue<Job>[] queues;
		private final int nShards;
		private final int batch;
		private final Counters done;
		private final Thread[] workers;
		/** per-producer round robin position, padded */
		private final int[] next;

		@SuppressWarnings( "unchecked")
		QueuePipeline( Kind kind, int nWorkers, int nProducers, Config cfg) {
			super( nWorkers, nProducers);
			nShards = kind.sharded() ? Math.min( nWorkers, cfg.shards > 0 ? cfg.shards : nWorkers) : 1;
			batch = kind.batched() ? Math.max( 2, cfg.batch) : 1;
			int capacity = cfg.backlog / nShards + 2 * cfg.chunk * nProducers + nWorkers * batch + 1024;
			queues = new BlockingQueue[ nShards];
			for ( int i = 0; i < nShards; i++) {
				queues[ i] = newQueue( kind.base(), capacity);
			}
			done = new Counters( nWorkers);
			workers = new Thread[ nWorkers];
			next = new int[ ( nProducers + 1) * 16];
		}

		private static BlockingQueue<Job> newQueue( String base, int capacity) {
			switch ( base) {
			case "ABQ":
				return new ArrayBlockingQueue<>( capacity);
			case "LBQ":
				return new LinkedBlockingQueue<>();
			case "LTQ":
				return new LinkedTransferQueue<>();
			case "CLBQ":
				return new ConcurrentLinkedBlockingQueue<>();
			default:
				throw new IllegalArgumentException( base);
			}
		}

		@Override
		void start( int[] cpus) throws InterruptedException {
			CountDownLatch ready = new CountDownLatch( nWorkers);
			for ( int w = 0; w < nWorkers; w++) {
				final int slot = w;
				final int cpu = cpus[ w];
				final BlockingQueue<Job> q = queues[ w % nShards];
				workers[ w] = daemon( () -> {
					Topology.pin( cpu);
					ready.countDown();
					if ( batch > 1) {
						loopBatched( q, slot);
					} else {
						loop( q, slot);
					}
				}, "worker-" + w);
				workers[ w].start();
			}
			ready.await();
		}

		private void loop( BlockingQueue<Job> q, int slot) {
			long n = 0;
			try {
				for ( ;;) {
					q.take().run();
					done.set( slot, ++ n);
				}
			} catch ( InterruptedException e) {
				// stop
			}
		}

		private void loopBatched( BlockingQueue<Job> q, int slot) {
			long n = 0;
			ArrayList<Job> buf = new ArrayList<>( batch);
			try {
				for ( ;;) {
					buf.add( q.take());
					q.drainTo( buf, batch - 1);
					for ( int i = 0, s = buf.size(); i < s; i++) {
						buf.get( i).run();
					}
					n += buf.size();
					buf.clear();
					done.set( slot, n);
				}
			} catch ( InterruptedException e) {
				// stop
			}
		}

		@Override
		void submit( Job job, int p) throws InterruptedException {
			if ( nShards == 1) {
				queues[ 0].put( job);
				return;
			}
			int i = next[ p << 4];
			queues[ i].put( job);
			next[ p << 4] = i + 1 == nShards ? 0 : i + 1;
		}

		@Override
		long completed() {
			return done.sum();
		}

		@Override
		void stop() throws InterruptedException {
			for ( Thread t : workers) {
				t.interrupt();
			}
			for ( Thread t : workers) {
				t.join();
			}
		}
	}

	// ------------------------------------------------------------------------------------------------------------

	/** Disruptor WorkerPool: every worker claims the next sequence with a CAS on a shared work sequence */
	static final class DisruptorPipeline extends Pipeline {
		static final class Event {
			Job job;
		}

		private final RingBuffer<Event> ring;
		private final WorkerPool<Event> pool;
		private final Counters done;
		private final List<Thread> threads = new CopyOnWriteArrayList<>();

		@SuppressWarnings( "unchecked")
		DisruptorPipeline( int nWorkers, int nProducers, Config cfg, WaitStrategy waitStrategy) {
			super( nWorkers, nProducers);
			int size = nextPow2( cfg.backlog + 2 * cfg.chunk * nProducers + 1024);
			EventFactory<Event> factory = Event::new;
			ring = RingBuffer.create( nProducers == 1 ? ProducerType.SINGLE : ProducerType.MULTI, factory, size, waitStrategy);
			done = new Counters( nWorkers);
			WorkHandler<Event>[] handlers = new WorkHandler[ nWorkers];
			for ( int w = 0; w < nWorkers; w++) {
				final int slot = w;
				handlers[ w] = new WorkHandler<Event>() {
					long n;

					@Override
					public void onEvent( Event e) {
						e.job.run();
						done.set( slot, ++ n);
					}
				};
			}
			pool = new WorkerPool<>( ring, ring.newBarrier(), new FatalExceptionHandler(), handlers);
			ring.addGatingSequences( pool.getWorkerSequences());
		}

		@Override
		void start( int[] cpus) throws InterruptedException {
			CountDownLatch ready = new CountDownLatch( nWorkers);
			AtomicInteger index = new AtomicInteger();
			pool.start( r -> {
				int i = index.getAndIncrement();
				Thread t = daemon( () -> {
					Topology.pin( i < cpus.length ? cpus[ i] : -1);
					ready.countDown();
					r.run();
				}, "disruptor-" + i);
				threads.add( t);
				t.start();
			});
			ready.await();
		}

		@Override
		void submit( Job job, int p) {
			long seq = ring.next();
			ring.get( seq).job = job;
			ring.publish( seq);
		}

		@Override
		long completed() {
			return done.sum();
		}

		@Override
		void stop() throws InterruptedException {
			pool.halt();
			for ( Thread t : threads) {
				t.join();
			}
		}
	}

	// ------------------------------------------------------------------------------------------------------------

	/** ForkJoinPool with external submissions; workers count in their own thread object */
	static final class ForkJoinPipeline extends Pipeline {

		static final class Worker extends ForkJoinWorkerThread {
			private final AtomicLongArray count = new AtomicLongArray( 32);
			private final int cpu;
			private long n;

			Worker( ForkJoinPool pool, int cpu) {
				super( pool);
				this.cpu = cpu;
			}

			@Override
			protected void onStart() {
				super.onStart();
				Topology.pin( cpu);
			}

			void inc() {
				count.lazySet( 16, ++ n);
			}

			long get() {
				return count.get( 16);
			}
		}

		static final class FjJob extends Job {
			FjJob( int iters, boolean ilp) {
				super( iters, ilp);
			}

			@Override
			public void run() {
				super.run();
				( ( Worker) Thread.currentThread()).inc();
			}
		}

		private final List<Worker> workers = new CopyOnWriteArrayList<>();
		private final AtomicInteger index = new AtomicInteger();
		private volatile int[] cpus = new int[ 0];
		private final ForkJoinPool pool;

		ForkJoinPipeline( int nWorkers, int nProducers) {
			super( nWorkers, nProducers);
			pool = new ForkJoinPool( nWorkers, p -> {
				int i = index.getAndIncrement();
				int[] c = cpus;
				Worker w = new Worker( p, i < c.length ? c[ i] : -1);
				w.setName( "fjp-" + i);
				workers.add( w);
				return w;
			}, null, true);
		}

		@Override
		Job newJob( int iters, boolean ilp) {
			return new FjJob( iters, ilp);
		}

		@Override
		void start( int[] cpus) throws InterruptedException {
			this.cpus = cpus;
			// the pool starts workers on demand: keep it busy until all of them exist
			long until = System.nanoTime() + TimeUnit.SECONDS.toNanos( 2);
			while ( pool.getPoolSize() < nWorkers && System.nanoTime() < until) {
				for ( int i = 0; i < 4 * nWorkers; i++) {
					pool.execute( () -> {
						long t = System.nanoTime() + 200_000;
						while ( System.nanoTime() < t) {
							// busy
						}
					});
				}
				Thread.sleep( 1);
			}
			pool.awaitQuiescence( 5, TimeUnit.SECONDS);
		}

		@Override
		void submit( Job job, int p) {
			pool.execute( job);
		}

		@Override
		long completed() {
			long s = 0;
			for ( Worker w : workers) {
				s += w.get();
			}
			return s;
		}

		@Override
		void stop() throws InterruptedException {
			pool.shutdownNow();
			pool.awaitTermination( 10, TimeUnit.SECONDS);
		}
	}
}
