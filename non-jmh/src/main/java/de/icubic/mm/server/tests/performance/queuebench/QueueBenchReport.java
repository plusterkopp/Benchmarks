package de.icubic.mm.server.tests.performance.queuebench;

import de.icubic.mm.server.tests.performance.queuebench.Pipeline.Kind;

import java.io.*;
import java.nio.charset.*;
import java.nio.file.*;
import java.util.*;

/**
 * Turns a {@link QueueBench} CSV into a Markdown report. Usage: {@code java ...QueueBenchReport file.csv}; writes
 * file.md next to it and prints it.
 * <p>
 * X = completed jobs per second, median over the repetitions. Efficiency = X(queue) / X(no queue) with the same
 * number of workers on the same CPUs. d50 = job duration where efficiency is 50%: there the hand-off costs as much
 * worker time as the job itself, so d50 approximates the per-job overhead. d90 = shortest job duration from which on
 * efficiency stays at 90% or more.
 */
public final class QueueBenchReport {

	public static void main( String[] args) throws IOException {
		if ( args.length != 1) {
			System.err.println( "usage: QueueBenchReport file.csv");
			System.exit( 1);
		}
		Path csv = Paths.get( args[ 0]);
		String r = report( csv);
		Path md = Paths.get( args[ 0].replaceAll( "\\.csv$", "") + ".md");
		Files.write( md, r.getBytes( StandardCharsets.UTF_8));
		System.out.println( r);
		System.out.println( "written to " + md);
	}

	private final Map<String, String> meta = new LinkedHashMap<>();
	private final Map<String, List<Double>> samples = new HashMap<>();
	/** voluntary context switches per job of workers and JVM threads, per key */
	private final Map<String, List<Double>> parks = new HashMap<>();
	private final Map<String, Double> medians = new HashMap<>();
	/** spin iterations per job, per key: the work a job really does, whatever its calibrated duration */
	private final Map<String, Integer> iters = new HashMap<>();
	private final List<String> queues = new ArrayList<>();
	private final List<String> pins = new ArrayList<>();
	private final TreeSet<Integer> workers = new TreeSet<>();
	private final TreeSet<Double> jobs = new TreeSet<>();
	private final TreeSet<Integer> producers = new TreeSet<>();
	private int cores;
	private int hw;
	private final List<Double> foreign = new ArrayList<>();

	static String report( Path csv) throws IOException {
		QueueBenchReport r = new QueueBenchReport();
		r.read( csv);
		return r.build();
	}

	private void read( Path csv) throws IOException {
		Map<String, Integer> col = null;
		Set<String> pinSet = new HashSet<>();
		for ( String line : Files.readAllLines( csv, StandardCharsets.UTF_8)) {
			if ( line.trim().isEmpty()) {
				continue;
			}
			if ( line.startsWith( "#")) {
				String m = line.substring( 1).trim();
				int eq = m.indexOf( '=');
				if ( eq > 0) {
					meta.putIfAbsent( m.substring( 0, eq), m.substring( eq + 1));
				}
				continue;
			}
			String[] f = line.split( ",", - 1);
			if ( col == null || f[ 0].equals( "machine")) {
				col = new HashMap<>();
				for ( int i = 0; i < f.length; i++) {
					col.put( f[ i], i);
				}
				continue;
			}
			String q = f[ col.get( "queue")];
			String pin = f[ col.get( "pin")];
			int p = Integer.parseInt( f[ col.get( "producers")]);
			int w = Integer.parseInt( f[ col.get( "workers")]);
			double d = Double.parseDouble( f[ col.get( "job_ns")]);
			double x = Double.parseDouble( f[ col.get( "mjobs_per_s")]);
			if ( ! queues.contains( q)) {
				queues.add( q);
			}
			pinSet.add( pin);
			workers.add( w);
			jobs.add( d);
			producers.add( p);
			samples.computeIfAbsent( key( q, pin, p, w, d), k -> new ArrayList<>()).add( x);
			Integer ic = col.get( "iters");
			if ( ic != null && ic < f.length && ! f[ ic].isEmpty()) {
				iters.put( key( q, pin, p, w, d), Integer.parseInt( f[ ic]));
			}
			Integer vc = col.get( "vcs_per_job");
			if ( vc != null && vc < f.length && ! f[ vc].isEmpty()) {
				double v = Double.parseDouble( f[ vc]);
				if ( ! Double.isNaN( v)) {
					parks.computeIfAbsent( key( q, pin, p, w, d), k -> new ArrayList<>()).add( Math.max( 0, v));
				}
			}
			Integer fc = col.get( "foreign_cpus");
			if ( fc != null && fc < f.length && ! f[ fc].isEmpty()) {
				double v = Double.parseDouble( f[ fc]);
				if ( ! Double.isNaN( v)) {
					foreign.add( v);
				}
			}
		}
		queues.sort( Comparator.comparingInt( q -> {
			try {
				return Kind.valueOf( q).ordinal();
			} catch ( IllegalArgumentException e) {
				return Integer.MAX_VALUE;
			}
		}));
		for ( String pin : new String[] { "NONE", "SPREAD", "COMPACT" }) {
			if ( pinSet.contains( pin)) {
				pins.add( pin);
			}
		}
		for ( Map.Entry<String, List<Double>> e : samples.entrySet()) {
			medians.put( e.getKey(), median( e.getValue()));
		}
		cores = Integer.parseInt( meta.getOrDefault( "cores", "0"));
		hw = Integer.parseInt( meta.getOrDefault( "hw_threads", "0"));
	}

