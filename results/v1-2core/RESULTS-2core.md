# Benchmark results (measured)

> **Where these numbers come from.** These numbers were produced by `java -jar build/adaptive-scheduler.jar bench --scenarios all --modes all --repeats 5`
> on the **development container: 2 logical cores (shared cloud VM, Intel Xeon @ 2.1 GHz), OpenJDK 21, Linux**.
> Raw data: [`results/bench.json`](./bench.json), [`results/bench.csv`](./bench.csv), console output in
> [`results/bench-console.txt`](./bench-console.txt), charts in [`charts/`](./charts).
> **Re-run on your own machine before presenting.** With 2 cores, parallel speedup is capped at 2× and noise is high. More cores give a much more interesting comparison.

## Methodology

* One deterministic workload per scenario (seed 42), reused **unchanged** for all five modes.
* Every mode runs once as an untimed warm-up (JIT compilation, page faults). Then 5 timed runs are **interleaved** across modes, rotating the starting mode each round, with `System.gc()` before each run.
* Event recording is **off** during timed runs. The tables show **medians**; the min–max range of the 5 runs is in brackets.
* `wallMs` runs from just before the pool starts to the end of the last task, so it includes thread start-up.
* Same worker limit for every parallel mode: `maxWorkers = 2` (logical cores). The adaptive modes may use 1–2.
* Speedup = T(sequential) / T(mode). Reduction % = (T(sequential) − T(mode)) / T(sequential) × 100. "vs fixed" = T(fixed) / T(mode), so above 1 means faster than the conventional pool.
* **CPU %** is OS-measured process CPU time divided by (wall time × logical cores). **Worker util %** is busy time divided by active (non-parked) worker time, which is the scheduler's own view. They differ: for example, a parked thread lowers neither CPU nor worker utilisation, while an idle-but-active worker lowers worker utilisation only.

## Headline findings

1. **Real parallelism.** Every parallel mode achieves a **1.8–2.1× speedup** over sequential on CPU-bound batch workloads on 2 cores (for example, balanced: 708 → 340 ms, a 52% reduction). Every one of the 175 timed runs executed every task exactly once (`Correct ✓` everywhere).
2. **On the batch scenarios (light, heavy, balanced, uneven), the parallel modes are statistically indistinguishable on this machine.** The run-to-run spread (often ±20–40%) is larger than the differences between medians. A separate 11-repeat rerun of `light` and `balanced` ([`bench-ab-light-balanced-11runs.json`](./bench-ab-light-balanced-11runs.json)) even reversed the ordering seen here: the hybrid had the lowest median in both (light 199 vs 215 ms; balanced 370 vs 408 ms), again with overlapping ranges. **Neither result should be quoted as "the hybrid is faster" or "the hybrid is slower".** On 2 cores, a shared FIFO is already perfectly balanced and has almost no lock contention (`lockContended` ≤ 3 in every run), so stealing has little to fix.
3. **Level 1 (adaptive sizing) has a clear, repeatable effect on time-varying loads.** For the same completion time and similar or lower waiting time, fewer threads are kept active:

   | Scenario | Active worker-time: fixed → hybrid | Avg active workers: fixed → hybrid | Avg wait ms: fixed → hybrid |
   |---|---|---|---|
   | Sudden spikes | 2,998 → 1,744 ms (**−42%**) | 2.00 → 1.16 | 8.25 → 6.65 |
   | Gradually decreasing | 2,993 → 2,401 ms (**−20%**) | 2.00 → 1.59 | 26.8 → 33.9 |
   | Continuous arrivals | 3,034 → 2,781 ms (**−8%**) | 2.00 → 1.80 | 4.20 → 5.40 |

   Worker utilisation rises from 32% to 55% (spike), because parked threads sleep on a condition variable instead of idling. The cost is visible too: in the decreasing and continuous scenarios, average waiting time rises by 1–7 ms, because a newly arriving burst sometimes waits for a parked worker to be reactivated.
