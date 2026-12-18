package os.sched.core;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * A schedulable task: the immutable spec plus scheduling bookkeeping.
 *
 * <p>Ownership rule (exactly-once guarantee): at any instant a pending Task reference lives in
 * exactly one queue, or in the private hand of exactly one thief that is moving it between
 * queues. Queues are only mutated under their own lock, and a task is removed from a queue
 * before it is executed, so it cannot be executed twice. {@link #execCount} is an independent
 * safety net: the executor increments it and any value other than 1 is reported as an error.</p>
 */
public final class Task {
    public final TaskSpec spec;

    /** Predicted cost in nanoseconds at submission time (set by the submitter). */
    public volatile long predictedNs;

    public volatile long submitNs;
    public volatile long startNs;
    public volatile long endNs;

    /** Worker whose queue received the task at submission (-1 = central queue). */
    public volatile int originWorker = -1;
    /** Worker that executed it. */
    public volatile int execWorker = -1;
    /** Number of times it was moved by stealing. */
    public volatile int stealCount;

    public volatile long checksum;

    public final AtomicInteger execCount = new AtomicInteger();

    public Task(TaskSpec spec) {
        this.spec = spec;
    }

    public int id() {
        return spec.id();
    }
}