	private static String key( String q, String pin, int p, int w, double d) {
		return q + "|" + pin + "|" + p + "|" + w + "|" + d;
	}

	private double x( String q, String pin, int p, int w, double d) {
		Double v = medians.get( key( q, pin, p, w, d));
		return v == null ? Double.NaN : v;
	}

	/**
	 * throughput relative to the baseline in work done (spin iterations per second), not in jobs: each child JVM
	 * calibrates its own iterations per job, and a calibration that is off by some percent would otherwise show up as
	 * the same error in the efficiency. Jobs without iterations (0 ns) are compared per job.
	 */
	private double eff( String q, String pin, int p, int w, double d) {
		double r = x( q, pin, p, w, d) / x( "NONE", pin, p, w, d);
		Integer iq = iters.get( key( q, pin, p, w, d));
		Integer in = iters.get( key( "NONE", pin, p, w, d));
		if ( iq != null && in != null && iq > 0 && in > 0) {
			r *= ( double) iq / in;
		}
		return r;
	}


	private String build() {
		StringBuilder sb = new StringBuilder();
		sb.append( "# Queue hand-off benchmark: ").append( meta.getOrDefault( "machine", "?")).append( "\n\n");
		sb.append( "- ").append( meta.getOrDefault( "topology", "")).append( "\n");
		sb.append( "- ").append( meta.getOrDefault( "jvm", "")).append( ", GC ").append( meta.getOrDefault( "gc", "")).append( ", ")
				.append( meta.getOrDefault( "os", "")).append( "\n");
		sb.append( "- ").append( meta.getOrDefault( "settings", "")).append( ", started ").append( meta.getOrDefault( "date", "")).append( "\n");
		sb.append( "- C = ").append( cores).append( " cores, H = ").append( hw).append( " hardware threads. W = workers.")
				.append( " X = jobs/s (median of repetitions). Efficiency = X / X without queue, same W on the same CPUs.\n");
		sb.append( "- d50: job duration at which efficiency first reaches 50%, where the hand-off costs about as much as the job"
				+ " itself. d90: job duration at which efficiency first reaches 90%. Both interpolated on a log scale; a later dip"
				+ " below the threshold is usually other load, see the spread figures.\n"
				+ "- d90 is only about 2 x d50 when a serialized step caps throughput (the producer, a lock), and about 9 x d50 when"
				+ " every job carries a fixed overhead on the worker (contention, wake-ups).\n"
				+ "- Efficiency compares work done (spin iterations per second), so calibration differences between the JVMs of"
				+ " the queue kinds cancel out. Job durations are calibrated on one busy core; with all cores busy the clock is"
				+ " lower and jobs take longer than their nominal duration.\n\n");
		noise( sb);
		for ( int p : producers) {
			if ( producers.size() > 1) {
				sb.append( "# ").append( p).append( " producer(s)\n\n");
			}
			thresholds( sb, p, 0.9, "d90: job duration (ns) at which efficiency reaches 90%");
			thresholds( sb, p, 0.5, "d50: break-even job (ns), about the per-job hand-off cost");
			capacity( sb, p);
			efficiencyTables( sb, p);
			parkTables( sb, p);
			pinning( sb, p);
			baseline( sb, p);
		}
		sb.append( "## Queue kinds\n\n");
		for ( String q : queues) {
			try {
				sb.append( "- **").append( q).append( "**: ").append( Kind.valueOf( q).description).append( "\n");
			} catch ( IllegalArgumentException e) {
				sb.append( "- **").append( q).append( "**\n");
			}
		}
		return sb.toString();
	}

