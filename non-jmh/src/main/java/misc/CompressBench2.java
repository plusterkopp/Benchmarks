/**
 *
 */
package misc;

import java.io.*;
import java.lang.management.ManagementFactory;
import java.nio.Buffer;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.text.*;
import java.util.*;
import java.util.function.*;
import java.util.regex.*;
import java.util.stream.*;
import java.util.zip.*;

/**
 *
 * versucht, einen brauchbare Parameterkombination zu finden, die Kompressionsrate und Ressourcenbedarf (RAM, Zeit)
 * unter einen Hut bringt.
 * <p>
 * Werkzeuge: 7zz (LZMA2, PPMd, BZip2), xz, zstd. Phasen:
 * <ol>
 * <li>baseline: alle Presets mit max. Threads, dazu Thread-Sweeps auf zwei Leveln und bekannte gute Kombinationen
 *     aus CompressBench als Startpunkte der Suche (Phase "seed")</li>
 * <li>sweep: um einen Anker je Familie jeden Parameter einzeln über alle Werte variieren (Sensitivität)</li>
 * <li>search: Pareto-Front (Zeit vs. Größe) je Familie bestimmen, Nachbarn der Frontpunkte messen (best first,
 *     erfolgversprechende Schritte zuerst), bis keine Kandidaten mehr übrig sind oder das Budget aufgebraucht ist.
 *     --no-prune misst auch Nachbarn geschlagener Frontpunkte und Schrittarten, die bisher fast nie getroffen haben.</li>
 * </ol>
 * Für weitere Maschinen gibt es statt der wochenlangen Suche den Schätzmodus (--estimate, --within, siehe Estimate): er
 * nutzt die Ergebnisse der anderen Maschinen und misst nur, was hier noch gewinnen könnte. Mitnehmen: das jar, die
 * neueste compressBench2-library-*.zip (alle bisherigen Ergebnisse, geschrieben mit --export und nach jedem
 * Schätzlauf) und den Korpus. Die neue Bibliothek danach zurückkopieren, so sammeln sich die Ergebnisse. Unter
 * Windows genügt 7-Zip (gleiche Version wie in der Bibliothek!), Verfahren ohne installiertes Werkzeug entfallen.
 * <p>
 * Aufruf: {@code CompressBench2 [--methods=LZMA2,PPMD,BZIP2,XZ,ZSTD] [--phases=baseline,sweep,search]
 * [--budget=Minuten] [--repeat=N] [--tmp=DIR] [--objective=wall|cpu] [--threads=1,4,16] [--no-test] [--no-prune]
 * [--dry-run] [--no-compare]
 * [--estimate] [--within=1,5,10] [--rerun=disturbed,cold,front,XZ,...] [--ignore-version=zstd,xz,7zz] [--tol=Zeit%[,Größe%]] [Dateien/Verzeichnisse...]},
 * nur Vergleich: {@code CompressBench2 --compare}, nur Bibliothek schreiben: {@code --export}, Schätzmodus an einer
 * bekannten Maschine ausprobieren, ohne zu messen: {@code --simulate=HOST [--within=1,5,10] [--methods=...]}. --dry-run zeigt, was nach Abzug der vorhandenen CSVs noch zu messen wäre.
 * <br>
 * Ohne Dateien: alle *.log im aktuellen Verzeichnis. 7z bekommt die Einzeldateien (solid), xz und zstd ein
 * einmalig erzeugtes, unkomprimiertes tar derselben Dateien. Ergebnisse werden pro Lauf an
 * compressBench2-&lt;Host&gt;-&lt;Datum&gt;.csv angehängt, im Kopf (#-Zeilen) stehen Maschine, Werkzeugversionen und
 * Korpus. Frühere CSVs derselben Maschine und desselben Korpus werden wiederverwendet; CSVs anderer Maschinen im
 * selben Verzeichnis werden zu einem Vergleich zusammengestellt (compressBench2-compare-&lt;Datum&gt;.txt/.tsv).
 * <br>
 * Temporäre Dateien (tar, Archive) liegen standardmäßig in compressBench2-tmp im aktuellen Verzeichnis, nicht in
 * einem RAM-Dateisystem (/tmp ist oft tmpfs: das tar konkurriert dort mit den Kompressoren um RAM und wird ausgelagert).
 * Je Lauf werden Störgrößen mitgeschrieben (Major Faults, unfreiwillige Kontextwechsel, CPU-Zeit anderer Prozesse,
 * Swap-In); Läufe, die dadurch geschätzt mehr als 10% langsamer waren, werden markiert und lassen sich mit
 * --rerun=disturbed nachmessen. Die Eingabe wird vor jedem Lauf in den Speicher gelesen; bei älteren CSVs ohne das kann ein
 * kurzer Lauf nach einem speicherhungrigen die Platte mitgemessen haben: --rerun=cold misst diese nach.
 *
 * @author rhelbing
 *
 */
public class CompressBench2 {

	private static final String CSV_SEP = "\t";
	public static final String COMPRESS_BENCH = "compressBench2-";
	public static final String CSV = ".csv";
	/** neue Spalten nur hinten anfügen: ältere CSVs bleiben lesbar */
	private static final String CSV_HEADER = String.join( CSV_SEP, "Family", "Level", "Threads", "Params", "Phase",
			"InputBytes", "Size", "Ratio", "WallMs", "UserMs", "SysMs", "MaxRssMB", "TestWallMs", "TestRssMB",
			"Status", "Command", "MajFaults", "InvCtxSw", "OtherCpuMs", "OtherPct", "SwapInMB", "Step");
	private static final int CSV_COMMAND = Arrays.asList( CSV_HEADER.split( CSV_SEP)).indexOf( "Command");
	/** Ergebnisse aller Maschinen in einer Datei, geschrieben mit --export */
	private static final String LIBRARY = COMPRESS_BENCH + "library-";
	/** Größenunterschied, ab dem ein Parameter im Sweep als wirksam gilt */
	private static final double SIZE_TOL = 0.001;
	/** Zeitunterschied, ab dem ein Parameter im Sweep als wirksam gilt (Messrauschen) */
	private static final double TIME_TOL = 0.03;
	/** Suche: Abstand, ab dem ein Frontpunkt als deutlich geschlagen gilt, seine offenen Nachbarn entfallen */
	private static final double PARENT_TIME_MARGIN = 0.05, PARENT_SIZE_MARGIN = 0.002;
	/** Suche: Schrittarten mit weniger Treffern (neuer Frontpunkt) nach so vielen Versuchen werden ausgelassen */
	private static final int PRUNE_MIN_TRIES = 20;
	private static final double PRUNE_HIT_RATE = 0.04;
	private static final String LEVEL = "level", THREADS = "threads";
	/** Schrittart: Sprung einer Speichergröße zum größten Wert, z.B. "d++" */
	private static final String JUMP = "++";
	/** Phase der bekannten guten Kombinationen */
	private static final String SEED = "seed";
	/** Bericht: schnellste Einstellung, die höchstens so viel größer ist als das kleinste Ergebnis */
	private static final double[] FASTEST_WITHIN = { 0.01, 0.05, 0.10};
	/** Phase der Messungen im Schätzmodus */
	private static final String ESTIMATE = "estimate";
	/** gestört: der Lauf war geschätzt um mehr als so viel langsamer (%), siehe Result.slowdown() */
	private static final double DISTURBED_PCT = 10;
	/** so viel langsamer (%) je MB/s Swap-In; die Menge allein sagt nichts: 3 GB in einem langen Lauf kosten nichts Messbares */
	private static final double SWAP_COST = 0.1;
	/** Lesegeschwindigkeit der Platte (Byte/ms) für die Frage, ob das Lesen der Eingabe einen Lauf merklich verlängert hätte */
	private static final long DISK_RATE = 2_000_000;
	/** CSV-Kopf: die Eingabe wurde vor jedem Lauf gelesen, siehe warmCache() */
	private static final String WARM_INPUT = "warmInput";
	/** Kennzeichen der Kernel-Threads in /proc/PID/stat (include/linux/sched.h) */
	private static final long PF_KTHREAD = 0x200000;

	private static final int	maxThreads = Runtime.getRuntime().availableProcessors();

	private static final DateFormat	df = new SimpleDateFormat("yyyy.MM.dd HH:mm:ss");
	private static final DateFormat outFormat = new SimpleDateFormat("yyyy-MM-dd_HHmmss");

	// Optionen
	private static EnumSet<Family> families;
	private static Set<String> phases = new LinkedHashSet<>( Arrays.asList( "baseline", "sweep", "search"));
	private static long deadline = Long.MAX_VALUE;
	private static int repeat = 1;
	private static File tmpDir = new File( System.getProperty( "user.dir"), "compressBench2-tmp");
	private static boolean cpuObjective = false;
	/** Pareto-Front mit Toleranz: Zeit- bzw. Größenunterschiede darunter gelten als gleich, 0 = streng */
	private static double frontTimeTol = TIME_TOL;
	private static double frontSizeTol = SIZE_TOL;
	private static boolean testArchives = true;
	/** Sweep-Dimensionen ohne Wirkung, erfolglose Schrittarten, Nachbarn geschlagener Frontpunkte auslassen */
	private static boolean prune = true;
	private static boolean dryRun = false;
	private static boolean compareOnly = false;
	private static boolean compareAfter = true;
	private static boolean exportOnly = false;
	/** Schätzmodus: nur Einstellungen, die höchstens so viel größer sind als das kleinste Ergebnis, leer = ganze Front */
	private static double[] within = new double[ 0];
	/** Schätzmodus an einer bekannten Maschine ausprobieren, ohne zu messen */
	private static String simulate;
	private static String[] mainArgs = new String[ 0];
	/** was aus früheren Läufen neu gemessen werden soll: disturbed, cold, front, Familiennamen */
	private static Set<String> rerun = new HashSet<>();
	/** Werkzeuge (7zz, xz, zstd), deren Versionsunterschied beim Wiederverwenden früherer Ergebnisse ignoriert wird */
	private static final Set<String> ignoreVersion = new HashSet<>();
	/** Hinweise für den Bericht, z.B. trotz anderer Werkzeugversion übernommene Ergebnisse */
	private static final List<String> runNotes = new ArrayList<>();
	/** Konfiguration → Schrittart für die nächste Messung, landet im CSV: ein Neustart zählt dieselben Schritte wie der Lauf */
	private static final Map<String, String> pendingSteps = new HashMap<>();
	private static final List<Config> rerunConfigs = new ArrayList<>();
	private static List<Integer> threadsList = defaultThreads( maxThreads);

	/** GNU time für CPU-Zeit und max. RSS, null wenn nicht vorhanden */
	private static String timeCmd;
	/** größter sinnvoller Zweierexponent für Wörterbücher/Fenster: ceil(log2(Eingabegröße)) */
	private static int inputExpCap = 31;

	// Zustand
	private static final List<Result> results = new ArrayList<>();
	private static final Map<String, Result> byKey = new HashMap<>();
	/** Config.setting() aller Ergebnisse in byKey */
	private static final Set<String> knownSettings = new HashSet<>();
	private static String outName;
	/** Zusammenfassung der Suche für den Bericht */
	private static final List<String> searchNotes = new ArrayList<>();
	/** Eigenschaften dieser Maschine und dieses Laufs */
	private static RunData machine;
	private static long startMS;
	private static int runCount;

	// ---------------------------------------------------------------------------------------------------------------
	// Parameterraum

	/** eine Parameterdimension: Kandidatenwerte, int-codiert */
	private static final class Dim {
		final String name;
		final int[] values;
		/** Anzeige je Wert (gleicher Index) oder null */
		final String[] labels;
		/** ungeordnet: Nachbarn sind alle anderen Werte statt nur ±1 */
		final boolean categorical;
		/** Werte sind Zweierexponenten, Kandidaten über der Eingabegröße fallen weg */
		final boolean log2;
		/**
		 * Speichergröße (Wörterbuch, Block, Fenster): die Suche springt zusätzlich direkt zum größten Wert. Bei großen
		 * Eingaben liegt das Optimum oft dort, und ein Einzelschritt nach dem anderen kostet je einen Lauf.
		 */
		final boolean jump;

		private Dim(String name, int[] values, String[] labels, boolean categorical, boolean log2, boolean jump) {
			this.name = name;
			this.values = values;
			this.labels = labels;
			this.categorical = categorical;
			this.log2 = log2;
			this.jump = jump;
		}

		static Dim num( String name, int... values) {
			return new Dim( name, values, null, false, false, false);
		}
		/** Zweierexponent, Anzeige als Zahl (zstd wlog) */
		static Dim log2( String name, int min, int max) {
			return new Dim( name, IntStream.rangeClosed( min, max).toArray(), null, false, true, true);
		}
		/** Zweierexponent, Anzeige als 64m usw. (7z-Syntax) */
		static Dim size( String name, int min, int max) {
			int[] v = IntStream.rangeClosed( min, max).toArray();
			return new Dim( name, v, IntStream.of( v).mapToObj( CompressBench2::sizeLabel).toArray( String[]::new), false, true, true);
		}
		static Dim cat( String name, String... labels) {
			return new Dim( name, IntStream.range( 0, labels.length).toArray(), labels, true, false, false);
		}
		/** geordnet mit Namen, Werte ab first */
		static Dim ordered( String name, int first, String... labels) {
			return new Dim( name, IntStream.range( first, first + labels.length).toArray(), labels, false, false, false);
		}
		Dim labeled( IntFunction<String> f) {
			return new Dim( name, values, IntStream.of( values).mapToObj( f).toArray( String[]::new), categorical, log2, jump);
		}
		Dim jumping() {
			return new Dim( name, values, labels, categorical, log2, true);
		}

		int[] candidates() {
			return log2 ? IntStream.of( values).filter( v -> v <= inputExpCap).toArray() : values;
		}
		int largest() {
			return IntStream.of( candidates()).max().orElse( values[ 0]);
		}
		/** Wert für das Zeitmodell: Zweierexponenten und große Zahlen logarithmisch, ein üblicher Schritt ist etwa 0.3 */
		double scaled( int v) {
			return log2 || name.endsWith( "log") ? v / 4.0
					: values[ values.length - 1] > 10 ? Math.log( Math.max( v, 1)) / Math.log( 8) : v / 3.0;
		}
		String format( int v) {
			if ( labels != null) {
				for ( int i = 0;  i < values.length;  i++) {
					if ( values[ i] == v) {
						return labels[ i];
			}   }   }
			return String.valueOf( v);
		}
		int parse( String s) {
			if ( labels != null) {
				for ( int i = 0;  i < labels.length;  i++) {
					if ( labels[ i].equals( s)) {
						return values[ i];
			}   }   }
			return Integer.parseInt( s);
		}
	}

	private static String sizeLabel( int exp) {
		if ( exp >= 30) return ( 1 << ( exp - 30)) + "g";
		if ( exp >= 20) return ( 1 << ( exp - 20)) + "m";
		return ( 1 << ( exp - 10)) + "k";
	}

	private static String xzSize( int exp) {
		if ( exp >= 30) return ( 1 << ( exp - 30)) + "GiB";
		if ( exp >= 20) return ( 1 << ( exp - 20)) + "MiB";
		return ( 1 << ( exp - 10)) + "KiB";
	}

	/** eine Messkonfiguration: Preset-Level + explizit abweichende Parameter */
	private static final class Config {
		final Family family;
		final int level;
		final int threads;
		/** nur Abweichungen vom Default des Levels */
		final TreeMap<String, Integer> params;
		final String key;
		private String effKey;

		Config(Family family, int level, int threads, Map<String, Integer> params) {
			this.family = family;
			this.level = level;
			this.threads = family.multiThreaded ? threads : 1;
			this.params = new TreeMap<>( params);
			this.key = family + " x" + level + " t" + this.threads + " " + paramString();
		}
		Config( Family family, int level, int threads) {
			this( family, level, threads, Collections.emptyMap());
		}

		/** effektiver Wert: explizit oder Default des Levels */
		int eff( String dim) {
			Integer v = params.get( dim);
			return v != null ? v : family.def( this, dim);
		}

		/**
		 * setzt dim=value und normalisiert: auch andere Parameter, deren Default von dim abhängt (c von d, bs von dict,
		 * mc von fb ...), fallen weg, wenn sie jetzt ihrem Default entsprechen. Sonst bekäme dieselbe Messung einen anderen
		 * Schlüssel als beim Einlesen aus dem CSV und würde erneut gemessen.
		 */
		Config with( String dim, int value) {
			TreeMap<String, Integer> p = new TreeMap<>( params);
			p.put( dim, value);
			return new Config( family, level, threads, p).normalized();
		}
		Config withLevel( int l) {
			return new Config( family, l, threads, params).normalized();
		}
		Config withThreads( int t) {
			return new Config( family, level, t, params);
		}
		/**
		 * ohne explizite Parameter, die bei den übrigen Werten ihrem Default entsprechen. Ändert nur den Schlüssel, nicht
		 * die Messung: der effektive Wert bleibt gleich, also auch die Defaults, die von ihm abhängen.
		 */
		Config normalized() {
			TreeMap<String, Integer> p = new TreeMap<>( params);
			for ( String d : params.keySet()) {
				Integer v = p.remove( d);
				if ( new Config( family, level, threads, p).eff( d) != v) {
					p.put( d, v);
				}
			}
			return p.equals( params) ? this : new Config( family, level, threads, p);
		}

		/**
		 * alle wirksamen Werte ohne Threads: -mx8 und -mx9 mit sonst gleichen Parametern sind dieselbe Einstellung. Geprüft an
		 * 3720 unter mehreren Leveln gemessenen Einstellungen: immer dieselbe Größe, die Zeiten gleich bis auf das Messrauschen.
		 */
		String effKey() {
			if ( effKey == null) {
				StringBuilder sb = new StringBuilder( family.name());
				for ( Dim d : family.dims) {
					if ( !d.name.equals( "e")) {	// xz -e setzt nur Defaults der anderen
						sb.append( ' ').append( eff( d.name));
				}   }
				effKey = sb.toString();
			}
			return effKey;
		}
		/** was gemessen wird, unabhängig vom Level, unter dem es angegeben ist */
		String setting() {
			return effKey() + " t" + threads;
		}

		String paramString() {
			if ( params.isEmpty()) {
				return "-";
			}
			return params.entrySet().stream()
					.map( e -> e.getKey() + "=" + family.dim( e.getKey()).format( e.getValue()))
					.collect( Collectors.joining( " "));
		}

		@Override
		public boolean equals( Object o) {
			return o instanceof Config && key.equals( ( (Config) o).key);
		}
		@Override
		public int hashCode() {
			return key.hashCode();
		}
		@Override
		public String toString() {
			return key;
		}
	}

	/**
	 * zstd-Parameter je Level für Eingaben > 256 KB (lib/compress/clevels.h):
	 * wlog, clog, hlog, slog, mml, tlen, strat. Zeile 0 ist die Basis für negative Level.
	 * Dient nur als Startpunkt für Nachbarschritte; gemessen wird immer mit den explizit übergebenen Werten.
	 */
	private static final int[][] ZSTD_CPARAMS = {
			{ 19, 12, 13, 1, 6,   1, 1 },
			{ 19, 13, 14, 1, 7,   0, 1 },  //  1
			{ 20, 15, 16, 1, 6,   0, 1 },
			{ 21, 16, 17, 1, 5,   0, 2 },
			{ 21, 18, 18, 1, 5,   0, 2 },
			{ 21, 18, 19, 3, 5,   2, 3 },  //  5
			{ 21, 18, 19, 3, 5,   4, 4 },
			{ 21, 19, 20, 4, 5,   8, 4 },
			{ 21, 19, 20, 4, 5,  16, 5 },
			{ 22, 20, 21, 4, 5,  16, 5 },
			{ 22, 21, 22, 5, 5,  16, 5 },  // 10
			{ 22, 21, 22, 6, 5,  16, 5 },
			{ 22, 22, 23, 6, 5,  32, 5 },
			{ 22, 22, 22, 4, 5,  32, 6 },
			{ 22, 22, 23, 5, 5,  32, 6 },
			{ 22, 23, 23, 6, 5,  32, 6 },  // 15
			{ 22, 22, 22, 5, 5,  48, 7 },
			{ 23, 23, 22, 5, 4,  64, 7 },
			{ 23, 23, 22, 6, 3,  64, 8 },
			{ 23, 24, 22, 7, 3, 256, 9 },
			{ 25, 25, 23, 7, 3, 256, 9 },  // 20
			{ 26, 26, 24, 7, 3, 512, 9 },
			{ 27, 27, 25, 9, 3, 999, 9 },
	};
	private static final String[] ZSTD_KEYS = { "wlog", "clog", "hlog", "slog", "mml", "tlen", "strat"};

