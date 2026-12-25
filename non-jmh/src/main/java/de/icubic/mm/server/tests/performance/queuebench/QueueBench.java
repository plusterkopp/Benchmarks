package de.icubic.mm.server.tests.performance.queuebench;

import de.icubic.mm.server.tests.performance.queuebench.Pipeline.Kind;
import de.icubic.mm.server.tests.performance.queuebench.Topology.Pin;

import java.io.*;
import java.lang.management.*;
import java.net.*;
import java.nio.charset.*;
import java.nio.file.*;
import java.text.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.*;

/**
 * How much does handing jobs from producer threads to worker threads cost, depending on the queue implementation,
 * the job duration, the number of workers relative to cores and hardware threads, and thread pinning?
 * <p>
 * Each run: P producers submit jobs of a calibrated duration as fast as the queue takes them (at most a bounded
 * backlog ahead of the workers), W workers take and run them, for about runMs. Throughput is measured over the
 * steady part of the run and compared with W threads running the same jobs without any queue (kind NONE). The
 * parent process runs one child JVM per queue kind, so no kind inherits another one's JIT profile, appends every run
 * to one CSV file and finally writes a report ({@link QueueBenchReport}).
 * <p>
 * Thread counts may be given relative to the machine: C = physical cores, H = hardware threads, e.g.
 * {@code --threads 1,2,C/2,C-1,C,H-1,H}. Run with {@code --help} for all options.
 */
public final class QueueBench {

	static final String DEFAULT_JOBS = "0,100,250,500,1000,2500,5000,10000,25000,50000";
	static final String[][] OPTIONS = {
			{ "queues", "all", "queue kinds, comma separated, or 'all' (NONE, the baseline, is always added)" },
			{ "jobs", DEFAULT_JOBS, "mean job durations in ns (single thread, calibrated)" },
			{ "threads", "auto", "worker counts; numbers or expressions of C (cores) and H (hardware threads) like C-1, H/2" },
			{ "pins", "none,spread,compact", "pinning modes: none, spread (cores first), compact (SMT siblings first)" },
			{ "producers", "1", "producer threads" },
			{ "runMs", "300", "duration of one run in ms" },
			{ "reps", "3", "repetitions of every configuration (the report uses the median)" },
			{ "backlog", "32768", "max jobs queued ahead of the workers (also limited to ~20 ms of work)" },
			{ "batch", "32", "max jobs per take for the _B kinds" },
			{ "shards", "0", "queues for the _M kinds, 0 = one per worker" },
			{ "work", "spin", "spin (one dependent chain, SMT friendly) or ilp (four chains, SMT hostile)" },
			{ "dist", "const", "job durations: const or exp (exponentially distributed around the mean)" },
			{ "warmupMs", "3000", "JIT warm-up per child JVM" },
			{ "nsPerIter", "0", "ns per work iteration; 0 = calibrate once in the parent, so every queue kind gets the same jobs" },
			{ "out", "", "CSV file, the report goes next to it; default queuebench-<machine>-<date>.csv in the current directory" },
			{ "machine", "", "machine name for the CSV, default host name" },
			{ "fork", "true", "one child JVM per queue kind" },
			{ "child", "false", "internal: run as child" },
			{ "topology", "false", "print the detected topology and pinning orders, then exit" },
			{ "list", "false", "list the queue kinds, then exit" },
			{ "help", "false", "this text" }, };

	static final String PRODUCER = "producer-";

	static final String CSV_HEADER = "machine,queue,pin,producers,workers,shards,batch,backlog,work,dist,job_ns,iters,ns_per_iter,"
			+ "run_ms,rep,jobs,elapsed_ns,mjobs_per_s,ramp_us,prod_pinned,foreign_cpus,vcs_per_job,ivcs_per_job";

	public static void main( String[] args) throws Exception {
		Options o = new Options( args);
		if ( o.flag( "help")) {
			usage( System.out);
			return;
		}
		if ( o.flag( "list")) {
			for ( Kind k : Kind.values()) {
				System.out.printf( "%-7s %s%n", k, k.description);
			}
			return;
		}
		Topology topo = Topology.detect();
		if ( o.flag( "topology")) {
			System.out.println( topo.describe());
			for ( Pin p : Pin.values()) {
				if ( p != Pin.NONE) {
					System.out.println( p + ": " + Arrays.toString( topo.order( p)));
				}
			}
			return;
		}
		Settings s = new Settings( o, topo);
		if ( s.child) {
			runChild( s, topo);
		} else {
			runParent( s, topo, o);
		}
	}

