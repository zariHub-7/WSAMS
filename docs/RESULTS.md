# Benchmark results (measured)

All numbers below were measured on **one machine**: Apple-silicon laptop, macOS, **10 logical cores (4 performance + 6 efficiency)**, OpenJDK 25.0.5, 4 GB max heap. Nothing is estimated or invented. Raw data:

* `results/bench.json`, `results/bench.csv`, `results/bench-console.txt`: 8 scenarios × 6 modes × 5 repeats (240 timed runs)
* `results/ablation.json`, `results/ablation.csv`, `results/ablation-console.txt`: 4 scenarios × 5 configurations × 5 repeats (100 timed runs)

**All 340 timed runs passed the benchmark completion and task-accounting checks.**

The original project's results (2-vCPU container, 5 modes) are kept unchanged in `results/v1-2core/` and [results/v1-2core/RESULTS-2core.md](../results/v1-2core/RESULTS-2core.md).

## Methodology

* Identical deterministic workloads for every mode (same seed 42, same calibration, same task list and arrival times).
* One warm-up run per mode, then 5 repeats **interleaved** across modes (mode order rotates), `System.gc()` between runs. Tables show **medians**. `±cv%` is the coefficient of variation of the wall time over the 5 repeats. The JSON also has std, min, max and IQR (`variability`).
* Recording (trace events) is **off** in timed runs. WSAMS still analyses and switches, and its own cost is measured.
* Columns: `wall ms` total execution time · `speedup` vs sequential · `vsFixed` = fixed wall ÷ this wall · `cpu%` process CPU ÷ (wall × cores) · `wrkUtl%` busy ÷ active worker time · `avgWait` submission → start · `maxResp` worst submission → end · `avgAct` mean active workers · `wrkrSec` active worker-thread seconds (resources held) · `steals` successful steal operations (basic or intelligent) · `decis.ms` time spent on scheduling decisions (controller ticks + choosing what to steal) · `trans` WSAMS strategy switches.
* The timed scenarios (`spike`, `decreasing`, `continuous`, `dynamic`) have a fixed duration, so wall time equals the arrival window in every parallel mode. Compare them by **waiting/response time and resources** (`wrkrSec`), not by wall time.

## Headline findings

1. **AUTO was never badly wrong, and never clearly best.** In all 8 scenarios its wall time is within run-to-run noise of the best of fixed, adaptive and hybrid. Under time-varying load it holds the same resources as adaptive and hybrid: **36–57% fewer worker-thread seconds than the fixed pool** on `spike`, `decreasing` and `dynamic`, and 7% fewer on `continuous`, which keeps most workers busy anyway.
2. **The analysis is cheap.** Benchmark runs: 4.56 ms CPU for 499 analyses in the 3 s dynamic run (**≈9 µs per analysis, ≈0.15% of one core**), 2.5–3.4 ms per 1.5 s run in the other timed scenarios. Switch time: 43 µs in total for the dynamic run's 11–14 switches (**≈4 µs per switch**). Total scheduling-decision time is below 0.5% of worker time in every scenario except `light` (2.9%, vs 3.0% for hybrid), where tasks are tiny.
3. **AUTO switches as designed, with no hard-coded transitions.** It used all three strategies on `dynamic` (median: 931 ms Fixed, 1730 ms Adaptive, 494 ms Hybrid; 11 switches; 117 held and 10 cost-rejected switches). On the batch scenarios it made exactly one switch (Adaptive → Hybrid at start-up, see below).
4. **Where AUTO loses (honestly):**
   * **Dynamic waiting time.** AUTO's median avgWait is **0.37 ms**, against **0.08 ms** for the fixed pool and **0.18 ms** for hybrid, and its maxResp is **26 ms against 19 ms**. All of these are far below the task sizes, but AUTO is last on this metric. The fixed pool keeps all 10 workers awake and so has the lowest latency at the highest resource cost (30.0 vs 19.2 worker-seconds). See the analysis below.
   * **Continuous arrivals.** Slightly higher wait (0.62 vs 0.31 ms fixed, 0.53 hybrid) with the same resources as adaptive and hybrid. It spent 1253 of 1520 ms in Hybrid: the Poisson arrivals keep producing short per-worker queue imbalances.
   * **Ablation, uneven.** A *fixed-size* pool with intelligent stealing (`steal-fixed`) beat every adaptive variant, AUTO included, by about 20% (128 ms vs 156–164 ms). The cause is start-up, not stealing: see the ablation.
   * **It never chose Fixed outside `dynamic`.** On `spike`, `decreasing` and `continuous` the load is too low or too variable for the Fixed rule (utilisation ≥ 55%, stable). That is the intended behaviour, but it means the Fixed strategy pays off only in long steady phases.