	/** PPMd-Ordnung je Level (7-Zip PpmdEncoder.cpp) */
	private static final int[] PPMD_ORDERS = { 3, 4, 4, 5, 5, 6, 8, 16, 24, 32};
	/** xz Wörterbuch-Exponent je Preset (liblzma lzma_encoder_presets.c) */
	private static final int[] XZ_DICT = { 18, 20, 21, 22, 22, 23, 23, 24, 25, 26};
	private static final int[] XZ_FAST_DEPTH = { 4, 8, 24, 48};

	private static final int MF7_HC4 = 0, MF7_HC5 = 1, MF7_BT4 = 4;
	private static final int MFXZ_HC3 = 0, MFXZ_HC4 = 1, MFXZ_BT4 = 4;

	private enum Family {
		/** 7z LZMA2 */
		LZMA2( "7zz", ".7z", true) {
			@Override
			List<Dim> createDims() {
				return Arrays.asList(
						Dim.size( "d", 18, 30),
						Dim.num( "fb", 8, 16, 24, 32, 48, 64, 96, 128, 192, 273),
						Dim.cat( "mf", "hc4", "hc5", "bt2", "bt3", "bt4", "bt5"),
						Dim.num( "mc", 1, 2, 4, 8, 12, 16, 24, 32, 48, 64, 96, 128, 256, 1000),
						Dim.num( "lc", 0, 1, 2, 3, 4),
						Dim.num( "lp", 0, 1, 2, 3, 4),
						Dim.num( "pb", 0, 1, 2, 3, 4),
						Dim.num( "a", 0, 1),
						// Blockgröße für Multithreading: pro Block ein Thread (bt-Matchfinder: zwei)
						Dim.size( "c", 20, 30));
			}
			@Override int[] levels() { return range( 1, 9); }
			@Override int[] baselineLevels() { return range( 1, 9); }
			@Override int[] threadSweepLevels() { return new int[] { 5, 9}; }
			@Override int anchorLevel() { return 9; }

			/** aus CompressBench: größtes Wörterbuch mit fb, dazu mc (dort 19, 38, 76; 2432 brachte noch 0.3% für die 7-fache Zeit) */
			@Override
			List<Config> seeds() {
				Config big = anchor().with( "d", dim( "d").largest());
				Config fb273 = big.with( "fb", 273);
				return Arrays.asList( big.with( "fb", 128), fb273, fb273.with( "mc", 64), fb273.with( "mc", 32), fb273.with( "mc", 16));
			}

			/**
			 * LzmaEnc.c LzmaEncProps_Normalize, Lzma2Enc.c Lzma2EncProps_Normalize. Wörterbuch wie 7-Zip 25 (64 Bit):
			 * 16m ab Level 4, dann je Level doppelt bis 256m ab Level 8 (geprüft mit 7zz l -slt). Ältere Versionen nehmen
			 * weniger, z.B. 64m bei Level 9. Ein falscher Wert verfälscht keine Messung, aber die Nachbarn: "d+" ab Level 9
			 * wäre sonst 128m statt 512m.
			 */
			@Override
			int def( Config c, String dim) {
				int level = c.level;
				switch ( dim) {
					case "d":  return level <= 4 ? level * 2 + 16 : Math.min( level, 8) + 20;
					case "a":  return level < 5 ? 0 : 1;
					case "fb": return level < 7 ? 32 : 64;
					case "mf": return c.eff( "a") == 0 ? MF7_HC5 : MF7_BT4;
					case "mc": return ( 16 + c.eff( "fb") / 2) >> ( isBt( c) ? 0 : 1);
					case "lc": return 3;
					case "lp": return 0;
					case "pb": return 2;
					case "c": {
						int d = c.eff( "d");
						return Math.max( d, Math.min( 28, Math.max( 20, d + 2)));
					}
				}
				throw new IllegalArgumentException( dim);
			}
			private boolean isBt( Config c) {
				return c.eff( "mf") >= 2;
			}
			/** bt-Matchfinder belegen zwei Threads je Block */
			@Override
			double parallel( Config c, int threads, long inputBytes) {
				return blocks( isBt( c) ? threads / 2.0 : threads, inputBytes, c.eff( "c"));
			}
			@Override
			boolean valid( Config c) {
				return c.eff( "lc") + c.eff( "lp") <= 4;
			}
			@Override
			boolean relevant( Config c, Dim d) {
				return !d.name.equals( "c") || c.threads > 1;
			}
			@Override
			List<String> compressArgs( Config c, File archive, Inputs in) {
				return sevenZipArgs( c, "LZMA2", archive, in);
			}
			@Override
			List<String> testArgs( File archive) {
				return sevenZipTestArgs( this, archive);
			}
		},
		/** 7z PPMd, single threaded */
		PPMD( "7zz", ".7z", false) {
			@Override
			List<Dim> createDims() {
				return Arrays.asList(
						Dim.size( "mem", 20, 31),
						Dim.num( "o", 2, 3, 4, 5, 6, 8, 10, 12, 16, 20, 24, 32));
			}
			@Override int[] levels() { return range( 1, 9); }
			@Override int[] baselineLevels() { return new int[] { 1, 3, 5, 7, 9}; }
			@Override int[] threadSweepLevels() { return new int[ 0]; }
			@Override int anchorLevel() { return 9; }
			@Override
			int def( Config c, String dim) {
				switch ( dim) {
					case "mem": return c.level + 19;
					case "o":   return PPMD_ORDERS[ c.level];
				}
				throw new IllegalArgumentException( dim);
			}
			@Override
			List<String> compressArgs( Config c, File archive, Inputs in) {
				return sevenZipArgs( c, "PPMd", archive, in);
			}
			@Override
			List<String> testArgs( File archive) {
				return sevenZipTestArgs( this, archive);
			}
		},
		/** 7z BZip2 */
		BZIP2( "7zz", ".7z", true) {
			@Override
			List<Dim> createDims() {
				return Arrays.asList(
						Dim.num( "d", 1, 3, 5, 7, 9).labeled( v -> v + "00k"),
						Dim.num( "pass", 1, 2, 3, 4, 5, 7, 10));
			}
			@Override int[] levels() { return range( 1, 9); }
			@Override int[] baselineLevels() { return new int[] { 1, 5, 9}; }
			@Override int[] threadSweepLevels() { return new int[] { 9}; }
			@Override int anchorLevel() { return 9; }
			/** BZip2Encoder.cpp CEncProps::Normalize */
			@Override
			int def( Config c, String dim) {
				int level = c.level;
				switch ( dim) {
					case "d":    return level >= 5 ? 9 : level * 2 - 1;
					case "pass": return level >= 9 ? 7 : level >= 7 ? 2 : 1;
				}
				throw new IllegalArgumentException( dim);
			}
			@Override
			List<String> compressArgs( Config c, File archive, Inputs in) {
				return sevenZipArgs( c, "BZip2", archive, in);
			}
			@Override
			List<String> testArgs( File archive) {
				return sevenZipTestArgs( this, archive);
			}
		},
		/** xz (liblzma LZMA2), bekommt das tar */
		XZ( "xz", ".xz", true) {
			@Override
			List<Dim> createDims() {
				return Arrays.asList(
						Dim.num( "e", 0, 1),
						Dim.size( "dict", 18, 30),
						Dim.cat( "mode", "fast", "normal"),
						Dim.cat( "mf", "hc3", "hc4", "bt2", "bt3", "bt4"),
						Dim.num( "nice", 8, 16, 32, 48, 64, 96, 128, 192, 273),
						Dim.num( "depth", 4, 8, 16, 24, 32, 48, 64, 128, 256, 512, 1000),
						Dim.num( "lc", 0, 1, 2, 3, 4),
						Dim.num( "lp", 0, 1, 2, 3, 4),
						Dim.num( "pb", 0, 1, 2, 3, 4),
						// Blockgröße in MiB für Multithreading, Default 3 * dict
						Dim.num( "bs", 1, 2, 3, 4, 6, 8, 12, 16, 24, 32, 48, 64, 96, 128, 192, 256, 384, 512, 768, 1024)
								.labeled( v -> v + "m").jumping());
			}
			@Override int[] levels() { return range( 0, 9); }
			@Override int[] baselineLevels() { return range( 0, 9); }
			@Override int[] threadSweepLevels() { return new int[] { 6, 9}; }
			@Override int anchorLevel() { return 9; }

			/** liblzma lzma_encoder_presets.c, Auto-Tiefe aus lz_encoder.c */
			@Override
			int def( Config c, String dim) {
				if ( dim.equals( "e")) {
					return 0;
				}
				int level = c.level;
				boolean extreme = c.eff( "e") == 1;
				switch ( dim) {
					case "dict":return XZ_DICT[ level];
					case "mode": return extreme || level > 3 ? 1 : 0;
					case "mf":   return extreme || level > 3 ? MFXZ_BT4 : level == 0 ? MFXZ_HC3 : MFXZ_HC4;
					case "nice":
						if ( extreme) return level == 3 || level == 5 ? 192 : 273;
						if ( level <= 3) return level <= 1 ? 128 : 273;
						return level == 4 ? 16 : level == 5 ? 32 : 64;
					case "depth": {
						if ( extreme && level != 3 && level != 5) return 512;
						if ( !extreme && level <= 3) return XZ_FAST_DEPTH[ level];
						int nice = c.eff( "nice");
						return c.eff( "mf") >= 2 ? 16 + nice / 2 : 4 + nice / 4;
					}
					case "lc": return 3;
					case "lp": return 0;
					case "pb": return 2;
					case "bs": {
						int dict = c.eff( "dict");
						return dict >= 20 ? 3 << ( dict - 20) : 1;	// min. 1 MiB
					}
				}
				throw new IllegalArgumentException( dim);
			}
			@Override
			boolean valid( Config c) {
				return c.eff( "lc") + c.eff( "lp") <= 4;
			}
			@Override
			boolean relevant( Config c, Dim d) {
				return !d.name.equals( "bs") || c.threads > 1;
			}
			@Override
			double parallel( Config c, int threads, long inputBytes) {
				return Math.max( 1, Math.min( threads, Math.ceil( (double) inputBytes / ( (long) c.eff( "bs") << 20))));
			}
			@Override
			boolean okExit( int rc) {
				return rc == 0 || rc == 2;	// 2 = Warnung
			}
			@Override
			boolean archiveOnStdout() {
				return true;
			}
			@Override
			List<String> compressArgs( Config c, File archive, Inputs in) {
				StringBuilder filter = new StringBuilder( "--lzma2=preset=" + c.level + ( c.eff( "e") == 1 ? "e" : ""));
				for ( Map.Entry<String, Integer> p : c.params.entrySet()) {
					String name = p.getKey();
					if ( name.equals( "e") || name.equals( "bs")) {
						continue;
					}
					String value = name.equals( "dict") ? xzSize( p.getValue()) : dim( name).format( p.getValue());
					filter.append( ',').append( name).append( '=').append( value);
				}
				List<String> args = new ArrayList<>( Arrays.asList( command(), "-c", "-T" + c.threads, filter.toString()));
				if ( c.params.containsKey( "bs")) {
					args.add( "--block-size=" + c.params.get( "bs") + "MiB");
				}
				args.add( in.stream.getPath());
				return args;
			}
			@Override
			List<String> testArgs( File archive) {
				return Arrays.asList( command(), "-t", "-T0", archive.getPath());
			}
		},
		/** zstd, bekommt das tar */
		ZSTD( "zstd", ".zst", true) {
			@Override
			List<Dim> createDims() {
				return Arrays.asList(
						Dim.log2( "wlog", 18, 30),
						Dim.num( "clog", 12, 14, 16, 18, 20, 22, 23, 24, 25, 26, 27, 28),
						Dim.num( "hlog", 12, 14, 16, 18, 20, 21, 22, 23, 24, 25, 26, 27, 28),
						Dim.num( "slog", 1, 2, 3, 4, 5, 6, 7, 8, 9, 10),
						Dim.num( "mml", 3, 4, 5, 6, 7),
						Dim.num( "tlen", 0, 1, 2, 4, 8, 16, 32, 48, 64, 96, 128, 256, 512, 999),
						Dim.ordered( "strat", 1,
								"fast", "dfast", "greedy", "lazy", "lazy2", "btlazy2", "btopt", "btultra", "btultra2"),
						// long distance matching, nur per --long einschaltbar
						Dim.num( "ldm", 0, 1));
			}
			@Override
			int[] levels() {
				return IntStream.concat( IntStream.of( -10, -7, -5, -3, -2, -1), IntStream.rangeClosed( 1, 22)).toArray();
			}
			@Override
			int[] baselineLevels() {
				return IntStream.concat( IntStream.of( -10, -5, -3, -1), IntStream.rangeClosed( 1, 22)).toArray();
			}
			@Override int[] threadSweepLevels() { return new int[] { 3, 19}; }
			@Override int anchorLevel() { return 19; }
			@Override
			int def( Config c, String dim) {
				if ( dim.equals( "ldm")) {
					return 0;
				}
				int idx = Arrays.asList( ZSTD_KEYS).indexOf( dim);
				if ( idx < 0) {
					throw new IllegalArgumentException( dim);
				}
				if ( c.level < 0 && dim.equals( "tlen")) {
					return -c.level;
				}
				return ZSTD_CPARAMS[ Math.max( 0, c.level)][ idx];
			}
			/** zstdmt_compress.c ZSTDMT_computeTargetJobLog */
			@Override
			double parallel( Config c, int threads, long inputBytes) {
				int job = c.eff( "ldm") == 1 ? Math.max( 21, c.eff( "clog") - ( c.eff( "strat") >= 6 ? 1 : 0) + 3)
						: Math.max( 20, c.eff( "wlog") + 2);
				return blocks( threads, inputBytes, Math.min( job, 30));
			}
			@Override
			List<String> compressArgs( Config c, File archive, Inputs in) {
				List<String> args = new ArrayList<>( Arrays.asList( command(), "-q", "-f", "-T" + c.threads, "--ultra",
						c.level < 0 ? "--fast=" + ( -c.level) : "-" + c.level));
				String zp = c.params.entrySet().stream()
						.filter( e -> !e.getKey().equals( "ldm"))
						.map( e -> e.getKey() + "=" + e.getValue())
						.collect( Collectors.joining( ","));
				if ( !zp.isEmpty()) {
					args.add( "--zstd=" + zp);
				}
				if ( c.eff( "ldm") == 1) {
					args.add( "--long=" + c.eff( "wlog"));
				}
				args.add( in.stream.getPath());
				args.add( "-o");
				args.add( archive.getPath());
				return args;
			}
			@Override
			List<String> testArgs( File archive) {
				return Arrays.asList( command(), "-t", "-q", "--long=31", archive.getPath());
			}
		};

		final String tool;
		final String suffix;
		final boolean multiThreaded;
		final List<Dim> dims;
		private String commandPath;

		Family( String tool, String suffix, boolean multiThreaded) {
			this.tool = tool;
			this.suffix = suffix;
			this.multiThreaded = multiThreaded;
			this.dims = createDims();
		}

		abstract List<Dim> createDims();
		/** alle Level, zwischen denen die Suche wechseln darf */
		abstract int[] levels();
		abstract int[] baselineLevels();
		abstract int[] threadSweepLevels();
		/** Ausgangspunkt für den Parameter-Sweep */
		abstract int anchorLevel();
		/** bekannte gute Kombinationen als Startpunkte der Suche; einzelne Parameter um den Anker misst schon der Sweep */
		List<Config> seeds() {
			return Collections.emptyList();
		}
		/** Default eines Parameters für Level und übrige Parameter von c */
		abstract int def( Config c, String dim);
		abstract List<String> compressArgs( Config c, File archive, Inputs in);
		abstract List<String> testArgs( File archive);

		boolean valid( Config c) {
			return true;
		}
		/** so viele Threads kann c höchstens beschäftigen: begrenzt durch die Anzahl der Blöcke, in die die Eingabe zerfällt */
		double parallel( Config c, int threads, long inputBytes) {
			return 1;
		}
		/** false: Parameter hat in dieser Konfiguration keine Wirkung, Nachbarn sparen */
		boolean relevant( Config c, Dim d) {
			return true;
		}
		boolean okExit( int rc) {
			return rc == 0 || ( tool.equals( "7zz") && rc == 1);	// 7z: 1 = Warnung
		}
		boolean archiveOnStdout() {
			return false;
		}
		Dim dim( String name) {
			for ( Dim d : dims) {
				if ( d.name.equals( name)) {
					return d;
			}   }
			throw new IllegalArgumentException( this + ": unknown parameter " + name);
		}
		String command() {
			if ( commandPath == null) {
				String found = find();
				commandPath = found != null ? found : tool;
			}
			return commandPath;
		}
		/** Werkzeug auf dieser Maschine vorhanden? */
		boolean available() {
			return find() != null;
		}
		private String find() {
			// Windows: 7z.exe (Installer) oder 7za.exe (eigenständig), 7zz gibt es dort nicht
			String[] names = tool.equals( "7zz") ? new String[] { "7zz", "7z", "7za"} : new String[] { tool};
			try {
				for ( String name : names) {
					String path = findCommand( name, tool.equals( "7zz") ? "7-Zip" : tool);
					if ( path != null) {
						return path;
				}   }
			} catch ( IOException e) {
				e.printStackTrace();
			}
			return null;
		}
		Config anchor() {
			return new Config( this, anchorLevel(), maxThreads);
		}
	}

	private static double blocks( double threads, long inputBytes, int blockExp) {
		return Math.max( 1, Math.min( threads, Math.ceil( (double) inputBytes / ( 1L << blockExp))));
	}

	private static int[] range( int from, int to) {
		return IntStream.rangeClosed( from, to).toArray();
	}

	private static List<String> sevenZipArgs( Config c, String method, File archive, Inputs in) {
		List<String> argList = new ArrayList<>();
		argList.add( c.family.command());
		argList.add( "a");
		argList.add( archive.getPath());
		argList.add( "-t7z");
		argList.add( "-ms=1t");	// solid Blockgröße 1TB
		if ( isWindows()) {
			argList.add( "-ssc");	// 7-Zip sortiert nach Namen, unter Windows sonst ohne Groß/Klein: andere Reihenfolge, andere Größe
		}
		argList.add( "-bso0");	// kein StdOut
		argList.add( "-bsp0");	// kein Fortschritt
		argList.add( "-mx=" + c.level);
		if ( c.family.multiThreaded) {
			argList.add( "-mmt=" + c.threads);
		}
		StringBuilder methodSpec = new StringBuilder( "-m0=" + method);
		for ( Map.Entry<String, Integer> p : c.params.entrySet()) {
			methodSpec.append( ':').append( p.getKey()).append( '=').append( c.family.dim( p.getKey()).format( p.getValue()));
		}
		argList.add( methodSpec.toString());
		for ( File f : in.files) {
			argList.add( f.getPath());
		}
		return argList;
	}

	private static List<String> sevenZipTestArgs( Family f, File archive) {
		return Arrays.asList( f.command(), "t", "-bso0", "-bsp0", archive.getPath());
	}

	// ---------------------------------------------------------------------------------------------------------------
	// Messung

	private static final class Inputs {
		final List<File> files;
		final long totalSize;
		/** Eingabe für xz/zstd: tar aller Dateien oder die einzige Datei */
		File stream;

		Inputs( List<File> files) {
			this.files = files;
			this.totalSize = files.stream().mapToLong( File::length).sum();
		}
	}

	private static final class Measure {
		int exit;
		long wallMS;
		long userMS = -1;
		long sysMS = -1;
		long maxRssKB = -1;
		/** Seitenfehler mit Plattenzugriff (beim Kompressor praktisch nur Swap) */
		long majFaults = -1;
		/** unfreiwillige Kontextwechsel: von anderen Prozessen verdrängt */
		long invCtxSw = -1;
		/** CPU-Zeit aller anderen Prozesse während des Laufs, ohne Kernel-Threads (in CSVs vor dem 28.12.2026 mit) */
		long otherCpuMS = -1;
		/** otherCpuMS als Anteil der ganzen Maschine (alle Threads × Wandzeit) */
		double otherPct = -1;
		/** systemweit eingelagert während des Laufs */
		long swapInMB = -1;
	}

	private static final class Result {
		final Config config;
		final String phase;
		final long inputBytes;
		long size = -1;
		Measure comp;
		Measure test;
		String status = "ok";
		String command = "";
		/** Schrittart der Suche, die zu dieser Messung geführt hat (z.B. "fb+"), sonst null */
		String step;
		/** eine ungestörte Nachmessung war deutlich langsamer: die Störung hat hier also nicht gebremst, siehe RunData.add() */
		boolean confirmed;
		/** kurzer Lauf, vor dem ein speicherhungriger die Eingabe verdrängt haben kann: hat evtl. die Platte mitgemessen */
		boolean cold;