	static void usage( PrintStream out) {
		out.println( "java " + QueueBench.class.getName() + " [--option value]...");
		for ( String[] opt : OPTIONS) {
			out.printf( "  --%-10s %s (default: %s)%n", opt[ 0], opt[ 2], opt[ 1].isEmpty() ? "-" : opt[ 1]);
		}
		out.println( "queue kinds:");
		for ( Kind k : Kind.values()) {
			out.printf( "  %-7s %s%n", k, k.description);
		}
	}

	// ----------------------------------------------------------------------------------------------------------------
	// parent

	static void runParent( Settings s, Topology topo, Options o) throws Exception {
		double foreignAtStart = SysLoad.measureIdle( 1000);
		if ( s.nsPerIter <= 0) {
			// one calibration for all kinds: a child that calibrates while other cores are busy gets a lower boost clock
			// and with it longer iterations, so its jobs would differ from the other kinds' jobs
			s.nsPerIter = Job.calibrate( s.ilp());
		}
		Path out = Paths.get( s.out);
		if ( out.getParent() != null) {
			Files.createDirectories( out.getParent());
		}
		boolean exists = Files.exists( out) && Files.size( out) > 0;
		try ( PrintWriter w = new PrintWriter( Files.newBufferedWriter( out, StandardCharsets.UTF_8, StandardOpenOption.CREATE,
				StandardOpenOption.APPEND))) {
			if ( ! exists) {
				for ( String line : metaLines( s, topo, foreignAtStart)) {
					w.println( "# " + line);
				}
				w.println( CSV_HEADER);
			}
		}
		System.out.println( topo.describe());
		System.out.println( "power policy: " + SysLoad.powerPolicy());
		System.out.printf( Locale.ROOT, "%.3f ns per %s iteration (single busy core), used by every queue kind%n", s.nsPerIter, s.work);
		if ( foreignAtStart > 0.5) {
			System.out.printf( Locale.ROOT, "WARNING: other processes use %.1f CPUs right now; results will be noisy and too low.%n", foreignAtStart);
		}
		System.out.println( "queues " + s.kinds + ", jobs " + s.jobsNs + " ns, workers " + s.threads + ", pins " + s.pins + ", "
				+ s.producers + " producer(s), " + s.reps + " x " + s.runMs + " ms");
		int perKind = s.reps * s.pins.size() * s.threads.size() * s.jobsNs.size();
		double estMin = s.kinds.size() * ( perKind * ( s.runMs + 40) + s.warmupMs + 2000) / 60000.0;
		System.out.printf( Locale.ROOT, "%d runs per queue kind, about %.0f minutes in all, writing %s%n", perKind, estMin, out);

		for ( Kind k : s.kinds) {
			if ( s.fork) {
				List<String> cmd = new ArrayList<>();
				cmd.add( Paths.get( System.getProperty( "java.home"), "bin", "java").toString());
				for ( String a : ManagementFactory.getRuntimeMXBean().getInputArguments()) {
					if ( ! a.startsWith( "-agentlib:jdwp") && ! a.startsWith( "-javaagent")) {
						cmd.add( a);
					}
				}
				cmd.add( "-cp");
				cmd.add( System.getProperty( "java.class.path"));
				cmd.add( QueueBench.class.getName());
				Map<String, String> over = new LinkedHashMap<>();
				over.put( "queues", k.name());
				over.put( "child", "true");
				over.put( "out", out.toString());
				over.put( "machine", s.machine);
				over.put( "nsPerIter", String.format( Locale.ROOT, "%.6f", s.nsPerIter));
				cmd.addAll( o.toArgs( over));
				Process p = new ProcessBuilder( cmd).inheritIO().start();
				int rc = p.waitFor();
				if ( rc != 0) {
					System.err.println( k + ": child exited with " + rc);
				}
			} else {
				Settings cs = s.copyFor( k);
				runChild( cs, topo);
			}
		}
		Path md = Paths.get( s.out.replaceAll( "\\.csv$", "") + ".md");
		String report = QueueBenchReport.report( out);
		Files.write( md, report.getBytes( StandardCharsets.UTF_8));
		System.out.println();
		System.out.println( report);
		System.out.println( "report written to " + md);
	}

