# WSAMS · Workload-Aware Self-Adaptive Multicore Scheduler

**Operating Systems · Java 17+ · User-space scheduling**

[Seven decisions explained](docs/CASE_STUDY.md) · [Experiment gallery](docs/screenshots/README.md) · [Technical report](TECHNICAL_REPORT.md) · [Architecture](docs/ARCHITECTURE.md) · [Demonstration](docs/DEMO.md) · [Benchmark data](results/bench.csv) · [Build guide](GUIDE.md)

Can a scheduler tell when moving work between threads will save more time than it costs? WSAMS tests this question with matrix multiplication, prime sieving, sorting and image processing. It runs real computations on Java worker threads. The host operating system decides which CPU cores run those threads.

![The workload analysis engine selects Fixed, Adaptive or Hybrid scheduling and uses execution measurements to guide future decisions.](docs/figures/workload-aware-scheduling.webp)

**Figure 1.** Workload-aware scheduling architecture illustrating runtime workload analysis, dynamic strategy selection and continuous performance feedback.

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
