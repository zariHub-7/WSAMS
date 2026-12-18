package os.sched.bench;

import os.sched.core.Calibration;
import os.sched.core.Mode;
import os.sched.core.SchedulerConfig;
import os.sched.trace.Json;
import os.sched.workload.Scenario;
import os.sched.workload.Workload;

import java.io.PrintStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Comparative benchmark.
 *
 * Methodology: for each scenario one deterministic workload is generated and reused for every
 * mode. Each mode first runs once as a discarded warm-up (JIT compilation, page faults), then
 * {@code repeats} timed runs are interleaved round-robin across modes (rotating the starting
 * mode each round) so slow drifts in machine state affect all modes equally. Event recording is
 * disabled during timed runs. Medians are reported, and the full per-trial data is kept.
 *
 * <p>Each compared configuration is a {@link Variant}: a mode plus optional config tweaks. The normal
 * benchmark uses one variant per mode; the ablation study uses variants such as "intelligent stealing
 * with a fixed worker count" (HYBRID with {@code poolResizing=false}).</p>
 */
public final class Benchmark {
    private Benchmark() {}

    /** One compared configuration. */
    public static final class Variant {
        public final String id, label;
        public final Mode mode;
        public final Consumer<SchedulerConfig> tweak;

        public Variant(String id, String label, Mode mode, Consumer<SchedulerConfig> tweak) {
            this.id = id;
            this.label = label;
            this.mode = mode;
            this.tweak = tweak;
        }

        public static Variant of(Mode m) {
            return new Variant(m.id, m.label, m, c -> {});
        }
    }

    /** The ablation study: each row adds one optimisation layer. */
    public static List<Variant> ablationVariants() {
        return List.of(
                new Variant("fixed", "1 Fixed Thread Pool", Mode.FIXED, c -> {}),
                new Variant("adaptive", "2 Adaptive Thread Pool", Mode.ADAPTIVE, c -> {}),
                new Variant("steal-fixed", "3 Intelligent stealing, fixed worker count", Mode.HYBRID, c -> c.poolResizing = false),
                new Variant("hybrid", "4 Adaptive pool + intelligent stealing", Mode.HYBRID, c -> {}),
                new Variant("auto", "5 Adaptive + stealing + Workload Analysis Engine", Mode.AUTO, c -> {}));
    }

    public static final class Options {
        public List<Scenario> scenarios = Arrays.asList(Scenario.values());
        public List<Mode> modes = Arrays.asList(Mode.values());
        /** If non-null, compared instead of {@link #modes}. */
        public List<Variant> variants;
        public int repeats = 5;
        public double scale = 1.0;
        public long seed = 42;
        public int count = 0;
        public double durationMs = 0;
        public boolean warmup = true;
        public SchedulerConfig base = new SchedulerConfig();
    }

    public interface Progress {
        void update(int done, int total, String message);
    }

    public static final class ModeStats {
        public Mode mode;
        public Variant variant;
        /** Wall-time variability over the timed trials. */
        public double wallStdMs, wallCvPct, wallMinMs, wallMaxMs, wallIqrMs;
        public List<RunResult> trials = new ArrayList<>();
        public Map<String, Double> median = new LinkedHashMap<>();
        public RunResult representative;   // trial whose wall time is the median
        public double speedupVsSequential = Double.NaN, reductionVsSequentialPct = Double.NaN;
        public double speedupVsFixed = Double.NaN, reductionVsFixedPct = Double.NaN;
        public boolean allCorrect = true;
    }

    public static final class ScenarioResult {
        public Scenario scenario;
        public int tasks;
        public double predictedWorkMs;
        /** Keyed by variant id (= mode id in the normal benchmark). */
        public Map<String, ModeStats> modes = new LinkedHashMap<>();
    }

    public static final class Result {
        public Options options;
        public Calibration calibration;
        public List<ScenarioResult> scenarios = new ArrayList<>();
        public String startedAt;
        public boolean cancelled;
    }

