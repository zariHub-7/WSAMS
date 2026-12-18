package os.sched.bench;

import java.io.IOException;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Reads CPU and memory figures from the OS. On Linux, machine-wide CPU comes from /proc/stat and
 * resident memory from /proc/self/statm; process CPU time comes from the JVM's
 * OperatingSystemMXBean. Everything degrades gracefully on other platforms.
 */
public final class SystemStats {
    private static final Path PROC_STAT = Path.of("/proc/stat");
    private static final Path STATM = Path.of("/proc/self/statm");
    private static final boolean LINUX = Files.isReadable(PROC_STAT);
    private static final com.sun.management.OperatingSystemMXBean OS = osBean();

    private long lastTotal = -1, lastIdle = -1, lastProcNs = -1, lastWallNs = -1;

    private static com.sun.management.OperatingSystemMXBean osBean() {
        try {
            return (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
        } catch (Throwable t) {
            return null;
        }
    }

    public static int cores() {
        return Runtime.getRuntime().availableProcessors();
    }

    public static boolean linux() {
        return LINUX;
    }

    /** Process CPU time (all threads, user+system) in ns, or -1. */
    public static long processCpuNs() {
        return OS == null ? -1 : OS.getProcessCpuTime();
    }

    /** Resident set size in MB (Linux), else JVM committed memory. */
    public static double rssMb() {
        if (LINUX) {
            try {
                String[] p = Files.readString(STATM).trim().split("\\s+");
                return Long.parseLong(p[1]) * 4096.0 / (1024 * 1024);
            } catch (IOException | RuntimeException ignored) { }
        }
        Runtime r = Runtime.getRuntime();
        return r.totalMemory() / (1024.0 * 1024);
    }

    public static double heapUsedMb() {
        Runtime r = Runtime.getRuntime();
        return (r.totalMemory() - r.freeMemory()) / (1024.0 * 1024);
    }

    public static long gcTimeMs() {
        long t = 0;
        for (GarbageCollectorMXBean b : ManagementFactory.getGarbageCollectorMXBeans()) t += Math.max(0, b.getCollectionTime());
        return t;
    }

    public static long gcCount() {
        long t = 0;
        for (GarbageCollectorMXBean b : ManagementFactory.getGarbageCollectorMXBeans()) t += Math.max(0, b.getCollectionCount());
        return t;
    }

    /**
     * Returns {machine CPU %, this-process CPU % (of all cores)} since the previous call.
     * First call primes the counters and returns zeros.
     */
    public double[] sampleCpu() {
        double sys = 0, proc = 0;
        long wall = System.nanoTime();
        long procNs = processCpuNs();
        if (LINUX) {
            try {
                String line = Files.readAllLines(PROC_STAT).get(0);
                String[] f = line.trim().split("\\s+");
                long total = 0;
                for (int i = 1; i < f.length; i++) total += Long.parseLong(f[i]);
                long idle = Long.parseLong(f[4]) + (f.length > 5 ? Long.parseLong(f[5]) : 0);
                if (lastTotal >= 0 && total > lastTotal) sys = 100.0 * (1.0 - (double) (idle - lastIdle) / (total - lastTotal));
                lastTotal = total;
                lastIdle = idle;
            } catch (IOException | RuntimeException ignored) { }
        } else if (OS != null) {
            sys = Math.max(0, OS.getCpuLoad() * 100);
        }
        if (lastProcNs >= 0 && procNs >= 0 && wall > lastWallNs)
            proc = 100.0 * (procNs - lastProcNs) / ((double) (wall - lastWallNs) * cores());
        lastProcNs = procNs;
        lastWallNs = wall;
        return new double[]{Math.max(0, Math.min(100, sys)), Math.max(0, Math.min(100, proc))};
    }
}
