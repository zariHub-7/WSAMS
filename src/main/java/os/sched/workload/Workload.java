package os.sched.workload;

import os.sched.core.Calibration;
import os.sched.core.TaskKind;
import os.sched.core.TaskSpec;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.SplittableRandom;

/**
 * A deterministic list of tasks (with arrival times) for one scenario. Built once and reused for
 * every mode, so all modes execute byte-for-byte identical work.
 */
public final class Workload {
    public final Scenario scenario;
    public final long seed;
    public final double scale;
    public final List<TaskSpec> tasks;
    public final double predictedTotalUs;

    private Workload(Scenario scenario, long seed, double scale, List<TaskSpec> tasks, Calibration cal) {
        this.scenario = scenario;
        this.seed = seed;
        this.scale = scale;
        this.tasks = Collections.unmodifiableList(tasks);
        double t = 0;
        for (TaskSpec s : tasks) t += cal.predictUs(s);
        this.predictedTotalUs = t;
    }

    /** Custom workload from an explicit task list (used by tests and experiments). */
    public static Workload of(Scenario label, List<TaskSpec> tasks, Calibration cal) {
        return new Workload(label, 0, 1.0, new ArrayList<>(tasks), cal);
    }

    public enum Size { SMALL, MEDIUM, LARGE, HUGE }

    /** A task of the given kind and size class (deterministic for a given seed). */
    public static TaskSpec task(int id, TaskKind k, Size sz, long seed, double arrivalMs) {
        SplittableRandom r = new SplittableRandom(seed);
        return new TaskSpec(id, k, sizeFor(k, sz, 1.0, r), seed, arrivalMs);
    }

    // base sizes per kind: {small, medium, large}; HUGE = large with 2.5× the work
    private static final int[][] BASE = {
            {40, 95, 180},      // MATRIX  n
            {60, 500, 3200},    // PRIMES  thousands
            {8, 60, 320},       // SORT    thousands
            {80, 230, 560},     // IMAGE   side length
    };

    static int sizeFor(TaskKind k, Size sz, double scale, SplittableRandom r) {
        int base = BASE[k.ordinal()][Math.min(sz.ordinal(), 2)];
        double work = scale * (sz == Size.HUGE ? 2.5 : 1.0) * (0.8 + 0.4 * r.nextDouble()); // ±20% jitter
        double f;
        switch (k) {
            case MATRIX: f = Math.cbrt(work); break;
            case IMAGE: f = Math.sqrt(work); break;
            default: f = work;
        }
        return Math.max(4, (int) Math.round(base * f));
    }

