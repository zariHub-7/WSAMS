package os.sched.core;

import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Thread-safe double-ended task queue owned by one worker.
 *
 * <ul>
 *   <li>Producers and the owner add at the BACK.</li>
 *   <li>The owner takes from the FRONT (oldest first, so waiting time stays fair for externally
 *       submitted tasks).</li>
 *   <li>Thieves take from the BACK: the newest tasks are the ones that would otherwise wait the
 *       longest behind the victim, so moving them gives the largest latency benefit.</li>
 * </ul>
 *
 * Every mutation happens under {@link #lock}. The pending count and the summed predicted cost
 * are mirrored in atomics so that idle workers can rank victims lock-free; those snapshots are
 * hints only and are re-validated under the victim's lock before any task moves.
 *
 * <p>Deadlock prevention: no code path ever holds two deque locks at once. A thief removes the
 * batch under the victim's lock, releases it, then inserts into its own deque.</p>
 */
public final class WorkerDeque {
    private final ReentrantLock lock = new ReentrantLock();
    private final ArrayDeque<Task> q = new ArrayDeque<>();
    private final AtomicInteger count = new AtomicInteger();
    private final AtomicLong costNs = new AtomicLong();
    private final SyncStats sync;

    public WorkerDeque(SyncStats sync) {
        this.sync = sync;
    }

    public void pushBack(Task t) {
        sync.lock(lock);
        try {
            q.addLast(t);
            costNs.addAndGet(t.predictedNs);
            count.incrementAndGet();
        } finally {
            lock.unlock();
        }
    }

    public void pushAllBack(List<Task> ts) {
        if (ts.isEmpty()) return;
        sync.lock(lock);
        try {
            long c = 0;
            for (Task t : ts) { q.addLast(t); c += t.predictedNs; }
            costNs.addAndGet(c);
            count.addAndGet(ts.size());
        } finally {
            lock.unlock();
        }
    }

    /** Owner's take: oldest pending task, or null if empty. */
    public Task pollFront() {
        if (count.get() == 0) return null;   // cheap fast path, re-checked under lock
        sync.lock(lock);
        try {
            Task t = q.pollFirst();
            if (t != null) { costNs.addAndGet(-t.predictedNs); count.decrementAndGet(); }
            return t;
        } finally {
            lock.unlock();
        }
    }

    /** Randomized stealing: take exactly one task from the back. */
    public Task stealOne() {
        if (count.get() == 0) return null;
        sync.lock(lock);
        try {
            Task t = q.pollLast();
            if (t != null) { costNs.addAndGet(-t.predictedNs); count.decrementAndGet(); }
            return t;
        } finally {
            lock.unlock();
        }
    }

    /** Decides how many tasks to take given the exact costs seen under the victim's lock. */
    public interface BatchPlanner {
        /**
         * @param costsFromBackUs predicted costs of up to maxLook tasks, newest first
         * @param pendingTotalUs  total predicted cost of all pending tasks in this deque
         * @param pendingCount    number of pending tasks
         * @return number of tasks to take (0 = reject)
         */
        int plan(double[] costsFromBackUs, double pendingTotalUs, int pendingCount);
    }

    /**
     * Intelligent batch steal. Runs the planner under the victim's lock (so the decision uses
     * exact, current queue contents) and removes the chosen batch from the back.
     *
     * @return -1 if the deque was empty, 0 if the planner rejected, else number of tasks moved
     */
    public int stealBatch(int maxLook, BatchPlanner planner, List<Task> out) {
        if (count.get() == 0) return -1;
        sync.lock(lock);
        try {
            int n = q.size();
            if (n == 0) return -1;
            int look = Math.min(n, maxLook);
            double[] costs = new double[look];
            Iterator<Task> it = q.descendingIterator();
            for (int i = 0; i < look; i++) costs[i] = it.next().predictedNs / 1000.0;
            int k = planner.plan(costs, costNs.get() / 1000.0, n);
            if (k <= 0) return 0;
            k = Math.min(k, look);
            long c = 0;
            for (int i = 0; i < k; i++) {
                Task t = q.pollLast();
                c += t.predictedNs;
                out.add(t);
            }
            costNs.addAndGet(-c);
            count.addAndGet(-k);
            return k;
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

    /** Task ids front→back (for tests / debugging only). */
    public List<Integer> snapshotIds() {
        sync.lock(lock);
        try {
            List<Integer> ids = new ArrayList<>(q.size());
            for (Task t : q) ids.add(t.id());
            return ids;
        } finally {
            lock.unlock();
        }
    }
}
