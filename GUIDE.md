# Adaptive Multicore Task Scheduler with Intelligent Work Stealing

An Operating Systems project in **Java 17+** with **zero external dependencies**. It implements a dual-level scheduler built from real threads, mutexes, condition variables and atomics:

* **Level 1: adaptive thread pool.** A controller activates, parks, retires and re-creates worker threads. It decides from the estimated pending work, the remaining time of running tasks, the arrival rate, busy and idle workers, machine CPU load and the logical core count, using thresholds, cooldowns and min/max limits.
* **Level 2: predictive, overhead-aware work stealing.** Each worker owns a thread-safe deque. An idle worker ranks the others by estimated remaining workload, picks the best victim, chooses an **adaptive batch size** with a benefit model, and steals **only if the benefit justifies the measured overhead**. Task costs come from a predictor that learns from completed tasks.

**Extension: WSAMS, mode 6 (`auto`).** A Workload Analysis Engine measures the running workload every 5 ms (volume, task-cost complexity, queue imbalance, fluctuation, scheduling overhead). It then switches the scheduler between three strategies while it runs: **A Fixed pool**, **B Adaptive pool** and **C Hybrid intelligent stealing**. Switching uses hysteresis, cooldowns, a minimum residence time and a cost/benefit test, and every decision is explained. A new **Swing GUI** visualises the analysis, the decisions, the transitions and the workers, with step-by-step replay. See **[docs/WSAMS.md](docs/WSAMS.md)**.

It is compared against four baselines on identical workloads: **sequential**, **fixed pool**, **adaptive pool without stealing**, and **fixed pool with randomized stealing**. All tasks are real computations (matrix multiplication, prime sieve, sorting, image processing). Nothing sleeps.

```
$ java -jar build/adaptive-scheduler.jar run --mode hybrid --scenario spike --explain 20     # excerpt
     22.928 ms  RESIZE  Workload increased above the scaling threshold: 14 pending tasks ≈ 7.0 ms of estimated work, 7.05 ms
                        per active worker (threshold 6.0 ms). Activating 1 worker thread (1 → 2).
     26.316 ms  STEAL   Worker 1 is idle. Worker 0 has the highest estimated remaining workload (6.15 ms: 11 pending + 0.03 ms
                        of its running task). Adaptive batch: transferred 4 pending tasks (≈3.25 ms) to worker 1. Victim
                        6.08 → 2.83 ms, thief 0 → 3.26 ms; estimated benefit 2.82 ms vs 13.2 µs overhead.
     38.119 ms  REJECT  Worker 0 is idle but did not steal from worker 1 (best candidate, load 0.48 ms): moving tasks would
                        not finish the work sooner — the victim will reach its 1 pending task before a thief could.
     53.871 ms  RESIZE  Workload decreased: 0 of 2 active workers busy (smoothed idle 79% > threshold 35%) … Parking 1
                        worker thread (2 → 1); parked threads are reused if load returns and retire after 750 ms.
```

![WSAMS GUI: AUTO on the dynamic scenario at its 6th strategy switch](results/screens/auto-dynamic-switch6.png)

*The GUI, replaying a real AUTO run of the `dynamic` scenario at its 6th switch. More screenshots are in `results/screens/`.*

---

## Contents

| Document | What it covers |
|---|---|
| [docs/WSAMS.md](docs/WSAMS.md) | **The extension:** simple and technical explanation, metric formulas, selection rules, switching pseudocode, flowcharts, safety argument, configuration, measured overhead and limitations |
| [docs/CHANGES.md](docs/CHANGES.md) | Files added and modified by the extension |
| [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) | System diagram, thread inventory, module-by-module explanation, worker state machine, synchronization design (deadlock, race and lost-wake-up prevention) |
| [docs/ALGORITHM.md](docs/ALGORITHM.md) | Pseudocode and flowcharts for the predictor, worker loop, adaptive controller and intelligent stealing |
| [docs/TESTING.md](docs/TESTING.md) | Automated test suite mapped to the reliability requirements |
| [docs/RESULTS.md](docs/RESULTS.md) | Measured benchmark results, methodology, charts, honest analysis |
| [docs/DEMO.md](docs/DEMO.md) | Step-by-step presentation script, including the GUI demo |

