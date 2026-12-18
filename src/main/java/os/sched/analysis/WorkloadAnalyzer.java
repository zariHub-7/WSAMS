package os.sched.analysis;

import os.sched.core.SchedulerConfig;

/**
 * Level 1 of WSAMS — <b>workload intelligence</b>. Called on the monitor thread every
 * {@code autoAnalysisMs}; turns raw pool counters into {@link WorkloadMetrics} over a rolling window
 * of {@code autoWindow} periods.
 *
 * <h3>Cost</h3>
 * One call reads O(workers) atomics, differences two cumulative {@link TaskStats} snapshots and
 * updates fixed-size ring buffers: O(workers + window + 32) arithmetic, no locks, no allocation
 * proportional to the number of tasks. Its own duration is measured and reported as
 * {@code analysisUs}.
 *
 * <h3>Metrics (see docs/WSAMS.md for the formulas)</h3>
 * <ul>
 *   <li>Volume: arrival rate, work rate (predicted core-seconds per second), pending/running, remaining work.</li>
 *   <li>Complexity: mean cost, CV of predicted and of measured costs, long-task work share.</li>
 *   <li>Imbalance: per-worker estimated remaining load L_i = pending cost + running remainder;
 *       CV(L) over active workers (0 when the mean is ≈ 0), max − mean gap, idle-while-loaded workers.</li>
 *   <li>Fluctuation: CV of per-period arrival counts minus Poisson noise 1/√n̄, spike ratio against a slow
 *       baseline, swing of the needed worker count, mismatch between needed and active workers.</li>
 *   <li>Overhead: controller, stealing-decision, lock-wait, thread-management, transition and analysis time.</li>
 * </ul>
 */
public final class WorkloadAnalyzer {
    private final PoolProbe p;
    private final SchedulerConfig cfg;
    private final int W;

    // ring buffers, one entry per analysis period
    private final double[] periodMs, inCountR, demandR, utilR;
    private final TaskStats.Snapshot[] statsR;
    private int filled, head;

    private long lastNs = -1;
    private long lastSubCost;
    private TaskStats.Snapshot lastStats;
    private PoolProbe.Overhead lastOv;
    private double baselineRate = -1, demandEwma = -1;
    private WorkloadMetrics last;

    public WorkloadAnalyzer(PoolProbe probe, SchedulerConfig cfg) {
        this.p = probe;
        this.cfg = cfg;
        this.W = Math.max(2, cfg.autoWindow);
        periodMs = new double[W];
        inCountR = new double[W];
        demandR = new double[W];
        utilR = new double[W];
        statsR = new TaskStats.Snapshot[W];
    }

    /** Sets the time origin (run start). */
    public void begin(long t0Ns) {
        lastNs = t0Ns;
        lastSubCost = p.submittedCostNs();
        lastStats = p.taskStats().snapshot();
        lastOv = p.overhead();
    }

    public WorkloadMetrics last() {
        return last;
    }