		Result( Config config, String phase, long inputBytes) {
			this.config = config;
			this.phase = phase;
			this.inputBytes = inputBytes;
		}
		/** dieselbe Messung unter einer anderen Schreibweise derselben Einstellung */
		Result as( Config c) {
			Result r = new Result( c, phase, inputBytes);
			r.size = size;
			r.comp = comp;
			r.test = test;
			r.status = status;
			r.command = command;
			r.step = step;
			r.confirmed = confirmed;
			r.cold = cold;
			return r;
		}
		boolean ok() {
			return status.startsWith( "ok") && size > 0;
		}
		double ratio() {
			return size > 0 ? ( (double) inputBytes) / size : 0;
		}
		long cpuMS() {
			return comp.userMS < 0 ? -1 : comp.userMS + comp.sysMS;
		}
		/** Zeit-Zielgröße für die Pareto-Front */
		long time() {
			return cpuObjective && cpuMS() >= 0 ? cpuMS() : comp.wallMS;
		}
		/** CPU-Zeit / (Wandzeit × Threads): wie gut die Threads ausgelastet waren, -1 unbekannt */
		double efficiency() {
			return cpuMS() < 0 || comp.wallMS <= 0 ? -1 : 100.0 * cpuMS() / ( comp.wallMS * config.threads);
		}
		/**
		 * geschätzte Verlangsamung durch andere Prozesse und Swap-In in %. Aus rund 3600 mehrfach gemessenen Läufen auf dago25:
		 * 10% der Maschine für andere Prozesse kosten 11-14% Laufzeit, 10 MB/s Swap-In 0,6-1,4%.
		 */
		double slowdown() {
			double swapRate = comp.swapInMB > 0 && comp.wallMS > 0 ? comp.swapInMB * 1000.0 / comp.wallMS : 0;
			return Math.max( 0, comp.otherPct) + SWAP_COST * swapRate;
		}
		boolean disturbed() {
			return !confirmed && slowdown() > DISTURBED_PCT;
		}
		/** Varianz der logarithmierten Zeit im Schätzmodus: wer beim Messen Swap brauchte, sagt weniger über Maschinen mit mehr RAM */
		double timeVariance() {
			return disturbed() || comp.swapInMB > 100 ? 0.1 * 0.1 : 0;
		}
	}

	private static Measure runMeasured( List<String> cmd, File stdoutTo) throws IOException, InterruptedException {
		List<String> full = new ArrayList<>();
		File timeFile = new File( tmpDir, COMPRESS_BENCH + "time.txt");
		if ( timeCmd != null) {
			timeFile.delete();
			full.addAll( Arrays.asList( timeCmd, "-f", "%e %U %S %M %F %c", "-o", timeFile.getPath()));
		}
		full.addAll( cmd);
		// ohne GNU time (Windows): 7-Zip gibt Zeiten und Speicher mit -bt selbst aus, allerdings nur ohne -bso0
		File btFile = null;
		if ( timeCmd == null && stdoutTo == null && full.contains( "-bso0")) {
			full.set( full.indexOf( "-bso0"), "-bt");
			btFile = stdoutTo = new File( tmpDir, COMPRESS_BENCH + "7z.txt");
		}
		ProcessBuilder pb = new ProcessBuilder( full);
		pb.redirectError( ProcessBuilder.Redirect.INHERIT);
		pb.redirectOutput( stdoutTo != null ? ProcessBuilder.Redirect.to( stdoutTo) : ProcessBuilder.Redirect.INHERIT);
		Measure m = new Measure();
		Map<String, Long> kernelBefore = kernelThreadMS();	// außerhalb des Messzeitraums, kostet selbst etwas CPU
		long busyBefore = systemBusyMS();
		double loadBefore = busyBefore < 0 ? systemLoad() : 0;	// startet den Messzeitraum
		long swapBefore = swapInPages();
		long then = System.nanoTime();
		Process process = pb.start();
		m.exit = process.waitFor();
		m.wallMS = ( System.nanoTime() - then) / 1_000_000;
		long busyAfter = systemBusyMS();
		if ( busyBefore < 0 && loadBefore >= 0) {
			double load = systemLoad();
			if ( load >= 0) {
				busyBefore = 0;
				busyAfter = Math.round( load * m.wallMS * maxThreads);
			}
		}
		long swapAfter = swapInPages();
		// Archiv schreiben (btrfs komprimiert und prüft in kworkern), Speicher auslagern: Arbeit für diesen Lauf, keine Störung
		long kernelMS = kernelThreadMS().entrySet().stream()
				.mapToLong( e -> Math.max( 0, e.getValue() - kernelBefore.getOrDefault( e.getKey(), 0L))).sum();
		if ( swapBefore >= 0 && swapAfter >= 0) {
			m.swapInMB = ( swapAfter - swapBefore) * 4096 >> 20;
		}
		if ( timeCmd != null && timeFile.exists()) {
			// bei Fehler steht vorher "Command exited with non-zero status": letzte Zeile nehmen
			List<String> lines = Files.readAllLines( timeFile.toPath());
			for ( int i = lines.size() - 1;  i >= 0;  i--) {
				String[] parts = lines.get( i).trim().split( "\\s+");
				if ( parts.length == 6) {
					try {
						m.userMS = Math.round( Double.parseDouble( parts[ 1]) * 1000);
						m.sysMS = Math.round( Double.parseDouble( parts[ 2]) * 1000);
						m.maxRssKB = Long.parseLong( parts[ 3]);
						m.majFaults = Long.parseLong( parts[ 4]);
						m.invCtxSw = Long.parseLong( parts[ 5]);
						break;
					} catch ( NumberFormatException e) {
						// nächste Zeile
			}   }   }
			timeFile.delete();
		}
		if ( btFile != null) {
			String text = new String( Files.readAllBytes( btFile.toPath()), StandardCharsets.ISO_8859_1);
			double kernel = number( text, "Kernel\\s+Time\\s*=\\s*([\\d.]+)"), user = number( text, "User\\s+Time\\s*=\\s*([\\d.]+)");
			double mb = number( text, "Physical\\s+Memory\\s*=\\s*(\\d+)\\s*MB");	// nur Windows
			if ( kernel >= 0 && user >= 0) {
				m.userMS = Math.round( user * 1000);
				m.sysMS = Math.round( kernel * 1000);
			}
			if ( mb >= 0) {
				m.maxRssKB = Math.round( mb * 1024);
			}
			btFile.delete();
		}
		if ( busyBefore >= 0 && busyAfter >= 0 && m.userMS >= 0 && m.wallMS > 0) {
			m.otherCpuMS = Math.max( 0, busyAfter - busyBefore - m.userMS - m.sysMS - kernelMS);
			m.otherPct = 100.0 * m.otherCpuMS / ( m.wallMS * (double) maxThreads);
		}
		return m;
	}

	/** belegte CPU-Zeit aller Kerne seit Boot in ms (Linux /proc/stat, USER_HZ = 100), -1 wenn nicht verfügbar */
	private static long systemBusyMS() {
		try ( BufferedReader reader = new BufferedReader( new FileReader( "/proc/stat"))) {
			// cpu user nice system idle iowait irq softirq steal
			String[] p = reader.readLine().trim().split( "\\s+");
			long busy = 0;
			for ( int i : new int[] { 1, 2, 3, 6, 7, 8}) {
				busy += Long.parseLong( p[ i]);
			}
			return busy * 10;
		} catch ( Exception e) {
			return -1;
		}
	}

	/** bisherige CPU-Zeit der Kernel-Threads in ms je PID und Startzeit (Linux /proc/PID/stat), leer wenn nicht verfügbar */
	private static Map<String, Long> kernelThreadMS() {
		Map<String, Long> times = new HashMap<>();
		String[] pids = new File( "/proc").list( ( dir, name) -> Character.isDigit( name.charAt( 0)));
		if ( pids == null) {
			return times;
		}
		for ( String pid : pids) {
			try {
				String stat = new String( Files.readAllBytes( Paths.get( "/proc", pid, "stat")), StandardCharsets.ISO_8859_1);
				// pid (name) state ppid pgrp session tty tpgid flags ... utime stime ... starttime; name darf Leerzeichen und Klammern enthalten
				String[] p = stat.substring( stat.lastIndexOf( ')') + 2).split( " ");
				if ( ( Long.parseLong( p[ 6]) & PF_KTHREAD) != 0) {
					times.put( pid + " " + p[ 19], ( Long.parseLong( p[ 11]) + Long.parseLong( p[ 12])) * 10);
				}
			} catch ( IOException | RuntimeException e) {
				// inzwischen beendet
		}   }
		return times;
	}

	/** Auslastung der ganzen Maschine (0..1) seit dem vorigen Aufruf, -1 wenn nicht verfügbar: Ersatz für /proc/stat unter Windows */
	private static double systemLoad() {
		java.lang.management.OperatingSystemMXBean os = ManagementFactory.getOperatingSystemMXBean();
		if ( os instanceof com.sun.management.OperatingSystemMXBean) {
			double load = ( (com.sun.management.OperatingSystemMXBean) os).getSystemCpuLoad();
			return load >= 0 && load <= 1 ? load : -1;	// auch NaN
		}
		return -1;
	}

	/** erste Gruppe von regex in text als Zahl, -1 wenn nicht gefunden */
	private static double number( String text, String regex) {
		Matcher m = Pattern.compile( regex).matcher( text);
		return m.find() ? Double.parseDouble( m.group( 1)) : -1;
	}

	/** eingelagerte Seiten seit Boot (Linux /proc/vmstat), -1 wenn nicht verfügbar */
	private static long swapInPages() {
		try {
			for ( String line : Files.readAllLines( Paths.get( "/proc/vmstat"))) {
				if ( line.startsWith( "pswpin ")) {
					return Long.parseLong( line.substring( 7).trim());
			}   }
		} catch ( Exception e) {
			// nicht Linux
		}
		return -1;
	}

	private static Result runConfig( Config c, String phase, Inputs in) {
		Result r = new Result( c, phase, in.totalSize);
		r.step = pendingSteps.remove( c.key);
		File archive = new File( tmpDir, COMPRESS_BENCH + "tmp" + c.family.suffix);
		List<String> args = c.family.compressArgs( c, archive, in);
		r.command = String.join( " ", args);
		try {
			for ( int rep = 0;  rep < repeat;  rep++) {
				archive.delete();	// 7z würde sonst aktualisieren
				warmCache( in.stream != null && args.contains( in.stream.getPath()) ? Collections.singletonList( in.stream) : in.files);
				Measure m = runMeasured( args, c.family.archiveOnStdout() ? archive : null);
				if ( !c.family.okExit( m.exit)) {
					r.comp = m;
					r.status = "fail rc=" + m.exit;
					break;
				}
				if ( r.comp == null || m.wallMS < r.comp.wallMS) {
					r.comp = m;
				}
				r.size = archive.length();
			}
			if ( r.ok() && testArchives) {
				r.test = runMeasured( c.family.testArgs( archive), null);
				if ( !c.family.okExit( r.test.exit)) {
					r.status = "testfail rc=" + r.test.exit;
				}
			}
		} catch ( Exception e) {
			e.printStackTrace();
			r.status = "fail " + e.getClass().getSimpleName();
			if ( r.comp == null) {
				r.comp = new Measure();
			}
		} finally {
			archive.delete();
		}
		return r;
	}

	private static void remember( Config c, Result r) {
		byKey.put( c.key, r);
		knownSettings.add( c.setting());
	}

	/**
	 * misst alle noch unbekannten, gültigen Konfigurationen; false wenn das Budget erschöpft ist. Startpunkte entfallen auch,
	 * wenn dieselbe Einstellung unter einem anderen Level bekannt ist. Die reinen Level (baseline) und der Sweep um den
	 * Anker werden trotzdem gemessen: flatDims() und der Vergleich der -mx-Stufen brauchen sie, und es sind nur wenige.
	 */
	private static boolean runAll( Collection<Config> configs, String phase, Inputs in) {
		List<Config> todo = configs.stream()
				.distinct()
				.filter( c -> !byKey.containsKey( c.key) && !( phase.equals( SEED) && knownSettings.contains( c.setting())))
				.filter( c -> c.family.valid( c))
				.collect( Collectors.toList());
		for ( Config c : todo) {
			if ( dryRun) {
				System.out.println( "dry " + phase + ": " + c + "\n    " +
						String.join( " ", c.family.compressArgs( c, new File( tmpDir, "x" + c.family.suffix), in)));
				remember( c, null);
				continue;
			}
			if ( System.currentTimeMillis() > deadline) {
				System.out.println( "budget exhausted");
				return false;
			}
			Result r = runConfig( c, phase, in);
			results.add( r);
			remember( c, r);
			runCount++;
			writeTo( outName, out -> writeResult( r, out));
			printResult( r);
		}
		return true;
	}

	private static void printResult( Result r) {
		long el = ( System.currentTimeMillis() - startMS) / 1000;
		System.out.println( String.format( Locale.US,
				"%4d %-8s %-50s ratio %8.3f  wall %7.1fs  cpu %7.1fs  eff %3.0f%%  rss %6s MB  other %4.1f%%  swapin %5d MB%s  test %6.1fs  %s  [%d:%02d:%02d]",
				runCount, r.phase, r.config.key, r.ratio(), r.comp.wallMS / 1e3, r.cpuMS() / 1e3, r.efficiency(),
				r.comp.maxRssKB < 0 ? "?" : String.valueOf( r.comp.maxRssKB / 1024),
				r.comp.otherPct, r.comp.swapInMB, r.disturbed() ? " DISTURBED" : "",
				r.test != null ? r.test.wallMS / 1e3 : 0.0, r.status, el / 3600, el / 60 % 60, el % 60));
	}

	// ---------------------------------------------------------------------------------------------------------------
	// Phasen

	public static void main( String args[]) {
		try {
			mainArgs = args;
			List<File> files = parseArgs( args);
			if ( compareOnly) {
				compare( null);
				return;
			}
			if ( exportOnly) {
				exportLibrary();
				return;
			}
			if ( simulate != null) {
				new Estimate().simulate( simulate);
				return;
			}
			if ( files == null || files.isEmpty()) {
				System.err.println( "no input files");
				return;
			}
			runBenchmarks( files);
		} catch ( Exception e) {
			e.printStackTrace();
		}
	}

	private static void runBenchmarks( List<File> files) throws Exception {
		startMS = System.currentTimeMillis();
		Inputs in = new Inputs( files);
		inputExpCap = 64 - Long.numberOfLeadingZeros( in.totalSize - 1);
		timeCmd = !isWindows() && new File( "/usr/bin/time").canExecute() ? "/usr/bin/time" : null;
		if ( timeCmd == null) {
			System.out.println( "GNU time not found: CPU time and memory only for 7-Zip");
		}
		if ( !dryRun && !tmpDir.isDirectory() && !tmpDir.mkdirs()) {
			throw new IOException( "cannot create temp dir " + tmpDir);
		}
		String tmpFs = fsType( tmpDir);
		if ( tmpFs != null && ( tmpFs.equals( "tmpfs") || tmpFs.equals( "ramfs"))) {
			System.out.println( "WARNING: temp dir " + tmpDir + " is in RAM (" + tmpFs + "): the input tar ("
					+ in.totalSize / ( 1 << 20) + " MB) competes with the compressors for memory and may be swapped out."
					+ " Use --tmp=<dir on disk>.");
		}
		for ( Family f : EnumSet.copyOf( families)) {
			if ( !f.available()) {
				System.out.println( f + ": " + f.tool + " not found, skipped");
				families.remove( f);
		}   }
		if ( families.isEmpty()) {
			throw new IOException( "no compressor found");
		}
		machine = detectMachine( in);
		machine.info.put( "tmp", tmpDir.getAbsolutePath() + ( tmpFs != null ? " (" + tmpFs + ")" : ""));
		System.out.println( "Compress Bench on " + files.size() + " files, " + in.totalSize / ( 1 << 20) + " MB"
				+ ", families " + families + ", phases " + phases + ", threads " + threadsList);
		for ( Family f : families) {
			System.out.println( "  " + f + ": " + f.command());
		}
		machine.label = machine.get( "host");
		writeMachine( machine, new PrintWriter( System.out, true));

		resume( loadRuns());
		Estimate estimate = new Estimate();
		if ( phases.contains( ESTIMATE) && !estimate.prepare( machine, in.totalSize, results)) {
			System.out.println( "no results of other machines for this corpus (" + machine.corpus() + "): put a " + LIBRARY
					+ "*.zip or their CSVs into " + System.getProperty( "user.dir") + ". Known there: "
					+ loadRuns().stream().map( d -> d.get( "host") + " with " + d.corpus()).distinct().collect( Collectors.joining( "; ")));
			return;
		}
		if ( !dryRun) {
			prepareStream( in);
			outName = buildOutName();
			writeTo( outName, out -> {
				out.println( RunData.MAGIC);
				for ( Map.Entry<String, String> e : machine.info.entrySet()) {
					out.println( "#" + e.getKey() + CSV_SEP + e.getValue());
				}
				out.println( CSV_HEADER);
			});
		} else {
			in.stream = in.files.size() == 1 ? in.files.get( 0) : new File( tmpDir, COMPRESS_BENCH + "input.tar");
		}

		boolean inBudget = true;
		if ( !rerunConfigs.isEmpty()) {
			System.out.println( "rerunning " + rerunConfigs.size() + " earlier results (" + rerun + ")");
			inBudget = runAll( rerunConfigs, "rerun", in);
		}
		if ( inBudget && phases.contains( "baseline")) {
			List<Config> list = new ArrayList<>();
			for ( Family f : families) {
				for ( int level : f.baselineLevels()) {
					list.add( new Config( f, level, maxThreads));
				}
				for ( int level : f.threadSweepLevels()) {
					for ( int t : threadsList) {
						list.add( new Config( f, level, t));
					}
				}
			}
			inBudget = runAll( list, "baseline", in)
					&& runAll( families.stream().flatMap( f -> f.seeds().stream()).collect( Collectors.toList()), SEED, in);
		}
		if ( inBudget && phases.contains( "sweep")) {
			for ( Family f : families) {
				Config anchor = f.anchor();
				List<Config> list = new ArrayList<>();
				list.add( anchor);
				for ( Dim d : f.dims) {
					if ( f.relevant( anchor, d)) {
						for ( int v : d.candidates()) {
							list.add( anchor.with( d.name, v));
						}
					}
				}
				inBudget = runAll( list, "sweep", in);
				if ( !inBudget) {
					break;
				}
			}
		}
		if ( inBudget && phases.contains( "search")) {
			search( in);
		}
		if ( inBudget && phases.contains( ESTIMATE)) {
			estimate.run( in);
		}
		if ( !dryRun) {	// sonst träfe es das tar eines gleichzeitig laufenden Benchmarks
			if ( in.stream != null && !in.files.contains( in.stream)) {
				in.stream.delete();
			}
			tmpDir.delete();	// nur wenn leer
			writeReport( in);
			if ( compareAfter) {
				compare( machine.groupKey());
			}
			if ( phases.contains( ESTIMATE)) {
				exportLibrary();
			}
		}
	}

	/**
	 * Best-First-Nachbarschaftssuche ohne Runden: jeder neue Punkt der Pareto-Front einer Familie wird sofort expandiert
	 * (Level ±1, Threads ±1 Stufe, jeder Parameter ±1 Stufe bzw. alle Alternativen bei kategorischen, Speichergrößen
	 * zusätzlich direkt der größte Wert), nicht erst, wenn alle Nachbarn der vorigen Front gemessen sind. Die Familien
	 * kommen reihum dran, so verteilt sich das Budget gleichmäßig. Reihenfolge innerhalb einer Familie:
	 * <ol>
	 * <li>Momentum: derselbe Schritt, mit dem der Frontpunkt gefunden wurde, eine Stufe weiter</li>
	 * <li>bisherige Trefferquote der Schrittart (Treffer = neuer Frontpunkt)</li>
	 * <li>Einreihungsfolge, Sprünge zum größten Wert von den langsamsten Frontpunkten aus zuerst</li>
	 * </ol>
	 * Eine Einstellung, die unter einem anderen Level schon gemessen ist, wird nicht nochmal gemessen: sind Wörterbuch, fb, mc
	 * usw. angegeben, ändert das Level oft nichts mehr. Ein Levelschritt geht deshalb gleich zum nächsten Level, das etwas ändert.
	 * Ohne --no-prune entfallen außerdem
	 * <ul>
	 * <li>Nachbarn, deren Ausgangspunkt bis zur Messung deutlich geschlagen wurde (PARENT_TIME_MARGIN und
	 *     PARENT_SIZE_MARGIN): mit Runden ging fast die Hälfte der Suchzeit in solche Nachbarn</li>
	 * <li>Schrittarten mit weniger als PRUNE_HIT_RATE Treffern nach PRUNE_MIN_TRIES Versuchen, z.B. weniger Threads
	 *     bei Wandzeit als Ziel. Die Statistik wird aus den übernommenen Ergebnissen früherer Läufe nachgespielt.
	 *     Ausgenommen ist der Schritt zurück nach einem Sprung.</li>
	 * </ul>
	 * Ende, wenn keine Familie mehr Kandidaten hat.
	 */
	private static void search( Inputs in) {
		new Search().run( in);
	}

