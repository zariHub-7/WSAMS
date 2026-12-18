package os.sched.gui;

import os.sched.analysis.StrategyKind;
import os.sched.bench.RunResult;
import os.sched.core.Mode;
import os.sched.core.TaskSpec;
import os.sched.trace.Event;
import os.sched.trace.Sample;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The recorded trace of one run (live or finished) and an exact reconstruction of the scheduler state
 * at any instant, used by every GUI panel. All access happens on the Swing event thread.
 *
 * <p>Queue contents are replayed from the events rather than sampled, so the view is exact at any
 * replay speed: SUBMIT adds a task to its queue (worker −1 = central queue), STEAL moves its tasks from
 * the victim to the thief, START removes the task from the executing worker's queue (a thief that
 * executes a stolen task directly received it at the STEAL), END completes it.</p>
 */
public final class TraceModel {
    public final Mode mode;
    public final String scenarioLabel;
    public final int workers;
    public final List<TaskSpec> specs;
    public final List<Event> events = new ArrayList<>(1 << 14);
    public final List<Sample> samples = new ArrayList<>(1024);
    public RunResult result;
    public boolean finished;
    private long maxUs;

    // derived, rebuilt lazily after appends
    private boolean dirty = true;
    private long[] times = new long[0];
    private final List<Event> decisions = new ArrayList<>();
    private final List<Event> strategies = new ArrayList<>();
    private final List<Event> analyses = new ArrayList<>();

    public TraceModel(Mode mode, String scenarioLabel, int workers, List<TaskSpec> specs) {
        this.mode = mode;
        this.scenarioLabel = scenarioLabel;
        this.workers = workers;
        this.specs = specs;
    }

    /** Appends events (recorder insertion order is almost time-ordered; restore exact order locally). */
    public void append(List<Event> evs, List<Sample> ss) {
        for (Event e : evs) {
            int i = events.size();
            while (i > 0 && events.get(i - 1).tUs > e.tUs) i--;
            events.add(i, e);
            if (e.tUs > maxUs) maxUs = e.tUs;
        }
        for (Sample s : ss) {
            samples.add(s);
            if (s.tUs > maxUs) maxUs = s.tUs;
        }
        if (!evs.isEmpty()) dirty = true;
    }

    public long endUs() {
        if (result != null && finished) return Math.max(maxUs, (long) (result.wallMs() * 1000));
        return maxUs;
    }

    private void rebuild() {
        if (!dirty) return;
        dirty = false;
        times = new long[events.size()];
        decisions.clear();
        strategies.clear();
        analyses.clear();
        for (int i = 0; i < events.size(); i++) {
            Event e = events.get(i);
            times[i] = e.tUs;
            switch (e.type) {
                case SUBMIT: case START: case END: case CREATE: break;
                case ANALYSIS: analyses.add(e); break;
                case STRATEGY: strategies.add(e); decisions.add(e); break;
                default: decisions.add(e);
            }
        }
    }

    public List<Event> decisions() { rebuild(); return decisions; }
    public List<Event> strategies() { rebuild(); return strategies; }
    public List<Event> analyses() { rebuild(); return analyses; }

    /** Index of the last event with time ≤ t (−1 if none). */
    public int lastIndexAt(long tUs) {
        rebuild();
        int i = Arrays.binarySearch(times, tUs);
        if (i >= 0) { while (i + 1 < times.length && times[i + 1] == tUs) i++; return i; }
        return -i - 2;
    }

