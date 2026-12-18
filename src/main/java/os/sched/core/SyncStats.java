package os.sched.core;

import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Synchronization-overhead accounting. Locks are acquired with tryLock() first; only when that
 * fails (real contention) do we time the blocking acquisition. This keeps the measurement
 * itself cheap on the uncontended fast path.
 */
public final class SyncStats {
    public final LongAdder acquisitions = new LongAdder();
    public final LongAdder contended = new LongAdder();
    public final LongAdder waitNs = new LongAdder();

    public void lock(ReentrantLock l) {
        if (l.tryLock()) {
            acquisitions.increment();
            return;
        }
        long t = System.nanoTime();
        l.lock();
        waitNs.add(System.nanoTime() - t);
        contended.increment();
        acquisitions.increment();
    }
}
