package os.sched.core;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * All tunables. Defaults are reasonable for 2–32 logical cores.
 *
 * <p>Every public instance field is a configuration key: {@link #copy()}, {@link #set(String, String)}
 * and {@link #toMap()} work by reflection, so a new threshold is automatically settable from the
 * command line ({@code --autoMinResidenceMs 60}) and appears in traces and benchmark files.</p>
 */
public final class SchedulerConfig {
    public Mode mode = Mode.HYBRID;

    /** Fixed modes: pool size. Adaptive modes: hard upper limit (default = logical cores). */
    public int maxWorkers = Runtime.getRuntime().availableProcessors();
    /** Adaptive modes: lower limit; also the initial active count. */
    public int minWorkers = 1;

    // ---- Level 1: adaptive pool controller ----
    /** Controller period. */
    public double tickMs = 2.0;
    /** Scale-up threshold: estimated backlog per active worker above this activates workers. */
    public double scaleUpBacklogMs = 6.0;
    /** Target utilisation used when converting the arrival rate into needed workers. */
    public double targetUtilization = 0.85;
    /** Scale-down threshold: smoothed idle fraction of active workers above this parks workers. */
    public double scaleDownIdleFraction = 0.35;
    public double upCooldownMs = 4.0;
    public double downCooldownMs = 30.0;
    public int maxStepUp = 4;
    public int maxStepDown = 2;
    /** A parked thread exits ("retires") after this long without being reactivated. */
    public double retireAfterMs = 750.0;
    /** Do not scale up while OTHER processes use more than this % of total CPU. */
    public double cpuGuardPct = 90.0;
    /**
     * Ablation switch: false disables the Level-1 controller in adaptive modes (all worker slots are
     * active from the start and never resized). Used for "intelligent stealing with a fixed worker count".
     */
    public boolean poolResizing = true;

    // ---- Level 2: intelligent stealing ----
    public int maxBatch = 8;
    /** Accept a steal only if estimated benefit ≥ gainFactor × estimated overhead. */
    public double gainFactor = 1.0;
    /** Extra per-task overhead charged for moving a task (cache migration etc.). */
    public double migrationPenaltyUs = 2.0;
    /** Initial estimate of the fixed cost of one steal operation; refined by measurement. */
    public double initialStealOverheadUs = 4.0;
    /** How many ranked victims an idle worker examines per attempt. */
    public int victimsPerAttempt = 3;
    /** Whether the predictor updates its model from completed tasks (adaptive modes). */
    public boolean learn = true;

    // ---- WSAMS: Workload Analysis Engine (mode AUTO) ----
    /** Strategy AUTO starts with before any measurement exists: fixed | adaptive | hybrid. */
    public String autoInitial = "adaptive";
    /** How often the Workload Analysis Engine runs (on the monitor thread). */
    public double autoAnalysisMs = 5.0;
    /** Rolling observation window, in analysis periods (window = autoWindow × autoAnalysisMs). */
    public int autoWindow = 10;
    /** A strategy must stay active at least this long before the engine may move to a SIMPLER one. */
    public double autoMinResidenceMs = 40.0;
    /** A simplification must be recommended continuously for this long ("workload has stabilised"). */
    public double autoSimplifyHoldMs = 60.0;
    /** An escalation (towards a more complex strategy) must be recommended by this many consecutive analyses. */
    public int autoEscalateConfirm = 2;
    /** No strategy switch within this long after the previous one (any direction). */
    public double autoSwitchCooldownMs = 15.0;
    /** Anti-thrashing guard: at most this many switches in any rolling 1 s. */
    public int autoMaxSwitchesPerSec = 8;
    /** Lower bound for the estimated cost of one switch (the measured cost is usually smaller). */
    public double autoMinSwitchCostUs = 10.0;
    /** Switch only if predicted benefit ≥ autoSwitchGain × estimated switching cost. */
    public double autoSwitchGain = 1.0;
    /** Horizon over which rate-type benefits (overhead saved per ms) are accumulated. */
    public double autoHorizonMs = 100.0;
    /** Workload imbalance: coefficient of variation of worker loads that enters / leaves "uneven". */
    public double unevenEnterCv = 0.6;
    public double unevenExitCv = 0.3;
    /** Task-complexity variation (CV of task costs) that enters / leaves "uneven" while work is queued. */
    public double complexityEnterCv = 1.2;
    public double complexityExitCv = 0.7;
    /** Imbalance counts only if (max − mean) worker load exceeds this many average tasks. */
    public double imbalanceMinTasks = 2.0;
    /** Fluctuation score (0..1) that enters / leaves "fluctuating". */
    public double fluctEnter = 0.6;
    public double fluctExit = 0.3;
    /** Arrival-rate CV above Poisson noise that counts as fully fluctuating (score 1). */
    public double fluctCvHigh = 0.6;
    /** Swing of the needed worker count (fraction of the pool) that counts as fully fluctuating (score 1). */
    public double fluctSwingHigh = 0.6;
    /** Current work-arrival rate ≥ spikeFactor × long-run baseline ⇒ spike. */
    public double spikeFactor = 2.5;
    /** |needed − active| / active that counts as a full worker-count mismatch (score 1). */
    public double resizeMismatch = 0.6;
    /** Fixed Thread Pool is chosen only if average worker utilisation is at least this. */
    public double fixedMinUtil = 0.55;
    /** Below this utilisation the workload is "low" (adaptive pool parks workers). */
    public double lowLoadUtil = 0.25;

    // ---- Instrumentation ----
    /** Record the full event trace (dashboard). Off for timed benchmarks. */
    public boolean record = false;
    public double sampleMs = 10.0;
    /** Minimum gap between logged rejection events per worker (they are always counted). */
    public double rejectLogGapMs = 3.0;

    private static final Field[] FIELDS = fields();

    private static Field[] fields() {
        List<Field> fs = new ArrayList<>();
        for (Field f : SchedulerConfig.class.getFields())
            if (!Modifier.isStatic(f.getModifiers())) fs.add(f);
        return fs.toArray(new Field[0]);
    }

    public SchedulerConfig copy() {
        SchedulerConfig c = new SchedulerConfig();
        try {
            for (Field f : FIELDS) f.set(c, f.get(this));
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
        return c;
    }

    /** Number of worker slots the pool allocates for this mode. */
    public int slots() {
        return mode == Mode.SEQUENTIAL ? 1 : Math.max(1, maxWorkers);
    }

    public void validate() {
        if (maxWorkers < 1) throw new IllegalArgumentException("maxWorkers must be ≥ 1");
        if (minWorkers < 1) minWorkers = 1;
        if (minWorkers > maxWorkers) minWorkers = maxWorkers;
        if (maxBatch < 1) maxBatch = 1;
        if (tickMs <= 0) tickMs = 1;
        if (sampleMs < tickMs) sampleMs = tickMs;
        if (autoAnalysisMs < tickMs) autoAnalysisMs = tickMs;
        if (autoWindow < 2) autoWindow = 2;
        if (autoEscalateConfirm < 1) autoEscalateConfirm = 1;
        if (autoMaxSwitchesPerSec < 1) autoMaxSwitchesPerSec = 1;
        if (unevenExitCv > unevenEnterCv) unevenExitCv = unevenEnterCv;
        if (complexityExitCv > complexityEnterCv) complexityExitCv = complexityEnterCv;
        if (fluctExit > fluctEnter) fluctExit = fluctEnter;
    }

    /** Applies "key=value" overrides (used by CLI flags). "workers" is an alias of maxWorkers. */
    public void set(String key, String v) {
        if (key.equals("workers")) key = "maxWorkers";
        if (key.equals("mode")) { mode = Mode.byId(v); return; }
        Field f = field(key);
        if (f == null) throw new IllegalArgumentException("unknown config key: " + key);
        try {
            Class<?> t = f.getType();
            if (t == int.class) f.setInt(this, Integer.parseInt(v));
            else if (t == double.class) f.setDouble(this, Double.parseDouble(v));
            else if (t == boolean.class) f.setBoolean(this, Boolean.parseBoolean(v));
            else if (t == String.class) f.set(this, v);
            else throw new IllegalArgumentException("config key " + key + " is not settable");
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Field field(String key) {
        for (Field f : FIELDS) if (f.getName().equals(key)) return f;
        return null;
    }

    /** Every settable key (CLI help). */
    public static final String[] KEYS = keys();

    private static String[] keys() {
        List<String> k = new ArrayList<>();
        k.add("workers");
        for (Field f : FIELDS) {
            String n = f.getName();
            if (n.equals("mode") || n.equals("maxWorkers") || n.equals("record")) continue;
            k.add(n);
        }
        return k.toArray(new String[0]);
    }

    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<>();
        try {
            for (Field f : FIELDS) {
                Object v = f.get(this);
                if (v instanceof Mode md) v = md.id;
                m.put(f.getName().equals("maxWorkers") ? "workers" : f.getName(), v);
            }
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
        return m;
    }
}
