package os.sched.core;

import os.sched.bench.SystemStats;
import os.sched.trace.Event;
import os.sched.trace.Recorder;
import os.sched.trace.Sample;

import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.LockSupport;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Common machinery for every scheduling mode:
 * <ul>
 *   <li>worker slots and thread lifecycle (create → active ⇄ parked → retired → re-created),</li>
 *   <li>task execution with exactly-once checking and timing,</li>
 *   <li>completion tracking (producer waits on a condition variable),</li>
 *   <li>a monitor thread that samples metrics and, in adaptive modes, runs the Level-1
 *       controller that resizes the active worker set.</li>
 * </ul>
 *
 * Active workers always form the prefix [0, activeTarget) of the slot array, which makes the
 * resizing protocol simple: growing activates slots from the end of the prefix, shrinking parks
 * the highest-numbered workers once they run out of their own work.
 */
public abstract class Pool {
    public final SchedulerConfig cfg;
    public final Mode mode;
    public final WorkerSlot[] slots;
    public final Recorder rec;
    public final CostPredictor predictor;
    public final SyncStats sync = new SyncStats();

    protected final AtomicInteger activeTarget = new AtomicInteger();
    protected final AtomicInteger busy = new AtomicInteger();
    protected final AtomicLong completed = new AtomicLong();
    private volatile long expected = Long.MAX_VALUE;
    private final ReentrantLock doneLock = new ReentrantLock();
    private final Condition doneCond = doneLock.newCondition();
    protected volatile boolean stop;
    private Thread monitor;
    protected long t0Ns;

    // ---- counters (read by the runner after the run) ----
    public final LongAdder stealAttempts = new LongAdder();
    public final LongAdder steals = new LongAdder();
    public final LongAdder tasksStolen = new LongAdder();
    public final LongAdder stealRejected = new LongAdder();
    public final LongAdder stealFailedEmpty = new LongAdder();
    public final LongAdder stealNs = new LongAdder();
    public final LongAdder duplicates = new LongAdder();
    public final LongAdder taskErrors = new LongAdder();
    public final AtomicInteger threadsCreated = new AtomicInteger();
    public final LongAdder threadCreateNs = new LongAdder();
    public final LongAdder parks = new LongAdder();
    public final LongAdder unparks = new LongAdder();
    public final LongAdder retires = new LongAdder();
    public final AtomicInteger resizesUp = new AtomicInteger();
    public final AtomicInteger resizesDown = new AtomicInteger();
    public final AtomicInteger guardBlocks = new AtomicInteger();
    /** Time spent in Level-1 controller ticks (scheduling-decision overhead). */
    public final LongAdder controllerNs = new LongAdder();
    /** Time idle workers spent searching for / deciding on / moving work (all stealing modes). */
    public final LongAdder stealDecisionNs = new LongAdder();
    protected final AtomicLong submittedCostNs = new AtomicLong();
    public volatile double peakRssMb, peakHeapMb;
    public volatile int peakActive;
    protected volatile double lastSysCpu, lastProcCpu;

    // ---- controller state (monitor thread only) ----
    private double rateEwma = -1, idleEwma = 0;
    private long lastSubmittedCost, lastTickNs, lastUpNs, lastChangeNs, lastGuardLogNs;

    protected Pool(SchedulerConfig cfg, CostPredictor predictor, Recorder rec) {
        cfg.validate();
        this.cfg = cfg;
        this.mode = cfg.mode;
        this.predictor = predictor;
        this.rec = rec;
        this.slots = new WorkerSlot[cfg.slots()];
        for (int i = 0; i < slots.length; i++) slots[i] = new WorkerSlot(i, sync);
    }

    public static Pool create(SchedulerConfig cfg, CostPredictor predictor, Recorder rec) {
        if (cfg.mode == Mode.AUTO) return new WorkloadAwareScheduler(cfg, predictor, rec);
        return cfg.mode.perWorkerQueues() ? new StealPool(cfg, predictor, rec) : new CentralPool(cfg, predictor, rec);
    }

    // ------------------------------------------------------------------ public API

    /** Starts the initial workers and the monitor. {@code t0Ns} is the run's time origin. */
    public void start(long t0Ns, long expectedTasks) {
        this.t0Ns = t0Ns;
        this.expected = expectedTasks;
        this.lastTickNs = t0Ns;
        this.lastChangeNs = t0Ns;
        int initial = resizes() ? cfg.minWorkers : slots.length;
        activeTarget.set(initial);
        peakActive = initial;
        if (rec.on()) {
            Event e = new Event(rec.nowUs(), Event.Type.NOTE);
            e.text = String.format(Locale.ROOT, "%s started with %d of %d worker slot%s active%s.", mode.label, initial,
                    slots.length, slots.length == 1 ? "" : "s",
                    resizes() ? " (controller grows/shrinks between " + cfg.minWorkers + " and " + slots.length + ")" : "");
            rec.add(e);
        }
        for (int i = 0; i < initial; i++) activate(i);
        monitor = new Thread(this::monitorLoop, "sched-monitor");
        monitor.setDaemon(true);
        monitor.start();
    }

