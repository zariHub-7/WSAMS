# WSAMS — Workload-Aware Self-Adaptive Multicore Scheduling

Mode 6, `auto`. This is the extension added on top of the original five-mode scheduler. The original scheduler made **one** strategy smarter. WSAMS measures the workload while it runs and **chooses which strategy to use at each moment**:

| | Strategy | Level-1 pool controller | How an idle worker finds work |
|---|---|---|---|
| **A** | Fixed Thread Pool | paused: the worker count is frozen | basic sharing: take one task from the worker with the most queued tasks |
| **B** | Adaptive Thread Pool | on: grows, parks, retires workers | basic sharing |
| **C** | Hybrid (the original proposed scheduler) | on | intelligent stealing: prediction, victim ranking, adaptive batch, cost/benefit test |

## 1. Simple explanation

Think of a kitchen. When orders arrive at a steady rate and every dish takes about the same time, the kitchen runs best with a fixed crew and nobody re-planning: that is **Fixed**. When the rush hour starts and stops, you call cooks in and send them home: that is **Adaptive**. When some dishes take ten times longer than others and one cook's pile is far bigger than the rest, an idle cook should take over part of that pile, but only if carrying it over is worth the walk: that is **Hybrid**.

WSAMS is the head chef. Every 5 ms it looks at the kitchen (how many orders arrive, how long they take, how unequal the piles are, how quickly things change, and how much time is spent organising instead of cooking). Then it decides which way of working fits. It does not change its mind at every glance: it waits for confirmation, keeps a cooldown, and only switches when the expected gain exceeds the cost of switching.

## 2. Technical summary

* **One engine, no rebuilds.** `WorkloadAwareScheduler extends StealPool`. All three strategies use the same worker threads, the same per-worker deques, the same round-robin submission and the same `StealPolicy`. A strategy is a **`volatile StrategyKind`** that two hooks read:
  * `resizingAllowed()`: the monitor runs the Level-1 controller only when the strategy is not FIXED.
  * `stealKind()`: returns INTELLIGENT for HYBRID and BASIC otherwise.
* **A switch is one volatile write** (plus waking idle workers when entering HYBRID). Queues are never moved, copied or drained, so a switch cannot lose or duplicate a task, and it takes no extra locks.
* **The analysis runs on the existing monitor thread** (`onMonitorTick`), every `autoAnalysisMs` = 5 ms, over a rolling window of `autoWindow` = 10 periods (≈50 ms). It reads O(workers) atomics and two cumulative lock-free counters. It takes no locks and allocates nothing proportional to the task count.

```mermaid
flowchart LR
    subgraph Monitor["Monitor thread (existing)"]
        S["sample metrics<br/>(existing)"] --> T{"strategy ≠ FIXED?"}
        T -- yes --> C["Level-1 controller tick<br/>(existing)"]
        T -- no --> X["controller paused"]
        S --> A["WorkloadAnalyzer<br/>(every 5 ms)"]
        A --> CL["StrategySelector.classify<br/>(hysteresis)"]
        CL --> D["StrategySelector.decide<br/>cooldown · confirm · residence ·<br/>stability · anti-thrash · cost/benefit"]
        D -- SWITCH --> TM["StrategyTransitionManager.apply<br/>(volatile write, timed)"]
        D -- HOLD / REJECT --> L["explained event<br/>(rate-limited)"]
    end
    subgraph Workers["Worker threads (existing)"]
        W["own deque empty"] --> K{"stealKind()"}
        K -- BASIC --> B["stealOne() from the most-loaded<br/>or orphaned deque"]
        K -- INTELLIGENT --> I["ranking + batch +<br/>benefit ≥ gain × overhead"]
    end
    TM -. "strategy (volatile)" .-> K
    TM -. "resizingAllowed()" .-> T
```

## 3. Level 1 — Workload intelligence (`WorkloadAnalyzer`)

Inputs per worker *i*: `pending_i` (queued tasks), `pendingCost_i` (sum of predicted costs, an atomic mirror kept by `WorkerDeque`), `runRem_i` (predicted remainder of the running task). Inputs per period: submitted tasks and their predicted cost (`TaskStats`, lock-free adders plus a 32-bucket log2 histogram), completed tasks and their actual cost, and the overhead counters.