	private void noise( StringBuilder sb) {
		if ( ! foreign.isEmpty()) {
			int busy = 0;
			for ( double v : foreign) {
				if ( v > 0.5) {
					busy++;
				}
			}
			sb.append( String.format( Locale.ROOT, "Other processes used more than 0.5 CPUs during %d of %d runs (max %.1f CPUs, at start %s).%s%n%n", busy,
					foreign.size(), Collections.max( foreign), meta.getOrDefault( "foreign_cpus_at_start", "?"),
					busy > foreign.size() / 20 ? " **These results are disturbed by other load.**" : ""));
		}
		if ( meta.containsKey( "power")) {
			sb.append( "CPU power policy: ").append( meta.get( "power")).append( ".\n\n");
		}
		List<Double> spreads = new ArrayList<>();
		String worst = "";
		double worstV = 0;
		for ( Map.Entry<String, List<Double>> e : samples.entrySet()) {
			List<Double> v = e.getValue();
			if ( v.size() < 2) {
				continue;
			}
			double s = Collections.max( v) / Collections.min( v) - 1;
			spreads.add( s);
			if ( s > worstV) {
				worstV = s;
				worst = e.getKey().replace( '|', ' ');
			}
		}
		if ( spreads.isEmpty()) {
			return;
		}
		Collections.sort( spreads);
		sb.append( String.format( Locale.ROOT, "Spread across repetitions (max/min - 1): median %.1f%%, 90th percentile %.1f%%, worst %.0f%% (%s).%n%n",
				100 * spreads.get( spreads.size() / 2), 100 * spreads.get( ( int) ( spreads.size() * 0.9)), 100 * worstV, worst));
		// by pinning and load level, jobs >= 1 us, where the hand-off no longer dominates
		List<String> heads = Arrays.asList( "W <= C: median", "p90", "W > C: median", "p90");
		List<String> rows = new ArrayList<>();
		List<String[]> cells = new ArrayList<>();
		for ( String pin : pins) {
			List<Double> lo = new ArrayList<>(), hi = new ArrayList<>();
			for ( Map.Entry<String, List<Double>> e : samples.entrySet()) {
				String[] k = e.getKey().split( "\\|");
				List<Double> v = e.getValue();
				if ( ! k[ 1].equals( pin) || Double.parseDouble( k[ 4]) < 1000 || v.size() < 2) {
					continue;
				}
				( Integer.parseInt( k[ 3]) <= cores ? lo : hi).add( Collections.max( v) / Collections.min( v) - 1);
			}
			rows.add( pin);
			cells.add( new String[] { pctile( lo, 0.5), pctile( lo, 0.9), pctile( hi, 0.5), pctile( hi, 0.9) });
		}
		sb.append( "Spread across repetitions for jobs >= 1 us, by pinning:\n\n");
		table( sb, "pinning", heads, rows, cells);
	}

	private static String pctile( List<Double> v, double q) {
		if ( v.isEmpty()) {
			return "-";
		}
		List<Double> s = new ArrayList<>( v);
		Collections.sort( s);
		return String.format( Locale.ROOT, "%.1f%%", 100 * s.get( Math.min( s.size() - 1, ( int) ( s.size() * q))));
	}

	/** job duration at which the efficiency first reaches target */
	private void thresholds( StringBuilder sb, int p, double target, String title) {
		sb.append( "## ").append( title).append( "\n\n");
		for ( String pin : pins) {
			List<String> heads = new ArrayList<>();
			for ( int w : workers) {
				heads.add( "W=" + w);
			}
			List<String> rows = new ArrayList<>();
			List<String[]> cells = new ArrayList<>();
			for ( String q : queues) {
				if ( q.equals( "NONE")) {
					continue;
				}
				rows.add( q);
				String[] c = new String[ workers.size()];
				int i = 0;
				for ( int w : workers) {
					c[ i++] = threshold( q, pin, p, w, target);
				}
				cells.add( c);
			}
			sb.append( "pinning ").append( pin).append( "\n\n");
			table( sb, "queue", heads, rows, cells);
		}
	}

