# WSAMS | Technical report

**Operating Systems · Experimental evaluation of a workload-aware multicore task scheduler**

## 1. Research question and findings

When does changing the worker count and redistributing queued work justify the cost of monitoring and coordination?

In the archived 10-processor experiment, AUTO completed 500 uneven tasks in 160.32 ms. It saved 7.94 ms relative to Fixed and reduced average queue waiting time by 20.90%. Hybrid completed the same batch in 153.68 ms. The smaller differences between parallel modes and the variability across trials leave the ranking uncertain. For a steady, balanced batch, Fixed and AUTO finished within 0.05 ms of each other.

The central design contribution is a controller that uses observed workload conditions to choose a scheduling policy while preserving queued and running work. The experiments show where that flexibility helped and where it added cost.

## 2. Engineering challenges and design decisions

### 2.1 Equal task counts can hide unequal work

Suppose two workers each have three pending tasks. One queue holds three small sorts while the other holds three large matrix multiplications. A count of three gives no indication of which worker needs help.

WSAMS estimates work from input size and task type. For example, doubling a square matrix's dimension increases the estimated multiplication work eightfold. The predictor starts with machine calibration and updates its cost per work unit from measured completions. Once enough samples exist, it uses estimates specific to a size range. A slow or interrupted task can still distort predictions. The scheduler uses these estimates for planning only.

**Implementation** · [CostPredictor.java](src/main/java/os/sched/core/CostPredictor.java)

### 2.2 Matching active workers to changing demand

A burst creates a backlog. Keeping every worker active after the burst can waste resources, while recreating threads for the next burst adds delay. The controller uses estimated work per worker, arrivals, CPU load and idleness. It can wake parked workers before creating replacements. The default 4 ms scale-up cooldown and 30 ms scale-down cooldown favor a quick response to rising demand. Prolonged parking allows retirement after 750 ms.

These defaults are tuning choices. The 6 ms backlog threshold may respond differently on processors with different speeds. Worker utilization also differs from machine-wide CPU utilization.

### 2.3 Moving work can cost more than it saves

An idle worker ranks potential victims by remaining load. It can take pending tasks from the back of a deque while the owner normally takes from the front. An already executing task stays with its worker. An overloaded worker with no queued tasks has nothing to transfer.

For each candidate batch, let L be the victim's remaining work, S the work transferred and O the estimated overhead. All three quantities use the same time unit.

**Expected time saved** = L − max(L − S, S + O)

With 100 ms remaining, moving 40 ms at a cost of 2 ms leaves the owner with 60 ms and the helper with 42 ms. The pair should finish in 60 ms, saving 40 ms. Moving 2 ms out of 5 ms at a cost of 3 ms saves nothing. WSAMS rejects that transfer.

The policy evaluates up to eight pending tasks per batch by default. It requires a positive gain that covers the configured overhead margin. A queue with no active owner is a special case. Recovering pending work takes priority over the normal benefit test.

**Implementation** · [StealPolicy.java](src/main/java/os/sched/core/StealPolicy.java) · [StealPool.java](src/main/java/os/sched/core/StealPool.java)

### 2.4 Changing policy without losing tasks

Replacing an entire pool during execution would require migrating pending work and tracking ownership during the move. AUTO keeps the worker threads and their deques. A transition changes the rules workers follow on subsequent decisions.

| AUTO policy | Worker count | Work sharing |
|---|---|---|
| Fixed | Held constant | Basic sharing |
| Adaptive | Adjusted to demand | Basic sharing |
| Hybrid | Adjusted to demand | Predictive batch stealing |

The standalone Fixed and Adaptive baselines use a central queue. Their differences from AUTO therefore include queue organization as well as the controller. A direct comparison cannot isolate the benefit of the analysis engine.

Queue locks protect task removal and transfer. The tests exercise simultaneous access, forced transitions, shutdown with pending work and the rescue of inactive queues. Passing these tests provides evidence for the tested schedules. Other thread interleavings remain possible.

### 2.5 Distinguishing sustained changes from noise

The Workload Analysis Engine starts in Adaptive mode and samples approximately every 5 ms. It considers demand, task cost variation, load imbalance, fluctuations and scheduling overhead. A large difference in remaining loads warrants Hybrid only when enough work can actually move. Changing demand favors Adaptive. Stable, balanced demand with sufficient utilization favors Fixed.

The coefficient of variation divides the standard deviation of worker loads by their mean. The default imbalance entry and exit thresholds are 0.6 and 0.3. Separate thresholds prevent a value fluctuating around 0.6 from repeatedly reversing the decision. Confirmation, residence time, cooldown and estimated switching costs further limit transitions. The trade-off is slower response to some short changes.

**Design evidence** · [Workload analysis and transition rules](docs/WSAMS.md) · [Configuration](src/main/java/os/sched/core/SchedulerConfig.java)

## 3. Experimental method