	static List<String> metaLines( Settings s, Topology topo, double foreignAtStart) {
		List<String> l = new ArrayList<>();
		l.add( "date=" + new SimpleDateFormat( "yyyy-MM-dd HH:mm").format( new Date()));
		l.add( "machine=" + s.machine);
		l.add( "cpu=" + topo.model);
		l.add( "hw_threads=" + topo.hwThreads());
		l.add( "cores=" + topo.cores);
		l.add( "sockets=" + topo.sockets);
		l.add( "l3_domains=" + topo.l3Domains);
		l.add( "max_smt=" + topo.maxSmt);
		l.add( "can_pin=" + topo.canPin);
		l.add( "topology=" + topo.describe());
		l.add( "os=" + System.getProperty( "os.name") + " " + System.getProperty( "os.version"));
		l.add( "power=" + SysLoad.powerPolicy());
		l.add( String.format( Locale.ROOT, "foreign_cpus_at_start=%.2f", foreignAtStart));
		l.add( "jvm=" + System.getProperty( "java.vm.name") + " " + System.getProperty( "java.runtime.version"));
		StringBuilder gcs = new StringBuilder();
		for ( GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
			gcs.append( gcs.length() > 0 ? "/" : "").append( gc.getName());
		}
		l.add( "gc=" + gcs);
		l.add( "jvm_args=" + String.join( " ", ManagementFactory.getRuntimeMXBean().getInputArguments()));
		l.add( String.format( Locale.ROOT, "ns_per_iter=%.4f", s.nsPerIter));
		l.add( "settings=work " + s.work + ", dist " + s.dist + ", producers " + s.producers + ", backlog " + s.backlog + ", batch "
				+ s.batch + ", shards " + ( s.shards == 0 ? "per worker" : s.shards) + ", " + s.reps + " x " + s.runMs + " ms");
		return l;
	}

	// ----------------------------------------------------------------------------------------------------------------
	// child

	static void runChild( Settings s, Topology topo) throws Exception {
		Kind kind = s.kinds.get( 0);
		double nsPerIter = s.nsPerIter > 0 ? s.nsPerIter : Job.calibrate( s.ilp());
		System.out.printf( Locale.ROOT, "%s: %s; %.3f ns per %s iteration%n", kind, kind.description, nsPerIter, s.work);

		// JIT warm-up of producer, queue and worker code paths, results discarded
		int maxW = s.threads.get( s.threads.size() - 1);
		long warmEnd = System.nanoTime() + s.warmupMs * 1_000_000L;
		int[] warmW = { maxW, 1, Math.min( maxW, topo.cores) };
		double[] warmD = { 100, 0, 1000 };
		for ( int i = 0; System.nanoTime() < warmEnd || i < 3; i++) {
			run( s, topo, kind, Pin.NONE, warmW[ i % 3], warmD[ i % 3], 300, nsPerIter);
		}

		try ( PrintWriter csv = new PrintWriter( new OutputStreamWriter( new FileOutputStream( s.out, true), StandardCharsets.UTF_8))) {
			for ( int rep = 1; rep <= s.reps; rep++) {
				for ( Pin pin : s.pins) {
					for ( int w : s.threads) {
						StringBuilder line = new StringBuilder();
						double maxForeign = 0;
						line.append( String.format( Locale.ROOT, "%-6s rep %d %-7s W=%-3d", kind, rep, pin, w));
						for ( double d : s.jobsNs) {
							Result r = run( s, topo, kind, pin, w, d, s.runMs, nsPerIter);
							csv.println( String.join( ",", s.machine, kind.name(), pin.name(), "" + s.producers, "" + w, "" + r.shards,
									"" + r.batch, "" + r.backlog, s.work, s.dist, fmt( d), "" + r.iters, String.format( Locale.ROOT, "%.4f", nsPerIter),
									"" + s.runMs, "" + rep, "" + r.jobs, "" + r.elapsedNs, String.format( Locale.ROOT, "%.4f", r.mjobsPerSec()),
									"" + r.rampNs / 1000, r.prodPinned, String.format( Locale.ROOT, "%.2f", r.foreignCpus),
									String.format( Locale.ROOT, "%.4f", r.vcsPerJob), String.format( Locale.ROOT, "%.4f", r.ivcsPerJob)));
							maxForeign = Math.max( maxForeign, r.foreignCpus);
							csv.flush();
							line.append( String.format( Locale.ROOT, " %s:%.3g", fmt( d), r.mjobsPerSec()));
						}
						if ( maxForeign > 0.5) {
							line.append( String.format( Locale.ROOT, "  [other processes used up to %.1f CPUs]", maxForeign));
						}
						System.out.println( line);
					}
				}
			}
		}
	}

