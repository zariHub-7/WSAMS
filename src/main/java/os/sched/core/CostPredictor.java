package os.sched.core;

import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.DoubleAdder;
import java.util.concurrent.atomic.LongAdder;

/**
 * Execution-time prediction from input characteristics and history.
 *
 * <pre>
 *   units  = workUnits(task)                       (n³ for matrix, n·log n for sort, ...)
 *   bucket = floor(log2(units))                    (size class)
 *   coef   = coef[kind][bucket] if that bucket has ≥ MIN_SAMPLES observations
 *            else coef[kind]                       (calibrated per-kind model)
 *   predicted_us = coef × units
 *
 *   on completion: ratio = actual_us / units
 *                  coef[kind]         ← (1−α)·coef[kind]         + α·ratio
 *                  coef[kind][bucket] ← (1−α)·coef[kind][bucket] + α·ratio
 * </pre>
 *
 * The per-bucket table captures non-linear effects (caches, allocation, JIT) that one
 * coefficient per kind cannot. α starts at 1/n for the first samples (fast convergence) and
 * settles at {@code alpha}. Coefficients are stored as raw double bits in AtomicLongArrays and
 * updated with lock-free compare-and-set loops, so all workers can learn concurrently.
 */
public final class CostPredictor {
    private static final int BUCKETS = 48;
    private static final int MIN_SAMPLES = 3;
    private static final int KINDS = TaskKind.values().length;

    private final AtomicLongArray kindCoef = new AtomicLongArray(KINDS);
    private final AtomicLongArray kindN = new AtomicLongArray(KINDS);
    private final AtomicLongArray bucketCoef = new AtomicLongArray(KINDS * BUCKETS);
    private final AtomicLongArray bucketN = new AtomicLongArray(KINDS * BUCKETS);
    private final double alpha;
    private final boolean learning;
    private final DoubleAdder absPctErr = new DoubleAdder();
    private final LongAdder errCount = new LongAdder();

    public CostPredictor(Calibration cal, boolean learning) {
        this(cal, learning, 0.2);
    }

    public CostPredictor(Calibration cal, boolean learning, double alpha) {
        for (int i = 0; i < KINDS; i++) kindCoef.set(i, Double.doubleToRawLongBits(cal.usPerUnit[i]));
        this.alpha = alpha;
        this.learning = learning;
    }

    static int bucket(double units) {
        return Math.max(0, Math.min(BUCKETS - 1, (int) (Math.log(Math.max(1, units)) / Math.log(2))));
    }

    public double predictUs(TaskSpec s) {
        double units = s.workUnits();
        int k = s.kind().ordinal();
        int b = k * BUCKETS + bucket(units);
        double coef = bucketN.get(b) >= MIN_SAMPLES ? Double.longBitsToDouble(bucketCoef.get(b))
                : Double.longBitsToDouble(kindCoef.get(k));
        return coef * units;
    }

    public long predictNs(TaskSpec s) {
        return Math.max(1L, (long) (predictUs(s) * 1000.0));
    }

    /** Records a completed task: updates error statistics and (if learning) the model. */
    public void observe(TaskSpec s, long predictedNs, long actualNs) {
        if (actualNs <= 0) return;
        absPctErr.add(Math.abs(predictedNs - actualNs) * 100.0 / actualNs);
        errCount.increment();
        if (!learning) return;
        double units = s.workUnits();
        double ratio = (actualNs / 1000.0) / units;
        int k = s.kind().ordinal();
        update(kindCoef, kindN, k, ratio, true);      // calibration acts as one prior sample
        update(bucketCoef, bucketN, k * BUCKETS + bucket(units), ratio, false);
    }

    private void update(AtomicLongArray coef, AtomicLongArray count, int i, double ratio, boolean hasPrior) {
        long n = count.incrementAndGet(i) + (hasPrior ? 1 : 0);
        double a = n == 1 ? 1.0 : Math.max(alpha, 1.0 / n);
        while (true) {
            long cur = coef.get(i);
            double next = (1 - a) * Double.longBitsToDouble(cur) + a * ratio;
            if (coef.compareAndSet(i, cur, Double.doubleToRawLongBits(next))) return;
        }
    }

    public double coefficient(TaskKind k) {
        return Double.longBitsToDouble(kindCoef.get(k.ordinal()));
    }

    /** Mean absolute percentage error of the predictions made so far. */
    public double mapePct() {
        long n = errCount.sum();
        return n == 0 ? 0 : absPctErr.sum() / n;
    }

    public boolean isLearning() {
        return learning;
    }
}