4. **Level 2 (intelligent stealing) does far less, more targeted work than random stealing.** In `spike`, random stealing made 744 single-task steals and **5,674 failed probes** of empty queues. The hybrid moved 144 tasks in **20 batch steals** with 2 rejections and 0 failed probes. In `continuous` the figures are 226 steals plus 1,176 failed probes for random stealing, against 140 steals (233 tasks moved) plus 17 unsuccessful attempts for the hybrid.
5. **Prediction accuracy.** The learned predictor's mean absolute error was 15–20% on the timed scenarios (about 8–15% per kernel when measured single-threaded). It is higher during the first tasks of a run, before the per-size-class model has samples.
6. **Where the proposed design pays a price.** The hybrid starts at `minWorkers = 1`. In batch scenarios every task is therefore submitted to worker 0's deque before the controller's first tick, and the second worker must rebalance through steals of at most `maxBatch = 8` tasks (visible in the `--explain` output: dozens of batch steals in the first milliseconds). The predictor, victim ranking and controller also add a small cost per task. See "Limitations" in the README.

## Charts

| | |
|---|---|
| ![time](charts/01_execution_time.png) | ![speedup](charts/02_speedup.png) |
| ![vs fixed](charts/03_vs_fixed_pool.png) | ![util](charts/04_utilisation.png) |
| ![wait](charts/05_wait_and_workers.png) | ![steal](charts/06_stealing_and_sync.png) |

![active workers](charts/07_active_workers_over_time.png)

Example execution traces (`run --trace`, then `tools/plot_results.py --trace`):

![spike gantt](./trace-hybrid-spike_gantt.png)
*Hybrid on the spike scenario. At each burst the controller activates worker 1 (1→2), which immediately steals batches (arrows). When the burst has drained it is parked again (2→1).*

![uneven gantt](./trace-hybrid-uneven_gantt.png)
*Hybrid with 4 workers on 2 cores (deliberately oversubscribed) on the uneven scenario. Very large tasks dominate, and the controller shrinks the pool (4→2→1) at the end.*

## Full tables (medians of 5 runs)

"Unsuccessful" counts rejected steals (overhead-aware policy) plus probes that found an empty queue. "Sync ms" is lock waiting plus time spent in steal operations.

#### Light — 1500 tasks, ≈350 ms predicted work

| Mode | Median time ms (min–max) | Speedup vs seq | Reduction vs seq | vs fixed | Process CPU % | Worker util % | Avg active | Avg wait ms | Steals ok | Unsuccessful | Sync ms | Threads | Peak RSS MB | Correct |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| Sequential | 304.5 (251–329) | 1.00× | 0.0% | 0.55× | 77.5 | 99.5 | 1.00 | 150.89 | 0 | 0 | 0.00 | 1 | 363 | ✓ |
| Fixed pool | 168.7 (158–228) | 1.80× | 44.6% | 1.00× | 98.5 | 98.9 | 2.00 | 85.17 | 0 | 0 | 0.00 | 2 | 363 | ✓ |
| Adaptive pool | 151.4 (148–197) | 2.01× | 50.3% | 1.11× | 97.4 | 99.3 | 2.00 | 76.23 | 0 | 0 | 0.02 | 2 | 355 | ✓ |
| Random steal | 266.5 (179–272) | 1.14× | 12.5% | 0.63× | 99.2 | 98.5 | 2.00 | 125.69 | 73 | 6 | 0.08 | 2 | 356 | ✓ |
| **Hybrid (proposed)** | 226.4 (177–271) | 1.34× | 25.6% | 0.75× | 97.6 | 97.3 | 2.00 | 130.50 | 81 | 0 | 1.44 | 2 | 356 | ✓ |

#### Heavy — 80 tasks, ≈1047 ms predicted work

| Mode | Median time ms (min–max) | Speedup vs seq | Reduction vs seq | vs fixed | Process CPU % | Worker util % | Avg active | Avg wait ms | Steals ok | Unsuccessful | Sync ms | Threads | Peak RSS MB | Correct |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| Sequential | 936.9 (857–992) | 1.00× | 0.0% | 0.51× | 51.2 | 100.0 | 1.00 | 437.08 | 0 | 0 | 0.00 | 1 | 596 | ✓ |
| Fixed pool | 480.2 (437–527) | 1.95× | 48.7% | 1.00× | 98.0 | 99.7 | 2.00 | 237.56 | 0 | 0 | 0.00 | 2 | 597 | ✓ |
| Adaptive pool | 503.2 (445–556) | 1.86× | 46.3% | 0.95× | 97.4 | 99.7 | 1.98 | 250.13 | 0 | 0 | 0.00 | 2 | 597 | ✓ |
| Random steal | 516.6 (455–543) | 1.81× | 44.9% | 0.93× | 95.1 | 97.7 | 2.00 | 228.21 | 4 | 18 | 0.03 | 2 | 602 | ✓ |
| **Hybrid (proposed)** | 531.0 (454–566) | 1.76× | 43.3% | 0.90× | 97.9 | 99.1 | 1.98 | 265.89 | 5 | 0 | 0.09 | 2 | 596 | ✓ |