	private String threshold( String q, String pin, int p, int w, double target) {
		int prev = - 1;
		double prevD = 0, prevE = 0;
		for ( double d : jobs) {
			double e = eff( q, pin, p, w, d);
			if ( Double.isNaN( e)) {
				continue;
			}
			if ( e >= target) {
				if ( prev < 0) {
					return "<=" + sig2( d);
				}
				double frac = ( target - prevE) / ( e - prevE);
				double v = prevD <= 0 ? prevD + frac * ( d - prevD) : Math.exp( Math.log( prevD) + frac * ( Math.log( d) - Math.log( prevD)));
				return sig2( v);
			}
			prev = 1;
			prevD = d;
			prevE = e;
		}
		return prev < 0 ? "-" : ">" + sig2( prevD);
	}

	/**
	 * jobs of the shortest duration (normally 0 ns): the most a queue can hand off. With few producers this is usually
	 * capped by the producers, and more workers can only lower it (contention, wake-ups).
	 */
	private void capacity( StringBuilder sb, int p) {
		double d0 = jobs.first();
		sb.append( "## Capacity: million jobs/s with ").append( QueueBench.fmt( d0)).append( " ns jobs\n\n");
		sb.append( "Hand-off rate when the workers have no work of their own and so wait for the producer: the worst case for"
				+ " queues that park idle workers, since then nearly every hand-off pays a wake-up (see parks per job). Some queues"
				+ " therefore move more jobs per second with 250 ns or 1 us jobs than here. A row that falls with W shows that"
				+ " more waiting workers cost the producer time (contended cache lines, wake-ups) or take CPU from it.\n\n");
		for ( String pin : pins) {
			List<String> heads = new ArrayList<>();
			for ( int w : workers) {
				heads.add( "W=" + w);
			}
			heads.add( "peak at W");
			heads.add( "W=" + workers.last() + " vs peak");
			List<String> rows = new ArrayList<>();
			List<String[]> cells = new ArrayList<>();
			for ( String q : queues) {
				if ( q.equals( "NONE")) {
					continue;
				}
				rows.add( q);
				String[] c = new String[ heads.size()];
				int i = 0;
				double best = 0;
				int bestW = 0;
				for ( int w : workers) {
					double v = x( q, pin, p, w, d0);
					c[ i++] = mj( v);
					if ( v > best) {
						best = v;
						bestW = w;
					}
				}
				c[ i++] = bestW > 0 ? "" + bestW : "-";
				double last = x( q, pin, p, workers.last(), d0);
				c[ i] = best > 0 && ! Double.isNaN( last) ? String.format( Locale.ROOT, "%.0f%%", 100 * last / best) : "-";
				cells.add( c);
			}
			sb.append( "pinning ").append( pin).append( "\n\n");
			table( sb, "queue", heads, rows, cells);
		}
	}

	private void efficiencyTables( StringBuilder sb, int p) {
		TreeSet<Integer> show = new TreeSet<>();
		show.add( workers.first());
		if ( workers.contains( cores)) {
			show.add( cores);
		}
		show.add( workers.last());
		sb.append( "## Efficiency (%) by job duration (ns)\n\n");
		for ( int w : show) {
			for ( String pin : pins) {
				List<String> heads = new ArrayList<>();
				for ( double d : jobs) {
					heads.add( QueueBench.fmt( d));
				}
				List<String> rows = new ArrayList<>();
				List<String[]> cells = new ArrayList<>();
				for ( String q : queues) {
					if ( q.equals( "NONE")) {
						continue;
					}
					rows.add( q);
					String[] c = new String[ heads.size()];
					int i = 0;
					for ( double d : jobs) {
						c[ i++] = pct( eff( q, pin, p, w, d));
					}
					cells.add( c);
				}
				sb.append( "W=").append( w).append( ", pinning ").append( pin).append( "\n\n");
				table( sb, "queue", heads, rows, cells);
			}
		}
	}