## Requirements and installation

* **JDK 17 or newer.** That is the only requirement.
  * Ubuntu/Debian: `sudo apt install openjdk-17-jdk` (or `openjdk-21-jdk`)
  * Fedora: `sudo dnf install java-17-openjdk-devel`
  * macOS: `brew install openjdk@17`. Windows: install Temurin 17+ and use Git Bash for `build.sh`.
* Linux is recommended: machine-wide CPU (`/proc/stat`) and resident memory (`/proc/self/statm`) are read from `/proc`. On other systems these fall back to JVM figures.
* Optional: Python 3 with `matplotlib` (`pip install matplotlib`) to render charts.
* Optional: Maven. `pom.xml` is provided for IDE import (`mvn package`).

## Build, test, run

```bash
./build.sh            # → build/adaptive-scheduler.jar and build/tests.jar
./build.sh test       # build and run the 44 automated tests (≈35 s)

J="java -Dstdout.encoding=UTF-8 -jar build/adaptive-scheduler.jar"
$J                                                     # help
$J run   --mode hybrid --scenario uneven --explain 20  # one run + metrics + explained decisions
$J run   --mode fixed  --scenario heavy                # any mode × any scenario
$J run   --mode hybrid --scenario spike --trace results/trace.json   # full event trace (JSON)
$J bench --scenarios all --modes all --repeats 5 --out results/bench.json --csv results/bench.csv
$J run   --mode auto --scenario dynamic --explain 40   # WSAMS: watch it switch strategies
$J gui                                                 # Swing GUI: analysis, decisions, timeline, replay
$J ablation --scenarios balanced,uneven,spike,dynamic --repeats 5 --out results/ablation.json --csv results/ablation.csv
$J calibrate                                           # per-kernel cost coefficients on this machine
python3 tools/plot_results.py results/bench.json       # charts → results/charts/
python3 tools/plot_results.py --trace results/trace.json   # Gantt chart of one run
```

(`-Dstdout.encoding=UTF-8` only makes symbols such as µ and → print correctly on older terminals.)

**Modes:** `sequential` · `fixed` · `adaptive` · `random-steal` · `hybrid` · `auto` (WSAMS)
**Scenarios:** `light` (many tiny tasks) · `heavy` (few large) · `balanced` · `uneven` (heavy-tailed) · `spike` (sudden bursts) · `decreasing` (decaying arrival rate) · `continuous` (Poisson arrivals at ≈70% capacity) · `dynamic` (5 phases: steady → surge → heavy-tailed costs → decline → steady; for WSAMS)
**Workload options:** `--scale` (task size multiplier) · `--count` · `--duration` · `--seed`
**Scheduler options:** any `SchedulerConfig` field (WSAMS fields: see [docs/WSAMS.md §6](docs/WSAMS.md)), e.g. `--workers 8 --minWorkers 2 --maxBatch 16 --gainFactor 1.5 --scaleUpBacklogMs 4 --downCooldownMs 50 --retireAfterMs 500 --cpuGuardPct 90`

### Reading `run` output

| Metric | Meaning |
|---|---|
| `wallMs`, `throughputTps` | Total execution time (pool start → last task end); tasks per second |
| `cpuUtilPct` / `systemCpuPct` | OS-measured: this process's CPU time ÷ (wall × cores); whole machine from `/proc/stat` |
| `workerUtilPct`, `busyMs`, `idleMs`, `activeWorkerMs` | Scheduler view: time executing ÷ time active (not parked) |
| `avgWaitMs`, `p95WaitMs`, `avgTurnaroundMs` | Submission → start; submission → end |
| `avgActiveWorkers`, `peakActiveWorkers`, `resizesUp/Down`, `parks`, `unparks`, `retires` | Pool dynamics |
| `stealAttempts`, `steals`, `tasksStolen`, `stealRejected`, `stealFailedEmpty`, `stealOverheadEstimateUs` | Work stealing (successful and unsuccessful) |
| `lockAcquisitions`, `lockContended`, `lockWaitMs`, `syncOverheadMs/Pct` | Synchronization overhead |
| `threadsCreated`, `threadCreateMs`, `threadCreateAvgUs` | Thread creation overhead (create → running) |
| `peakRssMb`, `rssGrowthMb`, `peakHeapMb`, `gcMs` | Memory (resident set from `/proc`; JVM heap; GC time) |
| `predictionMapePct` | Mean absolute % error of the execution-time predictor |
| `maxWaitMs`, `avgResponseMs`, `maxResponseMs` | Worst wait; submission → end (response) |
| `controllerMs`, `stealDecisionMs`, `schedDecisionMs/Pct` | Time spent deciding: controller ticks, choosing what to steal, their sum and its share of worker time |
| `analysisMs`, `analysisCpuMs`, `analyses` | WSAMS analysis cost (wall and CPU) and count |
| `strategyTransitions`, `strategyRejects`, `strategyHolds`, `transitionOverheadUs` | WSAMS switches, refused and postponed switches, total switch time |
| `timeFixedMs`, `timeAdaptiveMs`, `timeHybridMs` | WSAMS time spent in each strategy |
| `duplicates`, `missing`, `taskErrors` | Correctness: must all be 0 |

