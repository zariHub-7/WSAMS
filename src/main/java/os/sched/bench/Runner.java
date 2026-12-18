package os.sched.bench;

import os.sched.core.Calibration;
import os.sched.core.CostPredictor;
import os.sched.core.Pool;
import os.sched.core.SchedulerConfig;
import os.sched.core.Task;
import os.sched.core.TaskSpec;
import os.sched.core.WorkerSlot;
import os.sched.core.WorkloadAwareScheduler;
import os.sched.analysis.AdaptiveStrategyController;
import os.sched.trace.Recorder;
import os.sched.trace.Sample;
import os.sched.workload.Workload;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

/**
 * Executes one workload under one scheduling mode and measures it. The calling thread is the
 * producer: it submits each task at its arrival time, then waits on the pool's completion
 * condition. A watchdog timeout turns a deadlock into a reported failure instead of a hang.
 */
public final class Runner {
    private Runner() {}

    public static final class Run {
        public RunResult result;
        public List<Task> tasks;
        public Pool pool;
    }

    public static RunResult run(Workload wl, SchedulerConfig cfg, Calibration cal) {
        return execute(wl, cfg, cal, Recorder.off(), () -> false).result;
    }

    public static Run execute(Workload wl, SchedulerConfig cfg, Calibration cal, Recorder rec, BooleanSupplier cancelled) {
        cfg = cfg.copy();
        cfg.validate();
        int n = wl.tasks.size();
        List<Task> tasks = new ArrayList<>(n);
        for (TaskSpec s : wl.tasks) tasks.add(new Task(s));

        CostPredictor predictor = new CostPredictor(cal, cfg.learn && cfg.mode.adaptive());
        Pool pool = Pool.create(cfg, predictor, rec);

        double rssStart = SystemStats.rssMb();
        long gcT0 = SystemStats.gcTimeMs(), gcN0 = SystemStats.gcCount();
        long cpu0 = SystemStats.processCpuNs();
        long t0 = System.nanoTime();
        rec.setT0(t0);
        pool.start(t0, n);

        boolean cancel = false;
        for (Task t : tasks) {
            if (t.spec.arrivalMs() > 0) {
                long target = t0 + (long) (t.spec.arrivalMs() * 1e6);
                long now;
                while ((now = System.nanoTime()) < target) {
                    long rem = target - now;
                    if (rem > 200_000) LockSupport.parkNanos(rem - 100_000);
                    else Thread.onSpinWait();
                }
                if (cancelled.getAsBoolean()) { cancel = true; break; }
            }
            pool.submit(t);
        }
        long timeoutMs = cancel ? 0 : Math.max(60_000, (long) (wl.predictedTotalUs / 1000 * 10));
        boolean ok = !cancel && pool.awaitCompletion(timeoutMs);
        long tEnd = System.nanoTime();
        long lastEnd = 0;
        for (Task t : tasks) lastEnd = Math.max(lastEnd, t.endNs);
        if (ok) tEnd = lastEnd;
        long cpu1 = SystemStats.processCpuNs();

        // snapshot per-worker active time at completion (before shutdown adds join time)
        int slots = pool.slots.length;
        double[] activeMs = new double[slots];
        for (int i = 0; i < slots; i++) activeMs[i] = activeNsAt(pool.slots[i], tEnd) / 1e6;

        int stuck = pool.shutdown();

        RunResult r = new RunResult();
        r.mode = cfg.mode;
        r.scenario = wl.scenario.id;
        r.tasks = n;
        r.workerSlots = slots;
        r.cores = SystemStats.cores();
        r.timedOut = !ok && !cancel;
        r.stuckThreads = stuck;

        double wallMs = (tEnd - t0) / 1e6;
        double busyMs = 0, activeTot = 0;
        r.wBusyMs = new double[slots];
        r.wActiveMs = activeMs;
        r.wAssignedMs = new double[slots];
        r.wExecutedMs = new double[slots];
        r.wCompleted = new long[slots];
        r.wStolenIn = new long[slots];
        r.wStolenOut = new long[slots];
        for (int i = 0; i < slots; i++) {
            WorkerSlot s = pool.slots[i];
            r.wBusyMs[i] = s.busyNs / 1e6;
            busyMs += r.wBusyMs[i];
            activeTot += activeMs[i];
            r.wAssignedMs[i] = s.assignedPredNs.get() / 1e6;
            r.wExecutedMs[i] = s.executedPredNs / 1e6;
            r.wCompleted[i] = s.completed;
            r.wStolenIn[i] = s.stolenIn.get();
            r.wStolenOut[i] = s.stolenOut.get();
        }

        long missing = 0, dup = 0, sum = 0;
        double[] waits = new double[n];
        double turn = 0, maxTurn = 0;
        int done = 0;
        for (Task t : tasks) {
            int c = t.execCount.get();
            if (c == 0) missing++;
            if (c > 1) dup += c - 1;
            if (t.endNs > 0) {
                waits[done++] = (t.startNs - t.submitNs) / 1e6;
                double tt = (t.endNs - t.submitNs) / 1e6;
                turn += tt;
                if (tt > maxTurn) maxTurn = tt;
                sum += t.checksum;
            }
        }
        double[] w = Arrays.copyOf(waits, done);
        Arrays.sort(w);
        double avgWait = 0;
        for (double x : w) avgWait += x;
        avgWait = done == 0 ? 0 : avgWait / done;

        List<Sample> samples = rec.samples();
        r.samples = samples;
        double sysAvg = 0, actAvg = 0;
        int ns = 0;
        for (Sample s : samples) { if (s.tUs > 0) { sysAvg += s.sysCpuPct; actAvg += s.active; ns++; } }
        sysAvg = ns == 0 ? 0 : sysAvg / ns;
        actAvg = ns == 0 ? pool.activeTarget() : actAvg / ns;

        double lockWaitMs = pool.sync.waitNs.sum() / 1e6;
        double stealMs = pool.stealNs.sum() / 1e6;
        int created = pool.threadsCreated.get();
        double cores = r.cores;

        r.put("wallMs", wallMs)
         .put("throughputTps", done / Math.max(1e-9, wallMs / 1000))
         .put("cpuUtilPct", cpu1 >= 0 && cpu0 >= 0 ? 100.0 * (cpu1 - cpu0) / (wallMs * 1e6 * cores) : Double.NaN)
         .put("systemCpuPct", sysAvg)
         .put("workerUtilPct", activeTot > 0 ? 100 * busyMs / activeTot : 0)
         .put("busyMs", busyMs)
         .put("activeWorkerMs", activeTot)
         .put("idleMs", Math.max(0, activeTot - busyMs))
         .put("parallelism", busyMs / Math.max(1e-9, wallMs))
         .put("avgWaitMs", avgWait)
         .put("p95WaitMs", w.length == 0 ? 0 : w[Math.min(w.length - 1, (int) (w.length * 0.95))])
         .put("avgTurnaroundMs", done == 0 ? 0 : turn / done)
         .put("stealAttempts", pool.stealAttempts.sum())
         .put("steals", pool.steals.sum())
         .put("tasksStolen", pool.tasksStolen.sum())
         .put("stealRejected", pool.stealRejected.sum())
         .put("stealFailedEmpty", pool.stealFailedEmpty.sum())
         .put("stealMs", stealMs)
         .put("stealOverheadEstimateUs", pool.stealOverheadEstimateUs())
         .put("lockAcquisitions", pool.sync.acquisitions.sum())
         .put("lockContended", pool.sync.contended.sum())
         .put("lockWaitMs", lockWaitMs)
         .put("syncOverheadMs", lockWaitMs + stealMs)
         .put("syncOverheadPct", busyMs > 0 ? 100 * (lockWaitMs + stealMs) / busyMs : 0)
         .put("threadsCreated", created)
         .put("threadCreateMs", pool.threadCreateNs.sum() / 1e6)
         .put("threadCreateAvgUs", created == 0 ? 0 : pool.threadCreateNs.sum() / 1e3 / created)
         .put("parks", pool.parks.sum())
         .put("unparks", pool.unparks.sum())
         .put("retires", pool.retires.sum())
         .put("resizesUp", pool.resizesUp.get())
         .put("resizesDown", pool.resizesDown.get())
         .put("cpuGuardBlocks", pool.guardBlocks.get())
         .put("avgActiveWorkers", actAvg)
         .put("peakActiveWorkers", pool.peakActive)
         .put("rssStartMb", rssStart)
         .put("peakRssMb", Math.max(pool.peakRssMb, rssStart))
         .put("rssGrowthMb", Math.max(0, pool.peakRssMb - rssStart))
         .put("peakHeapMb", pool.peakHeapMb)
         .put("gcMs", SystemStats.gcTimeMs() - gcT0)
         .put("gcCount", SystemStats.gcCount() - gcN0)
         .put("predictionMapePct", predictor.mapePct())
         .put("duplicates", dup + pool.duplicates.sum())
         .put("missing", missing)
         .put("taskErrors", pool.taskErrors.sum())
         .put("checksum", (double) (sum & 0xFFFFFFFFFFFFL));

        // ---- response latency and scheduling-decision overhead (all modes) ----
        double controllerMs = pool.controllerNs.sum() / 1e6, stealDecMs = pool.stealDecisionNs.sum() / 1e6;
        double analysisMs = 0, analysisCpuMs = 0, transitionUs = 0;
        double[] inStrategy = new double[3];
        double transitions = 0, rejects = 0, holds = 0, analyses = 0;
        if (pool instanceof WorkloadAwareScheduler ws) {
            AdaptiveStrategyController c = ws.controller();
            analysisMs = c.analysisNs.sum() / 1e6;
            analysisCpuMs = c.analysisCpuNs.sum() / 1e6;
            transitionUs = c.transitions().transitionNs.sum() / 1e3;
            transitions = c.transitions().transitions.sum();
            rejects = c.rejects.sum();
            holds = c.holds.sum();
            analyses = c.analyses.sum();
            long endUs = (tEnd - t0) / 1000;
            inStrategy = c.timeInStrategyMs(endUs);
            r.strategySegments = c.segments(endUs);
        }
        r.put("maxWaitMs", w.length == 0 ? 0 : w[w.length - 1])
         .put("avgResponseMs", done == 0 ? 0 : turn / done)
         .put("maxResponseMs", maxTurn)
         .put("controllerMs", controllerMs)
         .put("stealDecisionMs", stealDecMs)
         .put("analysisMs", analysisMs)
         .put("analysisCpuMs", analysisCpuMs)
         .put("analyses", analyses)
         .put("transitionOverheadUs", transitionUs)
         .put("schedDecisionMs", controllerMs + stealDecMs + analysisMs + transitionUs / 1000)
         .put("schedDecisionPct", busyMs > 0 ? 100 * (controllerMs + stealDecMs + analysisMs + transitionUs / 1000) / busyMs : 0)
         .put("strategyTransitions", transitions)
         .put("strategyRejects", rejects)
         .put("strategyHolds", holds)
         .put("timeFixedMs", inStrategy[0])
         .put("timeAdaptiveMs", inStrategy[1])
         .put("timeHybridMs", inStrategy[2]);

        Run run = new Run();
        run.result = r;
        run.tasks = tasks;
        run.pool = pool;
        return run;
    }

    private static long activeNsAt(WorkerSlot s, long tEnd) {
        return s.activeNsAt(tEnd);
    }
}