    /** Thread-safe submission (called by the producer thread). */
    public abstract void submit(Task t);

    /** Blocks until all expected tasks completed; false on timeout. */
    public boolean awaitCompletion(long timeoutMs) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        doneLock.lock();
        try {
            while (completed.get() < expected) {
                long rem = deadline - System.nanoTime();
                if (rem <= 0) return false;
                try {
                    doneCond.awaitNanos(rem);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return true;
        } finally {
            doneLock.unlock();
        }
    }

    /** Stops all threads and joins them. Safe to call more than once. Returns threads that failed to stop. */
    public int shutdown() {
        stop = true;
        onStop();
        for (WorkerSlot s : slots) {
            s.sleepLock.lock();
            try { s.wakeEpoch.incrementAndGet(); s.sleepCond.signalAll(); } finally { s.sleepLock.unlock(); }
        }
        int stuck = 0;
        for (WorkerSlot s : slots) {
            Thread t = s.thread;
            if (t != null) {
                try { t.join(5000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                if (t.isAlive()) stuck++;
            }
        }
        if (monitor != null) {
            try { monitor.join(5000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            if (monitor.isAlive()) stuck++;
        }
        return stuck;
    }

    public long completedCount() { return completed.get(); }
    public long submittedCostNs() { return submittedCostNs.get(); }
    public int activeTarget() { return activeTarget.get(); }
    public abstract int pendingCount();
    public abstract long pendingCostNs();
    public double stealOverheadEstimateUs() { return 0; }

    // ------------------------------------------------------------------ hooks

    protected abstract void runLoop(WorkerSlot s);
    protected void onStop() {}
    protected void onDeactivate(int from, int to) {}
    protected boolean canRetire(WorkerSlot s) { return true; }
    /** Monitor-thread hook, called every tick after the Level-1 controller (WSAMS analysis runs here). */
    protected void onMonitorTick(long now) {}
    /** Whether the Level-1 controller may act right now (AUTO pauses it in the Fixed strategy). */
    protected boolean resizingAllowed() { return true; }
    /** Submission / completion hooks (AUTO feeds its workload statistics from them). */
    protected void onSubmitted(Task t) {}
    protected void onCompleted(Task t, long actualNs) {}

    /** True if this pool runs the Level-1 adaptive controller at all. */
    public final boolean resizes() {
        return mode.adaptive() && cfg.poolResizing;
    }

    public int busyCount() { return busy.get(); }

    // ------------------------------------------------------------------ thread lifecycle

    private void workerMain(WorkerSlot s) {
        long started = System.nanoTime();
        long latency = started - s.createNs;
        threadCreateNs.add(latency);
        s.activeSinceNs = started;
        if (rec.on()) {
            Event e = new Event(rec.us(started), Event.Type.CREATE);
            e.worker = s.id;
            e.a = latency / 1000.0;
            e.text = String.format(Locale.ROOT, "Thread for worker %d created and running after %.0f µs (new OS thread).", s.id, e.a);
            rec.add(e);
        }
        try {
            runLoop(s);
        } finally {
            if (s.activeSinceNs >= 0) {
                s.activeNs += System.nanoTime() - s.activeSinceNs;
                s.activeSinceNs = -1;
            }
        }
    }

    /** Activates slot i: wakes a parked thread (reuse) or creates a new one. Monitor/start thread only. */
    protected void activate(int i) {
        WorkerSlot s = slots[i];
        boolean respawn;
        s.sleepLock.lock();
        try {
            respawn = s.state == WorkerState.NOT_STARTED || s.state == WorkerState.RETIRED;
            if (!respawn) { s.wakeEpoch.incrementAndGet(); s.sleepCond.signalAll(); }
        } finally {
            s.sleepLock.unlock();
        }
        if (respawn) spawn(s);
    }

    private void spawn(WorkerSlot s) {
        Thread old = s.thread;
        if (old != null) {
            boolean interrupted = false;
            while (true) {
                try { old.join(); break; } catch (InterruptedException e) { interrupted = true; }
            }
            if (interrupted) Thread.currentThread().interrupt();
        }
        s.state = WorkerState.IDLE;
        threadsCreated.incrementAndGet();
        s.createNs = System.nanoTime();
        Thread t = new Thread(() -> workerMain(s), "sched-" + mode.id + "-w" + s.id);
        t.setDaemon(true);
        s.thread = t;
        t.start();
    }

    /**
     * Parks the calling worker until reactivated. Returns false if the thread should exit
     * (retired after {@code retireAfterMs}, or pool stopping).
     */
    protected boolean park(WorkerSlot s) {
        long now = System.nanoTime();
        if (s.activeSinceNs >= 0) { s.activeNs += now - s.activeSinceNs; s.activeSinceNs = -1; }
        s.state = WorkerState.PARKED;
        parks.increment();
        if (rec.on()) {
            Event e = new Event(rec.us(now), Event.Type.STATE);
            e.worker = s.id;
            e.state = "parked";
            e.text = String.format(Locale.ROOT, "Worker %d parked: the controller's target is %d active worker%s. The thread blocks on its condition variable and uses no CPU.",
                    s.id, activeTarget.get(), activeTarget.get() == 1 ? "" : "s");
            rec.add(e);
        }
        long retireNs = ms(cfg.retireAfterMs);
        long deadline = now + retireNs;
        s.sleepLock.lock();
        try {
            while (true) {
                if (stop) return false;
                if (s.id < activeTarget.get()) break;
                long rem = deadline - System.nanoTime();
                if (rem <= 0) {
                    if (canRetire(s)) {
                        s.state = WorkerState.RETIRED;
                        retires.increment();
                        if (rec.on()) {
                            Event e = rec.add(Event.Type.RETIRE, s.id, String.format(Locale.ROOT,
                                    "Worker %d was parked for %.0f ms without demand; its thread exits to release resources. The slot stays and a new thread is created if load returns.",
                                    s.id, cfg.retireAfterMs));
                            e.state = "retired";
                        }
                        return false;
                    }
                    deadline = System.nanoTime() + retireNs;
                    continue;
                }
                try {
                    s.sleepCond.awaitNanos(rem);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        } finally {
            s.sleepLock.unlock();
        }
        s.activeSinceNs = System.nanoTime();
        s.state = WorkerState.IDLE;
        unparks.increment();
        if (rec.on()) {
            Event e = rec.add(Event.Type.STATE, s.id, String.format(Locale.ROOT,
                    "Worker %d reactivated: its parked thread is reused (no thread-creation cost).", s.id));
            e.state = "active";
        }
        return true;
    }

    /** Wakes a worker that is sleeping while idle (no-op if it is not sleeping). */
    protected void wake(WorkerSlot s) {
        if (!s.sleeping) return;
        s.sleepLock.lock();
        try { s.wakeEpoch.incrementAndGet(); s.sleepCond.signalAll(); } finally { s.sleepLock.unlock(); }
    }

    /**
     * Idle wait without lost wake-ups: publish sleeping=true, re-check for work, then block until
     * the wake epoch changes or the timeout expires. A submitter does the mirror image
     * (publish work, then read sleeping), so at least one side always sees the other.
     */
    protected void idleSleep(WorkerSlot s, long timeoutNs) {
        long e = s.wakeEpoch.get();
        s.sleeping = true;
        try {
            if (stop || s.dq.size() > 0 || s.id >= activeTarget.get()) return;
            s.sleepLock.lock();
            try {
                long rem = timeoutNs;
                while (s.wakeEpoch.get() == e && !stop && rem > 0) rem = s.sleepCond.awaitNanos(rem);
            } finally {
                s.sleepLock.unlock();
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } finally {
            s.sleeping = false;
        }
    }

    // ------------------------------------------------------------------ execution

    /** Stamps submission time and prediction; common to all submit() implementations. */
    protected void prepare(Task t) {
        t.predictedNs = predictor.predictNs(t.spec);
        t.submitNs = System.nanoTime();
        submittedCostNs.addAndGet(t.predictedNs);
        onSubmitted(t);
    }

    protected void recordSubmit(Task t, int worker) {
        if (!rec.on()) return;
        Event e = new Event(rec.us(t.submitNs), Event.Type.SUBMIT);
        e.worker = worker;
        e.task = t.id();
        e.a = t.predictedNs / 1000.0;
        rec.add(e);
    }

    protected final void execute(WorkerSlot s, Task t) {
        long start = System.nanoTime();
        if (t.execCount.getAndIncrement() != 0) duplicates.increment();
        t.startNs = start;
        t.execWorker = s.id;
        s.curPredNs = t.predictedNs;
        s.curStartNs = start;
        s.curTask = t.id();
        s.state = WorkerState.EXECUTING;
        busy.incrementAndGet();
        if (rec.on()) {
            Event e = new Event(rec.us(start), Event.Type.START);
            e.worker = s.id;
            e.task = t.id();
            e.a = (start - t.submitNs) / 1000.0;
            rec.add(e);
        }
        long cs;
        try {
            cs = Kernels.execute(t.spec);
        } catch (Throwable ex) {
            taskErrors.increment();
            cs = 0;
        }
        long end = System.nanoTime();
        t.checksum = cs;
        t.endNs = end;
        s.busyNs += end - start;
        s.completed++;
        s.executedPredNs += t.predictedNs;
        predictor.observe(t.spec, t.predictedNs, end - start);
        onCompleted(t, end - start);
        if (rec.on()) {
            Event e = new Event(rec.us(end), Event.Type.END);
            e.worker = s.id;
            e.task = t.id();
            e.a = (end - start) / 1000.0;
            e.b = t.predictedNs / 1000.0;
            rec.add(e);
        }
        s.curTask = -1;
        s.state = WorkerState.IDLE;
        busy.decrementAndGet();
        if (completed.incrementAndGet() >= expected) {
            doneLock.lock();
            try { doneCond.signalAll(); } finally { doneLock.unlock(); }
        }
    }

    protected long runningRemainingNs(long now) {
        long r = 0;
        for (WorkerSlot s : slots) r += s.runningRemainingNs(now);
        return r;
    }

    // ------------------------------------------------------------------ monitor + Level-1 controller

    private void monitorLoop() {
        SystemStats ss = new SystemStats();
        double[] cpu = ss.sampleCpu();
        long tick = ms(cfg.tickMs), sampleEvery = ms(cfg.sampleMs);
        long next = System.nanoTime(), nextSample = t0Ns;
        while (!stop) {
            next += tick;
            long now;
            while ((now = System.nanoTime()) < next && !stop) LockSupport.parkNanos(next - now);
            if (stop) break;
            if (resizes() && resizingAllowed()) {
                long c0 = System.nanoTime();
                controllerTick(now);
                controllerNs.add(System.nanoTime() - c0);
            }
            onMonitorTick(now);
            if (now >= nextSample) {
                cpu = ss.sampleCpu();
                lastSysCpu = cpu[0];
                lastProcCpu = cpu[1];
                takeSample(now, cpu);
                nextSample = now + sampleEvery;
            }
        }
        cpu = ss.sampleCpu();
        takeSample(System.nanoTime(), cpu);
    }

    private void takeSample(long now, double[] cpu) {
        Sample sm = new Sample();
        sm.tUs = (now - t0Ns) / 1000;
        sm.active = activeTarget.get();
        int alive = 0;
        for (WorkerSlot s : slots) if (!s.ownerInactive()) alive++;
        sm.alive = alive;
        sm.busy = busy.get();
        sm.pending = pendingCount();
        long work = pendingCostNs();
        sm.pendingUs = work / 1000.0;
        sm.backlogMsPerWorker = (work + runningRemainingNs(now)) / Math.max(1.0, sm.active) / 1e6;
        sm.sysCpuPct = cpu[0];
        sm.procCpuPct = cpu[1];
        sm.heapMb = SystemStats.heapUsedMb();
        sm.completed = completed.get();
        double rss = SystemStats.rssMb();
        if (rss > peakRssMb) peakRssMb = rss;
        if (sm.heapMb > peakHeapMb) peakHeapMb = sm.heapMb;
        if (rec.on()) {
            int n = slots.length;
            sm.qlen = new int[n];
            sm.qcostUs = new double[n];
            sm.loadUs = new double[n];
            sm.state = new String[n];
            for (int i = 0; i < n; i++) {
                WorkerSlot s = slots[i];
                sm.qlen[i] = s.dq.size();
                sm.qcostUs[i] = s.dq.costNs() / 1000.0;
                sm.loadUs[i] = sm.qcostUs[i] + s.runningRemainingNs(now) / 1000.0;
                sm.state[i] = s.state.id;
            }
        }
        rec.addSample(sm);
    }

    /**
     * Level 1 — adaptive pool sizing. Inputs: pending tasks, their predicted cost, the running
     * tasks' remaining time, the arrival rate of new work, busy/idle workers, machine CPU use and
     * the min/max limits (max defaults to the number of logical cores).
     *
     * <pre>
     *   demand_backlog = estimated remaining work / scale-up horizon
     *   demand_rate    = arrival rate of work (core-seconds per second) / target utilisation
     *   desired        = clamp(ceil(max(demand_backlog, demand_rate, busy)), min, min(max, busy+pending))
     *   grow  if desired > active and the up-cooldown elapsed and the CPU guard allows
     *   shrink if desired < active, the down-cooldown elapsed and smoothed idle > threshold
     * </pre>
     */
    private void controllerTick(long now) {
        int A = activeTarget.get();
        int busyNow = busy.get();
        int P = pendingCount();
        double workNs = pendingCostNs() + runningRemainingNs(now);

        long sub = submittedCostNs.get();
        double dt = Math.max(1, now - lastTickNs);
        double inst = (sub - lastSubmittedCost) / dt;
        rateEwma = rateEwma < 0 ? inst : 0.8 * rateEwma + 0.2 * inst;
        lastSubmittedCost = sub;
        lastTickNs = now;
        double idleInst = A > 0 ? Math.max(0, A - busyNow) / (double) A : 0;
        idleEwma = 0.7 * idleEwma + 0.3 * idleInst;

        double demandBacklog = workNs / ms(cfg.scaleUpBacklogMs);
        double demandRate = rateEwma / cfg.targetUtilization;
        int desired = (int) Math.ceil(Math.max(Math.max(demandBacklog, demandRate), busyNow) - 1e-9);
        desired = Math.min(desired, busyNow + P);
        desired = Math.max(cfg.minWorkers, Math.min(slots.length, desired));
        double backlogPerWorkerMs = workNs / Math.max(1, A) / 1e6;

        if (desired > A) {
            if (now - lastUpNs < ms(cfg.upCooldownMs)) return;
            double other = lastSysCpu - lastProcCpu;
            if (other > cfg.cpuGuardPct) {
                guardBlocks.incrementAndGet();
                if (rec.on() && now - lastGuardLogNs > ms(200)) {
                    lastGuardLogNs = now;
                    rec.add(Event.Type.GUARD, -1, String.format(Locale.ROOT,
                            "Scale-up deferred: other processes are using %.0f%% of the machine's CPU (guard %.0f%%); adding threads now would oversubscribe the cores.",
                            other, cfg.cpuGuardPct));
                }
                return;
            }
            int to = A + Math.min(desired - A, cfg.maxStepUp);
            String rate = demandRate > demandBacklog && demandRate > busyNow
                    ? String.format(Locale.ROOT, "; incoming work needs ≈%.1f workers at %.0f%% target utilisation", demandRate, cfg.targetUtilization * 100) : "";
            String why = String.format(Locale.ROOT,
                    "Workload increased above the scaling threshold: %d pending task%s ≈ %.1f ms of estimated work, %.2f ms per active worker (threshold %.1f ms)%s. Activating %d worker thread%s (%d → %d).",
                    P, P == 1 ? "" : "s", workNs / 1e6, backlogPerWorkerMs, cfg.scaleUpBacklogMs, rate, to - A, to - A == 1 ? "" : "s", A, to);
            resize(A, to, why, backlogPerWorkerMs, desired);
            lastUpNs = now;
            lastChangeNs = now;
            resizesUp.incrementAndGet();
        } else if (desired < A) {
            if (now - lastChangeNs < ms(cfg.downCooldownMs)) return;
            if (idleEwma <= cfg.scaleDownIdleFraction) return;
            int to = A - Math.min(A - desired, cfg.maxStepDown);
            String why = String.format(Locale.ROOT,
                    "Workload decreased: %d of %d active workers busy (smoothed idle %.0f%% > threshold %.0f%%), %d pending, backlog %.2f ms per worker. Parking %d worker thread%s (%d → %d); parked threads are reused if load returns and retire after %.0f ms.",
                    busyNow, A, idleEwma * 100, cfg.scaleDownIdleFraction * 100, P, backlogPerWorkerMs, A - to, A - to == 1 ? "" : "s", A, to, cfg.retireAfterMs);
            resize(A, to, why, backlogPerWorkerMs, desired);
            lastChangeNs = now;
            resizesDown.incrementAndGet();
        }
    }

    private void resize(int from, int to, String why, double backlogMs, int desired) {
        activeTarget.set(to);
        if (to > peakActive) peakActive = to;
        if (rec.on()) {
            Event e = new Event(rec.nowUs(), Event.Type.RESIZE);
            e.a = from;
            e.b = to;
            e.c = backlogMs;
            e.d = desired;
            e.text = why;
            rec.add(e);
        }
        if (to > from) {
            for (int i = from; i < to; i++) activate(i);
        } else {
            for (int i = to; i < from; i++) wake(slots[i]);
            onDeactivate(from, to);
        }
    }

    protected static long ms(double v) {
        return (long) (v * 1_000_000L);
    }
}
