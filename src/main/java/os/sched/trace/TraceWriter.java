package os.sched.trace;

import os.sched.bench.RunResult;
import os.sched.bench.SystemStats;
import os.sched.core.Calibration;
import os.sched.core.SchedulerConfig;
import os.sched.core.TaskSpec;
import os.sched.workload.Workload;

import java.util.List;

/**
 * Trace JSON consumed by the dashboard (live streaming uses the same pieces):
 * <pre>
 * { "meta": {...}, "tasks": [[id, kind, size, predictedUs, arrivalMs], ...],
 *   "events": [...Event], "samples": [...Sample], "result": {...RunResult} }
 * </pre>
 */
public final class TraceWriter {
    private TraceWriter() {}

    public static void meta(Json j, SchedulerConfig cfg, Workload wl, Calibration cal, int slots) {
        j.obj().kv("mode", cfg.mode.id).kv("modeLabel", cfg.mode.label).kv("scenario", wl.scenario.id)
                .kv("scenarioLabel", wl.scenario.label).kv("workers", slots).kv("cores", SystemStats.cores())
                .kv("seed", wl.seed).kv("scale", wl.scale).kv("taskCount", wl.tasks.size())
                .kv("predictedTotalMs", wl.predictedTotalUs / 1000).kv("calibration", cal.toString())
                .kv("java", System.getProperty("java.version")).kv("os", System.getProperty("os.name") + " " + System.getProperty("os.arch"))
                .key("config").any(cfg.toMap()).end();
    }

    public static void tasks(Json j, Workload wl, Calibration cal) {
        j.arr();
        for (TaskSpec s : wl.tasks)
            j.arr().val(s.id()).val(s.kind().ordinal()).val(s.size()).num(cal.predictUs(s), 1).num(s.arrivalMs(), 3).endArr();
        j.endArr();
    }

    public static void events(Json j, List<Event> evs) {
        j.arr();
        for (Event e : evs) e.write(j);
        j.endArr();
    }

    public static void samples(Json j, List<Sample> ss) {
        j.arr();
        for (Sample s : ss) s.write(j);
        j.endArr();
    }

    public static String full(SchedulerConfig cfg, Workload wl, Calibration cal, Recorder rec, RunResult r) {
        Json j = new Json(new StringBuilder(1 << 20));
        j.obj().kv("version", 1);
        j.key("meta"); meta(j, cfg, wl, cal, cfg.slots());
        j.key("tasks"); tasks(j, wl, cal);
        j.key("events"); events(j, rec.events());
        j.key("samples"); samples(j, rec.samples());
        if (r != null) { j.key("result"); r.write(j, false); }
        j.end();
        return j.toString();
    }
}
