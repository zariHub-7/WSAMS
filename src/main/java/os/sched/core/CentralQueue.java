package os.sched.core;

import java.util.ArrayDeque;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The classic producer–consumer queue used by conventional pools (sequential, fixed, adaptive
 * without stealing): one FIFO protected by a mutex, with a condition variable that consumers
 * block on while the queue is empty.
 */
public final class CentralQueue {
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition notEmpty = lock.newCondition();
    private final ArrayDeque<Task> q = new ArrayDeque<>();
    private final AtomicInteger count = new AtomicInteger();
    private final AtomicLong costNs = new AtomicLong();
    private final SyncStats sync;

    public CentralQueue(SyncStats sync) {
        this.sync = sync;
    }

    public void push(Task t) {
        sync.lock(lock);
        try {
            q.addLast(t);
            count.incrementAndGet();
            costNs.addAndGet(t.predictedNs);
            notEmpty.signal();
        } finally {
            lock.unlock();
        }
    }

    /** Blocks up to timeoutNs for a task; returns null on timeout or when interrupted. */
    public Task poll(long timeoutNs) {
        sync.lock(lock);
        try {
            long rem = timeoutNs;
            while (q.isEmpty()) {
                if (rem <= 0) return null;
                try {
                    rem = notEmpty.awaitNanos(rem);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
            Task t = q.pollFirst();
            count.decrementAndGet();
            costNs.addAndGet(-t.predictedNs);
            return t;
        } finally {
            lock.unlock();
        }
    }

    /** Wakes every blocked consumer (used for parking decisions and shutdown). */
    public void wakeAll() {
        lock.lock();
        try {
            notEmpty.signalAll();
        } finally {
            lock.unlock();
        }
    }

    public int size() {
        return count.get();
    }

    public long costNs() {
        return costNs.get();
    }
}