	/** ein Kandidat der Suche: Nachbar eines Frontpunkts */
	private static final class Step {
		final Config config;
		/** der Frontpunkt, von dem aus der Schritt geht */
		final Config parent;
		/** Schrittart, z.B. "fb+", "mf=bt5", "threads-" */
		final String type;
		/** Schritte seit der Front bei Suchbeginn, als Phase "search" + generation mitgeschrieben */
		final int generation;
		/** Rang unter Schritten gleicher Trefferquote, kleinster zuerst */
		final long seq;

		Step( Config config, Config parent, String type, int generation, long seq) {
			this.config = config;
			this.parent = parent;
			this.type = type;
			this.generation = generation;
			this.seq = seq;
		}
	}

	private static final class Search {
		final Map<Family, Set<String>> flat = new EnumMap<>( Family.class);
		final Map<Family, List<Result>> fronts = new EnumMap<>( Family.class);
		final Map<Family, List<Step>> queues = new EnumMap<>( Family.class);
		/** "Familie Schrittart" → { Versuche, Treffer } */
		final Map<String, int[]> stats = new TreeMap<>();
		/** Konfiguration → Schrittart, mit der sie auf die Front kam */
		final Map<String, String> arrival = new HashMap<>();
		final Set<String> expanded = new HashSet<>();
		final Set<String> prunedTypes = new HashSet<>();
		long seq;
		int measured, hits, parentBeaten, typePruned;

		void run( Inputs in) {
			for ( Family f : families) {
				flat.put( f, prune ? flatDims( f) : Collections.<String>emptySet());
				if ( !flat.get( f).isEmpty()) {
					System.out.println( f + ": no effect in sweep, not searched: " + flat.get( f));
				}
				fronts.put( f, new ArrayList<>());
				queues.put( f, new ArrayList<>());
			}
			int learned = learn();
			if ( learned > 0) {
				System.out.println( "step statistics from " + learned + " earlier search results"
						+ ( prune ? ", pruned: " + prunedStats() : ""));
			}
			for ( Family f : families) {
				for ( Result r : fronts.get( f)) {
					expand( r.config, 0);
				}
				long left = queues.get( f).stream().filter( s -> !pruned( f, s.type)).count();
				System.out.println( "search " + f + ": " + fronts.get( f).size() + " front points, "
						+ queues.get( f).size() + " candidates" + ( prune ? ", " + left + " not pruned" : ""));
			}
			if ( dryRun) {
				System.out.println( "dry search: first step only, hits would add more candidates");
				for ( Family f : families) {
					for ( Step s = next( f);  s != null;  s = next( f)) {
						System.out.println( "dry search " + s.type + ": " + s.config + "  from " + s.parent);
						knownSettings.add( s.config.setting());
				}   }
				return;
			}
			while ( true) {
				boolean any = false;
				for ( Family f : families) {
					Step s = next( f);
					if ( s == null) {
						continue;
					}
					any = true;
					pendingSteps.put( s.config.key, s.type);
					if ( !runAll( Collections.singletonList( s.config), "search" + s.generation, in)) {
						summary( "search stopped");
						return;
					}
					Result r = byKey.get( s.config.key);
					if ( r == null) {
						continue;
					}
					measured++;
					boolean hit = addToFront( r);
					count( f, s.type, hit);
					if ( hit) {
						hits++;
						arrival.put( r.config.key, s.type);
						expand( r.config, s.generation);
					}
				}
				if ( !any) {
					summary( "search converged");
					return;
				}
			}
		}

		/**
		 * spielt die vorhandenen Ergebnisse in ihrer Reihenfolge nach: Fronten, Trefferstatistik, Momentum.
		 * Die Schrittart steht im CSV (Spalte Step), so zählt ein Neustart genau, was der Lauf gezählt hat, und lässt
		 * dieselben Schrittarten aus. Für ältere Zeilen ohne Step wird der Ausgangspunkt geschätzt: ein Punkt, der sich in
		 * genau einer Angabe unterscheidet und irgendwann auf der Front lag (zuerst die aktuelle Front, dann der jüngste).
		 * Nur die aktuelle Front zu nehmen übersähe Schritte, deren Ausgangspunkt bis zur Messung verdrängt war.
		 */
		int learn() {
			int n = 0;
			Set<String> seen = new HashSet<>();
			Map<Family, List<Result>> everOnFront = new EnumMap<>( Family.class);
			for ( Result r : results) {
				Family f = r.config.family;
				if ( !fronts.containsKey( f)) {
					continue;
				}
				List<Result> ever = everOnFront.computeIfAbsent( f, k -> new ArrayList<>());
				String type = r.step;
				if ( type == null && r.phase.startsWith( "search")) {
					for ( Result p : fronts.get( f)) {
						if ( ( type = stepType( p.config, r.config)) != null) {
							break;
					}   }
					for ( int i = ever.size() - 1;  type == null && i >= 0;  i--) {
						type = stepType( ever.get( i).config, r.config);
					}
				}
				boolean hit = addToFront( r);
				if ( hit) {
					ever.add( r);
				}
				// ältere Läufe haben Einstellungen unter mehreren Leveln gemessen: deren Treffer waren nur Messrauschen
				if ( seen.add( r.config.setting()) && type != null) {
					count( f, type, hit);
					n++;
					if ( hit) {
						arrival.put( r.config.key, type);
				}   }
			}
			return n;
		}

		/** true, wenn r jetzt auf der Front liegt (die Front über alle Ergebnisse = Front über alte Front + r) */
		boolean addToFront( Result r) {
			List<Result> candidates = new ArrayList<>( fronts.get( r.config.family));
			candidates.add( r);
			List<Result> front = paretoFront( candidates);
			fronts.put( r.config.family, front);
			return front.contains( r);
		}

		void expand( Config c, int generation) {
			if ( !expanded.add( c.key)) {
				return;
			}
			for ( Map.Entry<Config, String> n : neighbors( c, flat.get( c.family)).entrySet()) {
				if ( !knownSettings.contains( n.getKey().setting()) && c.family.valid( n.getKey())) {
					// Sprünge von den langsamsten Frontpunkten aus zuerst: dort lohnen große Wörterbücher am ehesten. Vom schnellen
					// Ende her wäre die Schrittart nach PRUNE_MIN_TRIES Fehlversuchen gestrichen, bevor sie dort ankommt.
					long rank = n.getValue().endsWith( JUMP) ? -byKey.get( c.key).time() : seq++;
					queues.get( c.family).add( new Step( n.getKey(), c, n.getValue(), generation + 1, rank));
			}   }
		}

		/** bester noch sinnvoller Kandidat der Familie, null wenn keiner mehr übrig ist */
		Step next( Family f) {
			List<Step> q = queues.get( f);
			Comparator<Step> order = Comparator.<Step>comparingInt( s -> s.type.equals( arrival.get( s.parent.key)) ? 0 : 1)
					.thenComparingDouble( s -> -hitRate( f, s.type))
					.thenComparingLong( s -> s.seq);
			while ( !q.isEmpty()) {
				Step s = Collections.min( q, order);
				q.remove( s);
				if ( knownSettings.contains( s.config.setting())) {
					continue;	// schon über einen anderen Frontpunkt gemessen
				}
				if ( prune && parentBeaten( s.parent)) {
					parentBeaten++;
					continue;
				}
				if ( pruned( f, s.type) && !backAfterJump( s)) {
					if ( prunedTypes.add( f + " " + s.type)) {
						System.out.println( "pruning step " + f + " " + s.type + ": " + hitString( f + " " + s.type));
					}
					typePruned++;
					continue;
				}
				return s;
			}
			return null;
		}

		/** ein anderer Frontpunkt ist um mehr als PARENT_TIME_MARGIN schneller und PARENT_SIZE_MARGIN kleiner */
		boolean parentBeaten( Config parent) {
			Result p = byKey.get( parent.key);
			if ( p == null || !p.ok()) {
				return false;
			}
			for ( Result r : fronts.get( parent.family)) {
				if ( r != p && r.time() * ( 1 + PARENT_TIME_MARGIN) <= p.time() && r.size * ( 1 + PARENT_SIZE_MARGIN) <= p.size) {
					return true;
			}   }
			return false;
		}

		/**
		 * Schritt zurück nach einem Sprung (oder von einem Startpunkt): der Sprung lässt alle Werte dazwischen aus, und die
		 * Trefferquote von "d-" stammt aus einer anderen Gegend. Wird deshalb nicht ausgelassen.
		 */
		boolean backAfterJump( Step s) {
			Result p = byKey.get( s.parent.key);
			boolean seed = p != null && p.phase.equals( SEED);
			String from = arrival.get( s.parent.key);
			return s.parent.family.dims.stream().anyMatch( d -> d.jump && s.type.equals( d.name + "-")
					&& ( seed || ( d.name + JUMP).equals( from)));
		}

		void count( Family f, String type, boolean hit) {
			int[] s = stats.computeIfAbsent( f + " " + type, k -> new int[ 2]);
			s[ 0]++;
			if ( hit) {
				s[ 1]++;
			}
		}
		boolean pruned( Family f, String type) {
			return prune && pruned( stats.get( f + " " + type));
		}
		boolean pruned( int[] s) {
			return s != null && s[ 0] >= PRUNE_MIN_TRIES && s[ 1] < PRUNE_HIT_RATE * s[ 0];
		}
		/** geschätzte Trefferquote, ohne Versuche 1/7 (etwa der Durchschnitt aller Schritte) */
		double hitRate( Family f, String type) {
			int[] s = stats.get( f + " " + type);
			return s == null ? 1 / 7.0 : ( s[ 1] + 1.0) / ( s[ 0] + 7.0);
		}
		String hitString( String key) {
			int[] s = stats.get( key);
			return s[ 1] + " hits in " + s[ 0] + " tries";
		}
		String prunedStats() {
			String list = stats.entrySet().stream().filter( e -> pruned( e.getValue()))
					.map( e -> e.getKey() + " " + e.getValue()[ 1] + "/" + e.getValue()[ 0])
					.collect( Collectors.joining( ", "));
			return list.isEmpty() ? "none" : list;
		}

		void summary( String what) {
			searchNotes.clear();
			searchNotes.add( String.format( Locale.US, "%s: %d measured, %d new front points; skipped %d neighbors of beaten"
					+ " front points (> %.0f%% time and %.1f%% size), %d of pruned step types (< %.0f%% hits after %d tries)",
					what, measured, hits, parentBeaten, PARENT_TIME_MARGIN * 100, PARENT_SIZE_MARGIN * 100, typePruned,
					PRUNE_HIT_RATE * 100, PRUNE_MIN_TRIES));
			if ( prune) {
				searchNotes.add( "pruned step types (hits/tries): " + prunedStats());
			}
			searchNotes.forEach( System.out::println);
		}
	}

	// ---------------------------------------------------------------------------------------------------------------
	// Schätzmodus: Ergebnisse anderer Maschinen übertragen

	/**
	 * Sucht die besten Einstellungen einer neuen Maschine mit wenigen Messungen, aus den Ergebnissen anderer Maschinen
	 * mit demselben Korpus (CSVs oder Bibliothek im aktuellen Verzeichnis).
	 * <ul>
	 * <li>Die Größe hängt nur von den Einstellungen und der Werkzeugversion ab, wird also übernommen und bei jeder
	 *     Messung geprüft.</li>
	 * <li>Die Zeit wird vorhergesagt: Verhältnis neue/bekannte Maschine als Gauß-Prozess über die Parameter, die
	 *     erreichbare Parallelität (Blöcke, Threads) und das Verhalten auf der bekannten Maschine. Jede Messung
	 *     verbessert die Vorhersage. Ein fester Faktor je Verfahren reicht nicht, er liegt typisch 20–50 % daneben.</li>
	 * <li>Einstellungen, die nicht ins RAM passen, fallen vorher weg.</li>
	 * </ul>
	 * Gemessen wird jeweils die Einstellung mit dem größten erwarteten Gewinn je Aufwand, bis keine mehr mindestens
	 * MIN_CHANCE hat, die bisher beste gleich große um mehr als die Zeittoleranz zu schlagen. Mit --within zählen nur
	 * Einstellungen nahe am kleinsten Ergebnis. Eigene frühere Ergebnisse gehen wie Messungen ein: auf einer Maschine mit
	 * vielen Ergebnissen prüft der Modus, was nur andere Maschinen gefunden haben.
	 */
	private static final class Estimate {
		static final double MIN_CHANCE = 0.10;
		/** Messungen je Familie, verteilt über die Front der bekannten Maschine, bevor die Vorhersage entscheidet */
		static final int MIN_PROBES = 4;
		/** auf allen bekannten Maschinen mehr als so viel langsamer als die Front: kein Kandidat */
		static final double MAX_SLACK = Math.log( 4);
		/** Anteil des RAMs, den ein Kompressor vorhersehbar brauchen darf */
		static final double MAX_RAM = 0.9;
		static final double SIZE_CHECK = 0.0005;
		static final double SIZE_SCALE = 25;
		/** so viel kleiner als alles bisher Gemessene zählt als voller Gewinn, weniger anteilig */
		static final double SIZE_GAIN = 0.01;

		/** eine bekannte Maschine; times enthält nach complete() alle Einstellungen aller Maschinen */
		final class Source {
			final String host;
			final int threads;
			final Map<String, Result> results = new HashMap<>();
			final Map<String, String> versions = new HashMap<>();
			final Map<String, Known> times = new HashMap<>();

			Source( RunData d) {
				host = d.get( "host");
				threads = d.threads();
			}
			void add( RunData d) {
				for ( Result r : d.results) {
					if ( !r.ok() || !families.contains( r.config.family) || !usesMachine( r.config, threads)) {
						continue;
					}
					String key = r.config.effKey();
					Result old = results.get( key);
					// alle Threads vor weniger, ungestört vor gestört, dann das neuere
					if ( old == null || r.config.threads > old.config.threads
							|| r.config.threads == old.config.threads && ( old.disturbed() || !r.disturbed())) {
						results.put( key, r);
						versions.put( key, version( d.get( r.config.family.tool)));
						times.put( key, new Known( r));
				}   }
			}
		}

		/** Zeit einer Einstellung auf einer bekannten Maschine, gemessen oder aus einer anderen übertragen */
		final class Known {
			final Config config;
			final double logTime, variance;
			/** beschäftigte Threads (CPU-Zeit / Wandzeit) und Speicher, wie weit sie die Zeit begrenzen, unterscheidet Maschinen */
			final double busy, rssMB;

			Known( Result r) {
				config = r.config;
				logTime = Math.log( Math.max( 1, r.time()));
				variance = r.timeVariance();
				busy = r.cpuMS() > 0 && r.comp.wallMS > 0 ? (double) r.cpuMS() / r.comp.wallMS : parallel( config, config.threads);
				rssMB = r.comp.maxRssKB > 0 ? r.comp.maxRssKB / 1024.0 : -1;
			}
			Known( Known from, int threads, double logTime, double variance) {
				config = from.config.withThreads( threads);
				double scale = parallel( config, config.threads) / parallel( from.config, from.config.threads);
				this.logTime = logTime;
				this.variance = variance;
				busy = from.busy * scale;
				rssMB = from.rssMB < 0 ? -1 : from.rssMB * scale;
			}
		}

		final class Candidate {
			final Config config;
			final String effKey;
			/** Größe in der Bibliothek; exact: mit derselben Werkzeugversion gemessen, gilt also auch hier */
			long librarySize;
			boolean exact;
			/** erwartete Größe und ihre Unsicherheit (logarithmisch), bei anderer Version aus den Messungen korrigiert */
			double size, sizeSd;
			double rssMB = -1;
			/** Vorhersage: Logarithmus der Zeit in ms und Standardabweichung */
			double mean, sd = 1;
			Result measured;
			boolean dropped;

			Candidate( Config config, String effKey) {
				this.config = config;
				this.effKey = effKey;
			}
			boolean open() {
				return measured == null && !dropped;
			}
		}

		RunData target;
		int threads;
		long inputBytes;
		final Map<String, Source> sources = new LinkedHashMap<>();
		final Map<Family, List<Candidate>> candidates = new EnumMap<>( Family.class);
		/** eigene Ergebnisse (auch solche ohne Gegenstück in der Bibliothek), bestimmen die bisherige Front */
		final List<Result> own = new ArrayList<>();
		final Deque<Candidate> probes = new ArrayDeque<>();
		final List<Double> errors = new ArrayList<>();
		int measured, tooBig, sizeOk, sizeDiffers, sizeOther;
		double hours;
		/** Kandidaten mit mindestens MIN_CHANCE beim letzten pick() und ihre vorhergesagte Dauer */
		int promising;
		double promisingHours;
		String end = "";

		/** Thread-Anzahlen unter der Hälfte lasten die Maschine nicht aus und ergeben bei 7-Zip z.T. andere Größen */
		boolean usesMachine( Config c, int machineThreads) {
			return !c.family.multiThreaded || c.threads * 2 >= machineThreads && c.threads <= machineThreads;
		}
		double parallel( Config c, int t) {
			return c.family.parallel( c, t, inputBytes);
		}
		String version( String tool) {
			Matcher m = Pattern.compile( "\\d+\\.\\d+(\\.\\d+)?").matcher( tool);
			return m.find() ? m.group() : tool;	// "7-Zip (z) 25.01 (x64)" und "7-Zip 25.01 (x64)" (Windows) sind gleich
		}
		/** Merkmale einer Einstellung für das Verhältnis neue/bekannte Maschine; die ersten TimeModel.MACHINE hängen von ihr ab */
		double[] features( Known k, int newThreads, int newMax) {
			Family f = k.config.family;
			double[] x = new double[ TimeModel.MACHINE + f.dims.stream().mapToInt( d -> d.categorical ? d.values.length : 1).sum()];
			x[ 0] = Math.log( parallel( k.config, newThreads) / parallel( k.config, k.config.threads));
			x[ 1] = k.logTime / 2;
			x[ 2] = Math.log( Math.max( 0.1, k.busy));
			x[ 3] = Math.log( Math.max( 10, k.rssMB)) / 3;
			x[ 4] = f.multiThreaded ? 1.5 * Math.log( (double) newThreads / newMax) : 0;
			int i = TimeModel.MACHINE;
			for ( Dim d : f.dims) {
				int v = k.config.eff( d.name);
				if ( d.categorical) {
					x[ i + v] = 1;
					i += d.values.length;
				} else {
					x[ i++] = d.name.equals( "e") ? 0 : d.scaled( v);
			}   }
			return x;
		}

		/** @return false, wenn es für diesen Korpus keine Ergebnisse anderer Maschinen gibt */
		boolean prepare( RunData target, long inputBytes, Collection<Result> ownResults) {
			this.target = target;
			this.inputBytes = inputBytes;
			threads = target.threads();
			own.addAll( ownResults);
			for ( RunData d : loadRuns()) {
				if ( d.corpus().equals( target.corpus()) && !d.hardwareKey().equals( target.hardwareKey())) {
					sources.computeIfAbsent( d.hardwareKey(), k -> new Source( d)).add( d);
			}   }
			sources.values().removeIf( s -> s.results.isEmpty());
			if ( sources.isEmpty()) {
				return false;
			}
			for ( Source s : sources.values()) {
				System.out.println( "library: " + s.results.size() + " settings from " + s.host + " (" + s.threads + " threads)");
			}
			for ( Source s : sources.values()) {
				complete( s);
			}
			for ( Family f : families) {
				createCandidates( f);
			}
			return true;
		}

		/** Zeiten der Einstellungen, die s nicht kennt, aus denen der anderen bekannten Maschinen übertragen */
		void complete( Source s) {
			for ( Source from : sources.values()) {
				if ( from == s) {
					continue;
				}
				for ( Family f : families) {
					Map<String, Known> todo = new HashMap<>();
					List<double[]> x = new ArrayList<>();
					List<double[]> yn = new ArrayList<>();	// Verhältnis, Varianz, Abstand zur Front
					Map<String, Double> slack = slack( from, f);
					for ( Map.Entry<String, Result> e : from.results.entrySet()) {
						if ( e.getValue().config.family != f) {
							continue;
						}
						Known k = new Known( e.getValue());
						Result r = s.results.get( e.getKey());
						if ( r == null) {
							todo.put( e.getKey(), k);
						} else {
							Known here = new Known( r);
							x.add( features( k, r.config.threads, s.threads));
							yn.add( new double[] { here.logTime - k.logTime, here.variance + k.variance, slack.get( e.getKey())});
					}   }
					TimeModel model = TimeModel.fit( x, yn);
					for ( Map.Entry<String, Known> e : todo.entrySet()) {
						Known k = e.getValue();
						int t = f.multiThreaded ? s.threads : 1;
						double[] p = model.predict( features( k, t, s.threads));
						double variance = p[ 1] + k.variance;
						Known old = s.times.get( e.getKey());
						if ( old == null || variance < old.variance) {
							s.times.put( e.getKey(), new Known( k, t, k.logTime + p[ 0], variance));
			}   }   }   }
		}

