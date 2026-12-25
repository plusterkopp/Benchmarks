package de.icubic.mm.server.tests.performance.queuebench;

import de.pkmd.affinity.Affinity;
import de.pkmd.affinity.AffinityManager;
import de.pkmd.affinity.CpuLayout;

import java.io.*;
import java.nio.charset.*;
import java.nio.file.*;
import java.util.*;

/**
 * The CPUs this process may use, grouped into physical cores, sockets and L3 domains, detected at run time.
 * Sources, in this order: Linux sysfs, the affinity library's {@link CpuLayout} (Windows), a flat layout of
 * {@link Runtime#availableProcessors()} CPUs without SMT.
 * <p>
 * Pinning orders:
 * <ul>
 * <li>{@link Pin#SPREAD}: one hardware thread on every physical core first (socket by socket), then the second
 * hardware thread of every core, and so on.</li>
 * <li>{@link Pin#COMPACT}: all hardware threads of a core before the next core, so two threads share a core's
 * L1/L2.</li>
 * </ul>
 */
final class Topology {

	enum Pin {
		NONE, SPREAD, COMPACT
	}

	static final class Cpu {
		final int id;
		final int socket;
		/** unique per physical core across sockets */
		final int core;
		/** index of this hardware thread among its core's threads, 0 = first */
		int smt;
		/** index of the L3 domain, -1 if unknown */
		int l3 = -1;

		Cpu( int id, int socket, int core) {
			this.id = id;
			this.socket = socket;
			this.core = core;
		}
	}

	final List<Cpu> cpus;
	final int cores;
	final int sockets;
	final int l3Domains;
	final int maxSmt;
	final String source;
	final boolean canPin;
	final String model;
	final int availableProcessors;

	private Topology( List<Cpu> cpus, String source, boolean canPin) {
		this.cpus = Collections.unmodifiableList( cpus);
		this.source = source;
		this.canPin = canPin;
		Set<Integer> coreSet = new HashSet<>();
		Set<Integer> socketSet = new HashSet<>();
		Set<Integer> l3Set = new HashSet<>();
		int ms = 0;
		for ( Cpu c : cpus) {
			coreSet.add( c.core);
			socketSet.add( c.socket);
			if ( c.l3 >= 0) {
				l3Set.add( c.l3);
			}
			ms = Math.max( ms, c.smt + 1);
		}
		cores = coreSet.size();
		sockets = socketSet.size();
		l3Domains = l3Set.size();
		maxSmt = ms;
		model = cpuModel();
		availableProcessors = Runtime.getRuntime().availableProcessors();
	}

	/** usable hardware threads (logical CPUs) */
	int hwThreads() {
		return cpus.size();
	}

	/** CPU ids in the given pinning order; empty for {@link Pin#NONE} */
	int[] order( Pin pin) {
		List<Cpu> l = new ArrayList<>( cpus);
		switch ( pin) {
		case SPREAD:
			l.sort( Comparator.<Cpu> comparingInt( c -> c.smt).thenComparingInt( c -> c.socket).thenComparingInt( c -> c.core).thenComparingInt( c -> c.id));
			break;
		case COMPACT:
			l.sort( Comparator.<Cpu> comparingInt( c -> c.socket).thenComparingInt( c -> c.core).thenComparingInt( c -> c.smt).thenComparingInt( c -> c.id));
			break;
		default:
			return new int[ 0];
		}
		int[] r = new int[ l.size()];
		for ( int i = 0; i < r.length; i++) {
			r[ i] = l.get( i).id;
		}
		return r;
	}

	String describe() {
		StringBuilder sb = new StringBuilder();
		sb.append( model).append( ": ").append( hwThreads()).append( " hardware threads, ").append( cores).append( " cores, ")
				.append( sockets).append( sockets == 1 ? " socket" : " sockets");
		if ( l3Domains > 0) {
			sb.append( ", ").append( l3Domains).append( l3Domains == 1 ? " L3 domain" : " L3 domains");
		}
		sb.append( ", up to ").append( maxSmt).append( " threads/core (").append( source).append( "), pinning ")
				.append( canPin ? "supported" : "NOT supported");
		if ( availableProcessors != hwThreads()) {
			sb.append( ", availableProcessors=").append( availableProcessors).append( " (cgroup limit?)");
		}
		return sb.toString();
	}

	/** pins the current thread to one CPU; no-op for cpu < 0 */
	static void pin( int cpu) {
		if ( cpu >= 0) {
			Affinity.setAffinity( cpu);
		}
	}