	static String fmt( double d) {
		return d == Math.rint( d) ? Long.toString( ( long) d) : Double.toString( d);
	}

	static final class Result {
		long jobs;
		long elapsedNs;
		long rampNs;
		int iters;
		int shards;
		int batch;
		int backlog;
		String prodPinned = "-";
		double foreignCpus = Double.NaN;
		/**
		 * context switches per job in the measured window, of the workers and JVM threads (not the producers): voluntary
		 * (mostly parks) and involuntary (preemptions)
		 */
		double vcsPerJob = Double.NaN;
		double ivcsPerJob = Double.NaN;

		void contextSwitches( long[] cs0, long[] cs1) {
			if ( cs0 != null && cs1 != null && jobs > 0) {
				vcsPerJob = ( double) ( cs1[ 0] - cs0[ 0]) / jobs;
				ivcsPerJob = ( double) ( cs1[ 1] - cs0[ 1]) / jobs;
			}
		}

		double mjobsPerSec() {
			return elapsedNs > 0 ? 1e3 * jobs / elapsedNs : 0;
		}
	}

	/** which CPU each producer and worker is pinned to, -1 = not pinned */
	static final class CpuPlan {
		final int[] producers;
		final int[] workers;

		CpuPlan( Topology topo, Pin pin, int nProducers, int nWorkers) {
			producers = new int[ nProducers];
			workers = new int[ nWorkers];
			Arrays.fill( producers, - 1);
			Arrays.fill( workers, - 1);
			if ( pin == Pin.NONE || ! topo.canPin) {
				return;
			}
			int[] order = topo.order( pin);
			if ( nProducers + nWorkers <= order.length) {
				for ( int p = 0; p < nProducers; p++) {
					producers[ p] = order[ p];
				}
				for ( int w = 0; w < nWorkers; w++) {
					workers[ w] = order[ nProducers + w];
				}
			} else { // not enough hardware threads: producers float
				for ( int w = 0; w < Math.min( nWorkers, order.length); w++) {
					workers[ w] = order[ w];
				}
			}
		}

		String producersPinned() {
			return producers.length > 0 && producers[ 0] >= 0 ? "yes" : "no";
		}
	}

	/** jobs worth about 20 ms of ideal work, within [lower bound that keeps workers busy, configured backlog] */
	static int effectiveBacklog( Settings s, Kind kind, int nWorkers, double jobNs) {
		int min = 2 * s.chunk * s.producers + 2 * nWorkers * ( kind.batched() ? s.batch : 1) + 64;
		double ideal = jobNs > 0 ? nWorkers * 20e6 / jobNs : Double.MAX_VALUE;
		return ( int) Math.max( min, Math.min( s.backlog, ideal));
	}