    public static Result run(Options o, Calibration cal, Progress progress, BooleanSupplier cancel) {
        Result res = new Result();
        res.options = o;
        res.calibration = cal;
        res.startedAt = java.time.OffsetDateTime.now().toString();
        int cores = SystemStats.cores();
        List<Variant> vs = variants(o);
        int total = o.scenarios.size() * vs.size() * (o.repeats + (o.warmup ? 1 : 0));
        int done = 0;
        for (Scenario sc : o.scenarios) {
            Workload wl = Workload.generate(sc, o.seed, o.scale, o.count, o.durationMs, cal, cores);
            ScenarioResult sr = new ScenarioResult();
            sr.scenario = sc;
            sr.tasks = wl.tasks.size();
            sr.predictedWorkMs = wl.predictedTotalUs / 1000;
            for (Variant v : vs) { ModeStats ms = new ModeStats(); ms.mode = v.mode; ms.variant = v; sr.modes.put(v.id, ms); }
            res.scenarios.add(sr);

            if (o.warmup) {
                for (Variant m : vs) {
                    if (cancel.getAsBoolean()) { res.cancelled = true; return res; }
                    progress.update(done, total, String.format(Locale.ROOT, "%s · %s · warm-up", sc.id, m.id));
                    Runner.run(wl, cfgFor(o.base, m), cal);
                    done++;
                }
            }
            for (int r = 0; r < o.repeats; r++) {
                for (int i = 0; i < vs.size(); i++) {
                    Variant m = vs.get((i + r) % vs.size());
                    if (cancel.getAsBoolean()) { res.cancelled = true; finish(sr); return res; }
                    System.gc();
                    RunResult rr = Runner.run(wl, cfgFor(o.base, m), cal);
                    sr.modes.get(m.id).trials.add(rr);
                    done++;
                    progress.update(done, total, String.format(Locale.ROOT, "%s · %s · run %d/%d: %.1f ms%s",
                            sc.id, m.id, r + 1, o.repeats, rr.wallMs(), rr.correct() ? "" : " (CORRECTNESS FAILURE)"));
                }
            }
            finish(sr);
        }
        return res;
    }

    static List<Variant> variants(Options o) {
        if (o.variants != null) return o.variants;
        List<Variant> vs = new ArrayList<>();
        for (Mode m : o.modes) vs.add(Variant.of(m));
        return vs;
    }

    static SchedulerConfig cfgFor(SchedulerConfig base, Variant v) {
        SchedulerConfig c = base.copy();
        c.mode = v.mode;
        v.tweak.accept(c);
        c.record = false;
        return c;
    }

    private static void finish(ScenarioResult sr) {
        for (ModeStats ms : sr.modes.values()) {
            if (ms.trials.isEmpty()) continue;
            for (String k : ms.trials.get(0).m.keySet()) {
                double[] v = ms.trials.stream().mapToDouble(t -> t.get(k)).toArray();
                ms.median.put(k, median(v));
            }
            double mw = ms.median.get("wallMs");
            RunResult best = ms.trials.get(0);
            for (RunResult t : ms.trials) if (Math.abs(t.wallMs() - mw) < Math.abs(best.wallMs() - mw)) best = t;
            ms.representative = best;
            for (RunResult t : ms.trials) ms.allCorrect &= t.correct();
            double[] w = ms.trials.stream().mapToDouble(RunResult::wallMs).sorted().toArray();
            double mean = Arrays.stream(w).average().orElse(Double.NaN), ss = 0;
            for (double x : w) ss += (x - mean) * (x - mean);
            ms.wallStdMs = w.length > 1 ? Math.sqrt(ss / (w.length - 1)) : 0;
            ms.wallCvPct = mean > 0 ? 100 * ms.wallStdMs / mean : 0;
            ms.wallMinMs = w[0];
            ms.wallMaxMs = w[w.length - 1];
            ms.wallIqrMs = quantile(w, 0.75) - quantile(w, 0.25);
        }
        ModeStats seq = sr.modes.get(Mode.SEQUENTIAL.id), fix = sr.modes.get(Mode.FIXED.id);
        for (ModeStats ms : sr.modes.values()) {
            if (ms.median.isEmpty()) continue;
            double t = ms.median.get("wallMs");
            if (seq != null && !seq.median.isEmpty()) {
                double b = seq.median.get("wallMs");
                ms.speedupVsSequential = b / t;
                ms.reductionVsSequentialPct = (b - t) / b * 100;
            }
            if (fix != null && !fix.median.isEmpty()) {
                double b = fix.median.get("wallMs");
                ms.speedupVsFixed = b / t;
                ms.reductionVsFixedPct = (b - t) / b * 100;
            }
        }
    }