		/** Einstellung → logarithmischer Abstand zur schnellsten höchstens gleich großen derselben Familie */
		Map<String, Double> slack( Source s, Family f) {
			Map<String, Double> map = new HashMap<>();
			TreeMap<Long, Double> front = new TreeMap<>();
			s.results.values().stream().filter( r -> r.config.family == f).forEach( r -> addTo( front, r));
			s.results.forEach( ( k, r) -> {
				if ( r.config.family == f) {
					map.put( k, Math.log( Math.max( 1, r.time())) - best( front, r.size));
			}   });
			return map;
		}

		/** Größe → beste Zeit (logarithmisch) bis zu dieser Größe, nur echte Verbesserungen */
		void addTo( TreeMap<Long, Double> front, Result r) {
			double t = Math.log( Math.max( 1, r.time()));
			Map.Entry<Long, Double> smaller = front.floorEntry( r.size);
			if ( smaller != null && smaller.getValue() <= t) {
				return;
			}
			front.put( r.size, t);
			for ( Map.Entry<Long, Double> e = front.higherEntry( r.size);  e != null && e.getValue() >= t;  e = front.higherEntry( r.size)) {
				front.remove( e.getKey());
			}
		}
		/** beste Zeit bis zur Größe (mit Größentoleranz), unendlich wenn es keine gibt */
		double best( TreeMap<Long, Double> front, double size) {
			Map.Entry<Long, Double> e = front.floorEntry( Math.round( size * ( 1 + frontSizeTol)));
			return e == null ? Double.POSITIVE_INFINITY : e.getValue();
		}

		void createCandidates( Family f) {
			Map<String, Result> ownByKey = new HashMap<>();
			for ( Result r : own) {
				if ( r.config.family == f) {
					ownByKey.merge( r.config.setting(), r, ( a, b) -> a.ok() && ( !b.ok() || !a.disturbed()) ? a : b);
			}   }
			List<Map<String, Double>> slacks = sources.values().stream().map( s -> slack( s, f)).collect( Collectors.toList());
			Set<String> keys = new LinkedHashSet<>();
			sources.values().forEach( s -> s.results.forEach( ( k, r) -> {
				if ( r.config.family == f) {
					keys.add( k);
			}   }));
			Set<Integer> threadOptions = new TreeSet<>();
			if ( f.multiThreaded) {
				( simulate == null ? threadsList : defaultThreads( threads)).stream().filter( t -> t * 2 >= threads && t <= threads).forEach( threadOptions::add);
				threadOptions.add( threads);
				if ( target.get( "cores").matches( "\\d+") && Integer.parseInt( target.get( "cores")) * 2 >= threads) {
					threadOptions.add( Math.min( threads, Integer.parseInt( target.get( "cores"))));
				}
			} else {
				threadOptions.add( 1);
			}
			double ramMB = target.get( "ramMB").matches( "\\d+") ? Double.parseDouble( target.get( "ramMB")) : Double.POSITIVE_INFINITY;
			List<Candidate> list = new ArrayList<>();
			for ( String key : keys) {
				if ( slacks.stream().allMatch( s -> s.getOrDefault( key, 99.0) > MAX_SLACK)) {
					continue;
				}
				for ( int t : threadOptions) {
					Candidate c = null;
					double nearest = Double.POSITIVE_INFINITY;
					for ( Source s : sources.values()) {
						Result r = s.results.get( key);
						if ( r == null) {
							continue;
						}
						if ( c == null) {
							c = new Candidate( r.config.withThreads( t), key);
						}
						boolean exact = s.versions.get( key).equals( version( target.get( f.tool)));
						if ( c.librarySize == 0 || exact && !c.exact) {
							c.size = c.librarySize = r.size;
							c.exact = exact;
							c.sizeSd = exact ? 0 : 0.01;
						}
						double distance = Math.abs( Math.log( (double) r.config.threads / t));
						if ( r.comp.maxRssKB > 0 && distance < nearest) {
							nearest = distance;
							c.rssMB = r.comp.maxRssKB / 1024.0 * parallel( r.config, t) / parallel( r.config, r.config.threads);
						}
					}
					c.measured = ownByKey.get( key + " t" + t);
					if ( c.measured == null && c.rssMB > MAX_RAM * ramMB) {
						tooBig++;
						c.dropped = true;
					}
					list.add( c);
			}   }
			candidates.put( f, list);
		}

		/** Vorhersage für alle offenen Kandidaten der Familie aus den bisherigen Messungen */
		void predict( Family f) {
			List<Candidate> list = candidates.get( f);
			TreeMap<Long, Double> front = new TreeMap<>();
			own.stream().filter( r -> r.ok() && r.config.family == f).forEach( r -> addTo( front, r));
			TimeModel best = null;
			Source ref = null;
			// Bezug ist die bekannte Maschine, aus deren Zeiten sich die Messungen am besten erklären lassen
			for ( Source s : sources.values()) {
				List<double[]> x = new ArrayList<>();
				List<double[]> yn = new ArrayList<>();
				for ( Candidate c : list) {
					if ( c.measured != null && c.measured.ok()) {
						Known k = s.times.get( c.effKey);
						double t = Math.log( Math.max( 1, c.measured.time()));
						x.add( features( k, c.config.threads, threads));
						yn.add( new double[] { t - k.logTime, k.variance + c.measured.timeVariance(),
								t - best( front, c.measured.size)});
				}   }
				TimeModel m = TimeModel.fit( x, yn);
				if ( best == null || m.likelihood > best.likelihood) {
					best = m;
					ref = s;
			}   }
			TimeModel sizes = sizeModel( list, ref);
			for ( Candidate c : list) {
				if ( c.open()) {
					Known k = ref.times.get( c.effKey);
					double[] x = features( k, c.config.threads, threads);
					double[] p = best.predict( x);
					c.mean = k.logTime + p[ 0];
					c.sd = Math.sqrt( p[ 1] + k.variance + 0.03 * 0.03);
					if ( !c.exact && sizes != null) {
						double[] ps = sizes.predict( x);
						c.size = c.librarySize * Math.exp( ps[ 0] / SIZE_SCALE);
						c.sizeSd = Math.sqrt( ps[ 1]) / SIZE_SCALE;
			}   }   }
		}

		/**
		 * Größenverhältnis bei anderer Werkzeugversion: zstd 1.5.5 packt mit btultra2 bis 3.6 % schlechter als 1.6.0, mit
		 * lazy2 gleich gut. Dasselbe Modell wie für die Zeit, nur sind die Unterschiede um SIZE_SCALE kleiner.
		 */
		TimeModel sizeModel( List<Candidate> list, Source ref) {
			List<double[]> x = new ArrayList<>();
			List<double[]> yn = new ArrayList<>();
			for ( Candidate c : list) {
				if ( c.measured != null && c.measured.ok() && !c.exact) {
					x.add( features( ref.times.get( c.effKey), c.config.threads, threads));
					yn.add( new double[] { SIZE_SCALE * Math.log( (double) c.measured.size / c.librarySize), 0, -x.size()});
			}   }
			return x.isEmpty() ? null : TimeModel.fit( x, yn);
		}

		/** kleinste erreichbare Größe, unsichere Größen vorsichtig gerechnet: sie verschieben sonst die Grenzen von --within */
		double smallest() {
			return Math.min( candidates.values().stream().flatMap( List::stream).filter( Candidate::open).mapToDouble( c -> c.size * ( 1 + 2 * c.sizeSd)).min().orElse( Double.MAX_VALUE),
					own.stream().filter( Result::ok).mapToDouble( r -> r.size).min().orElse( Double.MAX_VALUE));
		}
		boolean relevant( Candidate c, double smallest) {
			return within.length == 0 || c.size <= smallest * ( 1 + within[ within.length - 1]);
		}

		/** erste Messungen je Familie: gleichmäßig über die Front der bekannten Maschine, bis ins langsame Viertel */
		void planProbes() {
			double smallest = smallest();
			for ( Family f : families) {
				List<Candidate> list = candidates.get( f);
				long known = list.stream().filter( c -> c.measured != null && c.measured.ok()).count();
				if ( known >= MIN_PROBES) {
					continue;
				}
				Map<Candidate, Double> time = new HashMap<>();
				list.stream().filter( c -> c.open() && relevant( c, smallest) && ( c.config.threads == threads || !f.multiThreaded)).forEach( c ->
						time.put( c, sources.values().stream().map( s -> s.times.get( c.effKey)).min( Comparator.comparingDouble( k -> k.variance)).get().logTime));
				List<Candidate> front = new ArrayList<>( time.keySet());
				front.sort( Comparator.<Candidate>comparingDouble( time::get).thenComparingDouble( c -> c.size).thenComparing( c -> c.config.key));
				double min = Double.POSITIVE_INFINITY;
				for ( Iterator<Candidate> i = front.iterator();  i.hasNext();) {
					Candidate c = i.next();
					if ( c.size < min * ( 1 - frontSizeTol)) {
						min = c.size;
					} else {
						i.remove();
				}   }
				double last = ( front.size() - 1) * ( within.length == 0 ? 0.75 : 1);
				for ( int i = 0;  i < MIN_PROBES && !front.isEmpty();  i++) {
					Candidate c = front.get( (int) Math.round( last * i / ( MIN_PROBES - 1)));
					if ( !probes.contains( c)) {
						probes.add( c);
				}   }
			}
		}

		/** Kandidat mit dem größten erwarteten Gewinn je Aufwand, null wenn keiner mehr lohnt */
		Candidate pick() {
			Candidate next = probes.poll();
			if ( next != null) {
				return next;
			}
			TreeMap<Long, Double> front = new TreeMap<>();
			own.stream().filter( Result::ok).forEach( r -> addTo( front, r));
			double smallest = smallest();
			promising = 0;
			promisingHours = 0;
			double left = Math.log( Math.max( 1, deadline - System.currentTimeMillis()));
			double bestScore = 0;
			end = "nothing left with a chance of " + Math.round( MIN_CHANCE * 100) + "% to be " + pct( frontTimeTol * 100) + "% faster";
			for ( List<Candidate> list : candidates.values()) {
				for ( Candidate c : list) {
					if ( !c.open() || !relevant( c, smallest)) {
						continue;
					}
					double gain = 0;
					if ( within.length == 0) {
						double best = best( front, c.size);
						// kleiner als alles Gemessene: Gewinn ist die Größe, nicht die Zeit
						gain = best < Double.POSITIVE_INFINITY || front.isEmpty() ? gain( c, best) : smallerGain( c, front.firstKey());
					}
					for ( double w : within) {
						if ( c.size <= smallest * ( 1 + w)) {
							gain = Math.max( gain, gain( c, best( front, smallest * ( 1 + w) / ( 1 + frontSizeTol))));
					}   }
					if ( gain > 0 && c.mean > left) {
						end = "budget exhausted";
						continue;
					}
					if ( gain > 0) {
						promising++;
						promisingHours += Math.exp( c.mean) / 3.6e6;
					}
					double score = gain * Math.exp( -c.mean / 2);
					if ( score > bestScore) {
						bestScore = score;
						next = c;
			}   }   }
			return next;
		}

		/** Gewinn (0..1), wenn c wahrscheinlich kleiner wird als das bisher kleinste Ergebnis */
		double smallerGain( Candidate c, double smallest) {
			double less = Math.log( smallest * ( 1 - frontSizeTol) / c.size);
			double p = c.sizeSd > 0 ? normal( less / c.sizeSd) : less > 0 ? 1 : 0;
			return p < MIN_CHANCE ? 0 : p * Math.min( 1, Math.max( frontSizeTol, less) / SIZE_GAIN);
		}

		/** erwartete Verbesserung (logarithmisch, höchstens 1) gegenüber der Zeit best, 0 unter MIN_CHANCE */
		double gain( Candidate c, double best) {
			if ( best == Double.POSITIVE_INFINITY) {
				return 1;	// so klein war noch nichts
			}
			double z = ( best - Math.log1p( frontTimeTol) - c.mean) / c.sd;
			double p = normal( z);
			return p < MIN_CHANCE ? 0 : Math.min( 1, c.sd * ( z * p + Math.exp( -z * z / 2) / Math.sqrt( 2 * Math.PI)));
		}

		/** Verteilungsfunktion der Normalverteilung (Abramowitz/Stegun 26.2.17) */
		double normal( double z) {
			double t = 1 / ( 1 + 0.2316419 * Math.abs( z));
			double tail = Math.exp( -z * z / 2) / Math.sqrt( 2 * Math.PI) * t
					* ( 0.319381530 + t * ( -0.356563782 + t * ( 1.781477937 + t * ( -1.821255978 + t * 1.330274429))));
			return z > 0 ? 1 - tail : tail;
		}

		/** misst mit measure, bis nichts mehr lohnt; measure liefert null, wenn das Budget erschöpft ist */
		void search( Function<Candidate, Result> measure) {
			planProbes();
			for ( Family f : families) {
				predict( f);
			}
			for ( Candidate c = pick();  c != null;  c = pick()) {
				if ( simulate == null) {
					System.out.println( String.format( Locale.US, "next %s: %s, expecting ratio %.3f%s, %.0f s (%.0f..%.0f)", ESTIMATE, c.config.key,
							inputBytes / c.size, c.exact ? "" : " (other version)", Math.exp( c.mean) / 1e3,
							Math.exp( c.mean - c.sd) / 1e3, Math.exp( c.mean + c.sd) / 1e3));
				}
				Family f = c.config.family;
				boolean modelled = candidates.get( f).stream().filter( o -> o.measured != null && o.measured.ok()).count() >= MIN_PROBES;
				Result r = measure.apply( c);
				if ( r == null) {
					end = "budget exhausted";
					break;
				}
				c.measured = r;
				own.add( r);
				measured++;
				hours += Math.max( 0, r.comp.wallMS) / 3.6e6;
				if ( r.ok()) {
					if ( modelled) {
						errors.add( Math.abs( Math.log( Math.max( 1, r.time())) - c.mean));
					}
					if ( !c.exact) {
						sizeOther++;
					} else if ( Math.abs( (double) r.size / c.librarySize - 1) <= SIZE_CHECK) {
						sizeOk++;
					} else {
						sizeDiffers++;
						System.out.println( String.format( Locale.US, "WARNING: %s has %d bytes, expected %d from the library (same %s version, different file order?)",
								c.config.key, r.size, c.librarySize, f.tool));
					}
				} else if ( c.rssMB > 0) {
					// wahrscheinlich zu wenig Speicher: was mindestens so viel braucht, nicht mehr versuchen
					for ( Candidate o : candidates.get( f)) {
						if ( o.open() && o.rssMB >= c.rssMB * 0.95) {
							o.dropped = true;
							tooBig++;
					}   }
				}
				predict( f);
			}
			summary();
		}

		void summary() {
			errors.sort( null);
			int all = candidates.values().stream().mapToInt( List::size).sum();
			searchNotes.clear();
			searchNotes.add( String.format( Locale.US, "estimate from %s: %d measured in %.1f h, %d candidates, %d of them skipped (memory); stopped: %s",
					sources.values().stream().map( s -> s.host).collect( Collectors.joining( ", ")), measured, hours, all, tooBig, end));
			if ( !errors.isEmpty()) {
				searchNotes.add( String.format( Locale.US, "time prediction was off by %.0f%% (median), %.0f%% (90th percentile)",
						100 * Math.expm1( errors.get( errors.size() / 2)), 100 * Math.expm1( errors.get( errors.size() * 9 / 10))));
			}
			searchNotes.add( "sizes: " + sizeOk + " as in the library, " + sizeDiffers + " different"
					+ ( sizeOther > 0 ? ", " + sizeOther + " not comparable (library has another tool version)" : ""));
			searchNotes.forEach( System.out::println);
		}

		/** nach prepare() */
		void run( Inputs in) {
			if ( dryRun) {
				planProbes();
				for ( Family f : families) {
					predict( f);
				}
				int open = candidates.values().stream().mapToInt( l -> (int) l.stream().filter( Candidate::open).count()).sum();
				System.out.println( "dry " + ESTIMATE + ": " + open + " open candidates, " + tooBig + " skipped (memory), first step:");
				Candidate first = probes.isEmpty() ? pick() : null;
				if ( first != null) {
					probes.add( first);
					System.out.println( String.format( Locale.US, "dry %s: %d of them promising, %.1f h if all were measured (each result usually rules out many)",
							ESTIMATE, promising, promisingHours));
				}
				probes.forEach( c -> System.out.println( "dry " + ESTIMATE + ": " + c.config.key));
				return;
			}
			search( c -> {
				if ( System.currentTimeMillis() > deadline || !runAll( Collections.singletonList( c.config), ESTIMATE, in)) {
					return null;
				}
				return byKey.get( c.config.key);
			});
		}

		/**
		 * Probe aufs Exempel: tut so, als wäre host unbekannt, und schlägt statt zu messen in dessen Ergebnissen nach.
		 * Kandidaten sind nur Einstellungen, die auch dort gemessen sind; der Verlust bezieht sich auf die beste davon.
		 */
		void simulate( String host) {
			List<RunData> runs = loadRuns();
			RunData t = runs.stream().filter( d -> d.get( "host").equals( host)).max( Comparator.comparingInt( d -> d.results.size()))
					.orElseThrow( () -> new IllegalArgumentException( "no results from " + host));
			Map<String, Result> truth = new HashMap<>();
			double sweep = 0;
			for ( RunData d : runs) {
				if ( d.hardwareKey().equals( t.hardwareKey()) && d.corpus().equals( t.corpus())) {
					for ( Result r : d.results) {
						if ( r.ok() && families.contains( r.config.family)) {
							sweep += r.comp.wallMS / 3.6e6;
							truth.merge( r.config.setting(), r, ( a, b) -> a.disturbed() && !b.disturbed() ? b : a);
			}   }   }   }
			if ( truth.isEmpty() || !prepare( t, truth.values().iterator().next().inputBytes, Collections.emptyList())) {
				throw new IllegalArgumentException( "nothing to compare with " + host);
			}
			candidates.values().forEach( l -> l.removeIf( c -> !truth.containsKey( c.effKey + " t" + c.config.threads)));
			families.removeIf( f -> candidates.get( f).isEmpty());
			candidates.keySet().retainAll( families);
			search( c -> truth.get( c.effKey + " t" + c.config.threads));

			List<Result> all = candidates.values().stream().flatMap( List::stream)
					.map( c -> truth.get( c.effKey + " t" + c.config.threads)).collect( Collectors.toList());
			System.out.println( String.format( Locale.US, "simulated %s: %d runs, %.1f h; all %d results from there took %.0f h", host, measured, hours,
					truth.size(), sweep));
			TreeMap<Long, Double> found = new TreeMap<>();
			own.stream().filter( Result::ok).forEach( r -> addTo( found, r));
			if ( within.length == 0) {
				List<Result> front = paretoFront( all);
				List<Double> loss = front.stream().filter( r -> best( found, r.size) < Double.POSITIVE_INFINITY)
						.map( r -> Math.max( 0, best( found, r.size) - Math.log( Math.max( 1, r.time())))).sorted().collect( Collectors.toList());
				System.out.println( String.format( Locale.US, "smallest found is %.2f%% larger than the smallest there, %d of %d best settings are smaller",
						100.0 * found.firstKey() / front.get( front.size() - 1).size - 100, front.size() - loss.size(), front.size()));
				System.out.println( String.format( Locale.US, "slower than the best measured setting of the same size: median %.0f%%, 90%% within %.0f%%, worst %.0f%%",
						100 * Math.expm1( loss.get( loss.size() / 2)), 100 * Math.expm1( loss.get( loss.size() * 9 / 10)),
						100 * Math.expm1( loss.get( loss.size() - 1))));
			}
			for ( double w : within.length > 0 ? within : FASTEST_WITHIN) {
				double limit = all.stream().mapToLong( r -> r.size).min().orElse( 0) * ( 1 + w);
				Result best = fastestBelow( all, limit), mine = fastestBelow( own, limit);
				if ( mine == null) {
					System.out.println( "fastest within " + pct( w * 100) + "% of the smallest: nothing found");
					continue;
				}
				System.out.println( String.format( Locale.US, "fastest within %s%% of the smallest: found %.0f s, best %.0f s (%+.0f%%)  %s", pct( w * 100),
						mine.time() / 1e3, best.time() / 1e3, 100.0 * mine.time() / best.time() - 100, mine.config.key));
			}
		}
	}

	/**
	 * Gauß-Prozess für den Logarithmus des Zeitverhältnisses zweier Maschinen: unbekannter Faktor + linearer Anteil (Merkmale
	 * der Maschine und Parameter getrennt gewichtet) + glatte Abweichung + Messrauschen. Die Gewichte werden aus einem
	 * kleinen Raster nach der Wahrscheinlichkeit der Messungen gewählt.
	 */
	private static final class TimeModel {
		/** so viele Merkmale am Anfang beschreiben die Maschine, der Rest die Parameter */
		static final int MACHINE = 5;
		/** mehr Messungen verbessern die Vorhersage kaum, der Aufwand wächst mit der dritten Potenz */
		static final int MAX_POINTS = 200;
		static final double OFFSET_SD = 1;
		static final double[] MACHINE_SD = { 0.1, 0.4}, PARAM_SD = { 0.03, 0.1, 0.2}, SMOOTH_SD = { 0.1, 0.25, 0.5}, NOISE_SD = { 0.04, 0.08, 0.2};