	static Result run( Settings s, Topology topo, Kind kind, Pin pin, int nWorkers, double jobNs, int runMs, double nsPerIter)
			throws InterruptedException {
		CpuPlan plan = new CpuPlan( topo, pin, s.producers, nWorkers);
		if ( kind == Kind.NONE) {
			return runBaseline( s, plan, nWorkers, jobNs, runMs, nsPerIter);
		}
		final int nProducers = s.producers;
		final int backlog = effectiveBacklog( s, kind, nWorkers, jobNs);
		Pipeline.Config cfg = new Pipeline.Config();
		cfg.backlog = backlog;
		cfg.batch = s.batch;
		cfg.shards = s.shards;
		cfg.chunk = s.chunk;
		final Pipeline pl = Pipeline.create( kind, nWorkers, nProducers, cfg);
		int poolSize = Pipeline.nextPow2( Math.max( 4096, 2 * backlog / nProducers + 2 * s.chunk));
		final Job[][] pools = new Job[ nProducers][];
		for ( int p = 0; p < nProducers; p++) {
			pools[ p] = Job.pool( poolSize, jobNs, nsPerIter, s.ilp(), s.exp(), 17 + p, pl::newJob);
		}
		pl.start( plan.workers);

		final Counters produced = new Counters( nProducers);
		final CountDownLatch ready = new CountDownLatch( nProducers);
		final CountDownLatch go = new CountDownLatch( 1);
		final long[] deadline = new long[ 1];
		Thread[] producers = new Thread[ nProducers];
		for ( int p = 0; p < nProducers; p++) {
			final int pi = p;
			producers[ p] = Pipeline.daemon( () -> {
				Topology.pin( plan.producers[ pi]);
				ready.countDown();
				try {
					go.await();
					produce( pl, pi, pools[ pi], produced, nProducers, backlog, s.chunk, deadline[ 0]);
				} catch ( InterruptedException e) {
					// stop
				}
			}, PRODUCER + p);
			producers[ p].start();
		}
		ready.await();

		SysLoad load = new SysLoad();
		final long t0 = System.nanoTime();
		deadline[ 0] = t0 + runMs * 1_000_000L;
		go.countDown();
		// steady state starts once every worker could have completed a job or two
		long ta, ca;
		for ( ;;) {
			long c = pl.completed();
			long now = System.nanoTime();
			if ( c >= 2L * nWorkers || now - t0 > runMs * 250_000L) {
				ta = now;
				ca = c;
				break;
			}
			LockSupport.parkNanos( 10_000);
		}
		long[] cs0 = SysLoad.contextSwitches( PRODUCER);
		for ( Thread t : producers) {
			t.join();
		}
		final long total = produced.sum();
		long c;
		while ( ( c = pl.completed()) < total) {
			long now = System.nanoTime();
			double perNs = ( double) ( c - ca) / Math.max( 1, now - ta);
			long eta = perNs > 0 ? ( long) ( ( total - c) / perNs) : 1_000_000;
			LockSupport.parkNanos( Math.max( 20_000, Math.min( 5_000_000, eta / 2)));
		}
		long tb = System.nanoTime();
		long[] cs1 = SysLoad.contextSwitches( PRODUCER);
		double foreign = load.foreignCpus();
		pl.stop();

		Result r = new Result();
		r.jobs = total - ca;
		r.elapsedNs = tb - ta;
		r.rampNs = ta - t0;
		r.iters = pools[ 0][ 0].iters;
		r.shards = kind.sharded() ? Math.min( nWorkers, s.shards > 0 ? s.shards : nWorkers) : 1;
		r.batch = kind.batched() ? s.batch : 1;
		r.backlog = backlog;
		r.prodPinned = plan.producersPinned();
		r.foreignCpus = foreign;
		r.contextSwitches( cs0, cs1);
		return r;
	}

	/**
	 * Submits jobs until the deadline. At most backlog jobs are in flight: when that is reached, the producer parks
	 * until the workers have worked off half of it, so it reads the workers' counters rarely.
	 */
	static void produce( Pipeline pl, int p, Job[] pool, Counters produced, int nProducers, long backlog, int chunk, long deadline)
			throws InterruptedException {
		final int mask = pool.length - 1;
		final long full = backlog - ( long) chunk * nProducers;
		final long low = backlog / 2;
		long n = 0;
		int idx = 0;
		long slack = 0;
		for ( ;;) {
			if ( slack < chunk) {
				long inFlight = produced.sum() - pl.completed();
				if ( inFlight > full) {
					do {
						if ( System.nanoTime() >= deadline) {
							return;
						}
						LockSupport.parkNanos( 20_000);
						inFlight = produced.sum() - pl.completed();
					} while ( inFlight > low);
				}
				slack = ( backlog - inFlight) / nProducers;
			}
			for ( int k = 0; k < chunk; k++) {
				Job j = pool[ idx];
				idx = ( idx + 1) & mask;
				j.seq = n + k;
				pl.submit( j, p);
			}
			n += chunk;
			slack -= chunk;
			produced.set( p, n);
			if ( System.nanoTime() >= deadline) {
				return;
			}
		}
	}