    /** Linear-interpolated quantile of a sorted array. */
    static double quantile(double[] sorted, double q) {
        if (sorted.length == 0) return Double.NaN;
        double pos = q * (sorted.length - 1);
        int lo = (int) Math.floor(pos), hi = (int) Math.ceil(pos);
        return sorted[lo] + (sorted[hi] - sorted[lo]) * (pos - lo);
    }

    static double median(double[] v) {
        double[] s = v.clone();
        Arrays.sort(s);
        int n = s.length;
        if (n == 0) return Double.NaN;
        return n % 2 == 1 ? s[n / 2] : (s[n / 2 - 1] + s[n / 2]) / 2;
    }

    // ------------------------------------------------------------------ output

    public static String toJson(Result res) {
        Json j = new Json(new StringBuilder(1 << 18));
        j.obj().kv("type", "benchmark").kv("startedAt", res.startedAt).kv("cancelled", res.cancelled)
                .key("machine").obj().kv("cores", SystemStats.cores()).kv("java", System.getProperty("java.version"))
                .kv("vm", System.getProperty("java.vm.name")).kv("os", System.getProperty("os.name") + " " + System.getProperty("os.arch"))
                .kv("maxHeapMb", Runtime.getRuntime().maxMemory() / (1024 * 1024)).end()
                .key("options").obj().kv("repeats", res.options.repeats).kv("scale", res.options.scale)
                .kv("seed", res.options.seed).kv("warmup", res.options.warmup)
                .key("config").any(res.options.base.toMap()).end()
                .kv("calibration", res.calibration.toString());
        j.key("scenarios").arr();
        for (ScenarioResult sr : res.scenarios) {
            j.obj().kv("id", sr.scenario.id).kv("label", sr.scenario.label).kv("tasks", sr.tasks)
                    .kv("predictedWorkMs", sr.predictedWorkMs);
            j.key("modes").arr();
            for (ModeStats ms : sr.modes.values()) {
                if (ms.median.isEmpty()) continue;
                j.obj().kv("mode", ms.variant.id).kv("label", ms.variant.label).kv("baseMode", ms.mode.id).kv("allCorrect", ms.allCorrect)
                        .kv("speedupVsSequential", ms.speedupVsSequential).kv("reductionVsSequentialPct", ms.reductionVsSequentialPct)
                        .kv("speedupVsFixed", ms.speedupVsFixed).kv("reductionVsFixedPct", ms.reductionVsFixedPct);
                j.key("median").obj();
                for (Map.Entry<String, Double> e : ms.median.entrySet()) j.key(e.getKey()).num(e.getValue(), 4);
                j.end();
                j.key("variability").obj().kv("wallStdMs", ms.wallStdMs).kv("wallCvPct", ms.wallCvPct)
                        .kv("wallMinMs", ms.wallMinMs).kv("wallMaxMs", ms.wallMaxMs).kv("wallIqrMs", ms.wallIqrMs).end();
                j.key("wallMsTrials").arr();
                for (RunResult t : ms.trials) j.num(t.wallMs(), 3);
                j.endArr();
                j.key("representative");
                ms.representative.write(j, true);
                j.end();
            }
            j.endArr().end();
        }
        j.endArr().end();
        return j.toString();
    }