		double[][] x = {};
		double[] mean = {};
		double[] weights;
		double[][] chol;
		double machineVar = 0.3 * 0.3, paramVar = 0.1 * 0.1, smoothVar = 0.25 * 0.25;
		double likelihood = Double.NEGATIVE_INFINITY;

		/** @param yn je Messung Verhältnis, zusätzliche Varianz, Abstand zur Front (bei zu vielen zählen die nächsten) */
		static TimeModel fit( List<double[]> x, List<double[]> yn) {
			TimeModel best = new TimeModel();
			if ( x.isEmpty()) {
				return best;
			}
			int[] order = IntStream.range( 0, x.size()).boxed().sorted( Comparator.comparingDouble( i -> yn.get( i)[ 2]))
					.limit( MAX_POINTS).mapToInt( Integer::intValue).toArray();
			double[] mean = new double[ x.get( 0).length];
			for ( int i : order) {
				for ( int j = 0;  j < mean.length;  j++) {
					mean[ j] += x.get( i)[ j] / order.length;
			}   }
			double[][] px = IntStream.of( order).mapToObj( i -> minus( x.get( i), mean)).toArray( double[][]::new);
			double[] y = IntStream.of( order).mapToDouble( i -> yn.get( i)[ 0]).toArray();
			double[] extra = IntStream.of( order).mapToDouble( i -> yn.get( i)[ 1]).toArray();
			if ( order.length < 8) {	// zu wenig, um Gewichte zu wählen
				best.solve( px, mean, y, extra, 0.06);
				return best;
			}
			for ( double m : MACHINE_SD) for ( double p : PARAM_SD) for ( double s : SMOOTH_SD) for ( double n : NOISE_SD) {
				TimeModel t = new TimeModel();
				t.machineVar = m * m;
				t.paramVar = p * p;
				t.smoothVar = s * s;
				t.solve( px, mean, y, extra, n);
				if ( t.likelihood > best.likelihood) {
					best = t;
			}   }
			return best;
		}

		static double[] minus( double[] a, double[] b) {
			double[] c = new double[ a.length];
			for ( int i = 0;  i < a.length;  i++) {
				c[ i] = a[ i] - b[ i];
			}
			return c;
		}

		double kernel( double[] a, double[] b) {
			double m = 0, p = 0, d2 = 0;
			for ( int i = 0;  i < a.length;  i++) {
				if ( i < MACHINE) m += a[ i] * b[ i]; else p += a[ i] * b[ i];
				double d = a[ i] - b[ i];
				d2 += d * d;
			}
			return OFFSET_SD * OFFSET_SD + machineVar * m + paramVar * p + smoothVar * Math.exp( -d2 / 9);
		}

		void solve( double[][] px, double[] mean, double[] y, double[] extra, double noise) {
			int n = y.length;
			double[][] l = new double[ n][];
			double logDet = 0;
			for ( int i = 0;  i < n;  i++) {
				l[ i] = new double[ i + 1];
				for ( int j = 0;  j <= i;  j++) {
					double sum = kernel( px[ i], px[ j]) + ( i == j ? noise * noise + extra[ i] : 0);
					for ( int k = 0;  k < j;  k++) {
						sum -= l[ i][ k] * l[ j][ k];
					}
					l[ i][ j] = i == j ? Math.sqrt( Math.max( sum, 1e-9)) : sum / l[ j][ j];
				}
				logDet += Math.log( l[ i][ i]);
			}
			double[] a = forward( l, y);
			double fit = 0;
			for ( double v : a) {
				fit += v * v;
			}
			for ( int i = n - 1;  i >= 0;  i--) {
				for ( int k = i + 1;  k < n;  k++) {
					a[ i] -= l[ k][ i] * a[ k];
				}
				a[ i] /= l[ i][ i];
			}
			this.x = px;
			this.mean = mean;
			this.chol = l;
			this.weights = a;
			this.likelihood = -fit / 2 - logDet - n * Math.log( 2 * Math.PI) / 2;
		}

		static double[] forward( double[][] l, double[] y) {
			double[] a = y.clone();
			for ( int i = 0;  i < a.length;  i++) {
				for ( int k = 0;  k < i;  k++) {
					a[ i] -= l[ i][ k] * a[ k];
				}
				a[ i] /= l[ i][ i];
			}
			return a;
		}

		/** @return Mittelwert und Varianz */
		double[] predict( double[] features) {
			if ( x.length == 0) {
				return new double[] { 0, OFFSET_SD * OFFSET_SD};
			}
			double[] q = minus( features, mean);
			double[] k = new double[ x.length];
			double m = 0;
			for ( int i = 0;  i < k.length;  i++) {
				k[ i] = kernel( q, x[ i]);
				m += k[ i] * weights[ i];
			}
			double var = kernel( q, q);
			for ( double v : forward( chol, k)) {
				var -= v * v;
			}
			return new double[] { m, Math.max( var, 1e-6)};
		}
	}

	/** Nachbarn von c mit ihrer Schrittart, z.B. "level-", "fb+", "mf=bt5", "d++" (Sprung zum größten Wert) */
	private static Map<Config, String> neighbors( Config c, Set<String> skip) {
		Family f = c.family;
		Map<Config, String> map = new LinkedHashMap<>();
		int[] levels = f.levels();
		for ( int l : stepNeighbors( levels, c.level)) {
			// Level überspringen, die mit den angegebenen Parametern nichts ändern
			int i = Arrays.binarySearch( levels, l), step = l > c.level ? 1 : -1;
			while ( i >= 0 && i < levels.length && c.withLevel( levels[ i]).setting().equals( c.setting())) {
				i += step;
			}
			if ( i >= 0 && i < levels.length) {
				map.putIfAbsent( c.withLevel( levels[ i]), stepType( LEVEL, c.level, l, null));
			}
		}
		if ( f.multiThreaded) {
			for ( int t : stepNeighbors( threadsList.stream().mapToInt( Integer::intValue).toArray(), c.threads)) {
				map.putIfAbsent( c.withThreads( t), stepType( THREADS, c.threads, t, null));
			}
		}
		for ( Dim d : f.dims) {
			if ( skip.contains( d.name) || !f.relevant( c, d)) {
				continue;
			}
			int cur = c.eff( d.name);
			int[] values = d.categorical ? d.candidates() : stepNeighbors( d.candidates(), cur);
			for ( int v : values) {
				if ( v != cur) {
					map.putIfAbsent( c.with( d.name, v), stepType( d.name, cur, v, d));
				}
			}
			if ( d.jump && d.largest() > cur) {
				map.putIfAbsent( c.with( d.name, d.largest()), d.name + JUMP);
			}
		}
		return map;
	}

	/** Schrittart von p nach c, null wenn sie sich nicht in genau einer Angabe unterscheiden */
	private static String stepType( Config p, Config c) {
		if ( p.family != c.family) {
			return null;
		}
		List<String> diff = new ArrayList<>();
		if ( p.level != c.level) {
			diff.add( LEVEL);
		}
		if ( p.threads != c.threads) {
			diff.add( THREADS);
		}
		Set<String> names = new TreeSet<>( p.params.keySet());
		names.addAll( c.params.keySet());
		for ( String n : names) {
			if ( !Objects.equals( p.params.get( n), c.params.get( n))) {
				diff.add( n);
		}   }
		if ( diff.size() != 1) {
			return null;
		}
		String d = diff.get( 0);
		switch ( d) {
			case LEVEL:   return stepType( d, p.level, c.level, null);
			case THREADS: return stepType( d, p.threads, c.threads, null);
			default:      return stepType( d, p.eff( d), c.eff( d), p.family.dim( d));
		}
	}

	private static String stepType( String name, int from, int to, Dim d) {
		return d != null && d.categorical ? name + "=" + d.format( to) : name + ( to > from ? "+" : "-");
	}

	/** nächstkleinerer und nächstgrößerer Kandidat zu cur (cur muss nicht in values sein) */
	private static int[] stepNeighbors( int[] values, int cur) {
		int[] sorted = values.clone();
		Arrays.sort( sorted);
		Integer lower = null, higher = null;
		for ( int v : sorted) {
			if ( v < cur) lower = v;
			if ( v > cur && higher == null) higher = v;
		}
		return Stream.of( lower, higher).filter( Objects::nonNull).mapToInt( Integer::intValue).toArray();
	}

	/** Parameter, die im Sweep um den Anker weder Größe noch Zeit merklich verbessert haben */
	private static Set<String> flatDims( Family f) {
		Set<String> flat = new TreeSet<>();
		Config anchor = f.anchor();
		Result ar = byKey.get( anchor.key);
		if ( ar == null || !ar.ok()) {
			return flat;
		}
		for ( Dim d : f.dims) {
			List<Result> variants = IntStream.of( d.candidates())
					.mapToObj( v -> anchor.with( d.name, v))
					.filter( c -> !c.equals( anchor))
					.map( c -> byKey.get( c.key))
					.filter( r -> r != null && r.ok())
					.collect( Collectors.toList());
			boolean useful = variants.stream().anyMatch(
					r -> r.size < ar.size * ( 1 - SIZE_TOL) || r.time() < ar.time() * ( 1 - TIME_TOL));
			if ( !variants.isEmpty() && !useful) {
				flat.add( d.name);
			}
		}
		return flat;
	}

	private static List<Result> resultsOf( Family f) {
		return results.stream().filter( r -> r.config.family == f).collect( Collectors.toList());
	}

	/**
	 * nicht dominierte Ergebnisse (kein anderes ist zugleich kleiner-gleich und schneller-gleich), nach Zeit sortiert.
	 * Mit Toleranz (ε-Boxen): Zeit und Größe werden logarithmisch in Boxen der Breite frontTimeTol bzw. frontSizeTol
	 * eingeteilt, je Box zählt nur das kleinste Ergebnis, dominiert wird über die Boxnummern. Messrauschen erzeugt so
	 * keine Treppe fast gleicher Punkte, und anders als bei "b ist höchstens x% langsamer" gibt es keine Ketten,
	 * in denen sich viele kleine Schritte zu einem großen Zeitunterschied aufsummieren.
	 */
	private static List<Result> paretoFront( Collection<Result> rs) {
		Map<String, Result> boxes = new HashMap<>();
		for ( Result r : rs) {
			if ( r.ok()) {
				String k = box( r.time(), frontTimeTol) + "/" + box( r.size, frontSizeTol);
				Result cur = boxes.get( k);
				if ( cur == null || r.size < cur.size || r.size == cur.size && r.time() < cur.time()) {
					boxes.put( k, r);
		}   }   }
		// nach Zeitbox, dann Größenbox sortiert ist eine Box dominiert, wenn eine Box davor keine größere Größenbox hat
		List<Result> reps = new ArrayList<>( boxes.values());
		reps.sort( Comparator.<Result>comparingDouble( r -> box( r.time(), frontTimeTol))
				.thenComparingDouble( r -> box( r.size, frontSizeTol)));
		List<Result> front = new ArrayList<>();
		double minSize = Double.POSITIVE_INFINITY;
		for ( Result r : reps) {
			double s = box( r.size, frontSizeTol);
			if ( s < minSize) {
				front.add( r);
				minSize = s;
		}   }
		front.sort( Comparator.comparingLong( Result::time));
		return front;
	}

	/** Boxnummer für die tolerante Front, ohne Toleranz der Wert selbst */
	private static double box( double v, double tol) {
		return tol <= 0 ? v : Math.floor( Math.log( Math.max( v, 1)) / Math.log1p( tol));
	}

	// ---------------------------------------------------------------------------------------------------------------
	// Ein-/Ausgabe

	private static List<File> parseArgs( String[] args) {
		families = EnumSet.of( Family.LZMA2, Family.PPMD, Family.XZ, Family.ZSTD);
		List<File> files = new ArrayList<>();
		for ( String arg : args) {
			if ( arg.startsWith( "--")) {
				int eq = arg.indexOf( '=');
				String name = eq < 0 ? arg.substring( 2) : arg.substring( 2, eq);
				String value = eq < 0 ? "" : arg.substring( eq + 1);
				switch ( name) {
					case "methods":
						families = EnumSet.noneOf( Family.class);
						for ( String m : value.split( ",")) {
							families.add( Family.valueOf( m.trim().toUpperCase()));
						}
						break;
					case "phases":    phases = new LinkedHashSet<>( Arrays.asList( value.split( ","))); break;
					case "budget":    deadline = System.currentTimeMillis() + (long) ( Double.parseDouble( value) * 60_000); break;
					case "repeat":    repeat = Integer.parseInt( value); break;
					case "tmp":       tmpDir = new File( value); break;
					case "objective": cpuObjective = value.equals( "cpu"); break;
					case "tol": {
						String[] t = value.split( ",");
						frontTimeTol = Double.parseDouble( t[ 0]) / 100;
						if ( t.length > 1) {
							frontSizeTol = Double.parseDouble( t[ 1]) / 100;
						}
						break;
					}
					case "no-test":   testArchives = false; break;
					case "no-prune":  prune = false; break;
					case "ignore-version":
						ignoreVersion.addAll( Arrays.asList( value.toLowerCase().split( ",")));
						break;
					case "dry-run":   dryRun = true; break;
					case "compare":   compareOnly = true; break;
					case "no-compare": compareAfter = false; break;
					case "export":    exportOnly = true; break;
					case "estimate":  phases = new LinkedHashSet<>( Collections.singletonList( ESTIMATE)); break;
					case "simulate":  simulate = value; break;
					case "within":
						phases = new LinkedHashSet<>( Collections.singletonList( ESTIMATE));
						within = Arrays.stream( value.split( ",")).mapToDouble( v -> Double.parseDouble( v) / 100).sorted().toArray();
						break;
					case "rerun":
						for ( String what : value.split( ",")) {
							rerun.add( Arrays.stream( Family.values()).anyMatch( f -> f.name().equalsIgnoreCase( what))
									? what.toUpperCase() : what.toLowerCase());
						}
						break;
					case "threads":
						threadsList = Arrays.stream( value.split( ",")).map( Integer::valueOf).collect( Collectors.toList());
						break;
					default:
						throw new IllegalArgumentException( "unknown option " + arg);
				}
			} else {
				File f = new File( arg);
				if ( f.isDirectory()) {
					File[] children = f.listFiles( c -> c.isFile() && !c.getName().startsWith( COMPRESS_BENCH));
					if ( children != null) {
						Arrays.sort( children, Comparator.comparing( File::getName));
						files.addAll( Arrays.asList( children));
					}
				} else {
					files.add( f);
				}
			}
		}
		if ( files.isEmpty() && !compareOnly && !exportOnly && simulate == null) {
			files = findFiles();
		}
		return files == null ? null : files.stream().map( File::getAbsoluteFile).collect( Collectors.toList());
	}

	private static List<Integer> defaultThreads( int max) {
		List<Integer> list = new ArrayList<>();
		for ( int t = 1;  t < max;  t *= 2) {
			list.add( t);
		}
		list.add( max);
		return list;
	}

	/** xz und zstd komprimieren einen Strom: mehrere Dateien einmal zu einem tar zusammenfassen */
	private static void prepareStream( Inputs in) throws IOException, InterruptedException {
		boolean needed = families.stream().anyMatch( f -> f == Family.XZ || f == Family.ZSTD);
		if ( !needed) {
			return;
		}
		if ( in.files.size() == 1) {
			in.stream = in.files.get( 0);
			return;
		}
		File tar = new File( tmpDir, COMPRESS_BENCH + "input.tar");
		List<String> args = new ArrayList<>( Arrays.asList( "tar", "-cf", tar.getPath()));
		for ( File f : in.files) {
			args.addAll( Arrays.asList( "-C", f.getParent(), f.getName()));
		}
		Process p = new ProcessBuilder( args).inheritIO().start();
		if ( p.waitFor() != 0) {
			throw new IOException( "tar failed: " + args);
		}
		in.stream = tar;
		System.out.println( "tar for xz/zstd: " + tar + " (" + tar.length() / ( 1 << 20) + " MB)");
	}

	/**
	 * Eingaben vor jedem Lauf lesen: ein Lauf mit großem Wörterbuch verdrängt sie aus dem Speicher, und der nächste misst sonst
	 * die Platte mit (zstd -5: 4,5 s statt 1,3 s). Liegen sie noch im Speicher, dauert es nur 0,2-0,3 s für 7 GB.
	 */
	private static void warmCache( List<File> input) throws IOException {
		if ( availableRam() < input.stream().mapToLong( File::length).sum()) {
			return;	// passt ohnehin nicht hinein
		}
		ByteBuffer buf = ByteBuffer.allocateDirect( 4 << 20);
		for ( File f : input) {
			try ( FileChannel ch = FileChannel.open( f.toPath(), StandardOpenOption.READ)) {
				while ( ch.read( buf) > 0) {
					( (Buffer) buf).clear();	// ohne Cast mit neuerem JDK gebaut unter Java 8 nicht lauffähig
		}   }   }
	}

	// ---------------------------------------------------------------------------------------------------------------
	// Maschinen, frühere Läufe, Vergleich

	/** Ergebnisse einer Maschine (ggf. aus mehreren CSVs zusammengeführt) samt Eigenschaften aus dem CSV-Kopf */
	private static final class RunData {
		static final String MAGIC = "#CompressBench2";
		/** bestimmen die Vergleichbarkeit: andere Werte = andere Maschine bzw. andere Werkzeugversion */
		static final String[] IDENTITY = { "host", "cpu", "threads", "ramGB", "7zz", "xz", "zstd"};
		/** die Hardware allein (ohne Werkzeugversionen): Voraussetzung dafür, Ergebnisse wiederzuverwenden */
		static final int HARDWARE_FIELDS = 4;

		final Map<String, String> info = new LinkedHashMap<>();
		final List<Result> results = new ArrayList<>();
		final Map<String, Result> byKey = new HashMap<>();
		final List<String> files = new ArrayList<>();
		String label;

		String get( String key) {
			String v = info.get( key);
			return v != null ? v : "?";
		}
		String groupKey() {
			return Arrays.stream( IDENTITY).map( this::get).collect( Collectors.joining( "|"));
		}
		String hardwareKey() {
			return Arrays.stream( IDENTITY).limit( HARDWARE_FIELDS).map( this::get).collect( Collectors.joining( "|"));
		}
		String corpus() {
			return get( "corpus");
		}
		/** ab diesem Speicherbedarf eines Laufs (MB) bleiben Einzeldateien und tar (je inputBytes) evtl. nicht im Speicher */
		long evictingMB( long inputBytes) {
			try {
				return Long.parseLong( get( "ramMB")) * 8 / 10 - 2 * ( inputBytes >> 20);
			} catch ( NumberFormatException e) {
				return Long.MAX_VALUE;
			}
		}
		int threads() {
			try {
				return Integer.parseInt( get( "threads"));
			} catch ( NumberFormatException e) {
				return Integer.MAX_VALUE;
			}
		}
		/**
		 * Ein späteres Ergebnis derselben Konfiguration (Nachmessung) ersetzt das frühere, außer es ist fehlgeschlagen oder
		 * schlechter. Störungen machen einen Lauf nur langsamer: von zwei gestörten zählt der schnellere, und ist der ungestörte
		 * deutlich langsamer als der gestörte, wurde er unbemerkt gebremst (z.B. Eingabe nicht mehr im Speicher).
		 * Ein Ergebnis, das die Platte mitgemessen haben kann (cold), ersetzt kein sicheres.
		 */
		void add( Result r) {
			Result old = byKey.get( r.config.key);
			if ( old != null && old.ok()) {
				if ( !r.ok()) {
					return;
				}
				boolean faster = r.comp.wallMS < old.comp.wallMS;
				if ( r.disturbed()) {
					if ( !faster || !old.disturbed() && !old.cold) {
						return;
					}
				} else if ( old.slowdown() > DISTURBED_PCT) {
					if ( old.comp.wallMS < 0.9 * r.comp.wallMS) {
						if ( !r.cold) {
							old.confirmed = true;
							old.cold = false;
						}
						return;
					}
				} else if ( r.cold && ( !faster || !old.cold)) {
					return;
			}   }
			byKey.put( r.config.key, r);
			if ( old != null) {
				results.set( results.indexOf( old), r);
			} else {
				results.add( r);
			}
		}
	}

