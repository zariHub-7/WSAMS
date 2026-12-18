package os.sched.analysis;

/**
 * Everything the Workload Analysis Engine measured in one analysis period (rolling-window values).
 * Plain data, produced by {@link WorkloadAnalyzer}, consumed by {@link StrategySelector}, the trace
 * ({@link #toArray()}, layout {@link #KEYS}) and the GUI.
 */
public final class WorkloadMetrics {
    public long tUs;
    /** Length of the rolling window actually covered (ms). */
    public double windowMs;
    /** Length of the last analysis period (ms); the overhead values below cover this period. */
    public double periodMs;

    // ---- A. volume ----
    public double arrivalRateTps;     // tasks submitted per second (window)
    public double workRateCores;      // predicted work arriving per unit time, in "cores"
    public int incoming;              // tasks submitted in the last analysis period
    public int pending;               // tasks waiting in queues
    public int running;               // tasks executing
    public double pendingWorkMs;      // Σ predicted cost of pending tasks
    public double remainingWorkMs;    // pending + predicted remaining time of running tasks

    // ---- B. task complexity ----
    public double avgCostMs;          // mean predicted cost of tasks in the window
    public double predictedCv;        // CV of predicted task costs
    public double actualCv;           // CV of measured task costs (robust to prediction errors)
    public double complexityCv;       // max(predictedCv, actualCv)
    public double longTaskShare;      // share of submitted work in tasks ≥ 4× the mean cost
    public double predictionErrorPct; // mean |predicted − actual| / actual of tasks completed in the window

    // ---- C. imbalance ----
    public int activeWorkers;
    public int idleWorkers;           // active, not executing, own queue empty
    public int idleWhileLoaded;       // idle workers while another worker holds substantial pending work
    public int orphanPending;         // tasks queued at parked workers
    public double meanLoadMs, maxLoadMs, minLoadMs;
    public double imbalanceCv;        // CV of estimated remaining load of active workers (0 if mean ≈ 0)
    public double imbalanceGapMs;     // max − mean load
    /**
     * Stealable gap: max over workers of min(pending cost, load − mean). Running tasks cannot be moved,
     * so only this part of the imbalance can be removed by work stealing.
     */
    public double stealableGapMs;
    public double[] workerLoadMs;     // per worker (not serialised)

    // ---- D. fluctuation ----
    public double rateCv;             // CV of per-period arrival counts over the window
    public double rateCvExcess;       // rateCv minus Poisson noise 1/sqrt(mean count)
    public double spikeRatio;         // current work rate / long-run baseline
    public boolean spike;
    public double demandWorkers;      // workers needed now (Level-1 formula)
    public double demandSwing;        // (max − min) demand over the window / slots
    public double mismatch;           // |demand − active| / active
    public double utilization;        // mean busy / active over the window
    public boolean lowLoad, sustainedHigh;
    public double fluctuationScore;   // 0..1 = max of the component scores below (and 1 on a spike)
    public double scoreRateCv, scoreSwing, scoreMismatch;

    // ---- E. overhead (window, µs) ----
    public double controllerUs, stealDecisionUs, stealMoveUs, syncWaitUs, threadMgmtUs, transitionUs, analysisUs;
    public long stealAttempts, steals, failedSteals, rejectedSteals, parks, unparks;
    public double overheadPct;        // Σ overhead / (active workers × window)
    public double stealOverheadEstUs;

    /** Serialised layout (events "v" array). Keep in sync with {@link #toArray()}. */
    public static final String[] KEYS = {
            "arrivalRateTps", "workRateCores", "incoming", "pending", "running", "pendingWorkMs", "remainingWorkMs",
            "avgCostMs", "predictedCv", "actualCv", "complexityCv", "longTaskShare", "predictionErrorPct",
            "activeWorkers", "idleWorkers", "idleWhileLoaded", "orphanPending", "meanLoadMs", "maxLoadMs", "minLoadMs",
            "imbalanceCv", "imbalanceGapMs", "stealableGapMs",
            "rateCv", "rateCvExcess", "spikeRatio", "spike", "demandWorkers", "demandSwing", "mismatch", "utilization",
            "lowLoad", "sustainedHigh", "fluctuationScore",
            "controllerUs", "stealDecisionUs", "stealMoveUs", "syncWaitUs", "threadMgmtUs", "transitionUs", "analysisUs",
            "stealAttempts", "steals", "failedSteals", "rejectedSteals", "overheadPct", "windowMs", "periodMs"};

    public double[] toArray() {
        return new double[]{
                arrivalRateTps, workRateCores, incoming, pending, running, pendingWorkMs, remainingWorkMs,
                avgCostMs, predictedCv, actualCv, complexityCv, longTaskShare, predictionErrorPct,
                activeWorkers, idleWorkers, idleWhileLoaded, orphanPending, meanLoadMs, maxLoadMs, minLoadMs,
                imbalanceCv, imbalanceGapMs, stealableGapMs,
                rateCv, rateCvExcess, spikeRatio, spike ? 1 : 0, demandWorkers, demandSwing, mismatch, utilization,
                lowLoad ? 1 : 0, sustainedHigh ? 1 : 0, fluctuationScore,
                controllerUs, stealDecisionUs, stealMoveUs, syncWaitUs, threadMgmtUs, transitionUs, analysisUs,
                stealAttempts, steals, failedSteals, rejectedSteals, overheadPct, windowMs, periodMs};
    }

    /** Index of a key in {@link #KEYS} (-1 if absent). */
    public static int idx(String key) {
        for (int i = 0; i < KEYS.length; i++) if (KEYS[i].equals(key)) return i;
        return -1;
    }

    /** Reads a value from a serialised vector (NaN if missing). */
    public static double get(double[] v, String key) {
        int i = idx(key);
        return v == null || i < 0 || i >= v.length ? Double.NaN : v[i];
    }

    public double totalOverheadUs() {
        return controllerUs + stealDecisionUs + syncWaitUs + threadMgmtUs + transitionUs + analysisUs;
    }
}
