package os.sched.analysis;

import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.DoubleAdder;
import java.util.concurrent.atomic.LongAdder;

/**
 * Lock-free cumulative statistics of submitted and completed tasks, written by the producer and
 * worker threads (a few adder increments per task) and read by the analyzer, which turns them into
 * rolling-window values by differencing consecutive snapshots.
 *
 * <ul>
 *   <li>incoming: count, Σ predicted cost, Σ predicted cost², log2 histogram of predicted cost</li>
 *   <li>completed: count, Σ actual cost, Σ actual cost², Σ |predicted − actual| / actual</li>
 * </ul>
 * Keeping both predicted and actual moments lets the engine detect cost variation even when the
 * execution-time predictor is wrong.
 */
public final class TaskStats {
    /** Histogram bucket b holds tasks with predicted cost in [2^b, 2^(b+1)) µs. */
    public static final int BUCKETS = 32;

    final LongAdder inCount = new LongAdder();
    final DoubleAdder inSumUs = new DoubleAdder();
    final DoubleAdder inSumSqUs = new DoubleAdder();
    final AtomicLongArray inHist = new AtomicLongArray(BUCKETS);
    final LongAdder outCount = new LongAdder();
    final DoubleAdder outSumUs = new DoubleAdder();
    final DoubleAdder outSumSqUs = new DoubleAdder();
    final DoubleAdder outAbsErrPct = new DoubleAdder();

    public void onSubmit(double predictedUs) {
        inCount.increment();
        inSumUs.add(predictedUs);
        inSumSqUs.add(predictedUs * predictedUs);
        inHist.incrementAndGet(bucket(predictedUs));
    }

    public void onComplete(double actualUs, double predictedUs) {
        outCount.increment();
        outSumUs.add(actualUs);
        outSumSqUs.add(actualUs * actualUs);
        if (actualUs > 0) outAbsErrPct.add(Math.abs(predictedUs - actualUs) * 100.0 / actualUs);
    }

    public static int bucket(double us) {
        if (us < 1) return 0;
        return Math.min(BUCKETS - 1, 63 - Long.numberOfLeadingZeros((long) us));
    }

    /** Immutable cumulative snapshot. */
    public static final class Snapshot {
        public long inCount, outCount;
        public double inSumUs, inSumSqUs, outSumUs, outSumSqUs, outAbsErrPct;
        public final long[] inHist = new long[BUCKETS];

        /** this − older, element-wise (window values). */
        public Snapshot minus(Snapshot o) {
            Snapshot d = new Snapshot();
            d.inCount = inCount - o.inCount;
            d.outCount = outCount - o.outCount;
            d.inSumUs = inSumUs - o.inSumUs;
            d.inSumSqUs = inSumSqUs - o.inSumSqUs;
            d.outSumUs = outSumUs - o.outSumUs;
            d.outSumSqUs = outSumSqUs - o.outSumSqUs;
            d.outAbsErrPct = outAbsErrPct - o.outAbsErrPct;
            for (int i = 0; i < BUCKETS; i++) d.inHist[i] = inHist[i] - o.inHist[i];
            return d;
        }

        public void addTo(Snapshot acc) {
            acc.inCount += inCount;
            acc.outCount += outCount;
            acc.inSumUs += inSumUs;
            acc.inSumSqUs += inSumSqUs;
            acc.outSumUs += outSumUs;
            acc.outSumSqUs += outSumSqUs;
            acc.outAbsErrPct += outAbsErrPct;
            for (int i = 0; i < BUCKETS; i++) acc.inHist[i] += inHist[i];
        }
    }

    public Snapshot snapshot() {
        Snapshot s = new Snapshot();
        s.inCount = inCount.sum();
        s.inSumUs = inSumUs.sum();
        s.inSumSqUs = inSumSqUs.sum();
        s.outCount = outCount.sum();
        s.outSumUs = outSumUs.sum();
        s.outSumSqUs = outSumSqUs.sum();
        s.outAbsErrPct = outAbsErrPct.sum();
        for (int i = 0; i < BUCKETS; i++) s.inHist[i] = inHist.get(i);
        return s;
    }
}