	/** voluntary context switches per job: how often a worker parked, at the same W as the efficiency tables */
	private void parkTables( StringBuilder sb, int p) {
		if ( parks.isEmpty()) {
			return;
		}
		String pin = pins.get( 0);
		TreeSet<Integer> show = new TreeSet<>();
		if ( workers.contains( cores)) {
			show.add( cores);
		}
		show.add( workers.last());
		sb.append( "## Parks per job\n\n");
		sb.append( "Voluntary context switches per job of the workers (and JVM threads), not the producers. About 1 means a"
				+ " worker ran dry and parked for nearly every job, so the producer pays a wake-up (a futex call) per hand-off;"
				+ " a queue in that state is far slower than the same queue with busy workers.\n\n");
		for ( int w : show) {
			List<String> heads = new ArrayList<>();
			for ( double d : jobs) {
				heads.add( QueueBench.fmt( d));
			}
			List<String> rows = new ArrayList<>();
			List<String[]> cells = new ArrayList<>();
			for ( String q : queues) {
				if ( q.equals( "NONE")) {
					continue;
				}
				String[] c = new String[ heads.size()];
				int i = 0;
				boolean any = false;
				for ( double d : jobs) {
					List<Double> v = parks.get( key( q, pin, p, w, d));
					any |= v != null;
					c[ i++] = v == null ? "-" : String.format( Locale.ROOT, "%.2f", median( v));
				}
				if ( any) {
					rows.add( q);
					cells.add( c);
				}
			}
			sb.append( "W=").append( w).append( ", pinning ").append( pin).append( "\n\n");
			table( sb, "queue", heads, rows, cells);
		}
	}

	/** throughput with pinning relative to unpinned, at the shortest job and at the job closest to 1 us */
	private void pinning( StringBuilder sb, int p) {
		if ( ! pins.contains( "NONE") || pins.size() < 2) {
			return;
		}
		double d1 = jobs.first();
		for ( double d : jobs) {
			if ( Math.abs( Math.log( Math.max( d, 1) / 1000)) < Math.abs( Math.log( Math.max( d1, 1) / 1000))) {
				d1 = d;
			}
		}
		Set<Double> ds = new LinkedHashSet<>( Arrays.asList( jobs.first(), d1));
		sb.append( "## Pinning: throughput change against unpinned (%)\n\n");
		// summary: median over all queue kinds and the job durations of a range
		double[][] ranges = { { 1, 999 }, { 1000, 9999 }, { 10000, Double.MAX_VALUE } };
		String[] rangeNames = { "jobs < 1 us", "jobs 1-10 us", "jobs >= 10 us" };
		List<String> sheads = new ArrayList<>();
		for ( int w : workers) {
			sheads.add( "W=" + w);
		}
		List<String> srows = new ArrayList<>();
		List<String[]> scells = new ArrayList<>();
		for ( String pin : pins) {
			if ( pin.equals( "NONE")) {
				continue;
			}
			for ( int r = 0; r < ranges.length; r++) {
				String[] c = new String[ sheads.size()];
				int i = 0;
				boolean any = false;
				for ( int w : workers) {
					List<Double> ratios = new ArrayList<>();
					for ( String q : queues) {
						if ( q.equals( "NONE")) {
							continue;
						}
						for ( double d : jobs) {
							double v = x( q, pin, p, w, d) / x( q, "NONE", p, w, d);
							if ( d >= ranges[ r][ 0] && d <= ranges[ r][ 1] && ! Double.isNaN( v)) {
								ratios.add( v);
							}
						}
					}
					any |= ! ratios.isEmpty();
					c[ i++] = ratios.isEmpty() ? "-" : String.format( Locale.ROOT, "%+.0f", 100 * ( median( ratios) - 1));
				}
				if ( any) {
					srows.add( pin + ", " + rangeNames[ r]);
					scells.add( c);
				}
			}
		}
		sb.append( "Median over all queue kinds:\n\n");
		table( sb, "pinning", sheads, srows, scells);
		for ( String pin : pins) {
			if ( pin.equals( "NONE")) {
				continue;
			}
			for ( double d : ds) {
				List<String> heads = new ArrayList<>();
				for ( int w : workers) {
					heads.add( "W=" + w);
				}
				List<String> rows = new ArrayList<>();
				List<String[]> cells = new ArrayList<>();
				for ( String q : queues) {
					rows.add( q);
					String[] c = new String[ heads.size()];
					int i = 0;
					for ( int w : workers) {
						double r = x( q, pin, p, w, d) / x( q, "NONE", p, w, d);
						c[ i++] = Double.isNaN( r) ? "-" : String.format( Locale.ROOT, "%+.0f", 100 * ( r - 1));
					}
					cells.add( c);
				}
				sb.append( pin).append( " vs NONE, ").append( QueueBench.fmt( d)).append( " ns jobs\n\n");
				table( sb, "queue", heads, rows, cells);
			}
		}
	}