#### Balanced — 400 tasks, ≈829 ms predicted work

| Mode | Median time ms (min–max) | Speedup vs seq | Reduction vs seq | vs fixed | Process CPU % | Worker util % | Avg active | Avg wait ms | Steals ok | Unsuccessful | Sync ms | Threads | Peak RSS MB | Correct |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| Sequential | 708.2 (607–737) | 1.00× | 0.0% | 0.48× | 51.5 | 99.8 | 1.00 | 354.70 | 0 | 0 | 0.00 | 1 | 614 | ✓ |
| Fixed pool | 340.1 (315–356) | 2.08× | 52.0% | 1.00× | 98.4 | 99.5 | 2.00 | 166.85 | 0 | 0 | 0.00 | 2 | 614 | ✓ |
| Adaptive pool | 350.2 (308–366) | 2.02× | 50.5% | 0.97× | 99.2 | 99.5 | 2.00 | 169.00 | 0 | 0 | 0.00 | 2 | 614 | ✓ |
| Random steal | 337.7 (316–390) | 2.10× | 52.3% | 1.01× | 98.8 | 99.3 | 2.00 | 153.56 | 49 | 9 | 0.04 | 2 | 614 | ✓ |
| **Hybrid (proposed)** | 385.5 (370–393) | 1.84× | 45.6% | 0.88× | 98.0 | 99.1 | 2.00 | 191.71 | 25 | 0 | 0.23 | 2 | 614 | ✓ |

#### Highly uneven — 500 tasks, ≈1248 ms predicted work

| Mode | Median time ms (min–max) | Speedup vs seq | Reduction vs seq | vs fixed | Process CPU % | Worker util % | Avg active | Avg wait ms | Steals ok | Unsuccessful | Sync ms | Threads | Peak RSS MB | Correct |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| Sequential | 1137.1 (979–1249) | 1.00× | 0.0% | 0.54× | 50.7 | 100.0 | 1.00 | 577.68 | 0 | 0 | 0.01 | 1 | 614 | ✓ |
| Fixed pool | 619.2 (511–639) | 1.84× | 45.5% | 1.00× | 95.3 | 97.4 | 2.00 | 299.99 | 0 | 0 | 0.00 | 2 | 614 | ✓ |
| Adaptive pool | 594.1 (578–709) | 1.91× | 47.8% | 1.04× | 95.8 | 98.2 | 1.94 | 292.04 | 0 | 0 | 0.00 | 2 | 614 | ✓ |
| Random steal | 582.6 (560–643) | 1.95× | 48.8% | 1.06× | 98.7 | 99.0 | 2.00 | 291.89 | 11 | 13 | 0.05 | 2 | 614 | ✓ |
| **Hybrid (proposed)** | 628.9 (561–667) | 1.81× | 44.7% | 0.98× | 98.7 | 99.7 | 2.00 | 296.85 | 34 | 0 | 0.29 | 2 | 614 | ✓ |

#### Sudden spikes — 2678 tasks, ≈916 ms predicted work

| Mode | Median time ms (min–max) | Speedup vs seq | Reduction vs seq | vs fixed | Process CPU % | Worker util % | Avg active | Avg wait ms | Steals ok | Unsuccessful | Sync ms | Threads | Peak RSS MB | Correct |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| Sequential | 1499.7 (1500–1500) | 1.00× | 0.0% | 1.00× | 34.7 | 57.1 | 1.00 | 24.74 | 0 | 0 | 0.04 | 1 | 619 | ✓ |
| Fixed pool | 1499.7 (1500–1500) | 1.00× | -0.0% | 1.00× | 37.3 | 32.4 | 2.00 | 8.25 | 0 | 0 | 0.04 | 2 | 619 | ✓ |
| Adaptive pool | 1499.8 (1500–1500) | 1.00× | -0.0% | 1.00× | 36.3 | 54.2 | 1.17 | 7.51 | 0 | 0 | 0.02 | 2 | 619 | ✓ |
| Random steal | 1499.7 (1500–1500) | 1.00× | 0.0% | 1.00× | 40.0 | 31.9 | 2.00 | 6.37 | 744 | 5674 | 0.51 | 2 | 619 | ✓ |
| **Hybrid (proposed)** | 1499.7 (1500–1500) | 1.00× | 0.0% | 1.00× | 39.0 | 54.5 | 1.16 | 6.65 | 20 | 2 | 0.18 | 2 | 619 | ✓ |

