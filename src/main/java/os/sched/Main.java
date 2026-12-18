package os.sched;

import os.sched.bench.Benchmark;
import os.sched.bench.RunResult;
import os.sched.bench.Runner;
import os.sched.bench.SystemStats;
import os.sched.core.Calibration;
import os.sched.core.Mode;
import os.sched.core.SchedulerConfig;
import os.sched.trace.Recorder;
import os.sched.trace.TraceWriter;
import os.sched.workload.Scenario;
import os.sched.workload.Workload;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Command-line entry point. Run without arguments for help. */
public final class Main {
    private static final String HELP = String.join("\n",
            "Adaptive Multicore Task Scheduler with Intelligent Work Stealing",
            "+ WSAMS: Workload-Aware Self-Adaptive Multicore Scheduling (mode auto)",
            "",
            "usage: java -jar adaptive-scheduler.jar <command> [options]",
            "",
            "commands:",
            "  run        execute one mode on one scenario      --mode hybrid --scenario uneven [--trace out.json]",
            "                                                   [--explain 40]  print the first N scheduling decisions",
            "  bench      comparative benchmark (medians)       --scenarios all --modes all --repeats 5",
            "                                                   [--out results/bench.json] [--csv results/bench.csv]",
            "  ablation   isolate each optimisation layer       --scenarios balanced,uneven,spike,dynamic --repeats 5",
            "                                                   [--out results/ablation.json] [--csv results/ablation.csv]",
            "  gui        Swing GUI: live run, step-by-step replay, strategy timeline, benchmark tab",
            "  calibrate  measure kernel cost coefficients on this machine",
            "",
            "workload options:  --scale 1.0  --count N  --duration MS  --seed 42  --calibration a,b,c,d",
            "scheduler options: --workers N (fixed size / adaptive max)  --minWorkers 1  --maxBatch 8 ...",
            "                   any key of SchedulerConfig: " + String.join(" ", SchedulerConfig.KEYS),
            "",
            "modes:     sequential | fixed | adaptive | random-steal | hybrid | auto",
            "scenarios: light | heavy | balanced | uneven | spike | decreasing | continuous | dynamic");

    public static void main(String[] args) throws Exception {
        if (args.length == 0 || args[0].equals("-h") || args[0].equals("--help")) {
            System.out.println(HELP);
            return;
        }
        Map<String, String> o = parse(args);
        switch (args[0]) {
            case "run": run(o); break;
            case "bench": bench(o); break;
            case "ablation": ablation(o); break;
            case "gui": os.sched.gui.SchedulerGui.launch(o); break;
            case "calibrate": {
                Calibration c = Calibration.measure();
                System.out.println("calibration (µs per work unit: matrix,primes,sort,image) = " + c);
                break;
            }
            default:
                System.err.println("unknown command: " + args[0] + "\n\n" + HELP);
                System.exit(2);
        }
    }

    private static Map<String, String> parse(String[] args) {
        Map<String, String> m = new HashMap<>();
        for (int i = 1; i < args.length; i++) {
            String a = args[i];
            if (!a.startsWith("--")) throw new IllegalArgumentException("unexpected argument: " + a);
            String k = a.substring(2), v = "true";
            int eq = k.indexOf('=');
            if (eq > 0) { v = k.substring(eq + 1); k = k.substring(0, eq); }
            else if (i + 1 < args.length && !args[i + 1].startsWith("--")) v = args[++i];
            m.put(k, v);
        }
        return m;
    }

    private static Calibration calibration(Map<String, String> o) {
        if (o.containsKey("calibration")) return Calibration.parse(o.get("calibration"));
        System.err.print("calibrating kernels (JIT warm-up)... ");
        Calibration c = Calibration.measure();
        System.err.println(c);
        return c;
    }

    private static SchedulerConfig config(Map<String, String> o) {
        SchedulerConfig c = new SchedulerConfig();
        for (String k : SchedulerConfig.KEYS) if (o.containsKey(k)) c.set(k, o.get(k));
        if (o.containsKey("mode")) c.mode = Mode.byId(o.get("mode"));
        return c;
    }

    private static void run(Map<String, String> o) throws Exception {
        SchedulerConfig cfg = config(o);
        Scenario sc = Scenario.byId(o.getOrDefault("scenario", "uneven"));
        Calibration cal = calibration(o);
        Workload wl = Workload.generate(sc, Long.parseLong(o.getOrDefault("seed", "42")),
                Double.parseDouble(o.getOrDefault("scale", "1")), Integer.parseInt(o.getOrDefault("count", "0")),
                Double.parseDouble(o.getOrDefault("duration", "0")), cal, SystemStats.cores());
        boolean trace = o.containsKey("trace");
        int explain = o.containsKey("explain") ? Integer.parseInt(o.get("explain").equals("true") ? "40" : o.get("explain")) : 0;
        cfg.record = trace || explain > 0;
        if (!o.containsKey("no-warmup")) {
            SchedulerConfig w = cfg.copy();
            w.record = false;
            Runner.run(wl, w, cal);            // JIT warm-up, discarded
        }
        Recorder rec = new Recorder(cfg.record);
        Runner.Run r = Runner.execute(wl, cfg, cal, rec, () -> false);
        print(r.result, wl);
        if (explain > 0) explain(rec, explain);
        if (trace) {
            Path out = Path.of(o.get("trace"));
            if (out.getParent() != null) Files.createDirectories(out.getParent());
            Files.writeString(out, TraceWriter.full(cfg, wl, cal, rec, r.result));
            System.out.printf("trace written: %s (%d events)%n", out, rec.eventCount());
        }
        if (!r.result.correct()) System.exit(1);
    }

