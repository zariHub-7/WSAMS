package os.sched;

import os.sched.analysis.*;
import os.sched.bench.RunResult;
import os.sched.bench.Runner;
import os.sched.core.*;
import os.sched.trace.Event;
import os.sched.trace.Recorder;
import os.sched.trace.Sample;
import os.sched.trace.TraceWriter;
import os.sched.workload.Scenario;
import os.sched.workload.Workload;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.concurrent.locks.LockSupport;
import os.sched.bench.Benchmark;

/**
 * Self-contained automated test suite (no external test framework needed).
 * Every test runs under a watchdog: a test that does not finish within its limit is reported as
 * a probable DEADLOCK and the suite fails. Run: {@code java -ea -jar build/tests.jar [filter]}.
 */
public final class TestMain {
    interface Body { void run() throws Exception; }

    private static final Map<String, Body> TESTS = new LinkedHashMap<>();
    private static final Calibration CAL = Calibration.measure();
    private static final int CORES = Runtime.getRuntime().availableProcessors();

    static void test(String name, Body b) { TESTS.put(name, b); }

    static void check(boolean cond, String msg) { if (!cond) throw new AssertionError(msg); }

    public static void main(String[] args) throws Exception {
        register();
        String filter = args.length > 0 ? args[0] : "";
        int pass = 0, fail = 0;
        long t0 = System.nanoTime();
        for (Map.Entry<String, Body> e : TESTS.entrySet()) {
            if (!e.getKey().contains(filter)) continue;
            AtomicReference<Throwable> err = new AtomicReference<>();
            Thread th = new Thread(() -> { try { e.getValue().run(); } catch (Throwable t) { err.set(t); } }, "test");
            th.setDaemon(true);
            long s = System.nanoTime();
            th.start();
            th.join(120_000);
            double ms = (System.nanoTime() - s) / 1e6;
            if (th.isAlive()) {
                fail++;
                System.out.printf("  FAIL  %-58s TIMEOUT after 120 s - probable deadlock%n", e.getKey());
                for (Map.Entry<Thread, StackTraceElement[]> st : Thread.getAllStackTraces().entrySet())
                    if (st.getKey().getName().startsWith("sched")) System.out.println("        " + st.getKey().getName() + " " + st.getKey().getState());
            } else if (err.get() != null) {
                fail++;
                System.out.printf("  FAIL  %-58s %s%n", e.getKey(), err.get());
                err.get().printStackTrace(System.out);
            } else {
                pass++;
                System.out.printf("  ok    %-58s %8.0f ms%n", e.getKey(), ms);
            }
        }
        System.out.printf("%n%d passed, %d failed (%.1f s, %d logical cores)%n", pass, fail, (System.nanoTime() - t0) / 1e9, CORES);
        System.exit(fail == 0 ? 0 : 1);
    }

    // ------------------------------------------------------------------ helpers

    static SchedulerConfig cfg(Mode m, int workers) {
        SchedulerConfig c = new SchedulerConfig();
        c.mode = m;
        c.maxWorkers = workers;
        return c;
    }

    /** Asserts exactly-once execution and that checksums equal an independent sequential computation. */
    static RunResult runAndVerify(Workload wl, SchedulerConfig c, Map<Integer, Long> reference) {
        Runner.Run r = Runner.execute(wl, c, CAL, new Recorder(c.record), () -> false);
        check(!r.result.timedOut, c.mode.id + ": timed out (deadlock?)");
        check(r.result.stuckThreads == 0, c.mode.id + ": threads did not stop at shutdown");
        check(r.result.duplicates() == 0, c.mode.id + ": duplicate executions " + r.result.duplicates());
        check(r.result.missing() == 0, c.mode.id + ": missing executions " + r.result.missing());
        for (Task t : r.tasks) {
            check(t.execCount.get() == 1, "task " + t.id() + " executed " + t.execCount.get() + " times");
            if (reference != null) check(reference.get(t.id()) == t.checksum, "task " + t.id() + " wrong checksum under " + c.mode.id);
        }
        return r.result;
    }

    static Map<Integer, Long> reference(Workload wl) {
        Map<Integer, Long> m = new HashMap<>();
        for (TaskSpec s : wl.tasks) m.put(s.id(), Kernels.execute(s));
        return m;
    }

    // ------------------------------------------------------------------ WSAMS helpers

    /** Synthetic pool state for deterministic analyzer / selector tests. */
    static final class FakeProbe implements PoolProbe {
        final int n;
        int active, busy;
        final int[] pending;
        final long[] pendingNs, runningNs;
        final boolean[] exec;
        long subCost;
        final TaskStats stats = new TaskStats();
        final Overhead ov = new Overhead();

        FakeProbe(int n) {
            this.n = n; active = n;
            pending = new int[n]; pendingNs = new long[n]; runningNs = new long[n]; exec = new boolean[n];
        }
        /** Every active worker runs a task with runMs left and holds q pending tasks of costMs each. */
        void even(double runMs, int q, double costMs) {
            busy = 0;
            for (int i = 0; i < n; i++) {
                boolean a = i < active;
                exec[i] = a && runMs > 0; if (exec[i]) busy++;
                runningNs[i] = a ? (long) (runMs * 1e6) : 0;
                pending[i] = a ? q : 0; pendingNs[i] = a ? (long) (q * costMs * 1e6) : 0;
            }
        }
        void submit(int count, double costMs) {
            for (int i = 0; i < count; i++) { stats.onSubmit(costMs * 1000); subCost += (long) (costMs * 1e6); }
        }
        void complete(int count, double actualMs, double predictedMs) {
            for (int i = 0; i < count; i++) stats.onComplete(actualMs * 1000, predictedMs * 1000);
        }
        public int slotCount() { return n; }
        public int activeTarget() { return active; }
        public int busyWorkers() { return busy; }
        public boolean workerExecuting(int i) { return exec[i]; }
        public int workerPending(int i) { return pending[i]; }
        public long workerPendingCostNs(int i) { return pendingNs[i]; }
        public long workerRunningRemainingNs(int i, long now) { return runningNs[i]; }
        public long submittedCostNs() { return subCost; }
        public TaskStats taskStats() { return stats; }
        public Overhead overhead() { Overhead o = new Overhead(); o.controllerNs = ov.controllerNs; o.stealDecisionNs = ov.stealDecisionNs; return o; }
        public double stealOverheadEstimateUs() { return 4; }
        public int minWorkers() { return 1; }
    }

