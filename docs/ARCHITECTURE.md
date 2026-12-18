# Architecture

## System diagram

```mermaid
flowchart LR
    subgraph Producer["Producer thread (Runner)"]
        WG["Workload generator<br/>deterministic TaskSpecs<br/>+ arrival times"] --> SUB["submit(task)<br/>at arrival time"]
    end

    subgraph Pool["Pool (one of 6 modes)"]
        direction TB
        PRED["CostPredictor<br/>coef[kind][size-bucket]<br/>lock-free EWMA"]
        subgraph Q["Queues"]
            CQ["CentralQueue<br/>(modes 1-3)<br/>mutex + condition"]
            D0["WorkerDeque 0"]
            D1["WorkerDeque 1"]
            DN["WorkerDeque n"]
        end
        subgraph W["Worker threads (platform threads = OS threads)"]
            W0["Worker 0"]
            W1["Worker 1"]
            WN["Worker n<br/>(may be parked/retired)"]
        end
        MON["Monitor thread<br/>• samples metrics<br/>• Level-1 controller"]
        POL["StealPolicy<br/>(pure functions)<br/>victim ranking, batch plan"]
    end

    SUB -->|predict cost| PRED
    SUB -->|"round-robin (modes 4-5)"| D0 & D1 & DN
    SUB -->|"FIFO (modes 1-3)"| CQ
    CQ --> W0 & W1 & WN
    D0 --> W0
    D1 --> W1
    DN --> WN
    W1 -. "steal batch (Level 2)" .-> D0
    W1 --- POL
    MON -->|"activate / park"| W
    MON -->|reads backlog| Q
    W -->|"observe actual time"| PRED
    W --> REC["Recorder<br/>event trace (optional)"]
    MON --> REC
    REC --> OUT["CLI --explain / --trace JSON<br/>RunResult metrics → Benchmark"]
```

## Thread inventory during a run

| Thread | Count | Role |
|---|---|---|
| Producer (caller of `Runner.execute`) | 1 | Submits tasks at their arrival times, then blocks on the completion condition variable |
| Worker `sched-<mode>-w<i>` | 1 … `maxWorkers` | Executes tasks; in modes 4–5 also steals |
| Monitor `sched-monitor` | 1 | Samples metrics every `sampleMs`; in modes 3 and 5 runs the controller every `tickMs` |

All threads are Java **platform threads**: each is a native OS thread scheduled by the Linux kernel. The project does not use virtual threads, `ForkJoinPool`, `ExecutorService` or any work-stealing library.

## Module-by-module

| Package / class | Responsibility | OS concepts |
|---|---|---|
| `core.TaskKind`, `TaskSpec`, `Task` | Task description, the input characteristics (`workUnits`), and per-task bookkeeping (timestamps, origin, executor, `execCount`) | – |
| `core.Kernels` | The real computations: matrix multiply, prime sieve, sort, image pipeline. Each returns a checksum. | CPU-bound work |
| `core.Calibration` | Measures µs per work unit for each kernel on this machine, after a JIT warm-up | – |
| `core.CostPredictor` | Execution-time prediction: `coef[kind][log2 bucket] × units`, updated by EWMA on completion using lock-free CAS | atomics, CAS loops |
| `core.WorkerDeque` | Per-worker double-ended queue: `ReentrantLock` + `ArrayDeque`, with atomic mirrors of count and predicted cost for lock-free victim ranking | mutex, critical sections |
| `core.CentralQueue` | Shared FIFO for conventional pools: mutex + `Condition notEmpty` | producer–consumer, condition variables |
| `core.SyncStats` | Lock-contention accounting (`tryLock` fast path, timed slow path) | synchronization overhead |
| `core.WorkerSlot` | A worker position that outlives its thread: deque, state, current task, accounting, a per-worker sleep lock and condition | thread lifecycle |
| `core.Pool` | Shared base: thread creation, parking, retirement and re-creation; execution with exactly-once checks; completion signalling; the monitor thread and the Level-1 adaptive controller | thread pool, condition variables, lost-wake-up prevention |
| `core.CentralPool` | Modes 1–3 (sequential, fixed, adaptive without stealing) | – |
| `core.StealPool` | Modes 4–5: round-robin placement, randomized stealing, and the proposed intelligent stealing | load balancing |
| `core.StealPolicy` | Pure decision logic: victim ranking and the benefit/overhead batch planner | – |
| `core.SchedulerConfig`, `Mode`, `WorkerState` | Tunables, modes, states | – |
| `workload.Scenario`, `Workload` | The seven scenarios, generated deterministically from (scenario, seed, scale, calibration, cores) | – |
| `trace.*` | `Event`, `Sample`, `Recorder` (thread-safe append log), JSON writer, trace export | – |
| `bench.Runner` | Runs one workload in one mode; verifies correctness; computes all metrics | – |
| `bench.Benchmark` | Warm-up, interleaved repeats, medians, speedup and reduction, JSON/CSV/table output | – |
| `bench.SystemStats` | `/proc/stat` (machine CPU), `/proc/self/statm` (RSS), process CPU time, GC statistics | OS interfaces |
| `core.WorkloadAwareScheduler` | Mode 6 (`auto`, WSAMS): a `StealPool` whose controller and balancing method are switched at runtime | – |
| `analysis.*` | WSAMS workload analysis, strategy selection and transitions (see [WSAMS.md](WSAMS.md)) | lock-free counters, volatile publication |
| `gui.*` | Swing visualisation built on the trace (added; the original project had no GUI) | event-dispatch thread, `SwingWorker` |
| `Main` | CLI: `run`, `bench`, `ablation`, `calibrate`, `gui` | – |

## Worker state machine