    /** Prints scheduling decisions (not per-task events) in chronological order. */
    private static void explain(Recorder rec, int max) {
        System.out.println("\nscheduling decisions (time since start):");
        int shown = 0, total = 0;
        for (os.sched.trace.Event e : rec.events()) {
            switch (e.type) {
                case SUBMIT: case START: case END: case CREATE: case ANALYSIS: continue;
                default:
            }
            total++;
            if (shown < max && e.text != null) {
                System.out.printf(Locale.ROOT, "  %9.3f ms  %-7s %s%n", e.tUs / 1000.0, e.type.id.toUpperCase(Locale.ROOT), e.text);
                shown++;
            }
        }
        if (total > shown) System.out.printf("  ... %d more decision events (use --explain N or --trace file.json)%n", total - shown);
    }

    private static void print(RunResult r, Workload wl) {
        System.out.printf(Locale.ROOT, "%s on '%s' (%d tasks, %d worker slots, %d cores)%n", r.mode.label, wl.scenario.label,
                r.tasks, r.workerSlots, r.cores);
        for (Map.Entry<String, Double> e : r.m.entrySet())
            System.out.printf(Locale.ROOT, "  %-24s %14.3f%n", e.getKey(), e.getValue());
        System.out.println(r.correct() ? "  correctness: OK (every task executed exactly once)" : "  correctness: FAILED");
    }

    /** Ablation study: the same workloads under five configurations that add one layer at a time. */
    private static void ablation(Map<String, String> o) throws Exception {
        Benchmark.Options opt = new Benchmark.Options();
        opt.base = config(o);
        opt.variants = Benchmark.ablationVariants();
        opt.scenarios = new ArrayList<>();
        for (String s : o.getOrDefault("scenarios", "balanced,uneven,spike,dynamic").split(","))
            opt.scenarios.add(Scenario.byId(s.trim()));
        opt.repeats = Integer.parseInt(o.getOrDefault("repeats", "5"));
        opt.scale = Double.parseDouble(o.getOrDefault("scale", "1"));
        opt.seed = Long.parseLong(o.getOrDefault("seed", "42"));
        opt.count = Integer.parseInt(o.getOrDefault("count", "0"));
        opt.durationMs = Double.parseDouble(o.getOrDefault("duration", "0"));
        opt.warmup = !o.containsKey("no-warmup");
        Calibration cal = calibration(o);
        System.out.printf("ablation: %d scenario(s) × %d configurations × %d repeats on %d logical cores%n",
                opt.scenarios.size(), opt.variants.size(), opt.repeats, SystemStats.cores());
        for (Benchmark.Variant v : opt.variants) System.out.printf("  %-12s %s%n", v.id, v.label);
        Benchmark.Result res = Benchmark.run(opt, cal, (d, t, msg) -> System.err.printf("[%3d/%3d] %s%n", d, t, msg), () -> false);
        Benchmark.printTable(res, System.out);
        write(Path.of(o.getOrDefault("out", "results/ablation.json")), Benchmark.toJson(res));
        if (o.containsKey("csv")) write(Path.of(o.get("csv")), Benchmark.toCsv(res));
    }

    private static void write(Path p, String content) throws Exception {
        if (p.getParent() != null) Files.createDirectories(p.getParent());
        Files.writeString(p, content);
        System.out.println("written: " + p);
    }

    private static void bench(Map<String, String> o) throws Exception {
        Benchmark.Options opt = new Benchmark.Options();
        opt.base = config(o);
        if (o.containsKey("scenarios") && !o.get("scenarios").equals("all")) {
            opt.scenarios = new ArrayList<>();
            for (String s : o.get("scenarios").split(",")) opt.scenarios.add(Scenario.byId(s.trim()));
        }
        if (o.containsKey("modes") && !o.get("modes").equals("all")) {
            List<Mode> ms = new ArrayList<>();
            for (String s : o.get("modes").split(",")) ms.add(Mode.byId(s.trim()));
            opt.modes = ms;
        }
        opt.repeats = Integer.parseInt(o.getOrDefault("repeats", "5"));
        opt.scale = Double.parseDouble(o.getOrDefault("scale", "1"));
        opt.seed = Long.parseLong(o.getOrDefault("seed", "42"));
        opt.count = Integer.parseInt(o.getOrDefault("count", "0"));
        opt.durationMs = Double.parseDouble(o.getOrDefault("duration", "0"));
        opt.warmup = !o.containsKey("no-warmup");
        Calibration cal = calibration(o);
        System.out.printf("benchmark: %d scenario(s) × %d mode(s) × %d repeats on %d logical cores%n",
                opt.scenarios.size(), opt.modes.size(), opt.repeats, SystemStats.cores());
        Benchmark.Result res = Benchmark.run(opt, cal, (d, t, msg) -> System.err.printf("[%3d/%3d] %s%n", d, t, msg), () -> false);
        Benchmark.printTable(res, System.out);
        String out = o.getOrDefault("out", "results/bench.json");
        Path p = Path.of(out);
        if (p.getParent() != null) Files.createDirectories(p.getParent());
        Files.writeString(p, Benchmark.toJson(res));
        System.out.println("\nresults: " + p);
        if (o.containsKey("csv")) {
            Path c = Path.of(o.get("csv"));
            if (c.getParent() != null) Files.createDirectories(c.getParent());
            Files.writeString(c, Benchmark.toCsv(res));
            System.out.println("csv:     " + c);
        }
    }
}