    /** Drives the analyzer + selector over synthetic periods. */
    static final class Engine {
        final SchedulerConfig cfg = new SchedulerConfig();
        final FakeProbe p;
        final WorkloadAnalyzer an;
        final StrategySelector sel;
        final StrategySelector.SwitchState st;
        final long t0 = 1_000_000_000L;
        long now = t0;
        WorkloadProfile prof;
        WorkloadMetrics last;
        int switches;

        Engine(int workers, StrategyKind initial) {
            cfg.maxWorkers = workers;
            p = new FakeProbe(workers);
            an = new WorkloadAnalyzer(p, cfg);
            an.begin(t0);
            sel = new StrategySelector(cfg);
            st = new StrategySelector.SwitchState(initial, t0);
        }
        /** One analysis period; applies SWITCH decisions. */
        StrategySelector.Decision period() {
            now += (long) (cfg.autoAnalysisMs * 1e6);
            last = an.analyze(now, t0);
            prof = sel.classify(last, prof);
            StrategySelector.Decision d = sel.decide(prof, last, st, now);
            if (d.verdict == StrategySelector.Verdict.SWITCH) { st.switched(d.to, now, 2); switches++; }
            return d;
        }
    }

    static void finite(WorkloadMetrics m) {
        for (double v : m.toArray()) check(!Double.isNaN(v) && !Double.isInfinite(v), "metric is NaN/Inf: " + Arrays.toString(m.toArray()));
    }

    static Task task(int id, long predictedNs) {
        Task t = new Task(new TaskSpec(id, TaskKind.PRIMES, 1, id, 0));
        t.predictedNs = predictedNs;
        return t;
    }

    // ------------------------------------------------------------------ tests