#### Gradually decreasing — 1476 tasks, ≈1715 ms predicted work

| Mode | Median time ms (min–max) | Speedup vs seq | Reduction vs seq | vs fixed | Process CPU % | Worker util % | Avg active | Avg wait ms | Steals ok | Unsuccessful | Sync ms | Threads | Peak RSS MB | Correct |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| Sequential | 1496.8 (1497–1662) | 1.00× | 0.0% | 1.00× | 52.4 | 99.3 | 1.00 | 293.50 | 0 | 0 | 0.00 | 1 | 619 | ✓ |
| Fixed pool | 1496.9 (1497–1497) | 1.00× | -0.0% | 1.00× | 52.1 | 51.6 | 2.00 | 26.80 | 0 | 0 | 0.03 | 2 | 619 | ✓ |
| Adaptive pool | 1496.9 (1497–1498) | 1.00× | -0.0% | 1.00× | 55.8 | 65.2 | 1.62 | 25.69 | 0 | 0 | 0.01 | 2 | 619 | ✓ |
| Random steal | 1497.0 (1497–1497) | 1.00× | -0.0% | 1.00× | 55.4 | 54.4 | 2.00 | 32.76 | 141 | 1685 | 0.07 | 2 | 619 | ✓ |
| **Hybrid (proposed)** | 1497.4 (1497–1498) | 1.00× | -0.0% | 1.00× | 55.4 | 65.9 | 1.59 | 33.86 | 61 | 9 | 0.45 | 2 | 619 | ✓ |

#### Continuous arrivals — 1506 tasks, ≈2216 ms predicted work

| Mode | Median time ms (min–max) | Speedup vs seq | Reduction vs seq | vs fixed | Process CPU % | Worker util % | Avg active | Avg wait ms | Steals ok | Unsuccessful | Sync ms | Threads | Peak RSS MB | Correct |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| Sequential | 1966.5 (1842–2124) | 1.00× | 0.0% | 0.77× | 52.1 | 99.2 | 1.00 | 245.43 | 0 | 0 | 0.01 | 1 | 620 | ✓ |
| Fixed pool | 1517.3 (1513–1520) | 1.30× | 22.8% | 1.00× | 71.8 | 73.7 | 2.00 | 4.20 | 0 | 0 | 0.02 | 2 | 620 | ✓ |
| Adaptive pool | 1517.5 (1512–1520) | 1.30× | 22.8% | 1.00× | 69.4 | 75.2 | 1.81 | 3.61 | 0 | 0 | 0.01 | 2 | 620 | ✓ |
| Random steal | 1512.7 (1508–1517) | 1.30× | 23.1% | 1.00× | 75.3 | 76.2 | 2.00 | 5.86 | 226 | 1176 | 0.10 | 2 | 620 | ✓ |
| **Hybrid (proposed)** | 1516.8 (1514–1521) | 1.30× | 22.9% | 1.00× | 75.6 | 81.4 | 1.80 | 5.40 | 140 | 17 | 1.14 | 2 | 620 | ✓ |


### Timed scenarios: why the wall times are equal

`spike`, `decreasing` and `continuous` submit tasks over a fixed arrival window of about 1.5 s. Any mode that keeps up finishes when the last arrival does, so **wall time is not the right metric for them**. Compare instead waiting time, active worker-time and average active workers, CPU utilisation, and steal efficiency. The one exception is sequential execution in `continuous`, which cannot keep up (1.97 s, 245 ms average wait).

## Reproducing

```bash
./build.sh
java -Dstdout.encoding=UTF-8 -jar build/adaptive-scheduler.jar bench --scenarios all --modes all --repeats 5 \
     --out results/bench.json --csv results/bench.csv
python3 tools/plot_results.py results/bench.json         # optional, needs matplotlib
```
Keep the machine otherwise idle, plug laptops into mains power, and close browsers. For less noise, pin the JVM to a fixed set of cores with `taskset -c 0-7 java ...` and use a fixed heap (`-Xms2g -Xmx2g`).