	private static RunData detectMachine( Inputs in) {
		RunData m = new RunData();
		m.info.put( "date", df.format( new Date()));
		m.info.put( "host", hostName());
		m.info.put( "cpu", cpuName());
		m.info.put( "cores", physicalCores());
		m.info.put( "threads", String.valueOf( maxThreads));
		long ram = totalRam();
		m.info.put( "ramMB", String.valueOf( ram >> 20));
		m.info.put( "ramGB", String.valueOf( Math.round( ram / (double) ( 1L << 30))));
		m.info.put( "ramAvailMB", String.valueOf( availableRam() >> 20));
		m.info.put( "load", String.format( Locale.US, "%.2f", ManagementFactory.getOperatingSystemMXBean().getSystemLoadAverage()));
		m.info.put( "os", System.getProperty( "os.name") + " " + System.getProperty( "os.version") + " " + System.getProperty( "os.arch"));
		m.info.put( "java", System.getProperty( "java.version"));
		m.info.put( "7zz", toolVersion( Family.LZMA2.command()));
		m.info.put( "xz", toolVersion( Family.XZ.command(), "--version"));
		m.info.put( "zstd", toolVersion( Family.ZSTD.command(), "--version"));
		m.info.put( "corpus", corpusSignature( in.files));
		m.info.put( WARM_INPUT, "before each run");
		m.info.put( "args", String.join( " ", mainArgs));
		return m;
	}

	/** Dateisystemtyp des Verzeichnisses aus /proc/mounts (längster passender Mountpoint), null wenn unbekannt */
	private static String fsType( File dir) {
		try {
			String path = dir.getCanonicalPath();
			String best = null, type = null;
			for ( String line : Files.readAllLines( Paths.get( "/proc/mounts"))) {
				String[] p = line.split( " ");
				if ( p.length < 3) {
					continue;
				}
				String mp = p[ 1];
				boolean match = path.equals( mp) || path.startsWith( mp.endsWith( "/") ? mp : mp + "/");
				if ( match && ( best == null || mp.length() > best.length())) {
					best = mp;
					type = p[ 2];
			}   }
			return type;
		} catch ( IOException e) {
			return null;
		}
	}

	private static String hostName() {
		for ( String env : new String[] { "HOSTNAME", "COMPUTERNAME"}) {
			String h = System.getenv( env);
			if ( h != null && !h.isEmpty()) {
				return h;
		}   }
		try {
			List<String> lines = Files.readAllLines( Paths.get( "/etc/hostname"));
			if ( !lines.isEmpty() && !lines.get( 0).trim().isEmpty()) {
				return lines.get( 0).trim();
			}
		} catch ( IOException e) {
			// weiter
		}
		try {
			return java.net.InetAddress.getLocalHost().getHostName();
		} catch ( IOException e) {
			return "unknown";
		}
	}

	private static List<String> cpuInfo() {
		try {
			return Files.readAllLines( Paths.get( "/proc/cpuinfo"));
		} catch ( IOException e) {
			return Collections.emptyList();
		}
	}

	private static String cpuInfoValue( String line) {
		return line.substring( line.indexOf( ':') + 1).trim();
	}

	private static String cpuName() {
		for ( String line : cpuInfo()) {
			if ( line.startsWith( "model name")) {
				return cpuInfoValue( line);
		}   }
		String id = System.getenv( "PROCESSOR_IDENTIFIER");	// Windows, z.B. "AMD64 Family 25 Model 97 ..."
		if ( id != null) {
			String name = outputMatch( "ProcessorNameString\\s+REG_SZ\\s+(.*\\S)", "reg", "query",
					"HKLM\\HARDWARE\\DESCRIPTION\\System\\CentralProcessor\\0", "/v", "ProcessorNameString");
			return name != null ? name : id;
		}
		String mac = outputMatch( "(.+)", "sysctl", "-n", "machdep.cpu.brand_string");
		return mac != null ? mac : System.getProperty( "os.arch");
	}

	private static String physicalCores() {
		Set<String> cores = new HashSet<>();
		String physId = "";
		for ( String line : cpuInfo()) {
			if ( line.startsWith( "physical id")) {
				physId = cpuInfoValue( line);
			} else if ( line.startsWith( "core id")) {
				cores.add( physId + "/" + cpuInfoValue( line));
		}   }
		if ( !cores.isEmpty()) {
			return String.valueOf( cores.size());
		}
		String cores2 = isWindows()
				? outputMatch( "^(\\d+)$", "powershell", "-NoProfile", "-Command",
						"(Get-CimInstance Win32_Processor | Measure-Object -Property NumberOfCores -Sum).Sum")
				: outputMatch( "^(\\d+)$", "sysctl", "-n", "hw.physicalcpu");
		return cores2 != null ? cores2 : "?";
	}

	private static long totalRam() {
		java.lang.management.OperatingSystemMXBean os = ManagementFactory.getOperatingSystemMXBean();
		if ( os instanceof com.sun.management.OperatingSystemMXBean) {
			return ( (com.sun.management.OperatingSystemMXBean) os).getTotalPhysicalMemorySize();
		}
		return -1;
	}

	/** Linux: MemAvailable (inkl. freigebbarem Cache), sonst freier Speicher */
	private static long availableRam() {
		try {
			for ( String line : Files.readAllLines( Paths.get( "/proc/meminfo"))) {
				if ( line.startsWith( "MemAvailable:")) {
					return Long.parseLong( line.replaceAll( "\\D", "")) << 10;
			}   }
		} catch ( IOException | NumberFormatException e) {
			// weiter
		}
		java.lang.management.OperatingSystemMXBean os = ManagementFactory.getOperatingSystemMXBean();
		if ( os instanceof com.sun.management.OperatingSystemMXBean) {
			return ( (com.sun.management.OperatingSystemMXBean) os).getFreePhysicalMemorySize();
		}
		return -1;
	}

	/** erste Ausgabezeile mit Versionsnummer, z.B. "7-Zip (z) 25.01 (x64)" */
	private static String toolVersion( String... cmd) {
		try {
			Process p = new ProcessBuilder( cmd).redirectErrorStream( true).start();
			p.getOutputStream().close();
			String version = "-";
			try ( BufferedReader reader = new BufferedReader( new InputStreamReader( p.getInputStream()))) {
				String line;
				while ( ( line = reader.readLine()) != null) {
					if ( version.equals( "-") && line.matches( ".*\\d+\\.\\d+.*")) {
						version = line.replace( "*", "").split( " : |, by ")[ 0].trim();
			}   }   }
			p.waitFor();
			return version;
		} catch ( Exception e) {
			return "-";
		}
	}

	/** erste Gruppe von regex aus der ersten passenden Ausgabezeile, null wenn keine passt oder das Kommando fehlt */
	private static String outputMatch( String regex, String... cmd) {
		try {
			Process p = new ProcessBuilder( cmd).redirectErrorStream( true).start();
			p.getOutputStream().close();
			String found = null;
			try ( BufferedReader reader = new BufferedReader( new InputStreamReader( p.getInputStream()))) {
				String line;
				while ( ( line = reader.readLine()) != null) {
					Matcher m = Pattern.compile( regex).matcher( line.trim());
					if ( found == null && m.find()) {
						found = m.group( 1);
			}   }   }
			return p.waitFor() == 0 ? found : null;
		} catch ( Exception e) {
			return null;
		}
	}

	private static boolean isWindows() {
		return System.getProperty( "os.name").contains( "Win");
	}

	/** Dateianzahl, Größe und CRC über Namen und Größen: Vergleich nur bei gleichem Korpus sinnvoll */
	private static String corpusSignature( List<File> files) {
		CRC32 crc = new CRC32();
		long total = 0;
		List<File> sorted = new ArrayList<>( files);
		sorted.sort( Comparator.comparing( File::getName));
		for ( File f : sorted) {
			crc.update( ( f.getName() + ":" + f.length() + "\n").getBytes( StandardCharsets.UTF_8));
			total += f.length();
		}
		return files.size() + " files, " + total + " bytes, crc " + Long.toHexString( crc.getValue());
	}

	/**
	 * alle CSVs dieses Programms im aktuellen Verzeichnis, einzeln oder in Bibliotheken (LIBRARY*.zip): Name → Zeilen, nach
	 * Namen sortiert, also je Maschine nach Datum. Jeder Lauf hat seine eigene Datei, deshalb ist Zusammenführen einfach
	 * Nebeneinanderlegen. Mehrfach vorhandene Dateien zählen einmal: die einzelne CSV vor der in einer Bibliothek, unter
	 * Bibliotheken die längste (eine kann während des Laufs exportiert worden sein).
	 */
	private static SortedMap<String, List<String>> loadCsvs() {
		SortedMap<String, List<String>> csvs = new TreeMap<>();
		File[] files = new File( System.getProperty( "user.dir")).listFiles( f -> f.isFile() && f.getName().startsWith( COMPRESS_BENCH));
		if ( files == null) {
			return csvs;
		}
		for ( File f : files) {
			if ( f.getName().startsWith( LIBRARY) && f.getName().endsWith( ".zip")) {
				try ( ZipFile zip = new ZipFile( f)) {
					for ( ZipEntry e : Collections.list( zip.entries())) {
						if ( e.getName().startsWith( COMPRESS_BENCH) && e.getName().endsWith( CSV)) {
							csvs.merge( e.getName(), readLines( zip.getInputStream( e)), ( a, b) -> a.size() >= b.size() ? a : b);
					}   }
				} catch ( IOException e) {
					System.out.println( "skipping " + f.getName() + ": " + e);
		}   }   }
		for ( File f : files) {
			if ( f.getName().endsWith( CSV)) {
				try {
					csvs.put( f.getName(), readLines( new FileInputStream( f)));
				} catch ( IOException e) {
					System.out.println( "skipping " + f.getName() + ": " + e);
		}   }   }
		return csvs;
	}

	private static List<String> readLines( InputStream in) throws IOException {
		try ( BufferedReader reader = new BufferedReader( new InputStreamReader( in, StandardCharsets.UTF_8))) {
			return reader.lines().collect( Collectors.toList());
		} catch ( UncheckedIOException e) {
			throw e.getCause();
		}
	}

	/**
	 * schreibt alle bekannten Ergebnisse in eine Datei zum Mitnehmen auf die nächste Maschine. Kommandozeilen, Aufruf und
	 * temporäres Verzeichnis bleiben weg: sie enthalten Pfade und Benutzernamen und machen fast die ganze Größe aus.
	 */
	private static void exportLibrary() throws IOException {
		SortedMap<String, List<String>> csvs = loadCsvs();
		String name = LIBRARY + hostName().replaceAll( "[^A-Za-z0-9._-]", "_") + "-" + outFormat.format( new Date()) + ".zip";
		int files = 0;
		long rows = 0;
		try ( ZipOutputStream zip = new ZipOutputStream( new FileOutputStream( name))) {
			PrintWriter out = new PrintWriter( new OutputStreamWriter( zip, StandardCharsets.UTF_8));
			for ( Map.Entry<String, List<String>> e : csvs.entrySet()) {
				if ( e.getValue().isEmpty() || !e.getValue().get( 0).startsWith( RunData.MAGIC)) {
					continue;
				}
				zip.putNextEntry( new ZipEntry( e.getKey()));
				for ( String line : e.getValue()) {
					if ( line.startsWith( "#args" + CSV_SEP) || line.startsWith( "#tmp" + CSV_SEP)) {
						continue;
					}
					String[] a = line.split( CSV_SEP, -1);
					if ( !line.startsWith( "#") && a.length > CSV_COMMAND && !a[ CSV_COMMAND].equals( "Command")) {
						a[ CSV_COMMAND] = "";
						line = String.join( CSV_SEP, a);
						rows++;
					}
					out.print( line + "\n");
				}
				out.flush();
				zip.closeEntry();
				files++;
		}   }
		System.out.println( "library: " + name + " (" + files + " runs, " + rows + " results, " + new File( name).length() / 1024 + " KB)");
	}

	/**
	 * für den Vergleich: dieselbe Einstellung steht auf allen Maschinen in derselben Zeile, auch wenn die eine sie unter -mx8 und
	 * die andere unter -mx9 gemessen hat. Angezeigt wird die kürzeste Schreibweise. Reine Level behalten ihre eigene Zeile.
	 */
	private static List<RunData> mergeSettings( List<RunData> runs) {
		Map<String, Config> shortest = new HashMap<>();
		for ( RunData d : runs) {
			for ( Result r : d.results) {
				shortest.merge( r.config.setting(), r.config, ( a, b) -> Comparator.<Config>comparingInt( c -> c.params.size())
						.thenComparing( CONFIG_ORDER.reversed()).compare( a, b) <= 0 ? a : b);
		}   }
		List<RunData> merged = new ArrayList<>();
		for ( RunData d : runs) {
			RunData m = new RunData();
			m.label = d.label;
			m.info.putAll( d.info);
			m.files.addAll( d.files);
			for ( Result r : d.results) {
				m.add( r.config.params.isEmpty() ? r : r.as( shortest.get( r.config.setting())));
			}
			merged.add( m);
		}
		return merged;
	}

	/** liest alle CSVs dieses Programms im aktuellen Verzeichnis, zusammengeführt je Maschine und Korpus */
	private static List<RunData> loadRuns() {
		Map<String, RunData> groups = new LinkedHashMap<>();
		for ( Map.Entry<String, List<String>> csv : loadCsvs().entrySet()) {
			RunData file = readCsv( csv.getKey(), csv.getValue());
			if ( file == null) {
				System.out.println( "skipping " + csv.getKey() + ": no " + RunData.MAGIC + " header");
				continue;
			}
			String key = file.groupKey() + "|" + file.corpus();
			RunData group = groups.get( key);
			if ( group == null) {
				groups.put( key, file);
			} else {
				group.files.addAll( file.files);
				file.results.forEach( group::add);
				group.info.put( "lastDate", file.get( "date"));
			}
		}
		return new ArrayList<>( groups.values());
	}

	private static RunData readCsv( String name, List<String> lines) {
		if ( lines.isEmpty() || !lines.get( 0).startsWith( RunData.MAGIC)) {
			return null;
		}
		RunData data = new RunData();
		data.files.add( name);
		long[] biggest = new long[ 2];	// größter Speicherbedarf (MB), seit Einzeldateien [0] bzw. tar [1] zuletzt gelesen wurden
		for ( String line : lines.subList( 1, lines.size())) {
			if ( line.startsWith( "#")) {
				String[] kv = line.substring( 1).split( CSV_SEP, 2);
				if ( kv.length == 2) {
					data.info.put( kv[ 0], kv[ 1]);
				}
			} else if ( !line.startsWith( "Family" + CSV_SEP) && !line.trim().isEmpty()) {
				Result r = parseResult( line);
				if ( r != null) {
					int input = r.config.family == Family.XZ || r.config.family == Family.ZSTD ? 1 : 0;
					r.cold = r.ok() && !data.info.containsKey( WARM_INPUT) && biggest[ input] > data.evictingMB( r.inputBytes)
							&& r.comp.wallMS < 10 * r.inputBytes / DISK_RATE;
					long rssMB = r.comp.maxRssKB / 1024;
					biggest[ input] = rssMB;
					biggest[ 1 - input] = Math.max( biggest[ 1 - input], rssMB);
					data.add( r);
			}   }
		}
		return data;
	}

	private static Result parseResult( String line) {
		String[] a = line.split( CSV_SEP, -1);
		try {
			Family f = Family.valueOf( a[ 0]);
			Map<String, Integer> params = new TreeMap<>();
			if ( !a[ 3].equals( "-")) {
				for ( String kv : a[ 3].split( " ")) {
					String[] p = kv.split( "=", 2);
					params.put( p[ 0], f.dim( p[ 0]).parse( p[ 1]));
				}
			}
			Config c = new Config( f, Integer.parseInt( a[ 1]), Integer.parseInt( a[ 2]), params).normalized();
			Result r = new Result( c, a[ 4], Long.parseLong( a[ 5]));
			r.size = Long.parseLong( a[ 6]);
			r.comp = new Measure();
			r.comp.wallMS = Long.parseLong( a[ 8]);
			r.comp.userMS = Long.parseLong( a[ 9]);
			r.comp.sysMS = Long.parseLong( a[ 10]);
			r.comp.maxRssKB = Long.parseLong( a[ 11]) * 1024;
			if ( Long.parseLong( a[ 12]) >= 0) {
				r.test = new Measure();
				r.test.wallMS = Long.parseLong( a[ 12]);
				r.test.maxRssKB = Long.parseLong( a[ 13]) * 1024;
			}
			r.status = a[ 14];
			r.command = a.length > 15 ? a[ 15] : "";
			if ( a.length > 20) {
				r.comp.majFaults = Long.parseLong( a[ 16]);
				r.comp.invCtxSw = Long.parseLong( a[ 17]);
				r.comp.otherCpuMS = Long.parseLong( a[ 18]);
				r.comp.otherPct = Double.parseDouble( a[ 19]);
				r.comp.swapInMB = Long.parseLong( a[ 20]);
			}
			if ( a.length > 21 && !a[ 21].isEmpty()) {
				r.step = a[ 21];
			}
			return r;
		} catch ( Exception e) {
			System.out.println( "not a result: " + line + " (" + e + ")");
			return null;
		}
	}

	/**
	 * Ergebnisse derselben Maschine und desselben Korpus übernehmen: werden nicht wiederholt und fließen in die Suche ein.
	 * Die Werkzeugversion zählt je Familie: ein neues zstd macht nur die zstd-Ergebnisse unbrauchbar, nicht die von 7zz und xz.
	 * Läufe mit verschiedenen Versionen sind getrennte RunData; welches Ergebnis einer Konfiguration zählt, wird über alle
	 * hinweg entschieden, sonst zählte ohne --rerun eine gestörte Messung mit altem zstd weiter, obwohl sie nachgemessen ist,
	 * und mit --rerun=disturbed würde sie noch als Wiederholung angekündigt.
	 */
	private static void resume( List<RunData> runs) {
		List<RunData> sameMachine = new ArrayList<>();
		RunData best = new RunData();
		runs = new ArrayList<>( runs);
		runs.sort( Comparator.comparing( d -> d.groupKey().equals( machine.groupKey())));	// die jetzigen Versionen zuletzt, sie gehen vor
		for ( RunData d : runs) {
			if ( !d.hardwareKey().equals( machine.hardwareKey()) || !d.corpus().equals( machine.corpus())) {
				continue;
			}
			Set<Family> usable = EnumSet.noneOf( Family.class);
			for ( Family f : families) {
				boolean same = d.get( f.tool).equals( machine.get( f.tool));
				long n = d.results.stream().filter( r -> r.config.family == f).count();
				String what = n + " " + f + " results from " + d.files + ": " + f.tool + " was '" + d.get( f.tool)
						+ "', is '" + machine.get( f.tool) + "'";
				if ( same || ignoreVersion.contains( f.tool)) {
					usable.add( f);
					if ( !same && n > 0) {
						System.out.println( "reusing despite --ignore-version " + what);
						runNotes.add( "reused " + what + " (--ignore-version)");
					}
				} else if ( n > 0) {
					System.out.println( "not reusing " + what + " (--ignore-version=" + f.tool + " to reuse)");
				}
			}
			sameMachine.add( d);
			d.results.stream().filter( r -> usable.contains( r.config.family)).forEach( best::add);
		}
		Set<String> front = new HashSet<>();
		if ( rerun.contains( "front")) {
			for ( Family f : families) {
				best.results.stream().filter( r -> r.config.family == f).collect( Collectors.collectingAndThen(
						Collectors.toList(), CompressBench2::paretoFront)).forEach( r -> front.add( r.config.key));
		}   }
		// dieselbe wirksame Einstellung unter einem anderen -mx ungestört gemessen oder schon vorgemerkt: nicht nochmal messen
		Predicate<Result> unsure = r -> rerun.contains( "disturbed") && r.disturbed() || rerun.contains( "cold") && r.cold;
		Set<String> covered = new HashSet<>();
		best.results.stream().filter( r -> r.ok() && !r.disturbed() && !unsure.test( r)).forEach( r -> covered.add( r.config.setting()));
		if ( !rerun.contains( "cold")) {
			Set<String> warm = best.results.stream().filter( r -> r.ok() && !r.cold).map( r -> r.config.setting()).collect( Collectors.toSet());
			long cold = best.results.stream().filter( r -> r.cold).map( r -> r.config.setting()).filter( k -> !warm.contains( k)).distinct().count();
			if ( cold > 0) {
				System.out.println( cold + " short earlier results may include reading the input from disk, repeat them with --rerun=cold");
		}   }
		for ( RunData d : sameMachine) {
			int count = 0;
			for ( Result r : d.results) {
				if ( best.byKey.get( r.config.key) != r) {
					continue;
				}
				boolean again = rerun.contains( r.config.family.name())
						|| r.ok() && ( unsure.test( r) && covered.add( r.config.setting()) || front.contains( r.config.key));
				if ( again) {
					rerunConfigs.add( r.config);
					if ( r.step != null) {
						pendingSteps.put( r.config.key, r.step);	// die Nachmessung zählt als derselbe Suchschritt
					}
				} else {
					results.add( r);
					remember( r.config, r);
					count++;
			}   }
			if ( count > 0) {
				System.out.println( "reusing " + count + " results from " + d.files);
			}
		}
	}

