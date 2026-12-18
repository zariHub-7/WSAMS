# Case study | When should a scheduler change policy?

## One recorded run on macOS

The GUI generated matrix, sorting, prime and image tasks for about three seconds with a maximum of ten workers. The generator changed the arrival rate and task costs. The controller received measurements of actual work, without advance knowledge of the next phase.

All 9,844 submitted tasks completed exactly once. The run took 3,001.8 ms, averaged 53.09 ms of queue delay and recorded 92% worker utilization. Its 161 successful steals count transfer operations. A transfer can move several tasks.

### Reading the seven decisions

| Time (ms) | Change | Evidence available to the controller |
|---:|---|---|
| 0 | Start in Adaptive | There was no history to classify demand. |
| 65.2 | Adaptive → Fixed | The estimate was 4.2 workers with five active. Demand had stabilized. |
| 617.2 | Fixed → Adaptive | Arrivals reached 3,617 tasks/s and the fluctuation score reached 0.61. |
| 767.2 | Adaptive → Hybrid | The busiest worker had 64.4 ms of work versus a mean of 39.9 ms. About 24.6 ms could move. |
| 2,136.9 | Hybrid → Adaptive | Estimated demand fell to 1.8 workers with six active. Utilization fell to 30%. |
| 2,599.2 | Adaptive → Fixed | Demand stabilized at 3.8 estimated workers with five active. |
| 2,875.2 | Fixed → Adaptive | Demand rose to 9.2 estimated workers with five active. |
| 2,893.3 | Adaptive → Hybrid | The busiest worker had 24.5 ms versus a 10.3 ms mean, including 14.2 ms of movable work. |

At 3,001.26 ms the controller recommended Adaptive. Only 48 ms of the 60 ms stability period had elapsed. Hybrid remained active. The highlighted recommendation tells the reader what the engine prefers, while the active label identifies which rules the workers actually follow.

The seven direct transition durations sum to 13.09 microseconds, averaging 1.87 microseconds. The broader scheduling decision metric was 55.12 **milliseconds**. Direct transition time excludes analysis and other controller work. An estimated benefit in the decision log is a prediction. Only a controlled comparison can measure the difference between policies.

## Separate six-mode benchmark on the same Mac

The table transcribes displayed medians from the GUI benchmark screenshot. Each configuration used five timed repeats after warm-up. The individual trials for this screen were unavailable. The earlier Mac dataset in [the technical report](../TECHNICAL_REPORT.md) and the [Linux captures](screenshots/README.md) are separate experiments.

| Scenario | Sequential ms | Fixed ms | AUTO ms | Fixed → AUTO wait (ms) | Fixed → AUTO worker-seconds |
|---|---:|---:|---:|---:|---:|
| Light | 297.1 | 37.5 | 42.6 | 10.73 → 22.37 | 0.37 → 0.36 |
| Heavy | 934.6 | 122.6 | 132.9 | 45.13 → 56.46 | 1.22 → 1.24 |
| Balanced | 695.4 | 83.9 | 88.6 | 37.23 → 44.47 | 0.84 → 0.87 |
| Uneven | 1,083.2 | 168.2 | 168.2 | 49.04 → 42.24 | 1.68 → 1.57 |
| Spike | 4,052.5 | 1,500.1 | 1,500.2 | 6.36 → 4.23 | 15.00 → 6.29 |
| Decreasing | 7,469.9 | 1,504.3 | 1,505.9 | 49.11 → 38.93 | 15.04 → 9.84 |
| Continuous | 9,410.9 | 1,522.1 | 1,519.2 | 2.31 → 3.11 | 15.22 → 14.79 |
| Dynamic | 12,434.6 | 3,001.5 | 3,001.5 | 5.88 → 7.09 | 30.01 → 20.71 |

### Three questions to ask of these numbers

**How much faster was parallel execution?** On balanced tasks, 695.4 ÷ 88.6 gives 7.85× the sequential speed. Fixed took 83.9 ms and also benefited from parallelism. That makes it inappropriate to credit all 7.85× to workload analysis.

**What improved when the elapsed time stayed the same?** During spikes, tasks kept arriving for 1.5 seconds. Ten active workers throughout would cost 15 worker-seconds. AUTO used 6.29, equivalent to about 4.2 active workers on average. That is a 58.1% reduction in active worker time. Average waiting fell 33.5%. Worker-seconds measure allocation, not electricity consumption.

**Where did the trade-off reverse?** Under dynamic demand, AUTO used 31.0% fewer active worker-seconds while average waiting rose from 5.88 to 7.09 ms. Under light work, AUTO took 5.1 ms longer than Fixed. A workload with strict response deadlines needs a latency comparison before choosing a policy.

## What does each component contribute?

The [Linux component study](../results/linux/study/10-Ablation.csv) separately measured three repetitions under five configurations. On uneven work the medians were 253.80 ms for Fixed, 242.94 for Adaptive, 248.80 for fixed-size intelligent stealing, 263.95 for Hybrid and 238.48 for AUTO. AUTO had the lowest median, but its range of 217.56–282.52 ms overlapped the Fixed range of 224.32–283.83 ms. Queue layout also varies across configurations. Further repetitions with the same queue layout would better isolate the controller's contribution.

## A debugging challenge

The first replay showed zero switches even though the completion summary counted six. The GUI had stopped receiving events after its first batch. Adding an unlimited batch size to a positive cursor overflowed a Java integer. The [recorder](../src/main/java/os/sched/trace/Recorder.java) now widens the arithmetic before limiting the index. A [regression test](TESTING.md#incremental-replay-regression) exercises the second read. A later run showed seven switches in both panels. This fix affects the display of events and leaves policy selection unchanged.