    /**
     * @param count       task count for batch scenarios (≤0 = default)
     * @param durationMs  duration for timed scenarios (≤0 = default)
     * @param scale       multiplies each task's amount of work
     * @param cal         machine calibration (converts load into arrival rates)
     * @param cores       capacity used for arrival rates (normally the logical core count)
     */
    public static Workload generate(Scenario sc, long seed, double scale, int count, double durationMs,
                                    Calibration cal, int cores) {
        SplittableRandom r = new SplittableRandom(seed * 0x9E3779B97F4A7C15L + sc.ordinal());
        List<TaskSpec> list = new ArrayList<>();
        TaskKind[] kinds = TaskKind.values();
        int n = count > 0 ? count : sc.defaultCount;
        double dur = durationMs > 0 ? durationMs : sc.defaultDurationMs;
        int[] id = {0};

        java.util.function.BiFunction<Size, Double, TaskSpec> make = (sz, at) -> {
            TaskKind k = kinds[r.nextInt(kinds.length)];
            return new TaskSpec(id[0]++, k, sizeFor(k, sz, scale, r), r.nextLong(), at);
        };

        switch (sc) {
            case LIGHT:
                for (int i = 0; i < n; i++) list.add(make.apply(Size.SMALL, 0.0));
                break;
            case HEAVY:
                for (int i = 0; i < n; i++) list.add(make.apply(Size.LARGE, 0.0));
                break;
            case BALANCED:
                for (int i = 0; i < n; i++) {
                    TaskKind k = kinds[i % kinds.length];
                    list.add(new TaskSpec(id[0]++, k, sizeFor(k, Size.MEDIUM, scale, r), r.nextLong(), 0.0));
                }
                break;
            case UNEVEN:
                for (int i = 0; i < n; i++) {
                    double u = r.nextDouble();
                    Size sz = u < 0.82 ? Size.SMALL : u < 0.94 ? Size.MEDIUM : Size.HUGE;
                    list.add(make.apply(sz, 0.0));
                }
                break;
            case SPIKE: {
                double t = 0;
                double[] spikes = {dur * 0.22, dur * 0.62};
                int si = 0;
                while (t < dur) {
                    if (si < spikes.length && t >= spikes[si]) {
                        int burst = Math.max(8, (int) (cores * 14));
                        for (int b = 0; b < burst; b++) list.add(make.apply(r.nextDouble() < 0.6 ? Size.MEDIUM : Size.LARGE, t + r.nextDouble() * 3));
                        si++;
                    }
                    TaskSpec s = make.apply(Size.SMALL, t);
                    list.add(s);
                    t += expo(r, cal.predictUs(s) / 1000.0 / (0.2 * cores));
                }
                break;
            }
            case DECREASING: {
                double t = 0, tau = dur / 3.0;
                while (t < dur) {
                    double load = 1.6 * Math.exp(-t / tau) + 0.05;
                    TaskSpec s = make.apply(r.nextDouble() < 0.5 ? Size.SMALL : Size.MEDIUM, t);
                    list.add(s);
                    t += expo(r, cal.predictUs(s) / 1000.0 / (load * cores));
                }
                break;
            }
            case DYNAMIC: {
                // Phase boundaries as fractions of the duration. Costs are targets in ms (× scale) that
                // are turned into input sizes with the machine calibration, so the phases mean the same
                // thing on every machine. Arrival loads are fractions of the logical core count.
                double p1 = dur * 0.2, p2 = dur * 0.4, p3 = dur * 0.6, p4 = dur * 0.8;
                double t = 0;
                int i = 0;
                while (t < dur) {
                    TaskKind k = kinds[i++ % kinds.length];
                    double costMs, load;
                    boolean regular;
                    if (t < p1) {                         // 1: stable, balanced (near-identical costs, regular arrivals)
                        costMs = 2.0 * (0.9 + 0.2 * r.nextDouble()); load = 0.45; regular = true;
                    } else if (t < p2) {                  // 2: sudden increase in incoming tasks
                        costMs = 1.0 * (0.8 + 0.4 * r.nextDouble()); load = 0.75; regular = false;
                    } else if (t < p3) {                  // 3: highly uneven (heavy-tailed) costs
                        costMs = r.nextDouble() < 0.88 ? 0.25 * (0.8 + 0.4 * r.nextDouble()) : 14.0 * (0.8 + 0.4 * r.nextDouble());
                        load = 0.55; regular = false;
                    } else if (t < p4) {                  // 4: gradually decreasing
                        costMs = 2.0 * (0.8 + 0.4 * r.nextDouble());
                        load = 0.55 - 0.45 * (t - p3) / (p4 - p3); regular = false;
                    } else {                              // 5: stable again
                        costMs = 2.0 * (0.9 + 0.2 * r.nextDouble()); load = 0.45; regular = true;
                    }
                    TaskSpec s = new TaskSpec(id[0]++, k, sizeForCost(k, costMs * 1000 * scale, cal), r.nextLong(), t);
                    list.add(s);
                    double mean = cal.predictUs(s) / 1000.0 / (load * cores);
                    t += regular ? mean * (0.9 + 0.2 * r.nextDouble()) : expo(r, mean);
                }
                break;
            }
            case CONTINUOUS: {
                double t = 0;
                while (t < dur) {
                    double u = r.nextDouble();
                    TaskSpec s = make.apply(u < 0.6 ? Size.SMALL : u < 0.95 ? Size.MEDIUM : Size.LARGE, t);
                    list.add(s);
                    t += expo(r, cal.predictUs(s) / 1000.0 / (0.7 * cores));
                }
                break;
            }
        }
        if (sc.timed) {
            list.sort(Comparator.comparingDouble(TaskSpec::arrivalMs));
            List<TaskSpec> renum = new ArrayList<>(list.size());
            for (int i = 0; i < list.size(); i++) {
                TaskSpec s = list.get(i);
                renum.add(new TaskSpec(i, s.kind(), s.size(), s.seed(), s.arrivalMs()));
            }
            list = renum;
        }
        return new Workload(sc, seed, scale, list, cal);
    }

    /** Input size whose calibrated predicted cost is ≈ targetUs (inverts {@link TaskSpec#workUnits()}). */
    public static int sizeForCost(TaskKind k, double targetUs, Calibration cal) {
        double units = Math.max(1, targetUs / cal.usPerUnit[k.ordinal()]);
        double s;
        switch (k) {
            case MATRIX: s = Math.cbrt(units); break;
            case PRIMES: s = units / 1000.0; break;
            case SORT: {                                           // n·log2(n) = units, n = s·1000
                double n = Math.max(2, units / 10);
                for (int i = 0; i < 30; i++) n = units / (Math.log(Math.max(2, n)) / Math.log(2));
                s = n / 1000.0;
                break;
            }
            case IMAGE: s = Math.sqrt(units); break;
            default: throw new IllegalStateException();
        }
        return Math.max(4, (int) Math.round(s));
    }

    private static double expo(SplittableRandom r, double meanMs) {
        return -Math.log(1.0 - r.nextDouble()) * meanMs;
    }
}
