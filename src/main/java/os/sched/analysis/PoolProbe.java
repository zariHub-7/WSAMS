package os.sched.analysis;

/**
 * Read-only view of a running pool used by the {@link WorkloadAnalyzer}. Every method is a lock-free
 * read of an atomic or volatile field, so one analysis costs O(workers) memory reads and never
 * blocks a worker. Values are racy snapshots (hints), which is acceptable for classification.
 *
 * <p>The interface also lets the tests drive the analyzer with synthetic workloads.</p>
 */
public interface PoolProbe {
    int slotCount();

    /** Controller's active-worker target; active workers are the prefix [0, activeTarget). */
    int activeTarget();

    int busyWorkers();

    boolean workerExecuting(int i);

    int workerPending(int i);

    long workerPendingCostNs(int i);

    /** Predicted remaining time of the task worker i is running (0 if idle). */
    long workerRunningRemainingNs(int i, long now);

    /** Cumulative predicted cost of every submitted task. */
    long submittedCostNs();

    TaskStats taskStats();

    /** Cumulative overhead counters. */
    Overhead overhead();

    /** Current measured fixed cost of one intelligent steal (µs). */
    double stealOverheadEstimateUs();

    int minWorkers();

    /** Cumulative overhead counters, all in ns unless named otherwise. */
    final class Overhead {
        public long controllerNs, stealDecisionNs, stealNs, lockWaitNs, threadCreateNs;
        public long stealAttempts, steals, stealRejected, stealFailedEmpty, parks, unparks, threadsCreated;
        public long transitionNs, analysisNs;
    }
}