## Full tables: 6 modes (medians of 5 runs)

#### Light: 1500 tiny tasks, ≈334 ms predicted work
| mode | wall ms | ±cv% | speedup | avgWait | maxResp | wrkrSec | steals | decis.ms | trans |
|---|---|---|---|---|---|---|---|---|---|
| sequential | 297.3 | 4.5 | 1.00 | 145.11 | 296.8 | 0.30 | 0 | 0.00 | 0 |
| fixed | 42.2 | 8.5 | 7.05 | 16.72 | 36.4 | 0.42 | 0 | 0.00 | 0 |
| adaptive | 41.7 | 7.3 | 7.14 | 22.51 | 41.4 | 0.35 | 0 | 6.49 | 0 |
| random-steal | 38.5 | 62.4 | 7.72 | 17.40 | 36.2 | 0.38 | 106 | 0.39 | 0 |
| hybrid | 42.6 | 4.4 | 6.97 | 23.45 | 42.4 | 0.36 | 171 | 10.05 | 0 |
| **auto** | 40.9 | 3.7 | 7.26 | 22.65 | 40.6 | 0.34 | 498 | 9.48 | 1 |

#### Heavy: 80 large tasks, ≈974 ms
| mode | wall ms | ±cv% | speedup | avgWait | maxResp | wrkrSec | steals | decis.ms | trans |
|---|---|---|---|---|---|---|---|---|---|
| sequential | 928.9 | 1.5 | 1.00 | 451.65 | 928.8 | 0.93 | 0 | 0.00 | 0 |
| fixed | 115.5 | 5.2 | 8.04 | 45.17 | 115.1 | 1.15 | 0 | 0.00 | 0 |
| adaptive | 116.6 | 7.4 | 7.96 | 46.51 | 116.5 | 1.10 | 0 | 1.35 | 0 |
| random-steal | 119.5 | 2.8 | 7.77 | 41.34 | 118.9 | 1.19 | 15 | 0.31 | 0 |
| hybrid | 115.6 | 3.3 | 8.03 | 51.23 | 115.5 | 1.08 | 14 | 2.54 | 0 |
| **auto** | 114.9 | 12.6 | 8.09 | 49.28 | 114.6 | 1.08 | 24 | 3.13 | 1 |

#### Balanced: 400 tasks, ≈781 ms
| mode | wall ms | ±cv% | speedup | avgWait | maxResp | wrkrSec | steals | decis.ms | trans |
|---|---|---|---|---|---|---|---|---|---|
| sequential | 697.1 | 0.6 | 1.00 | 345.42 | 696.9 | 0.70 | 0 | 0.00 | 0 |
| fixed | 85.7 | 5.3 | 8.13 | 40.97 | 85.3 | 0.85 | 0 | 0.00 | 0 |
| adaptive | 87.1 | 8.9 | 8.00 | 43.15 | 87.0 | 0.81 | 0 | 3.07 | 0 |
| random-steal | 80.5 | 9.6 | 8.66 | 37.13 | 79.7 | 0.80 | 46 | 0.15 | 0 |
| hybrid | 84.1 | 4.7 | 8.29 | 43.01 | 84.0 | 0.78 | 52 | 2.54 | 0 |
| **auto** | 85.8 | 4.4 | 8.13 | 43.93 | 85.6 | 0.79 | 84 | 3.09 | 1 |