    public static final String[] CSV_COLS = {"wallMs", "throughputTps", "cpuUtilPct", "workerUtilPct", "busyMs", "activeWorkerMs", "idleMs",
            "avgWaitMs", "p95WaitMs", "avgResponseMs", "maxResponseMs", "avgActiveWorkers", "peakActiveWorkers", "stealAttempts", "steals", "tasksStolen",
            "stealRejected", "stealFailedEmpty", "syncOverheadMs", "lockContended", "threadsCreated", "threadCreateMs",
            "parks", "retires", "resizesUp", "resizesDown", "controllerMs", "stealDecisionMs", "analysisMs", "analysisCpuMs",
            "schedDecisionMs", "schedDecisionPct", "strategyTransitions", "strategyRejects", "transitionOverheadUs",
            "timeFixedMs", "timeAdaptiveMs", "timeHybridMs", "peakRssMb", "peakHeapMb", "gcMs", "predictionMapePct"};

    public static String toCsv(Result res) {
        StringBuilder sb = new StringBuilder("scenario,mode,label,trials,speedupVsSequential,reductionVsSequentialPct,speedupVsFixed,reductionVsFixedPct,allCorrect,wallCvPct,wallIqrMs,wallMinMs,wallMaxMs");
        for (String c : CSV_COLS) sb.append(',').append(c);
        sb.append('\n');
        for (ScenarioResult sr : res.scenarios)
            for (ModeStats ms : sr.modes.values()) {
                if (ms.median.isEmpty()) continue;
                sb.append(sr.scenario.id).append(',').append(ms.variant.id).append(",\"").append(ms.variant.label).append("\",").append(ms.trials.size())
                        .append(',').append(fmt(ms.speedupVsSequential)).append(',').append(fmt(ms.reductionVsSequentialPct))
                        .append(',').append(fmt(ms.speedupVsFixed)).append(',').append(fmt(ms.reductionVsFixedPct))
                        .append(',').append(ms.allCorrect).append(',').append(fmt(ms.wallCvPct)).append(',').append(fmt(ms.wallIqrMs))
                        .append(',').append(fmt(ms.wallMinMs)).append(',').append(fmt(ms.wallMaxMs));
                for (String c : CSV_COLS) sb.append(',').append(fmt(ms.median.getOrDefault(c, Double.NaN)));
                sb.append('\n');
            }
        return sb.toString();
    }

    private static String fmt(double v) {
        return Double.isNaN(v) ? "" : String.format(Locale.ROOT, "%.4f", v);
    }

    public static void printTable(Result res, PrintStream out) {
        for (ScenarioResult sr : res.scenarios) {
            out.printf(Locale.ROOT, "%n== %s (%d tasks, ≈%.0f ms of predicted work) — medians of %d runs ==%n",
                    sr.scenario.label, sr.tasks, sr.predictedWorkMs, res.options.repeats);
            out.printf(Locale.ROOT, "%-13s %9s %6s %7s %7s %8s %7s %7s %8s %8s %7s %7s %7s %7s %6s %5s%n", "mode", "wall ms", "±cv%",
                    "speedup", "vsFixed", "tasks/s", "cpu%", "wrkUtl%", "avgWait", "maxResp", "avgAct", "wrkrSec", "steals", "decis.ms", "trans", "ok");
            for (ModeStats ms : sr.modes.values()) {
                if (ms.median.isEmpty()) continue;
                Map<String, Double> m = ms.median;
                out.printf(Locale.ROOT, "%-13s %9.1f %6.1f %7s %7.2f %8.0f %7.1f %7.1f %8.2f %8.1f %7.2f %7.2f %7.0f %7.2f %6.0f %5s%n",
                        ms.variant.id, m.get("wallMs"), ms.wallCvPct,
                        Double.isNaN(ms.speedupVsSequential) ? "–" : String.format(Locale.ROOT, "%.2f", ms.speedupVsSequential), ms.speedupVsFixed, m.get("throughputTps"),
                        m.get("cpuUtilPct"), m.get("workerUtilPct"), m.get("avgWaitMs"), m.get("maxResponseMs"), m.get("avgActiveWorkers"),
                        m.get("activeWorkerMs") / 1000, m.get("steals"), m.get("schedDecisionMs"), m.get("strategyTransitions"),
                        ms.allCorrect ? "yes" : "NO!");
            }
        }
    }
}