    /** Last event of a (time-sorted) list at or before t, or null. */
    public static Event lastAt(List<Event> list, long tUs) {
        int lo = 0, hi = list.size() - 1, best = -1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (list.get(mid).tUs <= tUs) { best = mid; lo = mid + 1; } else hi = mid - 1;
        }
        return best < 0 ? null : list.get(best);
    }

    public static Event firstAfter(List<Event> list, long tUs) {
        int lo = 0, hi = list.size() - 1, best = -1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (list.get(mid).tUs > tUs) { best = mid; hi = mid - 1; } else lo = mid + 1;
        }
        return best < 0 ? null : list.get(best);
    }

    public StrategyKind strategyAt(long tUs) {
        Event e = lastAt(strategies(), tUs);
        return e == null || e.state == null ? null : StrategyKind.byId(e.state);
    }

    /** Scheduler state at one instant. */
    public static final class Snapshot {
        public long tUs;
        public int[] qlen;
        public double[] qcostUs;
        public int[] running;          // task id or −1
        public double[] runStartUs, runPredUs;
        public String[] state;         // not-started | idle | executing | parked | retired
        public double[] busyUs;        // busy time so far (finished tasks + running part)
        public long[] completedBy;
        public int centralQ;
        public double centralCostUs;
        public int submitted, completed, active;
        public StrategyKind strategy;
        public Event lastStrategy, lastAnalysis, lastDecision;
        public final List<Event> recentSteals = new ArrayList<>();
        public Sample sample;
    }

    public Snapshot at(long tUs, long stealWindowUs) {
        rebuild();
        int n = workers;
        Snapshot s = new Snapshot();
        s.tUs = tUs;
        s.qlen = new int[n];
        s.qcostUs = new double[n];
        s.running = new int[n];
        Arrays.fill(s.running, -1);
        s.runStartUs = new double[n];
        s.runPredUs = new double[n];
        s.state = new String[n];
        Arrays.fill(s.state, "not-started");
        s.busyUs = new double[n];
        s.completedBy = new long[n];
        int maxTask = specs.size() + 16;
        double[] pred = new double[maxTask];
        int last = lastIndexAt(tUs);
        for (int i = 0; i <= last; i++) {
            Event e = events.get(i);
            int w = e.worker;
            boolean wok = w >= 0 && w < n;
            switch (e.type) {
                case SUBMIT:
                    if (e.task >= 0 && e.task < maxTask) pred[e.task] = e.a;
                    s.submitted++;
                    if (wok) { s.qlen[w]++; s.qcostUs[w] += e.a; } else { s.centralQ++; s.centralCostUs += e.a; }
                    break;
                case STEAL:
                    if (e.tasks != null && wok && e.other >= 0 && e.other < n) {
                        double c = 0;
                        for (int k : e.tasks) if (k >= 0 && k < maxTask) c += pred[k];
                        s.qlen[e.other] -= e.tasks.length; s.qcostUs[e.other] -= c;
                        s.qlen[w] += e.tasks.length; s.qcostUs[w] += c;
                    }
                    break;
                case START:
                    if (!wok) break;
                    double p = e.task >= 0 && e.task < maxTask ? pred[e.task] : 0;
                    if (mode.perWorkerQueues()) { s.qlen[w]--; s.qcostUs[w] -= p; } else { s.centralQ--; s.centralCostUs -= p; }
                    s.running[w] = e.task;
                    s.runStartUs[w] = e.tUs;
                    s.runPredUs[w] = p;
                    s.state[w] = "executing";
                    break;
                case END:
                    if (!wok) break;
                    s.running[w] = -1;
                    s.busyUs[w] += e.a;
                    s.completedBy[w]++;
                    s.completed++;
                    s.state[w] = "idle";
                    break;
                case CREATE:
                    if (wok) s.state[w] = "idle";
                    break;
                case STATE:
                    if (wok) s.state[w] = "parked".equals(e.state) ? "parked" : (s.running[w] >= 0 ? "executing" : "idle");
                    break;
                case RETIRE:
                    if (wok) s.state[w] = "retired";
                    break;
                default:
            }
        }
        for (int w = 0; w < n; w++) {
            if (s.running[w] >= 0) s.busyUs[w] += Math.max(0, tUs - s.runStartUs[w]);
            if (s.qlen[w] < 0) s.qlen[w] = 0;
            if (s.qcostUs[w] < 0) s.qcostUs[w] = 0;
        }
        // recent steals (animated arrows)
        for (int i = last; i >= 0; i--) {
            Event e = events.get(i);
            if (tUs - e.tUs > stealWindowUs) break;
            if (e.type == Event.Type.STEAL) s.recentSteals.add(e);
        }
        s.lastStrategy = lastAt(strategies(), tUs);
        s.strategy = s.lastStrategy == null || s.lastStrategy.state == null ? null : StrategyKind.byId(s.lastStrategy.state);
        s.lastAnalysis = lastAt(analyses(), tUs);
        s.lastDecision = lastAt(decisions(), tUs);
        // nearest sample at or before t (active target; per-worker states for idle/stealing detail)
        int lo = 0, hi = samples.size() - 1, best = -1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (samples.get(mid).tUs <= tUs) { best = mid; lo = mid + 1; } else hi = mid - 1;
        }
        s.sample = best < 0 ? null : samples.get(best);
        s.active = s.sample != null ? s.sample.active : 0;
        Event rz = null;
        for (int i = Math.min(last, events.size() - 1); i >= 0; i--) {
            Event e = events.get(i);
            if (e.type == Event.Type.RESIZE) { rz = e; break; }
        }
        if (rz != null && (s.sample == null || rz.tUs >= s.sample.tUs)) s.active = (int) rz.b;
        return s;
    }
}