#### Highly uneven: 500 heavy-tailed tasks, ≈1155 ms
| mode | wall ms | ±cv% | speedup | avgWait | maxResp | wrkrSec | steals | decis.ms | trans |
|---|---|---|---|---|---|---|---|---|---|
| sequential | 1061.3 | 0.8 | 1.00 | 551.17 | 1061.1 | 1.06 | 0 | 0.00 | 0 |
| fixed | 168.3 | 3.8 | 6.31 | 49.65 | 167.9 | 1.68 | 0 | 0.00 | 0 |
| adaptive | 169.4 | 14.1 | 6.27 | 50.76 | 169.3 | 1.55 | 0 | 2.39 | 0 |
| random-steal | 168.8 | 8.2 | 6.29 | 48.11 | 168.3 | 1.69 | 137 | 0.36 | 0 |
| hybrid | **153.7** | 9.7 | 6.91 | 38.58 | 153.6 | 1.44 | 60 | 3.25 | 0 |
| **auto** | 160.3 | 8.4 | 6.62 | 39.27 | 160.2 | 1.49 | 149 | 5.26 | 1 |

#### Sudden spikes: 13878 tasks over 1.5 s
| mode | wall ms | avgWait | maxResp | avgAct | wrkrSec | steals | decis.ms | trans |
|---|---|---|---|---|---|---|---|---|
| sequential | 4265.9 | 1492.56 | 2766.5 | 1.00 | 4.27 | 0 | 0.00 | 0 |
| fixed | 1499.8 | 6.11 | 104.4 | 10.00 | 15.00 | 0 | 0.00 | 0 |
| adaptive | 1500.1 | 6.36 | 108.0 | 4.14 | 6.37 | 0 | 3.69 | 0 |
| random-steal | 1499.8 | 4.46 | 119.4 | 10.00 | 15.00 | 4375 | 50.47 | 0 |
| hybrid | 1499.9 | 4.79 | 115.2 | 4.23 | 6.44 | 2536 | 13.89 | 0 |
| **auto** | 1500.0 | 4.99 | 122.0 | 4.16 | 6.42 | 1092 | 11.77 | 6 |

#### Gradually decreasing: 7721 tasks over 1.5 s
| mode | wall ms | avgWait | maxResp | avgAct | wrkrSec | steals | decis.ms | trans |
|---|---|---|---|---|---|---|---|---|
| sequential | 7311.1 | 3212.69 | 5813.1 | 1.00 | 7.31 | 0 | 0.00 | 0 |
| fixed | 1502.2 | 22.68 | 60.3 | 10.00 | 15.02 | 0 | 0.00 | 0 |
| adaptive | 1502.2 | 22.89 | 63.5 | 6.30 | 9.64 | 0 | 2.14 | 0 |
| random-steal | 1502.3 | 19.82 | 86.0 | 10.00 | 15.02 | 1299 | 11.65 | 0 |
| hybrid | 1502.2 | 23.75 | 92.0 | 6.24 | 9.54 | 1182 | 5.59 | 0 |
| **auto** | 1502.3 | 22.88 | 91.7 | 6.16 | 9.36 | 956 | 6.26 | 8 |

#### Continuous arrivals: 7526 tasks over 1.5 s
| mode | wall ms | avgWait | maxResp | avgAct | wrkrSec | steals | decis.ms | trans |
|---|---|---|---|---|---|---|---|---|
| sequential | 9201.7 | 3844.43 | 7705.0 | 1.00 | 9.20 | 0 | 0.00 | 0 |
| fixed | 1521.0 | **0.31** | 32.8 | 10.00 | 15.21 | 0 | 0.00 | 0 |
| adaptive | 1519.9 | 0.46 | 33.0 | 9.19 | 14.23 | 0 | 3.55 | 0 |
| random-steal | 1520.3 | 0.37 | 35.3 | 10.00 | 15.20 | 4389 | 11.50 | 0 |
| hybrid | 1520.4 | 0.53 | 32.8 | 9.20 | 14.05 | 3523 | 16.91 | 0 |
| **auto** | 1520.2 | 0.62 | 32.2 | 9.16 | 14.07 | 3306 | 18.24 | 9 |

