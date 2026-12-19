# WSAMS · Workload-Aware Self-Adaptive Multicore Scheduler

**Operating Systems · Java 17+ · User-space scheduling**

[STAR features](#core-innovations--star-features) · [System demonstration](#system-demonstration) · [Seven decisions explained](docs/CASE_STUDY.md) · [Experiment gallery](docs/screenshots/README.md) · [Technical report](TECHNICAL_REPORT.md) · [Architecture](docs/ARCHITECTURE.md) · [Terminal guide](docs/DEMO.md) · [Benchmark data](results/bench.csv) · [Build guide](GUIDE.md)

Can a scheduler tell when moving work between threads will save more time than it costs? WSAMS tests this question with matrix multiplication, prime sieving, sorting and image processing. It runs real computations on Java worker threads. The host operating system decides which CPU cores run those threads.

[![Watch the WSAMS demonstration on Google Drive. The preview shows AUTO switching to Hybrid work stealing.](docs/video/preview.png)](https://drive.google.com/file/d/12UlBR9V2kvWMjz0Tz6QtKFCTjtzcpgwG/view?usp=drivesdk)

**[Watch the CSE323 demonstration on Google Drive](https://drive.google.com/file/d/12UlBR9V2kvWMjz0Tz6QtKFCTjtzcpgwG/view?usp=drivesdk)** · [Download the GitHub backup (MP4, 1080p)](https://github.com/zariHub-7/WSAMS/raw/refs/heads/main/docs/video/WSAMS_CSE323_PROJECT_DEMONSTRATION.mp4)

## Core Innovations & STAR Features

### Primary STAR Feature — Workload Analysis Engine

The Workload Analysis Engine is the decision-making core of WSAMS. Approximately every 5 ms, it evaluates five runtime workload characteristics: **volume, complexity, imbalance, fluctuation and scheduling overhead**. These observations guide scheduling decisions without requiring advance knowledge of upcoming workload phases.

### Supporting Innovations

| Innovation | How WSAMS addresses the challenge |
|---|---|
| **Self-Adaptive Strategy Selection** | Automatically selects between Fixed, Adaptive and Hybrid scheduling policies based on observed computational demand and workload imbalance. |
| **Predictive Intelligent Work Stealing** | Ranks potential victims by estimated remaining computational work, evaluates batch sizes and rejects ordinary steals when the predicted benefit is insufficient. Currently executing tasks are not transferred. |
| **Adaptive Resource Management** | Dynamically activates, parks and reuses Java worker threads as demand changes, reducing unnecessary active worker time and repeated thread creation. |
| **Overhead-Aware Scheduling and Switching** | Preserves existing worker threads and task queues when policies change. Hysteresis, cooldown, minimum residence time and stability confirmation help avoid unnecessary transitions. |

**What distinguishes WSAMS:** These mechanisms operate together in a continuous feedback loop. Rather than committing to a single scheduling policy, WSAMS observes runtime conditions, evaluates trade-offs and changes its behaviour when justified. The project evaluates this integration experimentally; the best-performing policy still depends on the workload.

![The workload analysis engine selects Fixed, Adaptive or Hybrid scheduling and uses execution measurements to guide future decisions.](docs/figures/workload-aware-scheduling.webp)

**Figure 1.** Workload-aware scheduling architecture illustrating runtime workload analysis, dynamic strategy selection and continuous performance feedback.

## Technical Skills Demonstrated

| Skill | Application in WSAMS |
|---|---|
| **Operating Systems** | Multicore scheduling, worker lifecycle management, synchronization and dynamic resource allocation. |
| **Concurrent Programming** | Java multithreading, thread-safe task queues, worker parking and reactivation. |
| **Algorithm Engineering** | Predictive workload estimation, intelligent victim selection, adaptive batch stealing and cost-benefit optimization. |
| **System Design** | Runtime workload analysis, feedback-driven strategy selection and safeguards against excessive switching. |
| **Performance Engineering** | Comparative benchmarking, scheduling-overhead measurement and ablation studies across workloads. |
| **Software Testing & Visualization** | Exactly-once task verification, regression testing, interactive scheduling visualization and recorded decision replay. |

## System Demonstration

[Watch the narrated walkthrough](https://drive.google.com/file/d/12UlBR9V2kvWMjz0Tz6QtKFCTjtzcpgwG/view?usp=drivesdk) to follow the Workload Analysis Engine, automatic strategy changes and work stealing. The video shows a separate MacBook run, so its measurements can differ from the results below.

The first three figures follow individual scheduling decisions. The last two compare complete runs. Select any screenshot to enlarge it, or browse the [full ten-image gallery](docs/screenshots/README.md).

These captures use Java 21 on Linux with nine logical processors. In the replay, the worker panel shows the selected instant and the footer summarizes the whole run. The Mac experiments appear separately below.

### Figure 2 · How AUTO chooses a strategy

![AUTO replay showing the switch from Hybrid to Adaptive and the strategy timeline](docs/screenshots/01-AUTO-Dynamic.png)

**Problem.** Five workers were active, but the Workload Analysis Engine estimated that the incoming work required about 3.6 workers. How should the scheduler respond if that change might be temporary?

**Decision.** At about 86 ms, the decision log shows that demand had supported a simpler policy for 60 ms. AUTO switched from Hybrid to Adaptive, keeping worker resizing enabled while returning to basic work sharing.

**Result.** The replay is paused at the second switch. The footer records 11 switches across the complete run. The colored timeline shows when each strategy was active.

### Figure 3 · How an idle worker helps a busy worker

![Hybrid replay showing worker queues, task transfers and the work-stealing decision log](docs/screenshots/02-Hybrid-Uneven.png)

**Problem.** Worker 1 was idle while Worker 0 had 25 tasks waiting behind a running computation. The estimated remaining load on Worker 0 was about 157 ms.

**Decision.** Hybrid compared possible batch sizes and transferred eight waiting tasks to Worker 1. Worker 0 continued its current computation. The yellow arrows show transfers between queues.

**Result.** The run recorded 63 successful steals and no failed or rejected attempts. A single steal can move several tasks, so the counter measures transfers rather than individual tasks.

### Figure 4 · How the pool responds to a burst

![Adaptive mode reactivating Worker 8 during a burst of arrivals](docs/screenshots/03-Adaptive-Spike.png)

**Problem.** A sudden increase in arriving tasks created a backlog in the shared queue. Creating a new thread would add startup work while tasks were already waiting.

**Decision.** The event above the worker panel shows the controller waking Worker 8, whose thread was parked and available for reuse.

**Result.** At about 677 ms, the target had reached nine active workers. The worker-count line below the strategy bar shows how the pool adjusted capacity while staying in Adaptive mode.

### Figure 5 · How much time did the scheduler save?

![Six scheduling modes compared across five workloads, including execution time, waiting time and utilization](docs/screenshots/09-Benchmark.png)

**Question.** How much of the speedup comes from parallel execution, and how much remains when the comparison already uses multiple workers?

**Method.** Compare the three uneven-workload rows below. Each time is the median of three measured trials after warm-up. The [six-mode benchmark CSV](results/linux/study/09-Benchmark.csv) includes all five workloads.

| Uneven workload | Elapsed time | Average queue wait |
|---|---:|---:|
| Sequential | 1,470.67 ms | 780.21 ms |
| Fixed | 286.47 ms | 106.60 ms |
| AUTO | 258.40 ms | 86.43 ms |

**Result.** AUTO achieved **5.69× the sequential speed**. Against Fixed, it used **9.8% less elapsed time** and reduced average queue wait by **18.9%**. Fixed's elapsed time varied substantially across trials, so the measured advantage needs more repetitions to establish how reliably it holds.

### Figure 6 · Which scheduling features helped?

![Ablation study comparing fixed sizing, adaptive sizing, intelligent stealing, Hybrid and AUTO](docs/screenshots/10-Ablation.png)

**Question.** Does combining worker resizing and intelligent stealing always improve performance?

**Method.** The [ablation study](results/linux/study/10-Ablation.csv) ran five configurations separately. Read down the uneven-workload rows to compare the policies on the same input.

**Result.** Adaptive alone finished in 242.94 ms and intelligent stealing with a fixed worker count took 248.80 ms. Combining them continuously in Hybrid took 263.95 ms. AUTO recorded the lowest median at 238.48 ms. The trial ranges overlap, and some configurations use different queue layouts. This comparison shows how the configurations performed together but cannot isolate the exact contribution of each feature.

## What changed during a burst?

In a five-repeat Mac benchmark, Fixed and AUTO both finished in about 1.5 seconds. The important difference was how many workers they kept active while waiting for new tasks.

| Spike workload | Fixed | AUTO |
|---|---:|---:|
| Median elapsed time | 1,500.1 ms | 1,500.2 ms |
| Active worker time | 15.00 worker-s | 6.29 worker-s |
| Average queue delay | 6.36 ms | 4.23 ms |

AUTO used **58.1% fewer active worker-seconds**. On the dynamic workload the trade-off changed. AUTO used fewer active worker-seconds while tasks waited longer. [Follow the decisions behind these measurements](docs/CASE_STUDY.md).

## How much time did parallel execution save?

The following comparison uses a separate archived Mac benchmark.

On a batch of **500 uneven tasks**, AUTO finished in **160.32 ms**. That was **6.62×** the sequential speed and **4.72% less elapsed time** than a fixed pool. Hybrid finished fastest at 153.68 ms. The comparison with Fixed shows how much time AUTO saved once parallel execution was already available.

![Median completion time for the five parallel modes on 500 uneven tasks](results/uneven.svg)

Five measured runs per mode on a 10-logical-processor Mac. The small differences between parallel modes fall within overlapping run ranges. [See all eight workloads and limitations](TECHNICAL_REPORT.md).

## How the scheduler responds

| Problem | Scheduling decision | What to measure |
|---|---|---|
| Equal task counts hide differences in cost | Estimate work from task type, size and previous timings | Queue delay and load imbalance |
| Demand rises and falls | Activate, park or retire workers | Active worker time and wait time |
| A worker finishes while another has a backlog | Evaluate victims and transfer a batch only when the estimated gain covers the cost | Completion time and stealing overhead |
| Short fluctuations trigger unnecessary changes | Check persistence, transition cost and cooldown before changing policy | Strategy history and latency |

### Workload Analysis Engine

AUTO starts in Adaptive mode. Approximately every 5 ms the engine samples demand, worker utilization, remaining work, imbalance and overhead. It can change the scheduling policy while workers continue executing.

```mermaid
flowchart TD
    A["Measure task arrivals and worker queues"] --> B{"Enough pending work to rebalance?"}
    B -->|"Significant imbalance"| C["Hybrid · resize and steal by cost"]
    B -->|"No"| D{"Stable and well utilized?"}
    D -->|"Yes"| E["Fixed · hold worker count"]
    D -->|"No"| F["Adaptive · adjust worker count"]
    C --> G["Check persistence and transition cost"]
    E --> G
    F --> G
    G --> H["Keep or change policy"]
    H --> A
```

![Recorded AUTO run showing the sixth strategy change](results/screens/auto-dynamic-switch6.png)

The screenshot captures one run. Switch counts depend on the observed workload and machine load.

## Run locally

Install a JDK 17 or newer. From the repository root in Bash, run the tests and inspect a dynamic workload.

```bash
bash build.sh test
java -jar build/adaptive-scheduler.jar run --mode auto --scenario dynamic --explain 40
java -jar build/adaptive-scheduler.jar gui
```

For a fresh comparison, write to a separate directory so the archived results remain available.

```bash
mkdir -p out
java -jar build/adaptive-scheduler.jar bench --scenarios all --modes all --seed 42 --repeats 5 --out out/bench.json --csv out/bench.csv
python3 tools/compare.py out/bench.csv
```

Python is optional and only used here to summarize CSV files. Run `python3 tools/compare.py results/bench.csv` to check the published figures.

## Verification

The current suite includes an incremental replay regression test. On Linux with Java 21, [44 of 44 tests passed with four JVM-visible processors](results/linux/replay-4cpu.txt). With [nine processors](results/linux/replay-9cpu.txt), 43 passed. The live switching test observed one transition in 1.5 seconds and expected at least two. Task verification passed before that assertion. The switch count is sensitive to runtime conditions. These two runs alone cannot establish the cause.

To repeat the four-processor test after building, run `java -ea -XX:ActiveProcessorCount=4 -Xmx1g -jar build/tests.jar`.

## Explore the project

| Question | Start here |
|---|---|
| How do the workers share tasks safely? | [Scheduling algorithms](docs/ALGORITHM.md) |
| Why did AUTO change its strategy? | [Engine and switching rules](docs/WSAMS.md) |
| How do the six modes compare? | [Full experimental results](docs/RESULTS.md) |
| How was correctness checked? | [Testing methods](docs/TESTING.md) · [Original 43-test run](results/linux/suite.txt) |
| Where is the implementation? | [Java source](src/main/java/os/sched) · [Tests](src/test/java/os/sched) |
