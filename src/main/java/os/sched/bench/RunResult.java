package os.sched.bench;

import os.sched.core.Mode;
import os.sched.trace.Json;
import os.sched.trace.Sample;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** All measurements of one run. Every number comes from the actual execution. */
public final class RunResult {
    public Mode mode;
    public String scenario;
    public int tasks;
    public int workerSlots;
    public int cores;
    public boolean timedOut;
    public int stuckThreads;

    /** Ordered scalar metrics (name → value). Units are in the names. */
    public final Map<String, Double> m = new LinkedHashMap<>();

    // per-worker
    public double[] wBusyMs, wActiveMs, wAssignedMs, wExecutedMs;
    public long[] wCompleted, wStolenIn, wStolenOut;

    public List<Sample> samples;
    /** AUTO only: chronological strategy timeline. */
    public List<os.sched.analysis.AdaptiveStrategyController.Segment> strategySegments;

    public double get(String k) {
        Double v = m.get(k);
        return v == null ? Double.NaN : v;
    }

    public RunResult put(String k, double v) {
        m.put(k, v);
        return this;
    }

    public long duplicates() { return (long) get("duplicates"); }
    public long missing() { return (long) get("missing"); }
    public double wallMs() { return get("wallMs"); }

    public boolean correct() {
        return !timedOut && duplicates() == 0 && missing() == 0 && get("taskErrors") == 0 && stuckThreads == 0;
    }

    public void write(Json j, boolean withSeries) {
        j.obj().kv("mode", mode.id).kv("modeLabel", mode.label).kv("scenario", scenario).kv("tasks", tasks)
                .kv("workerSlots", workerSlots).kv("cores", cores).kv("timedOut", timedOut).kv("correct", correct());
        j.key("metrics").obj();
        for (Map.Entry<String, Double> e : m.entrySet()) j.key(e.getKey()).num(e.getValue(), 4);
        j.end();
        j.key("perWorker").obj();
        arr(j, "busyMs", wBusyMs); arr(j, "activeMs", wActiveMs); arr(j, "assignedMs", wAssignedMs);
        arr(j, "executedMs", wExecutedMs);
        j.key("completed").any(wCompleted).key("stolenIn").any(wStolenIn).key("stolenOut").any(wStolenOut);
        j.end();
        if (withSeries && samples != null) {
            j.key("series").arr();
            for (Sample s : samples) {
                j.arr().val(s.tUs).val(s.active).val(s.alive).val(s.busy).val(s.pending)
                        .num(s.sysCpuPct, 1).num(s.procCpuPct, 1).num(s.backlogMsPerWorker, 3).endArr();
            }
            j.endArr();
        }
        j.end();
    }

    private static void arr(Json j, String k, double[] v) {
        j.key(k).arr();
        for (double x : v) j.num(x, 3);
        j.endArr();
    }
}