    public WorkloadMetrics analyze(long now, long t0Ns) {
        if (lastNs < 0) begin(t0Ns);
        long dtNs = now - lastNs;
        if (dtNs <= 0 && last != null) return last;
        dtNs = Math.max(1, dtNs);
        double dtMs = dtNs / 1e6;
        WorkloadMetrics m = new WorkloadMetrics();
        m.tUs = (now - t0Ns) / 1000;

        // ---------------------------------------------------------------- per-period deltas
        long subCost = p.submittedCostNs();
        double workIn = subCost - lastSubCost;
        lastSubCost = subCost;
        TaskStats.Snapshot st = p.taskStats().snapshot();
        TaskStats.Snapshot d = st.minus(lastStats);
        lastStats = st;
        PoolProbe.Overhead ov = p.overhead();
        PoolProbe.Overhead od = diff(ov, lastOv);
        lastOv = ov;
        lastNs = now;

        // ---------------------------------------------------------------- C. imbalance (also gives volume)
        int slots = p.slotCount();
        int active = Math.max(0, Math.min(slots, p.activeTarget()));
        double[] loads = new double[slots];
        int pending = 0, running = 0, idle = 0, orphan = 0;
        double pendingNs = 0, remainingNs = 0, sum = 0, sumSq = 0, max = 0, min = Double.MAX_VALUE;
        double maxPendingNs = 0;
        for (int i = 0; i < slots; i++) {
            int q = p.workerPending(i);
            long qc = p.workerPendingCostNs(i);
            long rr = p.workerRunningRemainingNs(i, now);
            boolean exec = p.workerExecuting(i);
            pending += q;
            pendingNs += qc;
            remainingNs += qc + rr;
            if (exec) running++;
            double L = (qc + rr) / 1e6;
            loads[i] = L;
            if (i >= active) { orphan += q; continue; }
            sum += L;
            sumSq += L * L;
            if (L > max) max = L;
            if (L < min) min = L;
            if (!exec && q == 0) idle++;
            if (qc > maxPendingNs) maxPendingNs = qc;
        }
        if (active == 0) min = 0;
        double mean = active > 0 ? sum / active : 0;
        double var = active > 0 ? Math.max(0, sumSq / active - mean * mean) : 0;
        m.activeWorkers = active;
        m.idleWorkers = idle;
        m.orphanPending = orphan;
        m.meanLoadMs = mean;
        m.maxLoadMs = max;
        m.minLoadMs = min;
        m.imbalanceCv = mean > 1e-6 ? Math.sqrt(var) / mean : 0;      // zero-average safe
        m.imbalanceGapMs = Math.max(0, max - mean);
        double stealable = 0;
        for (int i = 0; i < active; i++)
            stealable = Math.max(stealable, Math.min(p.workerPendingCostNs(i) / 1e6, Math.max(0, loads[i] - mean)));
        m.stealableGapMs = stealable;
        m.workerLoadMs = loads;
        m.pending = pending;
        m.running = running;
        m.pendingWorkMs = pendingNs / 1e6;
        m.remainingWorkMs = remainingNs / 1e6;
        m.incoming = (int) d.inCount;

        // ---------------------------------------------------------------- ring buffers
        double busyFrac = active > 0 ? Math.min(1.0, p.busyWorkers() / (double) active) : 0;
        double workRateNow = workIn / dtNs;                               // cores
        int cur = head;
        periodMs[cur] = dtMs;
        inCountR[cur] = d.inCount;
        utilR[cur] = busyFrac;
        statsR[cur] = d;
        head = (head + 1) % W;
        if (filled < W) filled++;

        double winMs = 0, cntSum = 0, cntSq = 0, uSum = 0;
        TaskStats.Snapshot agg = new TaskStats.Snapshot();
        for (int k = 0; k < filled; k++) {
            winMs += periodMs[k];
            cntSum += inCountR[k];
            cntSq += inCountR[k] * inCountR[k];
            uSum += utilR[k];
            statsR[k].addTo(agg);
        }
        m.windowMs = winMs;
        m.periodMs = dtMs;

        // ---------------------------------------------------------------- A. volume
        m.arrivalRateTps = winMs > 0 ? agg.inCount / (winMs / 1000) : 0;
        double winWorkNs = agg.inSumUs * 1000;
        m.workRateCores = winMs > 0 ? winWorkNs / (winMs * 1e6) : 0;

        // needed workers: the Level-1 controller's formula, evaluated by the engine itself (with the
        // window arrival rate) so it is available even while the controller is paused (Fixed strategy)
        // (the instantaneous busy count is left out and the result is smoothed: both only add noise here)
        int busyNow = p.busyWorkers();
        double demandNow = Math.max(remainingNs / (cfg.scaleUpBacklogMs * 1e6), m.workRateCores / cfg.targetUtilization);
        demandNow = Math.min(demandNow, busyNow + pending);
        demandNow = Math.max(p.minWorkers(), Math.min(slots, demandNow));
        demandEwma = demandEwma < 0 ? demandNow : 0.6 * demandEwma + 0.4 * demandNow;
        double demand = demandEwma;
        demandR[cur] = demand;
        double dMin = Double.MAX_VALUE, dMax = 0;
        for (int k = 0; k < filled; k++) { dMin = Math.min(dMin, demandR[k]); dMax = Math.max(dMax, demandR[k]); }

        // ---------------------------------------------------------------- B. complexity
        m.avgCostMs = agg.inCount > 0 ? agg.inSumUs / agg.inCount / 1000
                : agg.outCount > 0 ? agg.outSumUs / agg.outCount / 1000 : 0;
        m.predictedCv = cv(agg.inCount, agg.inSumUs, agg.inSumSqUs);
        m.actualCv = cv(agg.outCount, agg.outSumUs, agg.outSumSqUs);
        m.complexityCv = Math.max(m.predictedCv, m.actualCv);
        m.predictionErrorPct = agg.outCount > 0 ? agg.outAbsErrPct / agg.outCount : 0;
        if (agg.inCount > 0 && agg.inSumUs > 0) {
            double meanUs = agg.inSumUs / agg.inCount, longWork = 0, allWork = 0;
            for (int b = 0; b < TaskStats.BUCKETS; b++) {
                if (agg.inHist[b] == 0) continue;
                double lo = (double) (1L << b);                     // bucket lower bound (µs)
                double w = agg.inHist[b] * 1.5 * lo;               // × bucket midpoint
                allWork += w;
                if (lo >= 4 * meanUs) longWork += w;
            }
            m.longTaskShare = allWork > 0 ? longWork / allWork : 0;
        }

        // idle-while-loaded: idle workers while some worker holds pending work worth ≥ 2 average tasks
        double substantial = Math.max(cfg.imbalanceMinTasks * m.avgCostMs, 0.5) * 1e6;
        m.idleWhileLoaded = maxPendingNs >= substantial ? idle : 0;

        // ---------------------------------------------------------------- D. fluctuation
        int n = filled;
        double cMean = cntSum / n;
        double cVar = Math.max(0, cntSq / n - cMean * cMean);
        m.rateCv = cMean > 0 ? Math.sqrt(cVar) / cMean : 0;
        double noise = cMean > 0 ? 1.0 / Math.sqrt(cMean) : 0;            // Poisson: CV of counts = 1/√mean
        m.rateCvExcess = n >= 3 ? Math.max(0, m.rateCv - noise) : 0;
        if (baselineRate < 0) baselineRate = workRateNow;
        m.spikeRatio = workRateNow / Math.max(baselineRate, 0.05);
        m.spike = n >= 2 && d.inCount >= 3 && workRateNow >= cfg.spikeFactor * Math.max(baselineRate, 0.1)
                && workRateNow >= 0.5;
        double alpha = Math.min(1.0, dtMs / 250.0);                        // ≈250 ms time constant
        baselineRate = (1 - alpha) * baselineRate + alpha * workRateNow;
        m.demandWorkers = demand;
        m.demandSwing = slots > 0 ? (dMax - dMin) / slots : 0;
        double recentDemand = 0;
        int rk = Math.min(3, n);
        for (int k = 1; k <= rk; k++) recentDemand += demandR[(head - k + W) % W];
        recentDemand /= rk;
        m.mismatch = Math.abs(recentDemand - active) / Math.max(1, active);
        m.utilization = uSum / n;
        m.lowLoad = m.utilization < cfg.lowLoadUtil && m.workRateCores < 0.25 * Math.max(1, active) && pending == 0;
        m.sustainedHigh = m.utilization >= 0.9 && pending > active;
        m.scoreRateCv = clamp(m.rateCvExcess / cfg.fluctCvHigh);
        m.scoreSwing = clamp(m.demandSwing / cfg.fluctSwingHigh);
        m.scoreMismatch = n >= 3 ? clamp(m.mismatch / cfg.resizeMismatch) : 0;
        m.fluctuationScore = Math.max(Math.max(m.scoreRateCv, m.spike ? 1 : 0), Math.max(m.scoreSwing, m.scoreMismatch));

        // ---------------------------------------------------------------- E. overhead (this period)
        m.controllerUs = od.controllerNs / 1000.0;
        m.stealDecisionUs = od.stealDecisionNs / 1000.0;
        m.stealMoveUs = od.stealNs / 1000.0;
        m.syncWaitUs = od.lockWaitNs / 1000.0;
        m.threadMgmtUs = od.threadCreateNs / 1000.0;
        m.transitionUs = od.transitionNs / 1000.0;
        m.analysisUs = od.analysisNs / 1000.0;
        m.stealAttempts = od.stealAttempts;
        m.steals = od.steals;
        m.failedSteals = od.stealFailedEmpty;
        m.rejectedSteals = od.stealRejected;
        m.parks = od.parks;
        m.unparks = od.unparks;
        m.overheadPct = 100.0 * m.totalOverheadUs() / Math.max(1e-9, Math.max(1, active) * dtMs * 1000);
        m.stealOverheadEstUs = p.stealOverheadEstimateUs();
        last = m;
        return m;
    }