	static Topology detect() {
		BitSet allowed = null;
		try {
			allowed = Affinity.getAffinity();
		} catch ( Throwable t) {
			// no native support
		}
		int n = Runtime.getRuntime().availableProcessors();
		if ( allowed == null || allowed.cardinality() == 0) {
			allowed = new BitSet();
			allowed.set( 0, n);
		}
		List<Cpu> cpus = null;
		String source = null;
		try {
			cpus = fromSysfs( allowed);
			source = "sysfs";
		} catch ( Throwable t) {
			// not Linux
		}
		if ( cpus == null) {
			try {
				cpus = fromAffinityLayout( allowed);
				source = "affinity-lib";
			} catch ( Throwable t) {
				// no layout
			}
		}
		if ( cpus == null) {
			cpus = new ArrayList<>();
			for ( int i = 0; i < n; i++) {
				cpus.add( new Cpu( i, 0, i));
			}
			source = "flat";
		}
		assignSmtIndex( cpus);
		boolean canPin = ! "flat".equals( source) && testPinning( cpus.get( cpus.size() - 1).id);
		return new Topology( cpus, source, canPin);
	}

	private static List<Cpu> fromSysfs( BitSet allowed) throws IOException {
		Path base = Paths.get( "/sys/devices/system/cpu");
		if ( ! Files.isDirectory( base)) {
			throw new IOException( "no sysfs");
		}
		List<Cpu> cpus = new ArrayList<>();
		Map<String, Integer> l3Ids = new HashMap<>();
		for ( int id = allowed.nextSetBit( 0); id >= 0; id = allowed.nextSetBit( id + 1)) {
			Path topo = base.resolve( "cpu" + id).resolve( "topology");
			int socket = Integer.parseInt( read( topo.resolve( "physical_package_id")));
			int coreId = Integer.parseInt( read( topo.resolve( "core_id")));
			Cpu c = new Cpu( id, socket, socket * 1_000_000 + coreId);
			for ( int idx = 0; idx < 8; idx++) {
				Path cache = base.resolve( "cpu" + id).resolve( "cache").resolve( "index" + idx);
				if ( ! Files.isDirectory( cache)) {
					break;
				}
				try {
					if ( "3".equals( read( cache.resolve( "level")))) {
						String shared = read( cache.resolve( "shared_cpu_list"));
						Integer l3 = l3Ids.get( shared);
						if ( l3 == null) {
							l3 = l3Ids.size();
							l3Ids.put( shared, l3);
						}
						c.l3 = l3;
					}
				} catch ( IOException e) {
					// ignore cache info
				}
			}
			cpus.add( c);
		}
		if ( cpus.isEmpty()) {
			throw new IOException( "no cpus");
		}
		return cpus;
	}

	private static List<Cpu> fromAffinityLayout( BitSet allowed) {
		CpuLayout layout = AffinityManager.getInstance().getLayout();
		List<Cpu> cpus = new ArrayList<>();
		for ( int id = allowed.nextSetBit( 0); id >= 0 && id < layout.cpus(); id = allowed.nextSetBit( id + 1)) {
			int socket = layout.socketId( id);
			cpus.add( new Cpu( id, socket, socket * 1_000_000 + layout.coreId( id)));
		}
		if ( cpus.isEmpty()) {
			throw new IllegalStateException( "empty layout");
		}
		return cpus;
	}

	private static void assignSmtIndex( List<Cpu> cpus) {
		Map<Integer, Integer> perCore = new HashMap<>();
		List<Cpu> sorted = new ArrayList<>( cpus);
		sorted.sort( Comparator.comparingInt( c -> c.id));
		for ( Cpu c : sorted) {
			Integer k = perCore.get( c.core);
			c.smt = k == null ? 0 : k;
			perCore.put( c.core, c.smt + 1);
		}
	}

	private static boolean testPinning( int cpu) {
		final boolean[] ok = { false };
		Thread t = new Thread( () -> {
			try {
				Affinity.setAffinity( cpu);
				BitSet b = Affinity.getAffinity();
				ok[ 0] = b != null && b.cardinality() == 1 && b.get( cpu);
			} catch ( Throwable e) {
				ok[ 0] = false;
			}
		}, "pin-test");
		t.start();
		try {
			t.join();
		} catch ( InterruptedException e) {
			Thread.currentThread().interrupt();
		}
		return ok[ 0];
	}

	private static String read( Path p) throws IOException {
		return new String( Files.readAllBytes( p), StandardCharsets.US_ASCII).trim();
	}

	private static String cpuModel() {
		try {
			for ( String line : Files.readAllLines( Paths.get( "/proc/cpuinfo"), StandardCharsets.UTF_8)) {
				if ( line.startsWith( "model name") || line.startsWith( "Model") && line.contains( ":")) {
					return line.substring( line.indexOf( ':') + 1).trim();
				}
			}
		} catch ( Throwable t) {
			// not Linux
		}
		String id = System.getenv( "PROCESSOR_IDENTIFIER");
		if ( id != null) {
			return id;
		}
		return System.getProperty( "os.arch");
	}
}