The primary dataset shipped with the project. It records macOS on Apple silicon, 10 logical processors, OpenJDK 25.0.5.1 and a 4 GB maximum heap. The benchmark generated one workload per scenario with seed 42, warmed each mode, rotated the execution order and recorded five measured runs per mode. The six modes were Sequential, Fixed, Adaptive, Random Stealing, Hybrid and AUTO.

Eight scenarios × six modes × five trials produced 240 measured runs. A separate component comparison added 100 runs. The benchmark flags check missing or duplicate tasks, task errors, timeouts and stuck threads. Separate automated tests compare computational checksums with sequential reference results. The [Linux test log](results/linux/suite.txt) records 43 passes, including the 20,000-task test.

## 4. Time, throughput and efficiency

For the uneven batch, the median times were 1,061.2932 ms sequentially, 168.2566 ms with Fixed and 160.3153 ms with AUTO.

| Measure | Calculation | Interpretation |
|---|---|---|
| Speedup over Sequential | 1,061.2932 ÷ 160.3153 | 6.62× |
| Elapsed time saved against Sequential | 100 × (1 − 160.3153 ÷ 1,061.2932) | 84.89% |
| Elapsed time saved against Fixed | 100 × (1 − 160.3153 ÷ 168.2566) | 4.72% |
| Throughput gain against Fixed | 100 × (3,118.85 ÷ 2,971.65 − 1) | 4.95% more tasks per second |
| Queue wait reduction against Fixed | 100 × (1 − 39.2680 ÷ 49.6458) | 20.90% |
| Capacity-normalized parallel efficiency | 100 × 6.62 ÷ 10 | 66.2% of ideal ten-way speedup |

The efficiency denominator is the maximum of ten worker slots. AUTO varies the active count. The separate measured worker utilization was 83.88% for AUTO and 75.37% for Fixed. Neither figure measures energy savings.

### Results across workloads

Times are in milliseconds. Each wait value is the median of five per-run mean delays from task submission to execution start. Calculations use unrounded input.

| Workload | Sequential time | Fixed time | AUTO time | Fixed wait | AUTO wait |
|---|---:|---:|---:|---:|---:|
| Light | 297.32 | 42.18 | 40.95 | 16.72 | 22.65 |
| Heavy | 928.91 | 115.48 | 114.86 | 45.17 | 49.28 |
| Balanced | 697.05 | 85.74 | 85.79 | 40.97 | 43.93 |
| Uneven | 1,061.29 | 168.26 | 160.32 | 49.65 | 39.27 |
| Spike | 4,265.89 | 1,499.79 | 1,500.01 | 6.11 | 4.99 |
| Decreasing | 7,311.09 | 1,502.20 | 1,502.26 | 22.68 | 22.88 |
| Continuous | 9,201.68 | 1,520.97 | 1,520.19 | 0.31 | 0.62 |
| Dynamic | 12,575.14 | 3,001.38 | 3,001.38 | 0.08 | 0.37 |

**Light tasks.** AUTO finished the batch 2.93% sooner while average queue delay rose by 35.47%. Completion time depends on the final task. Average delay accounts for every task, so these measures can move in opposite directions.

**Timed arrivals.** In the spike experiment, tasks arrived for about 1.5 seconds. Both parallel modes finished close to that boundary. AUTO reduced average waiting time by 18.29%. In the dynamic experiment, Fixed had lower average wait despite almost identical finishing times. A higher switch count alone does not demonstrate a better schedule.

**Separate component experiment.** On uneven work, intelligent stealing with fixed sizing finished in 131.30 ms, Fixed in 157.36 ms and AUTO in 164.14 ms. This reversal shows that the best policy depends on the workload and run conditions. The separate experiment cannot establish that automatic switching alone produced the main benchmark improvement.

## 5. Reliability and limitations

On uneven work, AUTO ranged from 152.70 to 186.37 ms and Fixed from 158.43 to 173.73 ms. Their ranges overlap. Five repetitions with one seed provide descriptive evidence and do not establish a statistically reliable advantage.

A [separate AUTO-only run](results/linux/old42.csv) on Linux with nine logical processors and Java 21 recorded 495.75 ms for uneven work. Its dynamic mean wait reached a median of 851.06 ms. Hardware, calibration and host load can affect demand and timing. This run has no matching Fixed rows, so it cannot establish a relative improvement. The two machines' results are kept separate.

For stronger evidence, compare paired runs across multiple seeds, repeat each setting at least 15 times, report uncertainty and vary worker limits. To isolate switching cost, hold the deque implementation and worker limits constant and compare AUTO with each internal policy held fixed.

## 6. Reproduction and evidence

Follow the [build instructions](README.md#run-locally). After building, run the separate component experiment from the repository root.

```bash
mkdir -p out
java -jar build/adaptive-scheduler.jar ablation --scenarios balanced,uneven,spike,dynamic --seed 42 --repeats 5 --out out/ablation.json --csv out/ablation.csv
```

[Main CSV](results/bench.csv) · [Machine settings and individual wall times](results/bench.json) · [Component results](results/ablation.csv) · [Linux settings](results/linux/old42.json) · [Test design](docs/TESTING.md)