	private static String buildOutName() {
		Date d = new Date();
		String	dateS = outFormat.format( d);
		return COMPRESS_BENCH + machine.get( "host").replaceAll( "[^A-Za-z0-9._-]", "_") + "-" + dateS + CSV;
	}

	/**
	 * Vergleich aller Maschinen je Korpus: Konsole (Maschinen, relative Zeiten, Pareto-Konfigurationen),
	 * compressBench2-compare-...txt (zusätzlich alle Konfigurationen) und .tsv (alle Werte je Maschine).
	 * @param refKey groupKey der Referenzmaschine (aktueller Lauf) oder null: erste gefundene
	 */
	private static void compare( String refKey) {
		Map<String, List<RunData>> byCorpus = loadRuns().stream()
				.collect( Collectors.groupingBy( RunData::corpus, LinkedHashMap::new, Collectors.toList()));
		String dateS = outFormat.format( new Date());
		int n = 0;
		for ( Map.Entry<String, List<RunData>> e : byCorpus.entrySet()) {
			List<RunData> runs = mergeSettings( e.getValue());
			if ( runs.size() < 2) {
				System.out.println( "corpus " + e.getKey() + ": only " + runs.get( 0).get( "host") + ", nothing to compare");
				continue;
			}
			runs.sort( Comparator.comparing( ( RunData d) -> !d.groupKey().equals( refKey)));	// Referenz zuerst
			Map<String, Integer> hostCount = new HashMap<>();
			for ( RunData d : runs) {
				int c = hostCount.merge( d.get( "host"), 1, Integer::sum);
				d.label = d.get( "host") + ( c > 1 ? "#" + c : "");
			}
			StringWriter summary = new StringWriter();
			StringWriter full = new StringWriter();
			writeComparison( e.getKey(), runs, new PrintWriter( summary), new PrintWriter( full));
			String base = COMPRESS_BENCH + "compare-" + dateS + ( n++ > 0 ? "-" + n : "");
			System.out.println();
			System.out.print( summary);
			writeTo( base + ".txt", w -> w.print( full));
			writeTo( base + ".tsv", w -> writeComparisonTsv( runs, w));
			System.out.println( "comparison: " + base + ".txt, " + base + ".tsv");
		}
	}

	private static void writeMachine( RunData d, PrintWriter out) {
		out.println( d.label);
		out.println( "    CPU     " + d.get( "cpu") + ", " + d.get( "cores") + " cores / " + d.get( "threads") + " threads, "
				+ d.get( "ramGB") + " GB RAM (" + d.get( "ramAvailMB") + " MB available, load " + d.get( "load") + " at start)");
		out.println( "    System  " + d.get( "os") + ", Java " + d.get( "java"));
		out.println( "    Tools   " + d.get( "7zz") + " | " + d.get( "xz") + " | " + d.get( "zstd"));
		if ( !d.files.isEmpty()) {
			long failed = d.results.stream().filter( r -> !r.ok()).count();
			out.println( "    Runs    " + d.get( "date") + ( d.info.containsKey( "lastDate") ? " .. " + d.get( "lastDate") : "")
					+ ", " + d.results.size() + " results (" + failed + " failed) in " + d.files);
		}
	}

	private static final Comparator<Config> CONFIG_ORDER = Comparator.<Config>comparingInt( c -> c.family.ordinal())
			.thenComparingInt( c -> c.level).thenComparingInt( c -> c.threads).thenComparing( Config::paramString);

	private static List<Config> allConfigs( List<RunData> runs) {
		Map<String, Config> configs = new HashMap<>();
		for ( RunData d : runs) {
			for ( Result r : d.results) {
				configs.putIfAbsent( r.config.key, r.config);
		}   }
		List<Config> list = new ArrayList<>( configs.values());
		list.sort( CONFIG_ORDER);
		return list;
	}

	/** geometrisches Mittel von other/ref über gemeinsame, erfolgreiche Konfigurationen mit Referenzzeit >= 0.2 s */
	private static String relativeTime( RunData ref, RunData other, Predicate<Config> filter, ToLongFunction<Result> metric) {
		double logSum = 0;
		int count = 0;
		for ( Result r : ref.results) {
			Result o = other.byKey.get( r.config.key);
			if ( o != null && r.ok() && o.ok() && filter.test( r.config)
					&& metric.applyAsLong( r) >= 200 && metric.applyAsLong( o) > 0) {
				logSum += Math.log( (double) metric.applyAsLong( o) / metric.applyAsLong( r));
				count++;
		}   }
		return count == 0 ? "-" : String.format( Locale.US, "x%.2f (n=%d)", Math.exp( logSum / count), count);
	}

	private static void writeComparison( String corpus, List<RunData> runs, PrintWriter summary, PrintWriter full) {
		StringWriter sw = new StringWriter();
		PrintWriter out = new PrintWriter( sw);
		RunData ref = runs.get( 0);
		out.println( "=== Machines, corpus " + corpus + ", reference " + ref.label);
		for ( RunData d : runs) {
			writeMachine( d, out);
		}
		out.println();
		out.println( "=== Time relative to " + ref.label + " (geometric mean over common configs, >1 = slower)");
		out.println( String.format( "%-20s %-18s %-18s %-18s %-18s", "", "wall all", "wall 1 thread", "wall max threads", "cpu all"));
		for ( RunData d : runs.subList( 1, runs.size())) {
			int maxT = Math.min( ref.threads(), d.threads());
			out.println( String.format( "%-20s %-18s %-18s %-18s %-18s", d.label,
					relativeTime( ref, d, c -> true, r -> r.comp.wallMS),
					relativeTime( ref, d, c -> c.threads == 1, r -> r.comp.wallMS),
					relativeTime( ref, d, c -> c.threads == maxT, r -> r.comp.wallMS),
					relativeTime( ref, d, c -> true, Result::cpuMS)));
		}
		out.println();

		Set<String> onAnyFront = new HashSet<>();
		List<Set<String>> fronts = new ArrayList<>();
		for ( RunData d : runs) {
			Set<String> front = paretoFront( d.results).stream().map( r -> r.config.key).collect( Collectors.toSet());
			fronts.add( front);
			onAnyFront.addAll( front);
		}
		List<Config> all = allConfigs( runs);
		out.println( "=== Configs on the Pareto front of any machine (* = on this machine's front, ! = disturbed run,"
				+ " n/a = needs more threads)");
		writeComparisonTable( all.stream().filter( c -> onAnyFront.contains( c.key)).collect( Collectors.toList()), runs, fronts, out);
		out.flush();
		summary.print( sw);
		summary.flush();

		full.print( sw);
		full.println();
		full.println( "=== All configs");
		writeComparisonTable( all, runs, fronts, full);
		full.flush();
	}

	private static final String CELL_HEADER = String.format( "%8s %6s %8s %4s %6s   ", "Wall s", "rel", "CPU s", "Eff%", "RSS MB");
	private static final int CELL_WIDTH = CELL_HEADER.length();

	private static void writeComparisonTable( List<Config> configs, List<RunData> runs, List<Set<String>> fronts, PrintWriter out) {
		String rowFormat = "%-6s %4s %3s  %-45s %9s  ";
		StringBuilder h1 = new StringBuilder( String.format( rowFormat, "", "", "", "", ""));
		StringBuilder h2 = new StringBuilder( String.format( rowFormat, "Family", "Lvl", "Thr", "Params", "Ratio"));
		for ( RunData d : runs) {
			String l = "| " + d.label + " (" + d.threads() + " thr, " + d.get( "ramGB") + " GB)";
			h1.append( String.format( "%-" + CELL_WIDTH + "s", l.length() > CELL_WIDTH ? l.substring( 0, CELL_WIDTH) : l));
			h2.append( "|").append( CELL_HEADER.substring( 1));
		}
		out.println( h1);
		out.println( h2);
		RunData ref = runs.get( 0);
		for ( Config c : configs) {
			// Rate der ersten Maschine mit Ergebnis; ≠ wenn sie auf einer anderen abweicht (Version, gedrosselte Threads)
			double ratio = 0;
			boolean differs = false;
			for ( RunData d : runs) {
				Result r = d.byKey.get( c.key);
				if ( r != null && r.ok()) {
					if ( ratio == 0) {
						ratio = r.ratio();
					} else if ( Math.abs( r.ratio() / ratio - 1) > 0.0005) {
						differs = true;
			}   }   }
			StringBuilder row = new StringBuilder( String.format( Locale.US, rowFormat,
					c.family, c.level, c.threads, c.paramString(),
					ratio == 0 ? "-" : String.format( Locale.US, "%.3f%s", ratio, differs ? "≠" : " ")));
			Result refResult = ref.byKey.get( c.key);
			for ( int i = 0;  i < runs.size();  i++) {
				RunData d = runs.get( i);
				Result r = d.byKey.get( c.key);
				String cell;
				if ( r != null && r.ok()) {
					String rel = i > 0 && refResult != null && refResult.ok() && refResult.comp.wallMS > 0
							? String.format( Locale.US, "x%.2f", (double) r.comp.wallMS / refResult.comp.wallMS) : "";
					cell = String.format( Locale.US, "%8.2f %6s %8s %4s %6s%s%s ",
							r.comp.wallMS / 1e3, rel, r.cpuMS() < 0 ? "?" : String.format( Locale.US, "%.2f", r.cpuMS() / 1e3),
							pct( r.efficiency()), r.comp.maxRssKB < 0 ? "?" : String.valueOf( r.comp.maxRssKB / 1024),
							fronts.get( i).contains( c.key) ? "*" : " ", r.disturbed() ? "!" : " ");
				} else if ( r != null) {
					cell = "  " + r.status;
				} else if ( c.threads > d.threads()) {
					cell = "  n/a";
				} else {
					cell = "  -";
				}
				row.append( "|").append( String.format( "%-" + ( CELL_WIDTH - 1) + "s", cell));
			}
			out.println( row.toString().replaceAll( "\\s+$", ""));
		}
	}

	private static void writeComparisonTsv( List<RunData> runs, PrintWriter out) {
		List<String> header = new ArrayList<>( Arrays.asList( "Family", "Level", "Threads", "Params"));
		for ( RunData d : runs) {
			for ( String col : new String[] { "Ratio", "WallMs", "CpuMs", "EffPct", "MaxRssMB", "TestWallMs", "OtherPct",
					"SwapInMB", "Status", "Front", "Disturbed"}) {
				header.add( d.label + " " + col);
		}   }
		out.println( String.join( CSV_SEP, header));
		List<Set<String>> fronts = runs.stream()
				.map( d -> paretoFront( d.results).stream().map( r -> r.config.key).collect( Collectors.toSet()))
				.collect( Collectors.toList());
		for ( Config c : allConfigs( runs)) {
			List<String> row = new ArrayList<>( Arrays.asList(
					c.family.toString(), String.valueOf( c.level), String.valueOf( c.threads), c.paramString()));
			for ( int i = 0;  i < runs.size();  i++) {
				RunData d = runs.get( i);
				Result r = d.byKey.get( c.key);
				if ( r == null) {
					row.addAll( Arrays.asList( "", "", "", "", "", "", "", "", c.threads > d.threads() ? "n/a" : "", "", ""));
				} else {
					row.addAll( Arrays.asList(
							r.ok() ? String.format( Locale.US, "%.4f", r.ratio()) : "",
							String.valueOf( r.comp.wallMS), String.valueOf( r.cpuMS()), pct( r.efficiency()),
							String.valueOf( r.comp.maxRssKB < 0 ? -1 : r.comp.maxRssKB / 1024),
							String.valueOf( r.test != null ? r.test.wallMS : -1),
							pct( r.comp.otherPct), String.valueOf( r.comp.swapInMB),
							r.status, fronts.get( i).contains( c.key) ? "*" : "", r.disturbed() ? "!" : ""));
				}
			}
			out.println( String.join( CSV_SEP, row));
		}
	}

	private static void writeResult( Result r, PrintWriter out) {
		Config c = r.config;
		out.println( String.join( CSV_SEP,
				c.family.toString(), String.valueOf( c.level), String.valueOf( c.threads), c.paramString(), r.phase,
				String.valueOf( r.inputBytes), String.valueOf( r.size), String.format( Locale.US, "%.4f", r.ratio()),
				String.valueOf( r.comp.wallMS), String.valueOf( r.comp.userMS), String.valueOf( r.comp.sysMS),
				String.valueOf( r.comp.maxRssKB < 0 ? -1 : r.comp.maxRssKB / 1024),
				String.valueOf( r.test != null ? r.test.wallMS : -1),
				String.valueOf( r.test != null && r.test.maxRssKB >= 0 ? r.test.maxRssKB / 1024 : -1),
				r.status, r.command,
				String.valueOf( r.comp.majFaults), String.valueOf( r.comp.invCtxSw), String.valueOf( r.comp.otherCpuMS),
				String.format( Locale.US, "%.1f", r.comp.otherPct), String.valueOf( r.comp.swapInMB),
				r.step != null ? r.step : ""));
	}

	/** Pareto-Fronten gesamt und je Familie, auf Konsole und in compressBench2-...-pareto.txt */
	private static void writeReport( Inputs in) {
		StringWriter sw = new StringWriter();
		PrintWriter out = new PrintWriter( sw);
		out.println( "Compress Bench " + df.format( new Date()) + ": " + in.files.size() + " files, "
				+ in.totalSize + " bytes, " + results.size() + " results, objective " + ( cpuObjective ? "cpu" : "wall")
				+ String.format( Locale.US, ", front tolerance %.1f%% time / %.2f%% size", frontTimeTol * 100, frontSizeTol * 100));
		out.println();
		out.println( "=== Pareto front, all families");
		writeFront( paretoFront( results), out);
		for ( Family f : families) {
			out.println();
			out.println( "=== Pareto front " + f);
			writeFront( paretoFront( resultsOf( f)), out);
			Set<String> flat = flatDims( f);
			if ( !flat.isEmpty()) {
				out.println( "no effect around " + f.anchor().key + ": " + flat);
			}
		}
		out.println();
		writeFastest( out);
		if ( !runNotes.isEmpty()) {
			out.println();
			out.println( "=== notes");
			runNotes.forEach( out::println);
		}
		if ( !searchNotes.isEmpty()) {
			out.println();
			out.println( "=== search");
			searchNotes.forEach( out::println);
		}
		long disturbed = results.stream().filter( Result::disturbed).count();
		out.println();
		out.println( "! = disturbed (other processes and swapping made the run an estimated > " + (int) DISTURBED_PCT
				+ "% slower): " + disturbed + " of " + results.size() + " runs"
				+ ( disturbed > 0 ? ", re-measure with --rerun=disturbed" : ""));
		out.flush();
		System.out.println();
		System.out.println( sw);
		String reportName = outName.replace( CSV, "-pareto.txt");
		writeTo( reportName, w -> w.print( sw));
		System.out.println( "results: " + outName + ", report: " + reportName);
	}

	/** schnellstes Ergebnis, das höchstens um tolerance größer ist als das kleinste, null wenn rs keins enthält */
	private static Result fastestWithin( Collection<Result> rs, double tolerance) {
		return fastestBelow( rs, rs.stream().filter( Result::ok).mapToLong( r -> r.size).min().orElse( 0) * ( 1 + tolerance));
	}
	private static Result fastestBelow( Collection<Result> rs, double limit) {
		return rs.stream().filter( r -> r.ok() && r.size <= limit)
				.min( Comparator.comparingLong( Result::time).thenComparingLong( r -> r.size)).orElse( null);
	}

	private static void writeFastest( PrintWriter out) {
		out.println( "=== Fastest setting close to the smallest size");
		out.println( String.format( "%-7s %6s %9s %9s %9s  %s", "", "within", "Size MB", "Wall s", "RSS MB", "command"));
		for ( Family f : Family.values()) {
			writeFastest( f.toString(), resultsOf( f), out);
		}
		writeFastest( "all", results, out);
	}
	private static void writeFastest( String name, List<Result> rs, PrintWriter out) {
		for ( double w : FASTEST_WITHIN) {
			Result r = fastestWithin( rs, w);
			if ( r != null) {
				out.println( String.format( Locale.US, "%-7s %5s%% %9.2f %9.2f %9s  %s", name, pct( w * 100), r.size / 1e6, r.comp.wallMS / 1e3,
						r.comp.maxRssKB < 0 ? "?" : String.valueOf( r.comp.maxRssKB / 1024), shortCommand( r.config)));
		}   }
	}

	/** Kommando zum Abtippen, ohne Pfade. LZMA2 ist der Default von 7z, seine Parameter gehen dort auch ohne -m0= */
	private static String shortCommand( Config c) {
		if ( c.family == Family.LZMA2) {
			return "7zz a -mx" + c.level + " -mmt" + c.threads + ( c.level < 5 ? " -ms=1t" : "") + c.params.entrySet().stream()
					.map( e -> " -m" + e.getKey() + "=" + c.family.dim( e.getKey()).format( e.getValue())).collect( Collectors.joining());
		}
		Inputs in = new Inputs( Collections.singletonList( new File( "INPUT")));
		in.stream = new File( "INPUT.tar");
		List<String> args = new ArrayList<>( c.family.compressArgs( c, new File( "ARCHIVE" + c.family.suffix), in));
		args.set( 0, c.family.tool);
		args.removeAll( Arrays.asList( "-bso0", "-bsp0", "-t7z", "-ms=1t", "-q", "-f"));
		return String.join( " ", args);
	}

	private static void writeFront( List<Result> front, PrintWriter out) {
		out.println( String.format( "%-6s %4s %3s  %-45s %9s %9s %9s %8s %9s %5s %8s %8s %6s %7s",
				"Family", "Lvl", "Thr", "Params", "Ratio", "Size MB", "Wall s", "MB/s", "CPU s", "Eff%", "RSS MB",
				"Test s", "Oth%", "SwapMB"));
		for ( Result r : front) {
			out.println( String.format( Locale.US, "%-6s %4d %3d  %-45s %9.3f %9.2f %9.2f %8.1f %9.2f %5s %8s %8.2f %6s %7s%s",
					r.config.family, r.config.level, r.config.threads, r.config.paramString(), r.ratio(),
					r.size / 1e6, r.comp.wallMS / 1e3, r.inputBytes / 1e3 / Math.max( 1, r.comp.wallMS), r.cpuMS() / 1e3,
					pct( r.efficiency()), r.comp.maxRssKB < 0 ? "?" : String.valueOf( r.comp.maxRssKB / 1024),
					r.test != null ? r.test.wallMS / 1e3 : 0.0, pct( r.comp.otherPct),
					r.comp.swapInMB < 0 ? "?" : String.valueOf( r.comp.swapInMB), r.disturbed() ? " !" : ""));
		}
	}

	private static String pct( double v) {
		return v < 0 ? "?" : String.format( Locale.US, "%.0f", v);
	}

	private static void writeTo( String filename, Consumer<PrintWriter> writeJob) {
		try ( PrintWriter out =
				      new PrintWriter( new BufferedWriter( new FileWriter( filename, true)))) {
			writeJob.accept( out);
		} catch ( IOException e) {
			e.printStackTrace();
		}
	}

	/**
	 * @return kompletter Pfad zum Executable
	 * @throws IOException
	 * @param binName Name des Binary
	 * @param installFolder Namensteil des Installverzeichnisses
	 */
	private static String findCommand(String binName, String installFolder) throws IOException {
		if ( isWindows()) {
			binName += ".exe";
		}
		// typischer Install-Pfad
		final String instFolder = "C:\\Program Files\\" + installFolder;
		final File instFolderF = new File( instFolder);
		if ( instFolderF.exists()&& instFolderF.isDirectory()) {
			String	instPath = instFolder + File.separator +  binName;
			final File instFile = new File( instPath);
			if ( instFile.exists() && instFile.canExecute()) {
				return instPath;
			}
		}

		Map<String, String> env = System.getenv();
		String envpath = env.get( "PATH");
		if ( envpath == null) {
			envpath = env.get( "Path");
		}
		if ( envpath == null) {
			return binName;
		}
		String[] pathA = envpath.split( File.pathSeparator);
		for ( String path : pathA) {
			String fullPath = path + File.separator + binName;
			File file = new File( fullPath);
			if ( file.exists() && file.canExecute()) {
				return file.getCanonicalPath();
			}
		}
		if ( new File( binName).canExecute()) {
			return binName;
		}
		return null;
	}

	private static List<File> findFiles() {
		final Path path = new File( System.getProperty( "user.dir")).toPath();
		try ( Stream<Path> files = Files.list( path)) {
			return files
					.map( p -> p.toFile())
					.filter( f -> f.getName().endsWith( ".log"))
					// Path.compareTo ignoriert unter Windows Groß/Klein: andere Reihenfolge im tar, andere Größe
					.sorted( Comparator.comparing( File::getName))
					.collect( Collectors.toList());
		} catch ( IOException e) {
			e.printStackTrace();
		}
		return null;
	}
}
