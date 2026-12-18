package os.sched.analysis;

import java.util.concurrent.atomic.LongAdder;

/**
 * Applies a strategy change to the running scheduler and measures what it costs.
 *
 * <h3>Why a switch is safe</h3>
 * All three strategies run on ONE unified queue architecture: the per-worker deques of the existing
 * work-stealing pool. A switch therefore never moves, copies or re-creates a queue or a thread. It
 * only changes policy:
 * <ol>
 *   <li>one volatile write of the active strategy, which workers read before their next
 *       steal decision and the monitor thread reads before its next controller tick;</li>
 *   <li>Hybrid only: sleeping idle workers are woken so they evaluate intelligent stealing at once.</li>
 * </ol>
 * Consequences: running tasks are never interrupted (a worker finishes its task, then reads the new
 * policy); pending tasks stay in their deque, where exactly one owner or one thief can remove them
 * under the deque lock (no loss, no duplication); worker threads are reused; no new lock is
 * introduced, so the lock-ordering argument that rules out deadlock is unchanged (no code path holds
 * two locks).
 */
public final class StrategyTransitionManager {
    /** What the scheduler must provide to have its strategy changed. */
    public interface Host {
        /** Publishes the new strategy (volatile write) and performs the strategy's entry action. */
        void applyStrategy(StrategyKind to);
    }

    private final Host host;
    public final LongAdder transitionNs = new LongAdder();
    public final LongAdder transitions = new LongAdder();

    public StrategyTransitionManager(Host host) {
        this.host = host;
    }

    /** Applies the switch; returns its measured duration in µs (excluding logging). */
    public double apply(StrategyKind from, StrategyKind to) {
        long t0 = System.nanoTime();
        host.applyStrategy(to);
        long dt = System.nanoTime() - t0;
        transitionNs.add(dt);
        transitions.increment();
        return dt / 1000.0;
    }
}
