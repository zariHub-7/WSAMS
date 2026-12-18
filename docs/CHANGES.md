# Changes made by the WSAMS extension

The extension was built **on** the existing project. Every original algorithm (Level-1 controller, Level-2 intelligent stealing, randomized stealing, predictor, central queue, deques), every original mode, and the CLI commands `run`, `bench` and `calibrate` still behave as before. The original 25 tests still pass unchanged, apart from the renamed "all six modes" test, which now also covers `auto`. `build.sh` and `pom.xml` are unchanged, and the project still has zero dependencies.

> **About the GUI:** the original project had **no graphical interface**. No class used Swing or AWT. Visualisation was the `--explain` text, JSON traces and the matplotlib script `tools/plot_results.py`. So the GUI requested for this extension could not "extend the existing GUI". It is a **new** Swing GUI built on the existing trace system (`Recorder`/`Event`), and it shows only real recorded events.

## Added files

| File | Purpose |
|---|---|
| `src/main/java/os/sched/analysis/StrategyKind.java` | The three strategies A/B/C |
| `src/main/java/os/sched/analysis/PoolProbe.java` | Read-only view of a pool for the analyzer (also implemented by the tests' fake pool) |
| `src/main/java/os/sched/analysis/TaskStats.java` | Lock-free task-cost statistics and histogram |
| `src/main/java/os/sched/analysis/WorkloadMetrics.java` | One analysis result (characteristics A–E) |
| `src/main/java/os/sched/analysis/WorkloadAnalyzer.java` | Level 1: workload intelligence |
| `src/main/java/os/sched/analysis/WorkloadProfile.java` | Classification result |
| `src/main/java/os/sched/analysis/StrategySelector.java` | Level 2: classification and switching rules |
| `src/main/java/os/sched/analysis/StrategyTransitionManager.java` | Safe, timed strategy switch |
| `src/main/java/os/sched/analysis/AdaptiveStrategyController.java` | Ties analysis, selection and transitions together; events; time per strategy |
| `src/main/java/os/sched/core/WorkloadAwareScheduler.java` | Mode 6, `auto` |
| `src/main/java/os/sched/gui/*.java` (10 files) | Swing GUI: `SchedulerGui`, `MainView`, `TraceModel`, `Theme`, `FlowPanel`, `StrategyPanel`, `MetricsPanel`, `WorkerPanel`, `TimelinePanel`, `BenchmarkPanel` |
| `docs/WSAMS.md`, `docs/CHANGES.md` | Documentation of the extension |
| `results/bench.*`, `results/ablation.*`, `results/screens/` | New measurements (10-core machine) and GUI screenshots |

## Modified files

| File | Change |
|---|---|
| `core/Mode.java` | Added `AUTO`; it counts as adaptive and uses per-worker queues |
| `core/SchedulerConfig.java` | WSAMS parameters and the `poolResizing` ablation switch. `copy`/`set`/`toMap` are now reflection-based, so new fields need no hand-written code. |
| `core/Pool.java` | Hooks for subclasses (`onMonitorTick`, `resizingAllowed`, `onSubmitted`, `onCompleted`); timing of controller ticks; `poolResizing`; creates `WorkloadAwareScheduler` for AUTO. Behaviour of modes 1–5 is unchanged. |
| `core/StealPool.java` | No longer `final`. The balancing method is chosen by an overridable `stealKind()` (RANDOM / INTELLIGENT / the new BASIC sharing). Decision time is measured. Added `wakeAllIdle()`. |
| `trace/Event.java` | New event types `analysis`, `strategy` and `strategy-hold`, and a metric-vector field |
| `bench/Runner.java`, `bench/RunResult.java` | New metrics: response time, max wait, decision overhead, analysis cost, transitions, time per strategy, strategy segments |
| `bench/Benchmark.java` | Benchmark variants (needed for the ablation), variability statistics (std, CV, min, max, IQR), extra table and CSV columns |
| `workload/Scenario.java`, `workload/Workload.java` | New `dynamic` five-phase scenario; `sizeForCost` helper |
| `Main.java` | `ablation` and `gui` commands; help text |
| `src/test/java/os/sched/TestMain.java` | 18 new tests (43 in total) |
| `README.md`, `docs/ARCHITECTURE.md`, `docs/ALGORITHM.md`, `docs/TESTING.md`, `docs/DEMO.md`, `docs/RESULTS.md` | Updated for the extension |
| `tools/plot_results.py` | Knows the `auto` mode and the ablation variants |

## Moved

The original results (measured on a 2-vCPU container) moved from `results/` to `results/v1-2core/`. They are kept for comparison and were not altered.