#### Dynamic mixed workload (WSAMS scenario): 9845 tasks over 3 s, five phases
| mode | wall ms | avgWait | maxResp | avgAct | wrkrSec | steals | decis.ms | trans |
|---|---|---|---|---|---|---|---|---|
| sequential | 12575.1 | 4539.99 | 9575.6 | 1.00 | 12.58 | 0 | 0.00 | 0 |
| fixed | 3001.4 | **0.08** | 19.4 | 10.00 | 30.01 | 0 | 0.00 | 0 |
| adaptive | 3001.4 | 0.17 | 20.3 | 6.34 | 19.29 | 0 | 3.78 | 0 |
| random-steal | 3001.4 | 0.09 | 19.4 | 10.00 | 30.01 | 3514 | 30.26 | 0 |
| hybrid | 3001.4 | 0.18 | 18.7 | 6.33 | **19.11** | 3799 | 17.46 | 0 |
| **auto** | 3001.4 | 0.37 | 26.2 | 6.39 | 19.24 | 787 | 11.79 | 11 |

WSAMS internals, medians of 5 runs (`bench.json`):

| scenario | analyses | analysis CPU ms | switches | holds | cost rejects | switch µs (total) | Fixed / Adaptive / Hybrid ms |
|---|---|---|---|---|---|---|---|
| light | 5 | 0.37 | 1 | 2 | 0 | 1.5 | 0 / 16 / 25 |
| heavy | 16 | 0.94 | 1 | 4 | 0 | 2.0 | 0 / 13 / 102 |
| balanced | 11 | 0.43 | 1 | 2 | 0 | 2.0 | 0 / 13 / 73 |
| uneven | 22 | 0.92 | 1 | 10 | 0 | 4.9 | 0 / 13 / 148 |
| spike | 243 | 2.62 | 6 | 76 | 0 | 16.1 | 0 / 991 / 466 |
| decreasing | 241 | 2.48 | 8 | 95 | 0 | 25.9 | 0 / 487 / 1015 |
| continuous | 250 | 3.45 | 9 | 162 | 18 | 41.0 | 0 / 267 / 1253 |
| dynamic | 499 | 4.56 | 11 | 117 | 10 | 43.0 | 931 / 1730 / 494 |

(The three times are medians taken separately, so they need not add up exactly to the run time.) Short runs show a higher cost per analysis (≈75 µs in `light`) because the first analyses run before the JIT compiles the analyzer. Over long runs it settles at ≈9–14 µs.

### Why AUTO switches to Hybrid on every batch scenario

Adaptive modes start with `minWorkers` = 1 active worker, so at time 0 every batch task is submitted into worker 0's deque. As the controller activates workers, AUTO sees idle workers next to a deque holding hundreds of milliseconds of pending work (the "idle while loaded" rule). It escalates to Hybrid after two confirmations (≈10–13 ms) and stays there. Until then it uses BASIC sharing, one task at a time, which is why AUTO's `steals` count is higher than hybrid's. The decision is correct, but the start-up placement is the original project's documented limitation, and AUTO inherits it.

### Why AUTO waits longer on `dynamic`

AUTO's wait is 0.2–0.3 ms higher than the fixed pool's on `dynamic` and `continuous`, and its maxResp on `dynamic` is ≈7 ms higher. The design has two mechanisms that can cost latency:

1. **Reaction delay.** In the **Fixed** strategy the pool controller is paused. When load rises, workers are added only after the analyzer notices and escalates (≥ 2 analyses = 10 ms, plus the 15 ms cooldown if a switch just happened). Adaptive and hybrid react at the controller's 2 ms tick.
2. **BASIC sharing** moves one task at a time and makes no cost prediction. While AUTO is in Fixed or Adaptive, an imbalance is corrected more slowly than by the hybrid's batch steals.