    static double cv(long n, double sum, double sumSq) {
        if (n < 3 || sum <= 0) return 0;
        double mean = sum / n;
        double var = Math.max(0, sumSq / n - mean * mean);
        return Math.sqrt(var) / mean;
    }

    private static double clamp(double v) {
        return Double.isNaN(v) ? 0 : Math.max(0, Math.min(1, v));
    }

    private static PoolProbe.Overhead diff(PoolProbe.Overhead a, PoolProbe.Overhead b) {
        PoolProbe.Overhead d = new PoolProbe.Overhead();
        d.controllerNs = a.controllerNs - b.controllerNs;
        d.stealDecisionNs = a.stealDecisionNs - b.stealDecisionNs;
        d.stealNs = a.stealNs - b.stealNs;
        d.lockWaitNs = a.lockWaitNs - b.lockWaitNs;
        d.threadCreateNs = a.threadCreateNs - b.threadCreateNs;
        d.stealAttempts = a.stealAttempts - b.stealAttempts;
        d.steals = a.steals - b.steals;
        d.stealRejected = a.stealRejected - b.stealRejected;
        d.stealFailedEmpty = a.stealFailedEmpty - b.stealFailedEmpty;
        d.parks = a.parks - b.parks;
        d.unparks = a.unparks - b.unparks;
        d.threadsCreated = a.threadsCreated - b.threadsCreated;
        d.transitionNs = a.transitionNs - b.transitionNs;
        d.analysisNs = a.analysisNs - b.analysisNs;
        return d;
    }
}
