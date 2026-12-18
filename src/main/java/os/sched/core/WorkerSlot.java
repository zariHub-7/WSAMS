package os.sched.core;

import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * One worker position in a pool. The slot outlives its thread: when a parked thread retires,
 * the slot (and its deque) remain and a fresh thread is created on reactivation.
 *
 * Fields written only by the owning thread are plain volatiles (single writer, many readers);
 * fields written by other threads are atomics.
 */
public final class WorkerSlot {
    public final int id;
    public final WorkerDeque dq;

    volatile Thread thread;
    public volatile WorkerState state = WorkerState.NOT_STARTED;

    // currently executing task (read lock-free by thieves and the controller)
    public volatile int curTask = -1;
    public volatile long curStartNs;
    public volatile long curPredNs;

    // accounting (owner-written)
    public volatile long busyNs;
    public volatile long activeNs;
    volatile long activeSinceNs = -1;
    public volatile long completed;
    public volatile long executedPredNs;
    volatile long createNs;

    // written by submitter / thieves
    public final AtomicLong assignedPredNs = new AtomicLong();
    public final AtomicLong stolenIn = new AtomicLong();
    public final AtomicLong stolenOut = new AtomicLong();

    // sleeping / parking: one mutex + condition variable per worker
    final ReentrantLock sleepLock = new ReentrantLock();
    final Condition sleepCond = sleepLock.newCondition();
    volatile boolean sleeping;
    final AtomicLong wakeEpoch = new AtomicLong();

    long lastRejectLogNs;

    WorkerSlot(int id, SyncStats sync) {
        this.id = id;
        this.dq = new WorkerDeque(sync);
    }

    /** Predicted remaining time of the running task (never below 10% of its prediction while running). */
    public long runningRemainingNs(long now) {
        if (curTask < 0) return 0;
        long pred = curPredNs;
        return Math.max(pred - (now - curStartNs), pred / 10);
    }

    /** Accumulated active (not parked) time up to {@code t}, including a still-open interval. */
    public long activeNsAt(long t) {
        long since = activeSinceNs;
        return activeNs + (since >= 0 && t > since ? t - since : 0);
    }

    public boolean ownerInactive() {
        WorkerState st = state;
        return st == WorkerState.PARKED || st == WorkerState.RETIRED || st == WorkerState.NOT_STARTED;
    }
}