We could **not confirm with traces which of the two dominates.** Single recorded runs of this scenario on this machine vary enormously: two identical runs of the fixed pool averaged under 5 ms of wait in every phase in one case, and over 100 ms from phase 2 onward in the other. Phase 2 (75% load) runs close to the throughput of the 6 efficiency cores, so any slowdown builds a backlog that takes the rest of the run to drain. Only the warmed-up, interleaved benchmark medians are reliable here, and they show a small but consistent penalty for AUTO. In exchange AUTO holds 36% fewer worker-thread seconds than the fixed pool, the same as adaptive and hybrid.

## Ablation study (`results/ablation-console.txt`)

Five configurations, each adding one mechanism:

| id | configuration |
|---|---|
| fixed | Fixed thread pool (shared queue) |
| adaptive | + adaptive pool size (shared queue) |
| steal-fixed | intelligent stealing with a fixed worker count (hybrid with `poolResizing=false`) |
| hybrid | adaptive pool + intelligent stealing |
| auto | + Workload Analysis Engine (WSAMS) |

| scenario | metric | fixed | adaptive | steal-fixed | hybrid | auto |
|---|---|---|---|---|---|---|
| balanced | wall ms | 79.1 | 83.4 | **76.3** | 79.9 | 80.3 |
| uneven | wall ms | 157.4 | 163.2 | **128.0** | 156.2 | 164.1 |
| spike | avgWait ms | 5.97 | 6.02 | 3.93 | 3.98 | **3.54** |
| spike | worker-s | 15.00 | **6.45** | 15.00 | 6.48 | 6.48 |
| dynamic | avgWait ms | **0.18** | 0.25 | 0.19 | 0.46 | 0.60 |
| dynamic | worker-s | 30.02 | **21.31** | 30.02 | 21.84 | 21.88 |

What each mechanism contributes, as measured:

* **Intelligent stealing** is the most valuable single mechanism for imbalance: **−19% wall time on `uneven`** with a fixed worker count (steal-fixed 128.0 vs fixed 157.4), and it lowers spike waiting time by about a third (3.93 vs 5.97 ms).
* **Adaptive sizing** saves resources: **57% fewer worker-seconds on `spike`, 29% on `dynamic`**. On batch workloads it costs time, because it starts at one worker. This is why `hybrid` loses the uneven gain that `steal-fixed` shows (156 vs 128 ms).
* **The Workload Analysis Engine (auto vs hybrid)** made no significant difference to wall time on any of the four scenarios (differences within the ±3–8% run-to-run CV). Spike waiting time was the best of all five, but within noise of hybrid. Dynamic waiting time was the worst of all five (see above). Its measurable contributions are the explanations, the strategy timeline and a lower decision cost than hybrid on `spike` (13.3 vs 17.1 ms) and `dynamic` (15.1 vs 17.2 ms), because it uses intelligent stealing only when imbalance is detected. In the main benchmark it was higher on `continuous` (18.2 vs 16.9 ms).

**Conclusion.** On this machine, AUTO is a *safe* default: it never fell far behind the best fixed choice, it released idle threads like the adaptive modes, and it explains every decision. It is not a faster scheduler. The clearest win in the ablation came from stealing with all workers active from the start. A natural next step is to let WSAMS also choose the **initial worker count** (start in Fixed with all workers for batch submissions) and so remove the start-up penalty it inherits.

## Reproducing

```bash
./build.sh
J="java -Dstdout.encoding=UTF-8 -jar build/adaptive-scheduler.jar"
$J bench --scenarios all --modes all --repeats 5 --out results/bench.json --csv results/bench.csv
$J ablation --scenarios balanced,uneven,spike,dynamic --repeats 5 --out results/ablation.json --csv results/ablation.csv
```

The full benchmark and ablation took about 11 minutes on the 10-core machine. Run them with the machine otherwise idle: other load changes the timed scenarios a lot (see the variance discussion above). On zsh, call `$J` through `bash -c` or define `J` as a function, because zsh does not split the variable into words.