	/** W threads run the same jobs from private arrays: the throughput a perfect queue would allow */
	static Result runBaseline( Settings s, CpuPlan plan, int nWorkers, double jobNs, int runMs, double nsPerIter) throws InterruptedException {
		final Job[][] pools = new Job[ nWorkers][];
		for ( int w = 0; w < nWorkers; w++) {
			pools[ w] = Job.pool( 4096, jobNs, nsPerIter, s.ilp(), s.exp(), 17 + w, Job::new);
		}
		final Counters done = new Counters( nWorkers);
		final CountDownLatch ready = new CountDownLatch( nWorkers);
		final CountDownLatch go = new CountDownLatch( 1);
		final long[] deadline = new long[ 1];
		final int check = ( int) Math.max( 1, Math.min( 1024, 20_000 / Math.max( jobNs, 1)));
		Thread[] threads = new Thread[ nWorkers];
		for ( int w = 0; w < nWorkers; w++) {
			final int slot = w;
			threads[ w] = Pipeline.daemon( () -> {
				Topology.pin( plan.workers[ slot]);
				ready.countDown();
				try {
					go.await();
				} catch ( InterruptedException e) {
					return;
				}
				final Job[] pool = pools[ slot];
				final int mask = pool.length - 1;
				final long dl = deadline[ 0];
				long n = 0;
				int idx = 0;
				do {
					for ( int k = 0; k < check; k++) {
						pool[ idx].run();
						idx = ( idx + 1) & mask;
					}
					n += check;
				} while ( System.nanoTime() < dl);
				done.set( slot, n);
			}, "baseline-" + w);
			threads[ w].start();
		}
		ready.await();
		SysLoad load = new SysLoad();
		long[] cs0 = SysLoad.contextSwitches( "baseline-");
		long t0 = System.nanoTime();
		deadline[ 0] = t0 + runMs * 1_000_000L;
		go.countDown();
		for ( Thread t : threads) {
			t.join();
		}
		Result r = new Result();
		r.elapsedNs = System.nanoTime() - t0;
		r.foreignCpus = load.foreignCpus();
		r.jobs = done.sum();
		r.contextSwitches( cs0, SysLoad.contextSwitches( "baseline-"));
		r.iters = pools[ 0][ 0].iters;
		return r;
	}

	// ----------------------------------------------------------------------------------------------------------------
	// options

	static final class Settings {
		List<Kind> kinds = new ArrayList<>();
		List<Double> jobsNs = new ArrayList<>();
		List<Integer> threads = new ArrayList<>();
		List<Pin> pins = new ArrayList<>();
		int producers, runMs, reps, backlog, batch, shards, warmupMs;
		double nsPerIter;
		int chunk = 64;
		String work, dist, out, machine;
		boolean fork, child;

		Settings() {
		}

		Settings( Options o, Topology topo) {
			String q = o.get( "queues");
			if ( q.equalsIgnoreCase( "all")) {
				kinds.addAll( Arrays.asList( Kind.values()));
			} else {
				for ( String k : q.split( ",")) {
					kinds.add( Kind.valueOf( k.trim().toUpperCase()));
				}
			}
			child = o.flag( "child");
			if ( ! child && ! kinds.contains( Kind.NONE)) {
				kinds.add( 0, Kind.NONE);
			}
			for ( String d : o.get( "jobs").split( ",")) {
				jobsNs.add( Double.parseDouble( d.trim()));
			}
			Collections.sort( jobsNs);
			int c = topo.cores, h = topo.hwThreads();
			TreeSet<Integer> ts = new TreeSet<>();
			if ( o.get( "threads").equalsIgnoreCase( "auto")) {
				for ( int w = 1; w < c; w *= 2) {
					ts.add( w);
				}
				ts.add( Math.max( 1, c - 1));
				ts.add( c);
				if ( h > c) {
					ts.add( ( c + h) / 2);
					ts.add( h - 1);
					ts.add( h);
				}
			} else {
				for ( String t : o.get( "threads").split( ",")) {
					ts.add( evalCount( t, c, h));
				}
			}
			for ( int w : ts) {
				if ( w >= 1) {
					threads.add( w);
				}
			}
			for ( String p : o.get( "pins").split( ",")) {
				Pin pin = Pin.valueOf( p.trim().toUpperCase());
				if ( pin == Pin.NONE || topo.canPin) {
					pins.add( pin);
				} else if ( ! child) {
					System.err.println( "pinning not supported here, skipping " + pin);
				}
			}
			producers = Integer.parseInt( o.get( "producers"));
			runMs = Integer.parseInt( o.get( "runMs"));
			reps = Integer.parseInt( o.get( "reps"));
			backlog = Integer.parseInt( o.get( "backlog"));
			batch = Integer.parseInt( o.get( "batch"));
			shards = Integer.parseInt( o.get( "shards"));
			warmupMs = Integer.parseInt( o.get( "warmupMs"));
			nsPerIter = Double.parseDouble( o.get( "nsPerIter"));
			work = o.get( "work");
			dist = o.get( "dist");
			if ( ! work.equals( "spin") && ! work.equals( "ilp")) {
				throw new IllegalArgumentException( "--work spin|ilp");
			}
			if ( ! dist.equals( "const") && ! dist.equals( "exp")) {
				throw new IllegalArgumentException( "--dist const|exp");
			}
			machine = o.get( "machine").isEmpty() ? hostName() : o.get( "machine");
			out = o.get( "out").isEmpty()
					? "queuebench-" + machine + "-" + new SimpleDateFormat( "yyyyMMdd-HHmm").format( new Date()) + ".csv"
					: o.get( "out");
			fork = Boolean.parseBoolean( o.get( "fork"));
		}

