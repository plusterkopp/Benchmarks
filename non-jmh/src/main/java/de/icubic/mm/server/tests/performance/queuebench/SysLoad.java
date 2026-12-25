package de.icubic.mm.server.tests.performance.queuebench;

import java.lang.management.*;
import java.nio.charset.*;
import java.nio.file.*;
import java.util.*;

/**
 * CPU time used by other processes while a run is going on, from /proc/stat (Linux only, NaN elsewhere): busy time
 * of all CPUs minus this process's CPU time, in CPUs on average. Resolution is one jiffy (10 ms) per CPU, so
 * values below about 0.3 CPUs are noise.
 */
final class SysLoad {
	private static final Path STAT = Paths.get( "/proc/stat");
	private static final double NS_PER_JIFFY = 1e9 / 100; // USER_HZ is 100 on all mainstream Linux builds

	private final long busy0;
	private final long proc0;
	private final long t0;

	SysLoad() {
		busy0 = busyJiffies();
		proc0 = processCpuNs();
		t0 = System.nanoTime();
	}

	/** other processes' CPU use since construction, in CPUs */
	double foreignCpus() {
		long busy1 = busyJiffies();
		long proc1 = processCpuNs();
		long t1 = System.nanoTime();
		if ( busy0 < 0 || busy1 < 0 || proc0 < 0 || proc1 < 0 || t1 <= t0) {
			return Double.NaN;
		}
		double other = ( busy1 - busy0) * NS_PER_JIFFY - ( proc1 - proc0);
		return Math.max( 0, other / ( t1 - t0));
	}

	/** user + nice + system + irq + softirq + steal of all CPUs, -1 if unknown */
	static long busyJiffies() {
		try {
			for ( String line : Files.readAllLines( STAT, StandardCharsets.US_ASCII)) {
				if ( line.startsWith( "cpu ")) {
					String[] f = line.trim().split( "\\s+");
					long b = 0;
					int[] busyFields = { 1, 2, 3, 6, 7, 8 };
					for ( int i : busyFields) {
						if ( i < f.length) {
							b += Long.parseLong( f[ i]);
						}
					}
					return b;
				}
			}
		} catch ( Throwable t) {
			// not Linux
		}
		return - 1;
	}

	static long processCpuNs() {
		try {
			OperatingSystemMXBean os = ManagementFactory.getOperatingSystemMXBean();
			if ( os instanceof com.sun.management.OperatingSystemMXBean) {
				return ( ( com.sun.management.OperatingSystemMXBean) os).getProcessCpuTime();
			}
		} catch ( Throwable t) {
			// not available
		}
		return - 1;
	}

	/**
	 * voluntary and involuntary context switches so far of this process's threads whose names do not start with
	 * excludePrefix, from /proc/self/task/&#42;/status (Linux only, null elsewhere). Voluntary ones are mostly parks (a
	 * thread waits for work or a lock), involuntary ones preemptions by other threads. Threads that end between two
	 * readings drop out of the sum, so exclude those (the producers).
	 */
	static long[] contextSwitches( String excludePrefix) {
		long[] r = new long[ 2];
		try ( DirectoryStream<Path> tasks = Files.newDirectoryStream( Paths.get( "/proc/self/task"))) {
			for ( Path t : tasks) {
				try {
					String name = new String( Files.readAllBytes( t.resolve( "comm")), StandardCharsets.UTF_8).trim();
					if ( excludePrefix != null && name.startsWith( excludePrefix)) {
						continue;
					}
					for ( String line : Files.readAllLines( t.resolve( "status"), StandardCharsets.US_ASCII)) {
						if ( line.startsWith( "voluntary_ctxt_switches:")) {
							r[ 0] += Long.parseLong( line.substring( line.indexOf( ':') + 1).trim());
						} else if ( line.startsWith( "nonvoluntary_ctxt_switches:")) {
							r[ 1] += Long.parseLong( line.substring( line.indexOf( ':') + 1).trim());
						}
					}
				} catch ( Exception e) {
					// thread ended meanwhile
				}
			}
			return r;
		} catch ( Throwable t) {
			return null;
		}
	}

	/** foreign load measured over the given time while this process idles */
	static double measureIdle( long ms) throws InterruptedException {
		SysLoad l = new SysLoad();
		Thread.sleep( ms);
		return l.foreignCpus();
	}

	/** CPU frequency policy, Linux only */
	static String powerPolicy() {
		List<String> parts = new ArrayList<>();
		read( "/sys/devices/system/cpu/cpufreq/policy0/scaling_driver", "driver", parts);
		read( "/sys/devices/system/cpu/cpufreq/policy0/scaling_governor", "governor", parts);
		read( "/sys/devices/system/cpu/cpufreq/policy0/energy_performance_preference", "epp", parts);
		read( "/sys/firmware/acpi/platform_profile", "profile", parts);
		read( "/sys/devices/system/cpu/cpufreq/boost", "boost", parts);
		return parts.isEmpty() ? "unknown" : String.join( ", ", parts);
	}

	private static void read( String path, String name, List<String> parts) {
		try {
			parts.add( name + " " + new String( Files.readAllBytes( Paths.get( path)), StandardCharsets.US_ASCII).trim());
		} catch ( Throwable t) {
			// absent
		}
	}
}