```mermaid
stateDiagram-v2
    [*] --> NOT_STARTED
    NOT_STARTED --> IDLE: controller activates slot<br/>(new Thread().start())
    IDLE --> EXECUTING: task from own deque / central queue
    EXECUTING --> IDLE: task finished
    IDLE --> STEALING: own deque empty (modes 4-5)
    STEALING --> IDLE: steal accepted / rejected / failed
    IDLE --> IDLE: idleSleep (timed wait on condition)
    IDLE --> PARKED: id ≥ activeTarget and own deque empty
    PARKED --> IDLE: controller re-activates<br/>(signal, thread reused)
    PARKED --> RETIRED: parked > retireAfterMs<br/>(thread exits)
    RETIRED --> IDLE: controller re-activates<br/>(join old, create new thread)
```

## Synchronization design

**Locks and what they protect**

| Lock | Protects | Held for |
|---|---|---|
| `WorkerDeque.lock` (one per worker) | that worker's `ArrayDeque` and the atomic mirrors | one push, one pop, or one batch plan plus extraction (O(maxBatch)) |
| `CentralQueue.lock` | the shared FIFO; `notEmpty` condition | one push or pop, or a timed wait |
| `WorkerSlot.sleepLock` (one per worker) | wake epoch; parking, retirement and reactivation handshake | a condition wait |
| `Pool.doneLock` | completion condition | signalling |
| `Recorder.lock` | the event list (only when recording) | one append |

**Deadlock prevention.** No code path holds two of these locks at once. A thief extracts its batch under the victim's lock, releases it, and only then locks its own deque to insert the batch. The controller never takes a deque lock. Because there is never a second lock acquired while one is held, a lock-order cycle cannot form, so circular wait (one of Coffman's four necessary conditions) is impossible.

**Exactly-once execution.** A pending task reference is in exactly one place at any time: one queue, or the private list of the one thief that removed it under the victim's lock. Removal always happens before execution, and running tasks are never in a queue, so they cannot be stolen or duplicated. `Task.execCount` is an independent check: the executor increments it, and anything other than 1 is reported (`duplicates`/`missing` metrics, and asserted by the tests).

**No lost wake-ups.** Idle workers sleep with a Dekker-style handshake on volatile and atomic variables. Java volatiles and atomics are sequentially consistent.

```
worker:    e = wakeEpoch; sleeping = true; if (own deque non-empty) return; lock; while (wakeEpoch == e) await(timeout)
submitter: push(task) [atomic count++]; if (sleeping) { lock; wakeEpoch++; signal }
```

Either the worker sees the new task, or the submitter sees `sleeping == true` and bumps the epoch under the lock. Timeouts (50 µs to 2 ms exponential backoff) also bound the latency for steal opportunities that appear without a direct wake-up.

**Parking race.** The controller first publishes the new `activeTarget`, then signals the slot under its `sleepLock`. A parked worker re-checks `activeTarget` under that same lock before it waits and before it decides to retire. Activation therefore either wakes a waiting thread, or finds the slot already `RETIRED` and creates a new thread, joining the exited one first.

**Orphaned tasks.** In rare cases a submission can target a worker in the same instant it is deactivated. Such tasks are not lost: victim ranking puts workers whose owner is parked or retired first, and their tasks are always rescued. A worker never retires while its deque is non-empty.

## Instrumentation and measurement separation

When recording is off (every timed benchmark run), each instrumentation point costs one branch (`rec.on()`). Counters are `LongAdder`s or owner-written volatiles. The steal-overhead measurement excludes the time spent formatting explanation text, so the scheduler behaves the same whether or not it is observed.

## WSAMS extension (mode 6)

The extension adds no thread and no lock. Its parts sit on the existing structure:

| Existing part | What WSAMS adds |
|---|---|
| Monitor thread | `onMonitorTick` → `AdaptiveStrategyController.tick` every 5 ms: analyse, classify, decide, maybe switch. The Level-1 controller tick runs only when `resizingAllowed()`, and its duration is now timed (`controllerNs`). |
| Worker loop (`StealPool`) | `stealKind()` is read on each idle iteration: INTELLIGENT (the original policy) or BASIC (one task from the fullest or orphaned deque). The decision time is measured (`stealDecisionNs`). |
| Submission / completion | `onSubmitted` / `onCompleted` feed `TaskStats` (lock-free adders). |
| Recorder | New `analysis`, `strategy` and `strategy-hold` events. |

The full design, formulas and safety argument are in [WSAMS.md](WSAMS.md).

## GUI (`os.sched.gui`, added)

The original project visualised runs only through JSON traces and `tools/plot_results.py`. It had **no Swing GUI**. The new GUI reuses the trace system: it runs a real recorded run on a background thread, then `TraceModel` rebuilds the exact state at any instant (queue lengths, running tasks, active workers, strategy, latest analysis) from the events. Replay therefore never re-executes or invents anything, and it is separate from timed benchmarks, which record nothing.

| Class | Shows |
|---|---|
| `MainView` | controls (scenario, mode, scale, seed, workers), replay (play, step, next switch, speed, slider), decision log with filters, transitions table, summary |
| `FlowPanel` | the analyse → classify → decide → switch → execute cycle, with the active stage highlighted |
| `StrategyPanel` | the three strategy cards, current one highlighted |
| `MetricsPanel` | workload characteristics A–E with threshold bars and the current classification |
| `WorkerPanel` | per-worker state, queue length and predicted load, steal arrows |
| `TimelinePanel` | strategy band over time, active and busy workers, switch markers, playhead (click to seek) |
| `BenchmarkPanel` | runs the benchmark or ablation in a `SwingWorker` and shows the table |