## Project layout

```
adaptive-scheduler/
├── build.sh                         JDK-only build (+ "test")
├── pom.xml                          optional Maven build
├── src/main/java/os/sched/
│   ├── Main.java                    CLI: run | bench | ablation | calibrate | gui
│   ├── core/                        ── scheduling engine ──
│   │   ├── Pool.java                thread lifecycle, parking/retiring, execution, monitor + Level-1 controller
│   │   ├── CentralPool.java         modes 1-3 (shared FIFO)
│   │   ├── StealPool.java           modes 4-6 (per-worker deques, random / intelligent / basic sharing)
│   │   ├── WorkloadAwareScheduler.java  mode 6 AUTO (WSAMS): StealPool + runtime strategy switching
│   │   ├── StealPolicy.java         pure victim-ranking and batch/benefit/overhead decision logic
│   │   ├── WorkerDeque.java         thread-safe double-ended queue (mutex + atomic mirrors)
│   │   ├── CentralQueue.java        mutex + condition-variable producer–consumer queue
│   │   ├── CostPredictor.java       learned execution-time prediction (lock-free CAS)
│   │   ├── Kernels.java             real workloads: matrix, primes, sort, image pipeline
│   │   ├── WorkerSlot.java, WorkerState.java, Task*.java, Mode.java, SchedulerConfig.java, SyncStats.java, Calibration.java
│   ├── analysis/                    ── WSAMS ── analyzer, selector, transition manager, controller, metrics
│   ├── gui/                         Swing GUI (new) built on the trace: panels, timeline, replay, benchmark tab
│   ├── workload/                    Scenario + deterministic Workload generator
│   ├── bench/                       Runner (one measured run), Benchmark (medians), SystemStats (/proc)
│   └── trace/                       Event, Sample, Recorder, JSON writer, trace export
├── src/test/java/os/sched/TestMain.java   44 automated tests with deadlock watchdog
├── tools/plot_results.py            optional charts / Gantt from JSON
├── docs/                            architecture, algorithms, testing, results, demo
└── results/                         measured results (10-core run), ablation, GUI screenshots; v1-2core/ = original results
```

## How it works (short version)

**Execution model.** A producer thread submits each task at its arrival time. Modes 1–3 push to one shared FIFO (`ReentrantLock` + `Condition`). Modes 4–5 distribute tasks round-robin into per-worker deques. The owner takes from the front (oldest first), and thieves take from the back. The caller waits on a completion condition variable. Every worker is a platform thread, which is a native OS thread.

**Level 1 controller** (monitor thread, every 2 ms):
`desired = clamp(ceil(max(remaining_work / horizon, arrival_rate / target_util, busy)), min, min(max, busy + pending))`.
It grows the pool (respecting the up-cooldown, step limit and CPU guard) by signalling parked threads (reuse) or creating threads. It shrinks the pool (respecting the down-cooldown and a smoothed idle threshold) by lowering the active target; surplus workers park once their deque is empty. A thread parked longer than `retireAfterMs` exits, and its slot creates a new thread on demand. Every decision is logged with a human-readable reason.

