package os.sched.core;

import os.sched.analysis.AdaptiveStrategyController;
import os.sched.analysis.PoolProbe;
import os.sched.analysis.StrategyKind;
import os.sched.analysis.StrategyTransitionManager;
import os.sched.analysis.TaskStats;
import os.sched.trace.Recorder;

/**
 * Mode 6 — AUTO: <b>Workload-Aware Self-Adaptive Multicore Scheduling (WSAMS)</b>.
 *
 * <p>A unified scheduler: it IS the existing work-stealing pool (same worker threads, same per-worker
 * deques, same round-robin submission, same Level-1 controller, same {@link StealPolicy}), with
 * a Workload Analysis Engine on the monitor thread that decides, while the run is in progress, which of
 * the existing mechanisms are switched on:</p>
 *
 * <table>
 *   <tr><th>Strategy</th><th>Level-1 controller</th><th>Idle worker looks for work by</th></tr>
 *   <tr><td>A Fixed Thread Pool</td><td>paused (worker count frozen)</td><td>basic count-based sharing</td></tr>
 *   <tr><td>B Adaptive Thread Pool</td><td>on</td><td>basic count-based sharing</td></tr>
 *   <tr><td>C Hybrid</td><td>on</td><td>intelligent stealing (prediction, ranking, batch, cost-benefit)</td></tr>
 * </table>
 *
 * Nothing is destroyed or re-created on a switch; see {@link StrategyTransitionManager} for the
 * safety argument.
 */
public final class WorkloadAwareScheduler extends StealPool implements PoolProbe, StrategyTransitionManager.Host {
    private volatile StrategyKind strategy;
    private final TaskStats stats = new TaskStats();
    private final AdaptiveStrategyController ctl;

    WorkloadAwareScheduler(SchedulerConfig cfg, CostPredictor predictor, Recorder rec) {
        super(cfg, predictor, rec);
        this.ctl = new AdaptiveStrategyController(cfg, rec, this, this);
        this.strategy = ctl.current();
    }

    @Override
    public void start(long t0Ns, long expectedTasks) {
        ctl.begin(t0Ns);
        super.start(t0Ns, expectedTasks);
    }

    public AdaptiveStrategyController controller() {
        return ctl;
    }

    public StrategyKind strategy() {
        return strategy;
    }

    /** Test hook: switch immediately through the normal transition path. */
    public void forceStrategy(StrategyKind k, String why) {
        ctl.force(k, System.nanoTime(), why);
    }

    // ------------------------------------------------------------------ policy hooks

    @Override
    protected StealKind stealKind() {
        return strategy == StrategyKind.HYBRID ? StealKind.INTELLIGENT : StealKind.BASIC;
    }

    @Override
    protected boolean resizingAllowed() {
        return strategy != StrategyKind.FIXED;
    }

    @Override
    protected void onMonitorTick(long now) {
        ctl.tick(now);
    }

    @Override
    protected void onSubmitted(Task t) {
        stats.onSubmit(t.predictedNs / 1000.0);
    }

    @Override
    protected void onCompleted(Task t, long actualNs) {
        stats.onComplete(actualNs / 1000.0, t.predictedNs / 1000.0);
    }

    @Override
    public void applyStrategy(StrategyKind to) {
        strategy = to;                       // single volatile write: workers / monitor read it next time
        if (to == StrategyKind.HYBRID) wakeAllIdle();
    }

    // ------------------------------------------------------------------ PoolProbe

    @Override public int slotCount() { return slots.length; }
    @Override public int activeTarget() { return activeTarget.get(); }
    @Override public int busyWorkers() { return busy.get(); }
    @Override public boolean workerExecuting(int i) { return slots[i].curTask >= 0; }
    @Override public int workerPending(int i) { return slots[i].dq.size(); }
    @Override public long workerPendingCostNs(int i) { return slots[i].dq.costNs(); }
    @Override public long workerRunningRemainingNs(int i, long now) { return slots[i].runningRemainingNs(now); }
    @Override public long submittedCostNs() { return submittedCostNs.get(); }
    @Override public TaskStats taskStats() { return stats; }
    @Override public int minWorkers() { return cfg.minWorkers; }

    @Override
    public Overhead overhead() {
        Overhead o = new Overhead();
        o.controllerNs = controllerNs.sum();
        o.stealDecisionNs = stealDecisionNs.sum();
        o.stealNs = stealNs.sum();
        o.lockWaitNs = sync.waitNs.sum();
        o.threadCreateNs = threadCreateNs.sum();
        o.stealAttempts = stealAttempts.sum();
        o.steals = steals.sum();
        o.stealRejected = stealRejected.sum();
        o.stealFailedEmpty = stealFailedEmpty.sum();
        o.parks = parks.sum();
        o.unparks = unparks.sum();
        o.threadsCreated = threadsCreated.get();
        o.transitionNs = ctl.transitions().transitionNs.sum();
        o.analysisNs = ctl.analysisNs.sum();
        return o;
    }
}
