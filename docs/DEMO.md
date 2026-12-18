# Presentation / demonstration guide (≈15 minutes, terminal only)

Prepare beforehand: `./build.sh test`. Use a terminal font size that the room can read. `J="java -Dstdout.encoding=UTF-8 -jar build/adaptive-scheduler.jar"`.

### 1. Real threads, real work (2 min)
```bash
$J run --mode fixed --scenario balanced
```
Point out the thread count (`threadsCreated`), `cpuUtilPct` near 100%, and the correctness line ("every task executed exactly once"). Optionally run `top -H -p $(pgrep -f adaptive-scheduler)` in a second terminal during a longer run (`--scale 5`) to show one OS thread per worker.

### 2. Level 2: intelligent work stealing (4 min)
```bash
$J run --mode hybrid --scenario uneven --explain 15
```
Read one STEAL line aloud. It names the idle worker, the victim with the highest estimated remaining workload, the batch size, the loads before and after, and the benefit compared with the overhead. Then read a REJECT line, which shows a steal refused because the victim would reach the task soon, or because the saving was smaller than the overhead.

Contrast with the randomized baseline:
```bash
$J run --mode random-steal --scenario uneven --explain 8
```
Here every steal is a single task taken from a random victim, and failed probes on empty queues are counted.

### 3. Level 1: adaptive pool (4 min)
```bash
$J run --mode hybrid --scenario spike --explain 30
```
Follow the RESIZE lines: "Workload increased above the scaling threshold … Activating 1 worker thread (1 → 2)", then "Workload decreased … Parking …". Point out that reactivated workers reuse their parked thread ("no thread-creation cost"), and that the summary shows `resizesUp`, `resizesDown`, `parks`, `retires` and `avgActiveWorkers` below the maximum.

To show retirement and re-creation, run a long idle gap with a short `retireAfterMs`:
```bash
$J run --mode hybrid --scenario spike --retireAfterMs 100 --explain 60 | grep -E "RETIRE|reactivated|threadsCreated"
```

### 4. Fair comparison (4 min)
Run a small live benchmark, or show the saved one:
```bash
$J bench --scenarios uneven,spike,light --repeats 3 --out results/demo.json
python3 tools/plot_results.py results/demo.json        # optional charts
```
Explain the methodology: identical workloads, warm-up runs, interleaved repeats, medians, and recording turned off. Show both a scenario where the hybrid wins and one where it loses (`light`, which has many tiny tasks). The spec requires an honest evaluation.

### 5. Correctness (1 min)
```bash
java -ea -jar build/tests.jar
```
44 tests (including the replay regression), including concurrent queue stress, the deadlock watchdog, and resizing and shutdown stress.

### 6. WSAMS: automatic strategy switching (5 min, GUI)
```bash
$J gui
```
1. Leave **Scenario = dynamic** and **Mode = auto** and press **Run ▶**. This is a real recorded run of about 3 s. The replay then opens at the start.
2. Press **Next switch ⏭** repeatedly. Each press jumps to the next real STRATEGY event, and the panels show the state at that instant:
   * **Workload analysis (A–E):** the measured values against their thresholds, and the classification badge.
   * **Strategy cards:** the current strategy is highlighted.
   * **Decision flow:** the stage that produced the event is highlighted.
   * **Decision explanation:** the selector's own text, e.g. "High workload imbalance detected: … 15.4 ms of it pending and movable … Enabling intelligent work stealing (Hybrid)".
3. Narrate the five phases on the timeline band: steady (→ Fixed), surge (→ Adaptive), heavy-tailed costs (→ Hybrid), decline (→ Adaptive, parking workers), steady again (→ Fixed). The transitions are **not scripted**. Change the seed and run again: the exact times move, because they come from measurements.
4. Set speed to 0.05× and press **Play** to watch queues and steal arrows in the worker panel. Use **Step ▶** for event-by-event replay.
5. Set the log filter to **Strategy decisions**. Besides the switches, it shows the ones the engine decided *not* to make (SWITCH HELD BACK, SWITCH REJECTED): cooldowns, confirmations, and "rejected because the predicted improvement … does not justify the switching overhead".
6. Open the **Benchmark & ablation** tab and run a small comparison, or show `results/bench-console.txt` and `results/ablation-console.txt`. Point out the cases where AUTO is *not* the fastest, and why ([RESULTS.md](RESULTS.md)).

Terminal alternative:
```bash
$J run --mode auto --scenario dynamic --explain 40 | grep STRATEGY
$J ablation --scenarios dynamic,uneven --repeats 3
```

No display (SSH, CI)? `$J gui --snapshot out.png --switch 3` renders the GUI headlessly at the third switch.

### Optional visual
```bash
$J run --mode hybrid --scenario uneven --scale 2 --trace results/demo-trace.json
python3 tools/plot_results.py --trace results/demo-trace.json   # Gantt: steals as arrows, resizes as dotted lines
```

### Likely questions
* *Why Java and not C++?* Java platform threads are native OS threads. `ReentrantLock` and `Condition` map to mutexes and condition variables, and the JMM gives well-defined atomics. CPU affinity is the one feature not available per thread from pure Java (see the limitations in the README).
* *Why can it be slower than the fixed pool?* See TESTING.md, "When the proposed scheduler helps, and when it does not".
* *How do you know a task never runs twice?* Each task sits in exactly one queue, removal happens under that queue's lock before execution, and no code holds two locks. `execCount` checks this at runtime, and the tests assert it.
