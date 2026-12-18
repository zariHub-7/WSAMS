package os.sched.analysis;

/**
 * Classification of the current workload, produced by {@link StrategySelector#classify}. The categories
 * are NOT mutually exclusive: a workload can be fluctuating and uneven at the same time, and the
 * recommended strategy is derived from the combination.
 */
public final class WorkloadProfile {
    /** No pending, running or arriving work. */
    public boolean idle;
    /** Worker loads are significantly uneven (or will be: high cost variation with queued work, or idle workers starving). */
    public boolean uneven;
    /** Arrival rate / needed worker count changes significantly over the window. */
    public boolean fluctuating;
    /** Workers are well utilised (≥ fixedMinUtil). */
    public boolean wellUtilised;
    /** Low workload period. */
    public boolean lowLoad;

    // which signals made "uneven" true (for the explanation)
    public boolean measuredImbalance, complexityRisk, starving;
    /** Imbalance CV smoothed across analyses (hysteresis input). */
    public double imbalanceSmoothed;

    public StrategyKind recommended;
    public String label;
    /** Human-readable explanation built from the measured values. */
    public String reason;
}