| Characteristic | Metric | Formula |
|---|---|---|
| **A. Volume** | arrival rate | tasks submitted in the window ÷ window length |
| | work rate (cores) | Σ predicted cost submitted in the window ÷ window length |
| | pending, running, remaining work | Σ pending_i; executing workers; Σ (pendingCost_i + runRem_i) |
| | needed workers (demand) | `d = clamp(max(remaining / scaleUpBacklogMs, workRate / targetUtilization), minWorkers, slots)`, capped at `busy + pending`, then EWMA 0.6/0.4. This is the Level-1 formula, evaluated by the engine so it is available while the controller is paused. |
| **B. Complexity** | mean cost | mean predicted cost of tasks submitted in the window (falls back to completed tasks) |
| | complexity CV | `max(CV(predicted costs), CV(actual costs))`. Using the actual costs catches a wrong predictor. |
| | long-task share | share of the work in histogram buckets ≥ 4 × mean |
| | prediction error | mean \|actual − predicted\| / actual of tasks completed in the window |
| **C. Imbalance** | worker load | `L_i = pendingCost_i + runRem_i` over **active** workers |
| | imbalance CV | `σ(L) / mean(L)`, **0 when mean(L) ≈ 0** (zero-average safe) |
| | stealable gap | `max_i min(pendingCost_i, L_i − mean(L))`: only pending work can move; a long running task cannot |
| | idle-while-loaded | idle active workers, counted only while some worker holds ≥ max(2 × mean cost, 0.5 ms) of pending work |
| | orphan pending | tasks queued at parked workers |
| **D. Fluctuation** | rate CV excess | `CV(arrivals per period) − 1/√(mean arrivals per period)`. Poisson arrivals have CV = 1/√n̄, so only variation above pure randomness counts. |
| | spike | work rate now ≥ `spikeFactor` (2.5) × a slow baseline (EWMA, ≈250 ms) |
| | demand swing | (max − min of needed workers over the window) ÷ slots |
| | mismatch | \|needed (mean of last 3) − active\| ÷ active |
| | fluctuation score | `max(rateCvExcess / 0.6, spike ? 1 : 0, swing / 0.6, mismatch / 0.6)`, each clamped to [0, 1] |
| **E. Overhead** | per period, µs | controller tick time, stealing-decision time, steal transfer time, lock wait, thread creation, strategy transitions, the analysis itself; `overheadPct` = Σ ÷ (active × period) |

## 4. Level 2 — Strategy selection (`StrategySelector`)

```mermaid
flowchart TD
    M["metrics (every 5 ms)"] --> I{"no pending, running<br/>or arriving work?"}
    I -- yes --> AD1["B Adaptive<br/>(idle: park workers)"]
    I -- no --> U{"uneven?<br/>• material gap ∧ smoothed CV ≥ 0.6 (exit 0.3)<br/>• complexity CV ≥ 1.2 (exit 0.7) ∧ pending ≥ active<br/>• idle workers while work is queued"}
    U -- yes --> HY["C Hybrid"]
    U -- no --> F{"fluctuating?<br/>score ≥ 0.6 (exit 0.3)"}
    F -- yes --> AD2["B Adaptive"]
    F -- no --> W{"utilisation ≥ 55%?"}
    W -- yes --> FX["A Fixed"]
    W -- no --> AD3["B Adaptive<br/>(under-utilised / low load)"]
```

Each threshold pair is **hysteresis**: the "enter" value applies when the property was false at the previous analysis, and the lower "exit" value applies when it was true. "Fluctuating + uneven" maps to Hybrid, because Hybrid keeps adaptive sizing on and so handles both.

### Switching rules (`decide`)

The strategies are ordered Fixed < Adaptive < Hybrid. Moving right is **escalation** (react quickly), and moving left is **simplification** (be patient).

