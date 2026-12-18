# WSAMS experiment gallery

Original WSAMS scheduler, Linux x86-64, OpenJDK 21, nine logical processors, 1 GiB heap. These are separate experiments from the macOS results. The Java Swing interface was rendered offscreen. No scheduler logic was changed.

| Image | What to inspect |
|---|---|
| 01 | AUTO changing policy during mixed demand. The replay is paused at the second switch. |
| 02 | Hybrid selecting and transferring queued tasks during uneven work |
| 03 | Adaptive worker-count changes during arrival bursts |
| 04 | Fixed pool processing a balanced batch |
| 05 | AUTO workload measurements during decreasing demand |
| 06 | Random stealing activity with light tasks |
| 07 | Heavy tasks processed sequentially by one worker |
| 08 | AUTO responding to continuous arrivals |
| 09 | Six-mode performance comparison |
| 10 | Five configurations for examining component contributions |

Images 01–08 come from the built-in GUI snapshot command. The worker panel and analysis show a replay instant. The footer summarizes the entire run. These screenshots include recording overhead and use different scenarios. Use the same scenario across rows of a benchmark to compare performance.

Images 09–10 use the project's benchmark engine and Swing results panel with wider labels. A temporary capture helper loads the completed results directly into that panel. The [CSV and JSON files](../../results/linux/study) accompany these screenshots. The CSV files contain median measurements and the JSON files include individual trial times. Both experiments use light, heavy, balanced, uneven and dynamic workloads, one warm-up and three timed trials per configuration. The benchmark and ablation are separate runs. Three repeats support a demonstration only. Check variability before interpreting small differences.

### 01 AUTO Dynamic

![01-AUTO-Dynamic](01-AUTO-Dynamic.png)

### 02 Hybrid Uneven

![02-Hybrid-Uneven](02-Hybrid-Uneven.png)

### 03 Adaptive Spike

![03-Adaptive-Spike](03-Adaptive-Spike.png)

### 04 Fixed Balanced

![04-Fixed-Balanced](04-Fixed-Balanced.png)

### 05 AUTO Decreasing

![05-AUTO-Decreasing](05-AUTO-Decreasing.png)

### 06 Random Light

![06-Random-Light](06-Random-Light.png)

### 07 Sequential Heavy

![07-Sequential-Heavy](07-Sequential-Heavy.png)

### 08 AUTO Continuous

![08-AUTO-Continuous](08-AUTO-Continuous.png)

### 09 Benchmark

![09-Benchmark](09-Benchmark.png)

### 10 Ablation

![10-Ablation](10-Ablation.png)
