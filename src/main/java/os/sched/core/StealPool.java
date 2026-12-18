package os.sched.core;

import os.sched.trace.Event;
import os.sched.trace.Recorder;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Modes 4–5: every worker owns a {@link WorkerDeque}. External submissions are distributed
 * round-robin over the active workers (identical placement in both modes, so differences come
 * only from the stealing algorithm and pool sizing).
 *
 * <ul>
 *   <li>RANDOM_STEAL: fixed size; an idle worker tries random victims and takes one task.</li>
 *   <li>HYBRID: adaptive size (Level 1) + predictive, overhead-aware batch stealing (Level 2).</li>
 *   <li>AUTO ({@link WorkloadAwareScheduler}, a subclass): the same deques; the Workload Analysis Engine
 *       chooses the balancing policy at run time ({@link #stealKind()}).</li>
 * </ul>
 */
class StealPool extends Pool {
    /** How an idle worker looks for work when its own deque is empty. */
    public enum StealKind {
        /** Mode 4: one task from a random victim. */
        RANDOM,
        /** Mode 5: ranked victims, adaptive batch, cost-benefit check (StealPolicy). */
        INTELLIGENT,
        /**
         * AUTO Fixed/Adaptive strategies: cheap count-based sharing. Take ONE task from the worker with
         * the most pending tasks if it has ≥ 2 (or any task from a parked worker). No execution-time
         * prediction, no ranking, no batch planning, no cost-benefit computation.
         */
        BASIC
    }

    private static final long MIN_BACKOFF_NS = 50_000;     // 50 µs
    private static final long MAX_BACKOFF_NS = 2_000_000;  // 2 ms
    private static final double PER_TASK_MOVE_US = 0.3;

    private final AtomicLong rr = new AtomicLong();
    private final StealKind fixedKind;
    /** Measured fixed cost of one steal (EWMA, µs). Racy updates are acceptable: it is a heuristic. */
    private volatile double stealOverheadUs;

    StealPool(SchedulerConfig cfg, CostPredictor predictor, Recorder rec) {
        super(cfg, predictor, rec);
        this.fixedKind = cfg.mode == Mode.RANDOM_STEAL ? StealKind.RANDOM : StealKind.INTELLIGENT;
        this.stealOverheadUs = cfg.initialStealOverheadUs;
    }

    @Override
    public void submit(Task t) {
        prepare(t);
        int a = Math.max(1, activeTarget.get());
        int w = (int) Math.floorMod(rr.getAndIncrement(), (long) a);
        WorkerSlot s = slots[w];
        t.originWorker = w;
        s.assignedPredNs.addAndGet(t.predictedNs);
        recordSubmit(t, w);
        s.dq.pushBack(t);
        if (s.sleeping) wake(s);
        else if (s.curTask >= 0 || s.dq.size() > 1) wakeOneIdle(w);
    }

    /** Gives one sleeping active worker the chance to steal. */
    private void wakeOneIdle(int except) {
        int a = activeTarget.get();
        if (a <= 1) return;
        int start = ThreadLocalRandom.current().nextInt(a);
        for (int i = 0; i < a; i++) {
            int j = (start + i) % a;
            if (j != except && slots[j].sleeping) { wake(slots[j]); return; }
        }
    }

    @Override
    protected void runLoop(WorkerSlot s) {
        long backoff = MIN_BACKOFF_NS;
        while (!stop) {
            if (s.id >= activeTarget.get() && s.dq.size() == 0) {
                if (!park(s)) return;
                continue;
            }
            Task t = s.dq.pollFront();
            if (t == null) {
                long d0 = System.nanoTime();
                switch (stealKind()) {
                    case RANDOM: t = stealRandom(s); break;
                    case INTELLIGENT: t = stealIntelligent(s); break;
                    default: t = stealBasic(s);
                }
                stealDecisionNs.add(System.nanoTime() - d0);
            }
            if (t != null) {
                execute(s, t);
                backoff = MIN_BACKOFF_NS;
                continue;
            }
            s.state = WorkerState.IDLE;
            idleSleep(s, backoff);
            backoff = Math.min(backoff * 2, MAX_BACKOFF_NS);
        }
    }

    /** Balancing policy used right now. Fixed per mode; AUTO overrides it per strategy. */
    protected StealKind stealKind() {
        return fixedKind;
    }

    /** Wakes every sleeping active worker (AUTO: lets them re-evaluate after a policy change). */
    protected void wakeAllIdle() {
        int a = activeTarget.get();
        for (int i = 0; i < a && i < slots.length; i++) if (slots[i].sleeping) wake(slots[i]);
    }

    // ------------------------------------------------------------------ AUTO: basic sharing

    private Task stealBasic(WorkerSlot s) {
        int best = -1, bestCount = 0;
        boolean bestOrphan = false;
        for (int j = 0; j < slots.length; j++) {
            if (j == s.id) continue;
            int c = slots[j].dq.size();
            if (c == 0) continue;
            boolean orphan = slots[j].ownerInactive();
            if ((orphan && !bestOrphan) || (orphan == bestOrphan && c > bestCount)) {
                best = j; bestCount = c; bestOrphan = orphan;
            }
        }
        if (best < 0 || (!bestOrphan && bestCount < 2)) return null;   // owner reaches a single pending task itself
        WorkerSlot victim = slots[best];
        stealAttempts.increment();
        long t0 = System.nanoTime();
        Task t = victim.dq.stealOne();
        if (t == null) { stealFailedEmpty.increment(); return null; }
        stealNs.add(System.nanoTime() - t0);
        steals.increment();
        tasksStolen.increment();
        t.stealCount++;
        s.stolenIn.incrementAndGet();
        victim.stolenOut.incrementAndGet();
        if (rec.on()) {
            Event e = new Event(rec.us(t0), Event.Type.STEAL);
            e.worker = s.id;
            e.other = best;
            e.tasks = new int[]{t.id()};
            e.a = (victim.dq.costNs() + t.predictedNs) / 1000.0;
            e.b = victim.dq.costNs() / 1000.0;
            e.c = t.predictedNs / 1000.0;
            e.text = bestOrphan
                    ? String.format(Locale.ROOT, "Basic sharing: worker %d is idle and took task #%d from parked worker %d so it is not stranded.", s.id, t.id(), best)
                    : String.format(Locale.ROOT, "Basic sharing: worker %d is idle and took 1 task (#%d) from worker %d, which had the most pending tasks (%d). "
                            + "No execution-time prediction or cost-benefit check is used in this strategy.", s.id, t.id(), best, bestCount);
            rec.add(e);
        }
        return t;
    }

    @Override
    protected boolean canRetire(WorkerSlot s) {
        return s.dq.size() == 0;
    }

    // ------------------------------------------------------------------ mode 4: randomized

    private Task stealRandom(WorkerSlot s) {
        int n = slots.length;
        if (n < 2) return null;
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        for (int attempt = 0; attempt < n - 1; attempt++) {
            int v = rnd.nextInt(n - 1);
            if (v >= s.id) v++;
            WorkerSlot victim = slots[v];
            stealAttempts.increment();
            long t0 = System.nanoTime();
            long before = victim.dq.costNs();
            Task t = victim.dq.stealOne();
            if (t == null) {
                stealFailedEmpty.increment();
                continue;
            }
            stealNs.add(System.nanoTime() - t0);
            steals.increment();
            tasksStolen.increment();
            t.stealCount++;
            s.stolenIn.incrementAndGet();
            victim.stolenOut.incrementAndGet();
            if (rec.on()) {
                Event e = new Event(rec.nowUs(), Event.Type.STEAL);
                e.worker = s.id;
                e.other = v;
                e.tasks = new int[]{t.id()};
                e.a = before / 1000.0;
                e.b = (before - t.predictedNs) / 1000.0;
                e.c = t.predictedNs / 1000.0;
                e.text = String.format(Locale.ROOT, "Worker %d is idle and picked worker %d at random; stole 1 pending task (#%d, ≈%.2f ms). No load or overhead estimate was used.",
                        s.id, v, t.id(), t.predictedNs / 1e6);
                rec.add(e);
            }
            return t;
        }
        long now = System.nanoTime();
        if (rec.on() && now - s.lastRejectLogNs > ms(cfg.rejectLogGapMs)) {
            s.lastRejectLogNs = now;
            Event e = new Event(rec.us(now), Event.Type.REJECT);
            e.worker = s.id;
            e.text = String.format(Locale.ROOT, "Worker %d is idle; %d random victim probe%s found empty queues (failed steal attempts).",
                    s.id, n - 1, n - 1 == 1 ? "" : "s");
            rec.add(e);
        }
        return null;
    }

    // ------------------------------------------------------------------ mode 5: intelligent

    private Task stealIntelligent(WorkerSlot s) {
        long now = System.nanoTime();
        StealPolicy.Candidate[] all = new StealPolicy.Candidate[slots.length];
        boolean any = false;
        for (int j = 0; j < slots.length; j++) {
            WorkerSlot v = slots[j];
            int p = v.dq.size();
            if (j == s.id || p == 0) continue;
            all[j] = new StealPolicy.Candidate(j, p, v.dq.costNs() / 1000.0, v.runningRemainingNs(now) / 1000.0, v.ownerInactive());
            any = true;
        }
        if (!any) return null;                     // nothing pending anywhere: not a steal attempt
        StealPolicy.Candidate[] ranked = StealPolicy.rank(s.id, all, Math.max(1, cfg.victimsPerAttempt));
        s.state = WorkerState.STEALING;
        List<Task> got = new ArrayList<>(cfg.maxBatch);
        for (int r = 0; r < ranked.length; r++) {
            StealPolicy.Candidate c = ranked[r];
            WorkerSlot victim = slots[c.worker()];
            stealAttempts.increment();
            long t0 = System.nanoTime();
            final double fixedO = stealOverheadUs;
            final double perTask = PER_TASK_MOVE_US + cfg.migrationPenaltyUs;
            final double running = victim.runningRemainingNs(t0) / 1000.0;
            final boolean orphan = victim.ownerInactive();
            final StealPolicy.Plan[] plan = new StealPolicy.Plan[1];
            got.clear();
            int k = victim.dq.stealBatch(cfg.maxBatch, (costs, total, cnt) -> {
                StealPolicy.Plan p = StealPolicy.plan(costs, total, running, orphan, fixedO, perTask, cfg.maxBatch, cfg.gainFactor);
                plan[0] = p;
                return p.accept() ? p.batch() : 0;
            }, got);
            if (k < 0) {                            // emptied between snapshot and lock
                stealFailedEmpty.increment();
                continue;
            }
            StealPolicy.Plan p = plan[0];
            if (k == 0) {
                stealRejected.increment();
                logReject(s, c, p, r == 0);
                continue;
            }
            long tTaken = System.nanoTime();        // steal cost = lock + plan + extraction (+ push below)
            Collections.reverse(got);               // oldest of the batch first
            int[] ids = new int[got.size()];
            for (int i = 0; i < got.size(); i++) { Task t = got.get(i); t.stealCount++; ids[i] = t.id(); }
            // record before publishing the tasks, so the log never shows a stolen task starting first
            if (rec.on()) {
                Event e = new Event(rec.us(t0), Event.Type.STEAL);
                e.worker = s.id;
                e.other = c.worker();
                e.tasks = ids;
                e.a = p.victimBeforeUs();
                e.b = p.victimAfterUs();
                e.c = p.thiefAfterUs();
                e.d = p.overheadUs();
                e.e = p.benefitUs();
                e.text = orphan
                        ? String.format(Locale.ROOT, "Worker %d is idle. Worker %d is parked but still holds %d pending task%s; rescued %d (≈%.2f ms) so they are not stranded.",
                            s.id, c.worker(), c.pending(), c.pending() == 1 ? "" : "s", k, p.stolenUs() / 1000)
                        : String.format(Locale.ROOT, "Worker %d is idle. Worker %d has the %s estimated remaining workload (%.2f ms: %d pending + %.2f ms of its running task). "
                                + "%s %d pending task%s (≈%.2f ms) to worker %d. Victim %.2f → %.2f ms, thief 0 → %.2f ms; estimated benefit %.2f ms vs %.1f µs overhead.",
                            s.id, c.worker(), r == 0 ? "highest" : "next-highest suitable", c.loadUs() / 1000, c.pending(), running / 1000,
                            k == 1 ? "Transferred" : "Adaptive batch: transferred", k, k == 1 ? "" : "s", p.stolenUs() / 1000, s.id,
                            p.victimBeforeUs() / 1000, p.victimAfterUs() / 1000, p.thiefAfterUs() / 1000, p.benefitUs() / 1000, p.overheadUs());
                rec.add(e);
            }
            long tPush = System.nanoTime();
            s.dq.pushAllBack(got);
            // exclude instrumentation (event text formatting) from the measured overhead
            long dt = (tTaken - t0) + (System.nanoTime() - tPush);
            // learn the fixed part of the steal cost from the measured duration of this steal
            stealOverheadUs = 0.9 * stealOverheadUs + 0.1 * Math.max(0.5, dt / 1000.0 - PER_TASK_MOVE_US * k);
            stealNs.add(dt);
            steals.increment();
            tasksStolen.add(k);
            s.stolenIn.addAndGet(k);
            victim.stolenOut.addAndGet(k);
            s.state = WorkerState.IDLE;
            return s.dq.pollFront();
        }
        s.state = WorkerState.IDLE;
        return null;
    }

    private void logReject(WorkerSlot s, StealPolicy.Candidate c, StealPolicy.Plan p, boolean best) {
        long now = System.nanoTime();
        if (!rec.on() || now - s.lastRejectLogNs < ms(cfg.rejectLogGapMs)) return;
        s.lastRejectLogNs = now;
        Event e = new Event(rec.us(now), Event.Type.REJECT);
        e.worker = s.id;
        e.other = c.worker();
        e.a = p.victimBeforeUs();
        e.b = p.benefitUs();
        e.c = p.overheadUs();
        e.text = p.benefitUs() <= 0
                ? String.format(Locale.ROOT, "Worker %d is idle but did not steal from worker %d (%s candidate, load %.2f ms): moving tasks would not finish the work sooner — the victim will reach its %d pending task%s before a thief could.",
                    s.id, c.worker(), best ? "best" : "next", p.victimBeforeUs() / 1000, c.pending(), c.pending() == 1 ? "" : "s")
                : String.format(Locale.ROOT, "Worker %d is idle but did not steal from worker %d (load %.2f ms): best batch saves only %.1f µs, less than %.1f× the %.1f µs stealing overhead.",
                    s.id, c.worker(), p.victimBeforeUs() / 1000, p.benefitUs(), cfg.gainFactor, p.overheadUs());
        rec.add(e);
    }

    @Override
    public int pendingCount() {
        int n = 0;
        for (WorkerSlot s : slots) n += s.dq.size();
        return n;
    }

    @Override
    public long pendingCostNs() {
        long n = 0;
        for (WorkerSlot s : slots) n += s.dq.costNs();
        return n;
    }

    @Override
    public double stealOverheadEstimateUs() {
        return stealOverheadUs;
    }
}