**Level 2 stealing:** for a victim with remaining load `L` (pending + rest of its running task), stealing its `k` newest tasks of cost `S_k` at overhead `O_k` gives
`benefit(k) = L − max(L − S_k, S_k + O_k)`.
The thief picks `k* = argmax benefit`, accepts only if `benefit ≥ gainFactor × O_k*`, and learns `O` from measured steal durations. Tasks queued at parked workers are always rescued. Only pending tasks move, and running tasks are never touched. Details: [docs/ALGORITHM.md](docs/ALGORITHM.md).

**Correctness:** a task is in exactly one queue, or in one thief's hands, at a time. Removal happens under the queue's lock, before execution. No code path ever holds two locks (so there are no deadlocks). Idle sleeping uses an epoch handshake, so there are no lost wake-ups. `execCount` verifies exactly-once execution at runtime, and the tests check results against an independent sequential computation.

## Results in one paragraph

Measured on a 10-core laptop (4 performance + 6 efficiency cores; [docs/RESULTS.md](docs/RESULTS.md)), across 340 timed runs, all correct. The parallel modes reached **6.3–8.7× over sequential** on batch workloads and were within run-to-run noise of each other, except on `uneven`, where hybrid was 9% faster than the fixed pool. **AUTO (WSAMS)** was never far from the best mode in any scenario. On `spike`, `decreasing` and `dynamic` it held 36–57% fewer worker-thread seconds than the fixed pool, like adaptive and hybrid. Its analysis cost ≈9–14 µs CPU per 5 ms period, and a switch ≈4 µs. It used all three strategies on the `dynamic` scenario without scripted transitions. **It was not faster:** it had the highest (though sub-millisecond) average wait on `dynamic` and `continuous`. In the ablation, intelligent stealing with a *fixed* worker count beat every adaptive variant on `uneven` by ≈20%, because adaptive variants (AUTO included) start with one worker. The original 2-core results are in `results/v1-2core/`.

## Limitations

* **Test machine.** The current results come from one 10-core laptop with asymmetric cores (efficiency cores run tasks ≈1.5–2× slower). Run-to-run variation is 3–14% on batch scenarios, so differences below that are not significant. The original results came from a 2-vCPU VM (`results/v1-2core/`).
* **WSAMS is heuristic.** Its thresholds were tuned on millisecond-scale tasks on this machine. It reacts after ≥ 10 ms (escalation) or ≥ 60 ms (simplification), so it misses shorter bursts, and it cannot beat the best single strategy for a steady workload by construction. See [docs/WSAMS.md §9](docs/WSAMS.md).
* **GUI.** The Swing GUI replays a recorded run (recording adds overhead). Timed benchmarks are run without recording, and their numbers, not the replay's, are the measurements.
* **JVM effects.** JIT compilation, garbage collection and safepoints add noise. The benchmark mitigates this with warm-up runs, interleaving, medians and `System.gc()` between runs, and reports `gcMs`. They are not eliminated.
* **CPU affinity.** Pure Java cannot pin individual threads to cores (the spec lists affinity as optional). The whole JVM can be pinned with `taskset -c <cpus> java …`.
* **External submission only.** Tasks come from an external producer and do not spawn subtasks (no fork–join). Classic work stealing shines most with recursive task trees.
* **Start-up placement.** Adaptive modes start at `minWorkers`. In batch scenarios every task lands on the first worker's deque before the controller's first tick, and the others rebalance through batch steals (capped at `maxBatch`). Starting with more workers (`--minWorkers`) or placing work by predicted load would avoid this, at the cost of more idle threads.
* **Predictor.** The predictor is a per-(kind, size-class) linear model. Its error is about 8–15% single-threaded and 15–20% under contention, and it is worse for tasks whose cost depends on data rather than size.
* **Heuristic overhead estimate.** The steal overhead (an EWMA of measured durations) is shared and updated without locking, so concurrent updates may be lost. This is acceptable for a heuristic, but it is not exact.
* **Thresholds.** Controller thresholds (6 ms backlog horizon, 35% idle, 4/30 ms cooldowns) were tuned for millisecond-scale tasks. Very different task granularities need different values (all are configurable).
* **Rate-limited rejection log.** Rejected steals are always counted, but logged at most every 3 ms per worker so traces stay readable.

## License / academic use

Written as a university Operating Systems project. Cite it as your own work only if you understand and can explain every part. The docs are written to help with that.