    static void register() {
        test("replay: incremental reads with an unlimited batch retain later events", () -> {
            Recorder rec = new Recorder(true);
            rec.add(Event.Type.NOTE, 0, "first");
            int cursor = rec.eventsSince(0, Integer.MAX_VALUE).size();
            Event next = rec.add(Event.Type.NOTE, 0, "next");
            var batch = rec.eventsSince(cursor, Integer.MAX_VALUE);
            check(cursor == 1 && batch.size() == 1 && batch.get(0) == next, "missing replay event");
            check(rec.eventsSince(2, Integer.MAX_VALUE).isEmpty(), "duplicate replay event");
        });
        test("deque: empty pops/steals return null", () -> {
            WorkerDeque d = new WorkerDeque(new SyncStats());
            check(d.pollFront() == null && d.stealOne() == null, "empty deque returned a task");
            check(d.stealBatch(8, (c, t, n) -> 1, new ArrayList<>()) == -1, "empty batch steal should report -1");
            check(d.size() == 0 && d.costNs() == 0, "counters not zero");
        });

        test("deque: owner FIFO at front, thieves take newest at back", () -> {
            WorkerDeque d = new WorkerDeque(new SyncStats());
            for (int i = 0; i < 5; i++) d.pushBack(task(i, 1000));
            check(d.pollFront().id() == 0, "owner should get oldest");
            check(d.stealOne().id() == 4, "thief should get newest");
            List<Task> out = new ArrayList<>();
            check(d.stealBatch(8, (c, t, n) -> 2, out) == 2, "batch of 2");
            check(out.get(0).id() == 3 && out.get(1).id() == 2, "batch order newest-first");
            check(d.size() == 1 && d.costNs() == 1000, "count/cost mirrors wrong: " + d.size() + "/" + d.costNs());
        });

        test("deque: concurrent push/pop/steal - every item exactly once", () -> {
            WorkerDeque d = new WorkerDeque(new SyncStats());
            int producers = 4, perProducer = 50_000, total = producers * perProducer;
            AtomicIntegerArray seen = new AtomicIntegerArray(total);
            AtomicInteger taken = new AtomicInteger();
            AtomicBoolean producing = new AtomicBoolean(true);
            List<Thread> ts = new ArrayList<>();
            for (int p = 0; p < producers; p++) {
                int base = p * perProducer;
                ts.add(new Thread(() -> { for (int i = 0; i < perProducer; i++) d.pushBack(task(base + i, 10)); }));
            }
            for (int c = 0; c < 4; c++) {
                int mode = c;
                ts.add(new Thread(() -> {
                    List<Task> buf = new ArrayList<>();
                    while (producing.get() || d.size() > 0) {
                        buf.clear();
                        if (mode == 0) { Task t = d.pollFront(); if (t != null) buf.add(t); }
                        else if (mode == 1) { Task t = d.stealOne(); if (t != null) buf.add(t); }
                        else d.stealBatch(8, (cs, tot, n) -> 1 + (n % 4), buf);
                        for (Task t : buf) { seen.incrementAndGet(t.id()); taken.incrementAndGet(); }
                    }
                }));
            }
            for (Thread t : ts) t.start();
            for (int i = 0; i < producers; i++) ts.get(i).join();
            producing.set(false);
            for (Thread t : ts) t.join();
            check(taken.get() == total, "taken " + taken.get() + " of " + total);
            for (int i = 0; i < total; i++) check(seen.get(i) == 1, "item " + i + " seen " + seen.get(i) + " times");
            check(d.size() == 0 && d.costNs() == 0, "mirrored counters drifted");
        });

        test("central queue: producer/consumer with blocking waits", () -> {
            CentralQueue q = new CentralQueue(new SyncStats());
            int total = 100_000;
            AtomicIntegerArray seen = new AtomicIntegerArray(total);
            AtomicInteger got = new AtomicInteger();
            List<Thread> ts = new ArrayList<>();
            for (int c = 0; c < 4; c++) ts.add(new Thread(() -> {
                while (got.get() < total) { Task t = q.poll(1_000_000); if (t != null) { seen.incrementAndGet(t.id()); got.incrementAndGet(); } }
            }));
            for (Thread t : ts) t.start();
            for (int i = 0; i < total; i++) q.push(task(i, 1));
            for (Thread t : ts) t.join();
            for (int i = 0; i < total; i++) check(seen.get(i) == 1, "item " + i + " seen " + seen.get(i));
            check(q.poll(1000) == null, "empty queue poll should time out with null");
        });

        test("policy: steals a batch from a heavily loaded victim", () -> {
            double[] costs = {1000, 1000, 1000, 1000, 1000, 1000};          // µs, newest first
            StealPolicy.Plan p = StealPolicy.plan(costs, 6000, 2000, false, 5, 2, 8, 1.0);
            check(p.accept(), "should accept");
            check(p.batch() == 4, "balanced batch expected 4 (L=8000), got " + p.batch());
            check(p.victimAfterUs() == 4000 && p.thiefAfterUs() > 4000, "after-loads wrong");
        });

        test("policy: rejects when victim will reach the task soon", () -> {
            StealPolicy.Plan p = StealPolicy.plan(new double[]{50}, 50, 3, false, 5, 2, 8, 1.0);
            check(!p.accept() && p.batch() == 0, "should reject (victim finishes running task in 3 µs)");
        });

        test("policy: rejects when benefit < gainFactor x overhead", () -> {
            StealPolicy.Plan p = StealPolicy.plan(new double[]{20}, 20, 30, false, 15, 2, 8, 1.0);
            check(!p.accept(), "benefit " + p.benefitUs() + " vs overhead " + p.overheadUs() + " should be rejected");
        });

        test("policy: orphaned queue is always rescued", () -> {
            StealPolicy.Plan p = StealPolicy.plan(new double[]{1, 1, 1}, 3, 0, true, 50, 2, 8, 1.0);
            check(p.accept() && p.batch() == 3 && p.orphaned(), "orphan should be rescued fully");
        });

        test("policy: victim ranking prefers orphans, then highest load", () -> {
            StealPolicy.Candidate[] c = {
                    new StealPolicy.Candidate(0, 3, 300, 0, false),
                    new StealPolicy.Candidate(1, 1, 5000, 9000, false),
                    new StealPolicy.Candidate(2, 1, 10, 0, true),
                    new StealPolicy.Candidate(3, 0, 0, 99999, false),       // nothing pending: unsuitable
                    null};
            StealPolicy.Candidate[] r = StealPolicy.rank(4, c, 5);
            check(r.length == 3 && r[0].worker() == 2 && r[1].worker() == 1 && r[2].worker() == 0, "ranking " + Arrays.toString(r));
        });

        test("predictor: learns from history and reduces error", () -> {
            Calibration wrong = new Calibration();
            for (int i = 0; i < wrong.usPerUnit.length; i++) wrong.usPerUnit[i] = CAL.usPerUnit[i] * 5;  // 5x off
            CostPredictor p = new CostPredictor(wrong, true);
            Workload wl = Workload.generate(Scenario.BALANCED, 3, 0.5, 120, 0, CAL, CORES);
            double first = 0, last = 0;
            List<TaskSpec> ts = wl.tasks;
            for (int i = 0; i < ts.size(); i++) {
                TaskSpec s = ts.get(i);
                long pr = p.predictNs(s), t0 = System.nanoTime();
                Kernels.execute(s);
                long d = System.nanoTime() - t0;
                double e = Math.abs(pr - d) / (double) d;
                if (i < 20) first += e; else if (i >= ts.size() - 20) last += e;
                p.observe(s, pr, d);
            }
            check(last < first / 3, String.format("error did not drop enough: first %.2f last %.2f", first / 20, last / 20));
        });

        test("modes: all six execute every task exactly once with correct results", () -> {
            Workload wl = Workload.generate(Scenario.UNEVEN, 7, 0.4, 300, 0, CAL, CORES);
            Map<Integer, Long> ref = reference(wl);
            for (Mode m : Mode.values()) runAndVerify(wl, cfg(m, Math.max(2, CORES)), ref);
        });

        test("modes: timed scenario (spike) correct in every mode", () -> {
            Workload wl = Workload.generate(Scenario.SPIKE, 9, 0.3, 0, 400, CAL, CORES);
            Map<Integer, Long> ref = reference(wl);
            for (Mode m : Mode.values()) runAndVerify(wl, cfg(m, Math.max(2, CORES)), ref);
        });

        test("edge: empty workload completes immediately", () -> {
            Workload wl = Workload.of(Scenario.LIGHT, List.of(), CAL);
            for (Mode m : Mode.values()) {
                RunResult r = runAndVerify(wl, cfg(m, 4), null);
                check(r.wallMs() < 1000, "empty run took " + r.wallMs() + " ms");
            }
        });

        test("edge: single task, more workers than tasks", () -> {
            Workload wl = Workload.of(Scenario.LIGHT, List.of(Workload.task(0, TaskKind.SORT, Workload.Size.MEDIUM, 1, 0)), CAL);
            for (Mode m : Mode.values()) runAndVerify(wl, cfg(m, 8), reference(wl));
        });

        test("edge: oversubscribed pool (4x cores workers)", () -> {
            Workload wl = Workload.generate(Scenario.UNEVEN, 11, 0.3, 200, 0, CAL, CORES);
            Map<Integer, Long> ref = reference(wl);
            for (Mode m : new Mode[]{Mode.FIXED, Mode.RANDOM_STEAL, Mode.HYBRID}) runAndVerify(wl, cfg(m, CORES * 4), ref);
        });

        test("large: 20,000 tiny tasks (random-steal + hybrid + fixed)", () -> {
            List<TaskSpec> ts = new ArrayList<>();
            for (int i = 0; i < 20_000; i++) ts.add(new TaskSpec(i, TaskKind.values()[i % 4], i % 4 == 0 ? 8 : i % 4 == 3 ? 16 : 1, i, 0));
            Workload wl = Workload.of(Scenario.LIGHT, ts, CAL);
            for (Mode m : new Mode[]{Mode.FIXED, Mode.RANDOM_STEAL, Mode.HYBRID}) runAndVerify(wl, cfg(m, Math.max(2, CORES)), null);
        });

        test("concurrency: many producer threads submit simultaneously", () -> {
            for (Mode m : new Mode[]{Mode.FIXED, Mode.ADAPTIVE, Mode.RANDOM_STEAL, Mode.HYBRID}) {
                SchedulerConfig c = cfg(m, Math.max(2, CORES));
                Pool pool = Pool.create(c, new CostPredictor(CAL, true), Recorder.off());
                int per = 2000, prod = 6;
                List<Task> all = new ArrayList<>();
                for (int i = 0; i < per * prod; i++) all.add(new Task(new TaskSpec(i, TaskKind.values()[i % 4], 2 + i % 5, i, 0)));
                pool.start(System.nanoTime(), all.size());
                List<Thread> ps = new ArrayList<>();
                for (int p = 0; p < prod; p++) {
                    int base = p * per;
                    ps.add(new Thread(() -> { for (int i = 0; i < per; i++) pool.submit(all.get(base + i)); }));
                }
                for (Thread t : ps) t.start();
                for (Thread t : ps) t.join();
                check(pool.awaitCompletion(60_000), m.id + ": did not complete");
                check(pool.shutdown() == 0, m.id + ": threads stuck at shutdown");
                for (Task t : all) check(t.execCount.get() == 1, m.id + ": task " + t.id() + " executed " + t.execCount.get());
            }
        });

        test("lifecycle: repeated create/shutdown (incl. with pending work) never hangs", () -> {
            for (int i = 0; i < 40; i++) {
                Mode m = Mode.values()[i % Mode.values().length];
                SchedulerConfig c = cfg(m, 4);
                Pool pool = Pool.create(c, new CostPredictor(CAL, false), Recorder.off());
                pool.start(System.nanoTime(), 1_000_000);              // expectation never reached
                for (int k = 0; k < (i % 3) * 20; k++) pool.submit(new Task(new TaskSpec(k, TaskKind.PRIMES, 50, k, 0)));
                check(pool.shutdown() == 0, m.id + ": threads did not terminate");
                for (WorkerSlot s : pool.slots) check(s.state != WorkerState.EXECUTING, "worker still executing after shutdown");
            }
        });

        test("adaptive: grows on spikes, shrinks when idle, stays within limits", () -> {
            for (Mode m : new Mode[]{Mode.ADAPTIVE, Mode.HYBRID}) {
                SchedulerConfig c = cfg(m, Math.max(4, CORES));
                c.minWorkers = 1;
                Workload wl = Workload.generate(Scenario.SPIKE, 5, 0.5, 0, 900, CAL, CORES);
                RunResult r = runAndVerify(wl, c, null);
                check(r.get("resizesUp") >= 1, m.id + ": never scaled up");
                check(r.get("resizesDown") >= 1, m.id + ": never scaled down");
                for (Sample s : r.samples) check(s.active >= c.minWorkers && s.active <= c.maxWorkers, "active " + s.active + " outside limits");
            }
        });

        test("adaptive: parked threads retire and are re-created on demand", () -> {
            List<TaskSpec> ts = new ArrayList<>();
            int id = 0;
            for (int i = 0; i < 40; i++) ts.add(Workload.task(id++, TaskKind.values()[i % 4], Workload.Size.MEDIUM, i, 0));
            for (int i = 0; i < 40; i++) ts.add(Workload.task(id++, TaskKind.values()[i % 4], Workload.Size.MEDIUM, 100 + i, 600));
            Workload wl = Workload.of(Scenario.SPIKE, ts, CAL);
            for (Mode m : new Mode[]{Mode.ADAPTIVE, Mode.HYBRID}) {
                SchedulerConfig c = cfg(m, 4);
                c.retireAfterMs = 60;
                c.record = true;
                RunResult r = runAndVerify(wl, c, reference(wl));
                check(r.get("parks") >= 1, m.id + ": no worker parked");
                check(r.get("retires") >= 1, m.id + ": no worker retired after idle gap");
                check(r.get("threadsCreated") > r.get("peakActiveWorkers") - 0.5 || r.get("threadsCreated") >= 3,
                        m.id + ": expected re-creation after retirement");
            }
        });

        test("rapid workload changes: alternating bursts every 15 ms", () -> {
            List<TaskSpec> ts = new ArrayList<>();
            int id = 0;
            for (int b = 0; b < 30; b++) {
                int n = b % 2 == 0 ? 30 : 2;
                for (int i = 0; i < n; i++) ts.add(Workload.task(id++, TaskKind.values()[(b + i) % 4], b % 3 == 0 ? Workload.Size.MEDIUM : Workload.Size.SMALL, id * 31L, b * 15.0));
            }
            Workload wl = Workload.of(Scenario.SPIKE, ts, CAL);
            Map<Integer, Long> ref = reference(wl);
            for (Mode m : new Mode[]{Mode.ADAPTIVE, Mode.HYBRID}) {
                SchedulerConfig c = cfg(m, Math.max(4, CORES));
                c.downCooldownMs = 5;
                c.upCooldownMs = 1;
                c.retireAfterMs = 20;
                runAndVerify(wl, c, ref);
            }
        });

        test("stealing: successful steals happen on an uneven workload", () -> {
            Workload wl = Workload.generate(Scenario.UNEVEN, 13, 0.5, 300, 0, CAL, CORES);
            for (Mode m : new Mode[]{Mode.RANDOM_STEAL, Mode.HYBRID}) {
                RunResult r = runAndVerify(wl, cfg(m, Math.max(2, CORES)), null);
                check(r.get("steals") > 0 && r.get("tasksStolen") >= r.get("steals"), m.id + ": no successful steals");
            }
        });

        test("stealing: unsuccessful attempts are detected and counted", () -> {
            Workload wl = Workload.generate(Scenario.CONTINUOUS, 17, 0.5, 0, 500, CAL, CORES);
            RunResult rnd = runAndVerify(wl, cfg(Mode.RANDOM_STEAL, Math.max(3, CORES)), null);
            check(rnd.get("stealFailedEmpty") > 0, "random-steal should probe empty queues");
            runAndVerify(wl, cfg(Mode.HYBRID, Math.max(3, CORES)), null);
        });

        test("stealing: overhead-aware policy rejects tiny tasks under a huge overhead", () -> {
            Workload wl = Workload.generate(Scenario.LIGHT, 19, 0.3, 400, 0, CAL, CORES);
            SchedulerConfig c = cfg(Mode.HYBRID, Math.max(2, CORES));
            c.initialStealOverheadUs = 1_000_000;       // absurd overhead ⇒ (almost) every steal rejected
            c.migrationPenaltyUs = 1_000_000;
            c.minWorkers = c.maxWorkers;
            RunResult r = runAndVerify(wl, c, null);
            check(r.get("stealRejected") > 0, "expected rejections");
            check(r.get("steals") == 0, "no steal should pass with a 1 s overhead");
        });

        test("trace: events are consistent (start after submit, end after start, steals move pending tasks)", () -> {
            Workload wl = Workload.generate(Scenario.UNEVEN, 23, 0.4, 200, 0, CAL, CORES);
            SchedulerConfig c = cfg(Mode.HYBRID, Math.max(2, CORES));
            c.record = true;
            Recorder rec = new Recorder(true);
            Runner.Run r = Runner.execute(wl, c, CAL, rec, () -> false);
            Map<Integer, Integer> stage = new HashMap<>();        // 1 submitted, 2 started, 3 ended
            int starts = 0;
            for (Event e : rec.events()) {
                switch (e.type) {
                    case SUBMIT: check(stage.put(e.task, 1) == null, "double submit"); break;
                    case START: check(Integer.valueOf(1).equals(stage.put(e.task, 2)), "start without pending submit, task " + e.task); starts++; break;
                    case END: check(Integer.valueOf(2).equals(stage.put(e.task, 3)), "end without start"); break;
                    case STEAL: for (int k : e.tasks) check(Integer.valueOf(1).equals(stage.get(k)), "stole a non-pending task " + k); break;
                    default:
                }
            }
            check(starts == wl.tasks.size(), "start events " + starts);
            String json = TraceWriter.full(c, wl, CAL, rec, r.result);
            check(json.startsWith("{") && json.endsWith("}") && json.contains("\"events\""), "trace JSON malformed");
        });

        // ================================================================== WSAMS: Workload Analysis Engine

        test("wsams: balanced, stable workload is detected and Fixed is chosen", () -> {
            // first without any controller overhead: switching would save nothing, so it must be rejected
            Engine z = new Engine(8, StrategyKind.ADAPTIVE);
            for (int k = 0; k < 40; k++) { z.p.even(1.0, 1, 2.0); z.p.busy = 7; z.p.submit(16, 2.0); z.p.complete(16, 2.0, 2.0); z.period(); }
            check(z.prof.recommended == StrategyKind.FIXED && z.st.current == StrategyKind.ADAPTIVE,
                    "with zero measurable overhead the switch must be rejected by the cost-benefit check");
            Engine e = new Engine(8, StrategyKind.ADAPTIVE);
            e.p.active = 8;
            StrategySelector.Decision d = null;
            for (int k = 0; k < 40; k++) {                     // 200 ms of steady arrivals, equal loads, 80% busy
                e.p.even(1.0, 1, 2.0);
                e.p.busy = (k % 5 == 0) ? 6 : 7;
                e.p.submit(16, 2.0);
                e.p.complete(16, 2.0, 2.0);
                e.p.ov.controllerNs += 3_000;                  // the Level-1 controller costs ≈3 µs per period
                d = e.period();
            }
            finite(e.last);
            check(!e.prof.uneven && !e.prof.fluctuating, "balanced workload misclassified: " + e.prof.label);
            check(e.prof.recommended == StrategyKind.FIXED, "expected FIXED, got " + e.prof.recommended);
            check(e.st.current == StrategyKind.FIXED, "engine did not settle on FIXED (still " + e.st.current + ")");
            check(e.last.imbalanceCv < 0.3, "imbalance CV " + e.last.imbalanceCv);
            check(d.verdict == StrategySelector.Verdict.STAY, "should stay once settled");
        });

        test("wsams: fluctuating workload (sudden spike) is detected and Adaptive is chosen", () -> {
            Engine e = new Engine(8, StrategyKind.FIXED);
            e.p.active = 2;
            for (int k = 0; k < 30; k++) { e.p.even(0.5, 0, 1); e.p.busy = 1; e.p.submit(3, 1.0); e.period(); }   // light background
            StrategySelector.Decision d = null;
            boolean spikeSeen = false;
            for (int k = 0; k < 6; k++) {                     // burst: 30× the arrivals, backlog builds
                e.p.even(1.0, 20 + 10 * k, 1.0);
                e.p.busy = 2;
                e.p.submit(90, 1.0);
                d = e.period();
                spikeSeen |= e.last.spike;
            }
            check(spikeSeen, "spike not detected");
            check(e.prof.fluctuating, "not classified as fluctuating: fluct score " + e.last.fluctuationScore);
            check(e.st.current == StrategyKind.ADAPTIVE, "expected switch to ADAPTIVE, now " + e.st.current + " (" + d.reason + ")");
        });

        test("wsams: uneven workload is detected (stealable imbalance) and Hybrid is chosen", () -> {
            Engine e = new Engine(6, StrategyKind.ADAPTIVE);
            e.p.active = 6;
            for (int k = 0; k < 4; k++) {
                e.p.even(0, 0, 1);
                e.p.exec[0] = true; e.p.runningNs[0] = 30_000_000L;           // worker 0: long task running
                e.p.pending[0] = 12; e.p.pendingNs[0] = 60_000_000L;           // … and 60 ms of pending work
                e.p.busy = 1;
                e.p.submit(4, 1.5);
                e.period();
            }
            check(e.last.stealableGapMs > 10, "stealable gap " + e.last.stealableGapMs);
            check(e.last.idleWhileLoaded >= 1, "idle-while-loaded not detected");
            check(e.prof.uneven && e.prof.recommended == StrategyKind.HYBRID, "expected HYBRID, got " + e.prof.label);
            check(e.st.current == StrategyKind.HYBRID, "did not switch to HYBRID");
            check(e.prof.reason.contains("pending and movable") || e.prof.reason.contains("idle worker"), "reason lacks measurements: " + e.prof.reason);
        });

        test("wsams: imbalance from RUNNING tasks only is not treated as stealable", () -> {
            Engine e = new Engine(6, StrategyKind.ADAPTIVE);
            for (int k = 0; k < 6; k++) {
                e.p.even(0, 0, 1);
                e.p.exec[0] = true; e.p.runningNs[0] = 40_000_000L;           // one long task, nothing queued
                e.p.busy = 1;
                e.p.submit(2, 0.5);
                e.period();
            }
            check(e.last.imbalanceCv > 1, "raw CV should be high: " + e.last.imbalanceCv);
            check(e.last.stealableGapMs == 0, "nothing is stealable");
            check(!e.prof.measuredImbalance, "running-only imbalance must not trigger stealing");
            check(e.st.current != StrategyKind.HYBRID, "switched to HYBRID with nothing to steal");
        });

        test("wsams: combined fluctuation + imbalance is evaluated together", () -> {
            Engine e = new Engine(8, StrategyKind.FIXED);
            e.p.active = 4;
            for (int k = 0; k < 20; k++) { e.p.even(0.5, 0, 1); e.p.busy = 2; e.p.submit(2, 1.0); e.period(); }
            for (int k = 0; k < 5; k++) {
                e.p.even(0, 0, 1);
                e.p.exec[0] = true; e.p.runningNs[0] = 20_000_000L;
                e.p.pending[0] = 40; e.p.pendingNs[0] = 80_000_000L;
                e.p.busy = 1;
                e.p.submit(80, 1.0);                                           // burst at the same time
                e.period();
            }
            check(e.prof.uneven && e.prof.fluctuating, "expected both flags, got " + e.prof.label);
            check(e.prof.label.equals("Fluctuating + uneven"), "label " + e.prof.label);
            check(e.prof.recommended == StrategyKind.HYBRID, "combined case should use HYBRID (adaptive sizing + stealing)");
            check(e.prof.reason.contains("also fluctuates"), "combined reason missing: " + e.prof.reason);
        });

        test("wsams: empty workload - no NaN, zero-average imbalance is 0, idle → Adaptive", () -> {
            Engine e = new Engine(4, StrategyKind.FIXED);
            for (int k = 0; k < 20; k++) { e.p.even(0, 0, 1); e.p.busy = 0; e.period(); finite(e.last); }
            check(e.last.imbalanceCv == 0 && e.last.complexityCv == 0 && e.last.arrivalRateTps == 0, "empty metrics not zero");
            check(e.prof.idle, "not classified idle");
            check(e.prof.recommended == StrategyKind.ADAPTIVE, "idle should recommend ADAPTIVE");
            Engine z = new Engine(1, StrategyKind.ADAPTIVE);                  // single worker, zero active edge case
            z.p.active = 0;
            z.period();
            finite(z.last);
        });

        test("wsams: wrong execution-time predictions - measured costs still reveal variation", () -> {
            Engine e = new Engine(4, StrategyKind.ADAPTIVE);
            for (int k = 0; k < 10; k++) {
                e.p.even(1, 2, 1);
                e.p.submit(10, 1.0);                                           // predictor says: all 1 ms
                for (int i = 0; i < 10; i++) e.p.complete(1, i == 0 ? 40.0 : 0.3, 1.0);   // reality: heavy tail
                e.period();
            }
            check(e.last.predictedCv < 0.05, "predicted CV should be ≈0: " + e.last.predictedCv);
            check(e.last.actualCv > 1.5, "actual CV should be high: " + e.last.actualCv);
            check(e.last.complexityCv == Math.max(e.last.predictedCv, e.last.actualCv), "complexity must use the max");
            check(e.last.predictionErrorPct > 50, "prediction error not reported: " + e.last.predictionErrorPct);
        });

        test("wsams: hysteresis - enter and exit thresholds differ", () -> {
            Engine e = new Engine(4, StrategyKind.ADAPTIVE);
            WorkloadMetrics m = new WorkloadMetrics();
            m.activeWorkers = 4; m.pending = 8; m.avgCostMs = 1; m.meanLoadMs = 5; m.stealableGapMs = 4; m.utilization = 0.8;
            m.imbalanceCv = e.cfg.unevenEnterCv - 0.05;                        // below enter: not uneven
            WorkloadProfile p = e.sel.classify(m, null);
            check(!p.uneven, "entered below the enter threshold");
            m.imbalanceCv = e.cfg.unevenEnterCv + 0.3;
            p = e.sel.classify(m, null);
            check(p.uneven, "did not enter above threshold");
            m.imbalanceCv = (e.cfg.unevenEnterCv + e.cfg.unevenExitCv) / 2;    // between exit and enter
            WorkloadProfile q = e.sel.classify(m, p);
            check(q.uneven, "left 'uneven' although above the exit threshold (no hysteresis)");
            m.imbalanceCv = 0;
            q = e.sel.classify(m, q);
            q = e.sel.classify(m, q);
            check(!q.uneven, "did not leave 'uneven' after imbalance vanished");
        });

        test("wsams: switching cooldown, residence and stability hold are enforced", () -> {
            SchedulerConfig cfg = new SchedulerConfig();
            StrategySelector sel = new StrategySelector(cfg);
            long t = 5_000_000_000L;
            StrategySelector.SwitchState st = new StrategySelector.SwitchState(StrategyKind.ADAPTIVE, t);
            st.switched(StrategyKind.FIXED, t, 1);
            WorkloadProfile up = new WorkloadProfile(); up.recommended = StrategyKind.HYBRID; up.uneven = true;
            WorkloadMetrics m = new WorkloadMetrics(); m.stealableGapMs = 50; m.periodMs = 5; m.activeWorkers = 4;
            StrategySelector.Decision d = sel.decide(up, m, st, t + 5_000_000L);
            check(d.verdict == StrategySelector.Verdict.HOLD && d.block.equals("cooldown"), "cooldown not enforced: " + d.verdict + " " + d.block);
            d = sel.decide(up, m, st, t + 20_000_000L);
            check(d.verdict == StrategySelector.Verdict.SWITCH, "escalation after cooldown + confirmation should switch: " + d.reason);
            st.switched(StrategyKind.HYBRID, t + 20_000_000L, 1);
            WorkloadProfile down = new WorkloadProfile(); down.recommended = StrategyKind.FIXED;
            m.controllerUs = 1000; m.stealDecisionUs = 1000;                   // large saving, so only timing can block
            d = sel.decide(down, m, st, t + 40_000_000L);
            check(d.verdict == StrategySelector.Verdict.HOLD && d.block.equals("residence"), "residence not enforced: " + d.block);
            d = sel.decide(down, m, st, t + 70_000_000L);
            check(d.verdict == StrategySelector.Verdict.HOLD && d.block.equals("stability"), "stability hold not enforced: " + d.block);
            d = sel.decide(down, m, st, t + 140_000_000L);
            check(d.verdict == StrategySelector.Verdict.SWITCH, "should simplify after the hold: " + d.verdict + " " + d.reason);
            check(d.reason.contains("Returning to Fixed Thread Pool"), "reason: " + d.reason);
        });

        test("wsams: cost-benefit check rejects a switch that does not pay off", () -> {
            SchedulerConfig cfg = new SchedulerConfig();
            cfg.autoMinSwitchCostUs = 500;
            StrategySelector sel = new StrategySelector(cfg);
            long t = 1_000_000_000L;
            StrategySelector.SwitchState st = new StrategySelector.SwitchState(StrategyKind.ADAPTIVE, t);
            WorkloadProfile down = new WorkloadProfile(); down.recommended = StrategyKind.FIXED;
            WorkloadMetrics m = new WorkloadMetrics(); m.periodMs = 5; m.controllerUs = 0.5;      // tiny saving
            sel.decide(down, m, st, t + 50_000_000L);
            StrategySelector.Decision d = sel.decide(down, m, st, t + 200_000_000L);
            check(d.verdict == StrategySelector.Verdict.REJECT && d.block.equals("cost"), "expected cost rejection, got " + d.verdict);
            check(d.reason.contains("does not justify"), "reason: " + d.reason);
            check(st.current == StrategyKind.ADAPTIVE, "strategy changed despite rejection");
        });

        test("wsams: oscillating workload cannot cause excessive switching", () -> {
            Engine e = new Engine(8, StrategyKind.ADAPTIVE);
            int periods = (int) (2000 / e.cfg.autoAnalysisMs);                 // 2 s of alternating extremes
            for (int k = 0; k < periods; k++) {
                if (k % 2 == 0) {
                    e.p.even(0, 0, 1);
                    e.p.exec[0] = true; e.p.runningNs[0] = 20_000_000L; e.p.pending[0] = 30; e.p.pendingNs[0] = 60_000_000L;
                    e.p.busy = 1; e.p.submit(120, 1.0);
                } else { e.p.even(1, 1, 1); e.p.busy = 7; e.p.submit(1, 1.0); }
                e.period();
            }
            double perSec = e.switches / 2.0;
            check(perSec <= e.cfg.autoMaxSwitchesPerSec, "too many switches: " + e.switches + " in 2 s");
            check(e.switches <= periods / 4, "switching every few periods: " + e.switches);
        });

        test("wsams: AUTO switches strategies during a real run; every task exactly once", () -> {
            Workload wl = Workload.generate(Scenario.DYNAMIC, 31, 0.5, 0, 1500, CAL, CORES);
            Map<Integer, Long> ref = reference(wl);
            SchedulerConfig c = cfg(Mode.AUTO, Math.max(4, CORES));
            c.record = true;
            RunResult r = runAndVerify(wl, c, ref);
            check(r.get("strategyTransitions") >= 2, "expected run-time strategy switches, got " + r.get("strategyTransitions"));
            check(r.get("analyses") > 50, "analysis engine did not run");
            double total = r.get("timeFixedMs") + r.get("timeAdaptiveMs") + r.get("timeHybridMs");
            check(Math.abs(total - r.wallMs()) < 0.05 * r.wallMs() + 5, "time-in-strategy does not add up: " + total + " vs " + r.wallMs());
            check(r.strategySegments != null && r.strategySegments.size() == r.get("strategyTransitions") + 1, "timeline segments inconsistent");
        });

        test("wsams: forced strategy switches every 0.5 ms while tasks run - no loss, no duplicates, no deadlock", () -> {
            for (int round = 0; round < 3; round++) {
                SchedulerConfig c = cfg(Mode.AUTO, Math.max(4, CORES));
                c.retireAfterMs = 15;
                c.downCooldownMs = 3;
                Pool pool = Pool.create(c, new CostPredictor(CAL, true), Recorder.off());
                WorkloadAwareScheduler ws = (WorkloadAwareScheduler) pool;
                int per = 1500, prod = 4;
                List<Task> all = new ArrayList<>();
                for (int i = 0; i < per * prod; i++)
                    all.add(new Task(new TaskSpec(i, TaskKind.values()[i % 4], i % 50 == 0 ? 40 : 2 + i % 7, i, 0)));
                pool.start(System.nanoTime(), all.size());
                AtomicBoolean go = new AtomicBoolean(true);
                Thread chaos = new Thread(() -> {
                    StrategyKind[] ks = StrategyKind.values();
                    int i = 0;
                    while (go.get()) {
                        ws.forceStrategy(ks[i++ % 3], "chaos");
                        LockSupport.parkNanos(500_000);
                    }
                });
                chaos.start();
                List<Thread> ps = new ArrayList<>();
                for (int p = 0; p < prod; p++) {
                    int base = p * per;
                    ps.add(new Thread(() -> { for (int i = 0; i < per; i++) { pool.submit(all.get(base + i)); if (i % 100 == 0) LockSupport.parkNanos(200_000); } }));
                }
                for (Thread t : ps) t.start();
                for (Thread t : ps) t.join();
                boolean done = pool.awaitCompletion(60_000);
                go.set(false);
                chaos.join();
                check(done, "did not complete under forced switching (lost task?)");
                check(ws.controller().transitions().transitions.sum() > 20, "chaos thread did not switch");
                check(pool.shutdown() == 0, "threads stuck at shutdown");
                for (Task t : all) check(t.execCount.get() == 1, "task " + t.id() + " executed " + t.execCount.get() + " times");
            }
        });

        test("wsams: shutdown while switching with pending work never hangs", () -> {
            for (int i = 0; i < 15; i++) {
                SchedulerConfig c = cfg(Mode.AUTO, 4);
                Pool pool = Pool.create(c, new CostPredictor(CAL, false), Recorder.off());
                pool.start(System.nanoTime(), 1_000_000);
                for (int k = 0; k < 60; k++) pool.submit(new Task(new TaskSpec(k, TaskKind.PRIMES, 80, k, 0)));
                ((WorkloadAwareScheduler) pool).forceStrategy(StrategyKind.values()[i % 3], "test");
                check(pool.shutdown() == 0, "threads did not terminate");
            }
        });

        test("wsams: correctness under continuous incoming workloads (continuous + dynamic + spike)", () -> {
            for (Scenario sc : new Scenario[]{Scenario.CONTINUOUS, Scenario.DYNAMIC, Scenario.SPIKE}) {
                Workload wl = Workload.generate(sc, 37, 0.4, 0, 700, CAL, CORES);
                runAndVerify(wl, cfg(Mode.AUTO, Math.max(3, CORES)), reference(wl));
            }
        });

        test("wsams: wrong calibration (5x off, no learning) still executes correctly", () -> {
            Calibration wrong = new Calibration();
            for (int i = 0; i < wrong.usPerUnit.length; i++) wrong.usPerUnit[i] = CAL.usPerUnit[i] * (i % 2 == 0 ? 5 : 0.2);
            Workload wl = Workload.generate(Scenario.UNEVEN, 41, 0.4, 250, 0, CAL, CORES);
            SchedulerConfig c = cfg(Mode.AUTO, Math.max(2, CORES));
            c.learn = false;
            Runner.Run r = Runner.execute(wl, c, wrong, Recorder.off(), () -> false);
            check(r.result.correct(), "AUTO incorrect with a wrong predictor");
        });

        test("wsams: trace contains analyses, switches and explanations from real decisions", () -> {
            Workload wl = Workload.generate(Scenario.DYNAMIC, 43, 0.4, 0, 1000, CAL, CORES);
            SchedulerConfig c = cfg(Mode.AUTO, Math.max(4, CORES));
            c.record = true;
            Recorder rec = new Recorder(true);
            Runner.Run r = Runner.execute(wl, c, CAL, rec, () -> false);
            check(r.result.correct(), "incorrect run");
            int an = 0, sw = 0;
            for (Event e : rec.events()) {
                if (e.type == Event.Type.ANALYSIS) { an++; check(e.v != null && e.v.length == WorkloadMetrics.KEYS.length, "analysis vector"); }
                if (e.type == Event.Type.STRATEGY) { sw++; check(e.text != null && e.text.length() > 30, "switch without explanation"); }
            }
            check(an > 20 && sw >= 1, "analyses " + an + ", switches " + sw);
            check(sw == r.result.get("strategyTransitions") + 1, "STRATEGY events (incl. initial) != transitions + 1");
            String json = TraceWriter.full(c, wl, CAL, rec, r.result);
            check(json.contains("\"ty\":\"strategy\"") && json.contains("\"ty\":\"analysis\""), "trace JSON lacks WSAMS events");
        });

        test("benchmark: six modes + ablation variants run on identical workloads", () -> {
            Benchmark.Options o = new Benchmark.Options();
            o.scenarios = List.of(Scenario.UNEVEN);
            o.repeats = 1;
            o.scale = 0.3;
            o.count = 120;
            o.warmup = false;
            Benchmark.Result res = Benchmark.run(o, CAL, (d, t, m) -> {}, () -> false);
            check(res.scenarios.get(0).modes.size() == 6, "expected six modes");
            for (Benchmark.ModeStats ms : res.scenarios.get(0).modes.values()) check(ms.allCorrect, ms.variant.id + " incorrect");
            o.variants = Benchmark.ablationVariants();
            res = Benchmark.run(o, CAL, (d, t, m) -> {}, () -> false);
            check(res.scenarios.get(0).modes.size() == 5, "expected five ablation configurations");
            Benchmark.ModeStats sf = res.scenarios.get(0).modes.get("steal-fixed");
            check(sf.median.get("resizesUp") == 0 && sf.median.get("peakActiveWorkers") == CORES, "steal-fixed should never resize");
            check(Benchmark.toJson(res).contains("\"variability\""), "variability missing from JSON");
        });
    }
}