```
decide(profile p, metrics m, state s, now):
    if p.recommended == s.current:            reset candidate; return STAY
    track candidate (count, since when)
    if now − s.lastSwitch < cooldown (15 ms):  return HOLD("cooldown")
    if escalation:
        if candidateCount < confirm (2):       return HOLD("confirm")
    else:
        if now − s.entered < residence (40 ms): return HOLD("residence")
        if now − candidateSince < hold (60 ms): return HOLD("stability")
    if switches in the last second ≥ 8:        return REJECT("thrash")
    cost    = max(10 µs, EWMA of measured switch durations)
    benefit = predicted benefit (below), µs
    if benefit < gain (1.0) × cost:            return REJECT("cost")
    return SWITCH
```

Predicted benefit over a horizon H = 100 ms:

| Target | Benefit model |
|---|---|
| → Hybrid | stealable gap (or complexity CV × mean cost, or 2 × mean cost when workers starve) in µs, minus the steal overhead × idle workers |
| Fixed → Adaptive | \|needed − active\| × H: worker-time of missing or wasted capacity |
| Hybrid → Adaptive | measured stealing-decision time per ms × H |
| → Fixed | (controller + thread management [+ stealing decisions if leaving Hybrid]) time per ms × H: the overhead Fixed removes |

### Transition (`StrategyTransitionManager`)

```
apply(from, to, reason):
    t0 = nanoTime()
    host.applyStrategy(to)        // strategy = to  (volatile write)
                                  // if to == HYBRID: wake idle workers so they steal now
    ns = nanoTime() − t0          // measured switch cost → transitionNs, feeds the cost EWMA
    record STRATEGY event (from, to, µs, benefit, cost, reason)
```

**Why this is safe**

* *No loss or duplication.* A switch changes no queue. Every task stays in exactly the one deque it is in. Both BASIC and INTELLIGENT stealing remove tasks under the victim's lock, which is the same exactly-once mechanism as before, and `execCount` still verifies it at runtime.
* *No deadlock.* The switch takes no lock. The controller and analyzer run on the single monitor thread. The `AdaptiveStrategyController` methods `tick` and `force` are `synchronized` on the controller, and that monitor never holds a pool lock.
* *In-flight work.* A worker that already read the old `stealKind()` finishes its current attempt with the old method. Both methods are correct at all times, so the race is harmless.
* *Fixed and parked workers.* When Fixed freezes the controller, parked workers stay parked. Their queued tasks (orphans) are still rescued, because BASIC sharing targets orphaned deques first.
* *Shutdown during a switch.* Covered by a test: the run completes, and no thread survives.

## 5. Level 3 — Intelligent work distribution

Under Hybrid the original Level-2 stealing applies unchanged (see [ALGORITHM.md §3](ALGORITHM.md)). WSAMS adds **BASIC sharing**, the lightweight method used under Fixed and Adaptive:

```
stealBasic(thief):
    victim = orphaned deque with tasks, else the active deque with the most tasks
    if victim is orphaned or victim.size ≥ 2:
        task = victim.stealOne()         // newest task, under the victim's lock
        if task: execute; record "Basic sharing: …"
```

It makes no prediction and runs no cost-benefit test. This is the simple balancing a conventional pool gets from its shared queue, expressed on per-worker deques.

## 6. Configuration (all `--name value` on the CLI)

| Field | Default | Meaning |
|---|---|---|
| `autoInitial` | adaptive | strategy at start |
| `autoAnalysisMs`, `autoWindow` | 5, 10 | analysis period; rolling-window length (periods) |
| `autoSwitchCooldownMs` | 15 | minimum time between switches |
| `autoEscalateConfirm` | 2 | consecutive analyses before escalating |
| `autoMinResidenceMs`, `autoSimplifyHoldMs` | 40, 60 | patience before simplifying |
| `autoMaxSwitchesPerSec` | 8 | anti-thrash limit |
| `autoMinSwitchCostUs`, `autoSwitchGain`, `autoHorizonMs` | 10, 1.0, 100 | cost/benefit test |
| `unevenEnterCv` / `unevenExitCv` | 0.6 / 0.3 | worker-load CV hysteresis |
| `complexityEnterCv` / `complexityExitCv` | 1.2 / 0.7 | task-cost CV hysteresis |
| `imbalanceMinTasks` | 2.0 | material-gap size, in mean task costs |
| `fluctEnter` / `fluctExit` | 0.6 / 0.3 | fluctuation-score hysteresis |
| `fluctCvHigh`, `fluctSwingHigh`, `resizeMismatch`, `spikeFactor` | 0.6, 0.6, 0.6, 2.5 | score normalisers |
| `fixedMinUtil`, `lowLoadUtil` | 0.55, 0.25 | utilisation needed for Fixed; low-load threshold |
| `poolResizing` | true | ablation switch: false turns any adaptive mode into a fixed-size pool |