	private void baseline( StringBuilder sb, int p) {
		if ( ! queues.contains( "NONE")) {
			return;
		}
		sb.append( "## Without queue: speedup over 1 worker (hardware scaling)\n\n");
		for ( String pin : pins) {
			List<String> heads = new ArrayList<>();
			for ( double d : jobs) {
				if ( d > 0) {
					heads.add( QueueBench.fmt( d) + " ns");
				}
			}
			List<String> rows = new ArrayList<>();
			List<String[]> cells = new ArrayList<>();
			for ( int w : workers) {
				rows.add( "W=" + w);
				String[] c = new String[ heads.size()];
				int i = 0;
				for ( double d : jobs) {
					if ( d > 0) {
						double v = x( "NONE", pin, p, w, d) / x( "NONE", pin, p, workers.first(), d);
						c[ i++] = Double.isNaN( v) ? "-" : String.format( Locale.ROOT, "%.2f", v);
					}
				}
				cells.add( c);
			}
			sb.append( "pinning ").append( pin).append( "\n\n");
			table( sb, "workers", heads, rows, cells);
		}
	}

	// ----------------------------------------------------------------------------------------------------------------

	private static void table( StringBuilder sb, String corner, List<String> heads, List<String> rows, List<String[]> cells) {
		int[] wd = new int[ heads.size() + 1];
		wd[ 0] = corner.length();
		for ( String r : rows) {
			wd[ 0] = Math.max( wd[ 0], r.length());
		}
		for ( int i = 0; i < heads.size(); i++) {
			wd[ i + 1] = heads.get( i).length();
			for ( String[] c : cells) {
				wd[ i + 1] = Math.max( wd[ i + 1], c[ i].length());
			}
		}
		line( sb, wd, corner, heads.toArray( new String[ 0]), false);
		StringBuilder sep = new StringBuilder( "|");
		for ( int i = 0; i < wd.length; i++) {
			for ( int k = 0; k < wd[ i] + 2; k++) {
				sep.append( i > 0 && k == wd[ i] + 1 ? ':' : '-');
			}
			sep.append( '|');
		}
		sb.append( sep).append( '\n');
		for ( int r = 0; r < rows.size(); r++) {
			line( sb, wd, rows.get( r), cells.get( r), true);
		}
		sb.append( '\n');
	}

	private static void line( StringBuilder sb, int[] wd, String first, String[] rest, boolean right) {
		sb.append( "| ").append( pad( first, wd[ 0], false)).append( " |");
		for ( int i = 0; i < rest.length; i++) {
			sb.append( ' ').append( pad( rest[ i], wd[ i + 1], right)).append( " |");
		}
		sb.append( '\n');
	}

	private static String pad( String s, int w, boolean right) {
		StringBuilder b = new StringBuilder();
		if ( right) {
			for ( int i = s.length(); i < w; i++) {
				b.append( ' ');
			}
		}
		b.append( s);
		if ( ! right) {
			for ( int i = s.length(); i < w; i++) {
				b.append( ' ');
			}
		}
		return b.toString();
	}

	private static double median( List<Double> v) {
		List<Double> s = new ArrayList<>( v);
		Collections.sort( s);
		int n = s.size();
		return n % 2 == 1 ? s.get( n / 2) : ( s.get( n / 2 - 1) + s.get( n / 2)) / 2;
	}

	private static String mj( double v) {
		if ( Double.isNaN( v)) {
			return "-";
		}
		if ( v >= 100) {
			return String.format( Locale.ROOT, "%.0f", v);
		}
		if ( v >= 10) {
			return String.format( Locale.ROOT, "%.1f", v);
		}
		if ( v >= 0.1) {
			return String.format( Locale.ROOT, "%.2f", v);
		}
		return String.format( Locale.ROOT, "%.3f", v);
	}

	private static String pct( double v) {
		return Double.isNaN( v) ? "-" : String.format( Locale.ROOT, "%.0f", 100 * v);
	}

	/** rounded to two significant digits */
	static String sig2( double v) {
		if ( v <= 0) {
			return "0";
		}
		double mag = Math.pow( 10, Math.floor( Math.log10( v)) - 1);
		return String.format( Locale.ROOT, "%.0f", Math.round( v / mag) * mag);
	}
}
