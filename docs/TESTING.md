# Testing and reliability

Run everything:

```bash
./build.sh test            # or: java -ea -jar build/tests.jar [name-filter]
```

The suite is self-contained and needs no JUnit download. Every test runs under a **120 s watchdog**: a test that does not finish is reported as a probable **deadlock**, and the names and states of the scheduler threads are printed. Each run additionally has the `Runner` watchdog (`timedOut`), and `shutdown()` reports threads that failed to stop.

| Requirement (spec §9) | Test(s) |
|---|---|
| Correct task execution | `modes: all six execute every task exactly once with correct results`. Each task's checksum must equal an independent sequential computation, in every mode. |
| Duplicate-task prevention | Same tests: `execCount == 1` for every task. `duplicates` and `missing` must be 0. |
| Race conditions / concurrent queue access | `deque: concurrent push/pop/steal`: 4 producers and 4 consumers (owner pop, single steal, batch steal) move 200,000 items, each seen exactly once, with the atomic mirrors back at 0. `central queue: producer/consumer`. `concurrency: many producer threads submit simultaneously` (6 producers into every pool type). |
| Deadlocks | Watchdog on every test, plus `lifecycle` and `rapid workload changes` stress the park, wake and retire paths |
| Dynamic thread resizing | `adaptive: grows on spikes, shrinks when idle, stays within limits` (every sample satisfies min ≤ active ≤ max). `adaptive: parked threads retire and are re-created on demand`. |
| Safe worker shutdown | `lifecycle: repeated create/shutdown (incl. with pending work)`: 40 pools across all modes, all threads terminate |
| Successful stealing | `stealing: successful steals happen on an uneven workload` (random and hybrid) |
| Unsuccessful stealing | `stealing: unsuccessful attempts are detected and counted` (empty-queue probes). `stealing: overhead-aware policy rejects tiny tasks under a huge overhead`. Policy unit tests for both rejection reasons. |
| Empty task queues | `deque: empty pops/steals return null`, `edge: empty workload completes immediately` |
| Large workloads | `large: 20,000 tiny tasks` |
| Rapid workload changes | `rapid workload changes: alternating bursts every 15 ms` with 1–5 ms cooldowns and a 20 ms retirement time, to force constant park, unpark, retire and re-create cycles |
| Algorithm logic | `policy:*` (batch size, both rejection rules, orphan rescue, victim ranking), `predictor: learns from history and reduces error` |
| Trace consistency | `trace: events are consistent`: every START follows its SUBMIT, every END its START, and steals only move tasks that are still pending |

Repeated runs of the full suite on the development container (2 vCPUs) passed every time. Run it several times on your own machine too: concurrency bugs are probabilistic, and more cores exercise more interleavings.

## WSAMS tests (added with mode 6, `auto`)

18 tests were added; the original suite reached **43** (`./build.sh test`, ≈35 s on a 10-core laptop, 43/43 passing). The selection-logic tests drive `WorkloadAnalyzer` and `StrategySelector` with a `FakeProbe`: a synthetic pool whose queues, running tasks, arrivals and overhead counters the test sets directly. So every rule is checked against known inputs, with no timing luck involved. The engine tests run the real `WorkloadAwareScheduler`.

| Requirement (prompt §11) | Test |
|---|---|
| Balanced workload → Fixed | `wsams: balanced, stable workload is detected and Fixed is chosen`. It also asserts that the switch is **rejected** when the pool has zero controller overhead, because Fixed would then save nothing. |
| Fluctuating workload → Adaptive | `wsams: fluctuating workload (sudden spike) is detected and Adaptive is chosen` |
| Uneven workload → Hybrid | `wsams: uneven workload is detected (stealable imbalance) and Hybrid is chosen` |
| Imbalance that cannot be fixed | `wsams: imbalance from RUNNING tasks only is not treated as stealable` (one long running task, empty queues → no Hybrid) |
| Combined fluctuation + imbalance | `wsams: combined fluctuation + imbalance is evaluated together` (label "Fluctuating + uneven", Hybrid) |
| Empty workload / zero-average safety | `wsams: empty workload - no NaN, zero-average imbalance is 0, idle → Adaptive` (checks every metric is finite) |
| Incorrect predictions | `wsams: wrong execution-time predictions - measured costs still reveal variation` (all predictions equal, actual costs vary → actualCv detects it) and `wsams: wrong calibration (5x off, no learning) still executes correctly` |
| Hysteresis | `wsams: hysteresis - enter and exit thresholds differ` |
| Cooldown, residence, stability | `wsams: switching cooldown, residence and stability hold are enforced` |
| Cost-benefit rejection | `wsams: cost-benefit check rejects a switch that does not pay off` |
| Oscillation prevention | `wsams: oscillating workload cannot cause excessive switching` (the workload alternates between two extremes every 5 ms period for 2 s → at most 8 switches/s, and far fewer switches than periods) |
| Real switching during execution | `wsams: AUTO switches strategies during a real run; every task exactly once` (dynamic scenario: ≥ 2 transitions; time per strategy sums to the run time) |
| No loss / duplication / deadlock while switching | `wsams: forced strategy switches every 0.5 ms while tasks run - no loss, no duplicates, no deadlock` (4 producer threads, 3 rounds, thousands of switches) |
| Safe shutdown during a switch | `wsams: shutdown while switching with pending work never hangs` |
| Continuous incoming workloads | `wsams: correctness under continuous incoming workloads (continuous + dynamic + spike)` |
| Decisions are real and explained | `wsams: trace contains analyses, switches and explanations from real decisions` (every analysis carries the full metric vector, every STRATEGY event carries a reason, and their number equals the run's transitions + the initial selection) |
| Benchmark / ablation harness | `benchmark: six modes + ablation variants run on identical workloads` (also checks that `steal-fixed` never resizes and that the JSON has variability fields) |
| Six modes correct | `modes: all six execute every task exactly once with correct results`, `modes: timed scenario (spike) correct in every mode` (both now include `auto`) |

## When the proposed scheduler helps, and when it does not

The benchmark is designed to show both. See [RESULTS.md](RESULTS.md) for measured numbers. The general expectations:

* **It helps** when per-worker queues become imbalanced (uneven task costs, bursts) and when the load varies over time. Workers are parked during quiet periods, so CPU time and active threads drop, often with little or no loss in completion time.
* **It can hurt** with many tiny tasks (the `light` scenario). Prediction, victim ranking and a controller that starts at `minWorkers` and must ramp up are pure overhead there. On balanced workloads, a single shared FIFO is already perfectly balanced.
* **A central queue is a strong baseline.** A conventional fixed pool with one shared queue never suffers queue imbalance; its cost is lock contention, which grows with core count and task rate. Per-worker deques plus stealing pay off mainly at higher core counts, which a 2-vCPU container cannot show.

## Incremental replay regression

The current suite includes a 44th test. The GUI requests all events after its last cursor. Adding a nonzero cursor to Integer.MAX_VALUE previously overflowed a signed 32-bit integer. Later reads could return an empty list while the scheduler continued to finish tasks. The recorder now computes the end index in 64 bits and limits it to the list size before converting to an integer. The test reads one event, appends another, checks that the second read returns exactly the new event, and checks that the next read is empty.