		Settings copyFor( Kind k) {
			Settings c = new Settings();
			c.kinds = Collections.singletonList( k);
			c.jobsNs = jobsNs;
			c.threads = threads;
			c.pins = pins;
			c.producers = producers;
			c.runMs = runMs;
			c.reps = reps;
			c.backlog = backlog;
			c.batch = batch;
			c.shards = shards;
			c.warmupMs = warmupMs;
			c.nsPerIter = nsPerIter;
			c.chunk = chunk;
			c.work = work;
			c.dist = dist;
			c.out = out;
			c.machine = machine;
			c.child = true;
			return c;
		}

		boolean ilp() {
			return "ilp".equals( work);
		}

		boolean exp() {
			return "exp".equals( dist);
		}
	}

	/** N, C, H, or C/H followed by one of +-* / and a number: C-1, H/2, C*2 */
	static int evalCount( String tok, int cores, int hw) {
		String t = tok.trim().toUpperCase();
		int pos = 0;
		int base;
		if ( t.startsWith( "C") || t.startsWith( "H")) {
			base = t.charAt( 0) == 'C' ? cores : hw;
			pos = 1;
		} else {
			while ( pos < t.length() && Character.isDigit( t.charAt( pos))) {
				pos++;
			}
			base = Integer.parseInt( t.substring( 0, pos));
		}
		if ( pos == t.length()) {
			return base;
		}
		int arg = Integer.parseInt( t.substring( pos + 1).trim());
		switch ( t.charAt( pos)) {
		case '+':
			return base + arg;
		case '-':
			return base - arg;
		case '*':
			return base * arg;
		case '/':
			return base / arg;
		default:
			throw new IllegalArgumentException( "bad thread count: " + tok);
		}
	}

	static String hostName() {
		String h = System.getenv( "COMPUTERNAME");
		if ( h == null) {
			h = System.getenv( "HOSTNAME");
		}
		if ( h == null) {
			try {
				h = InetAddress.getLocalHost().getHostName();
			} catch ( Exception e) {
				h = "unknown";
			}
		}
		int dot = h.indexOf( '.');
		return dot > 0 ? h.substring( 0, dot) : h;
	}

	static final class Options {
		private final Map<String, String> given = new LinkedHashMap<>();
		private final Map<String, String> defaults = new LinkedHashMap<>();

		Options( String[] args) {
			for ( String[] opt : OPTIONS) {
				defaults.put( opt[ 0], opt[ 1]);
			}
			for ( int i = 0; i < args.length; i++) {
				String a = args[ i];
				if ( ! a.startsWith( "--")) {
					throw new IllegalArgumentException( "expected --option, got " + a);
				}
				String k = a.substring( 2);
				String v;
				int eq = k.indexOf( '=');
				if ( eq >= 0) {
					v = k.substring( eq + 1);
					k = k.substring( 0, eq);
				} else if ( i + 1 < args.length && ! args[ i + 1].startsWith( "--")) {
					v = args[ ++ i];
				} else {
					v = "true";
				}
				if ( ! defaults.containsKey( k)) {
					usage( System.err);
					throw new IllegalArgumentException( "unknown option --" + k);
				}
				given.put( k, v);
			}
		}

		String get( String k) {
			String v = given.get( k);
			return v != null ? v : defaults.get( k);
		}

		boolean flag( String k) {
			return Boolean.parseBoolean( get( k));
		}

		List<String> toArgs( Map<String, String> overrides) {
			Map<String, String> m = new LinkedHashMap<>( given);
			m.putAll( overrides);
			List<String> l = new ArrayList<>();
			for ( Map.Entry<String, String> e : m.entrySet()) {
				l.add( "--" + e.getKey() + "=" + e.getValue());
			}
			return l;
		}
	}
}