## 7. Classes

| Class | Responsibility |
|---|---|
| `analysis.StrategyKind` | FIXED / ADAPTIVE / HYBRID with labels and letters A/B/C |
| `analysis.PoolProbe` | read-only view of the pool the analyzer needs (and an `Overhead` snapshot); lets tests use a fake pool |
| `analysis.TaskStats` | lock-free cumulative counters of submitted and completed task costs, and a log2 histogram |
| `analysis.WorkloadMetrics` | one analysis result (all A–E metrics); `KEYS` and `toArray()` define the trace layout |
| `analysis.WorkloadAnalyzer` | Level 1: computes metrics over the rolling window |
| `analysis.WorkloadProfile` | the classification: flags, label, recommended strategy, explanation |
| `analysis.StrategySelector` | Level 2: pure classification and switching rules (unit-tested with synthetic metrics) |
| `analysis.StrategyTransitionManager` | performs and times a switch |
| `analysis.AdaptiveStrategyController` | ties the parts together on each monitor tick; records ANALYSIS, STRATEGY and SHOLD events; time per strategy; segment list |
| `core.WorkloadAwareScheduler` | mode 6: `StealPool` + the hooks above |

## 8. Trace events added

| Event | When | Payload |
|---|---|---|
| `analysis` | every analysis period (only when recording) | `v` = metrics array in `WorkloadMetrics.KEYS` order, label, recommended strategy |
| `strategy` | initial strategy (a = −1) and each switch | a = from, b = to (ordinals), c = switch µs, d = benefit µs, e = cost µs, text = reason |
| `strategy-hold` | a held or rejected recommendation; logged at most every 50 ms unless the reason changes | verdict, block category, reason |

Recording is off during timed benchmark runs, so these events cost nothing there. Analysis and switching still run, and their cost is measured (`analysisMs`, `transitionOverheadUs`).

## 9. Measured overhead and honest limitations

* **Analysis cost.** A warm microbenchmark of `analyze + classify` takes ≈1 µs. In real benchmark runs the measured cost is **≈9–14 µs CPU per analysis** (`analysisCpuMs ÷ analyses`; e.g. 4.56 ms for 499 analyses in the 3 s dynamic run). It is up to ≈75 µs in very short runs, before the JIT has compiled the analyzer. The difference from the microbenchmark comes from cache misses on atomics that worker threads on other cores keep writing. At one analysis per 5 ms that is ≈0.2% of one core, spent on the monitor thread rather than on the workers. It is reported in every benchmark row.
* **Switch cost.** A switch itself takes a few µs (a volatile write and possibly signalling idle workers). Its *indirect* cost is what matters: a period of the wrong strategy until the analyzer notices, plus the lost cache and queue locality when stealing starts.
* **Reaction delay.** Escalation needs ≥ 2 analyses (≥ 10 ms). Simplification needs ≥ 60 ms. A burst shorter than this is over before WSAMS reacts, so the strategy that was already running (and, under Adaptive or Hybrid, the existing controller) handles it.
* **Thresholds are heuristics** tuned on millisecond-scale tasks on a 10-core laptop (4 performance + 6 efficiency cores). Other task sizes or machines may need different values, and all of them are configurable.
* **AUTO cannot beat the best fixed choice by construction.** It runs the same mechanisms, so at best it matches whichever strategy suits each phase, minus its detection delay and analysis overhead. Its value is never being badly wrong when the workload changes, not winning any single steady scenario. See [RESULTS.md](RESULTS.md) for the measured cases where it loses.
* **Heterogeneous cores.** Efficiency cores run the same task ≈1.5–2× slower. The predictor learns per-kind costs, not per-core speeds, so on an asymmetric CPU the "imbalance" WSAMS sees partly reflects core speed.
