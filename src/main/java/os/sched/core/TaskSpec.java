package os.sched.core;

/**
 * Immutable description of one unit of work. Every scheduling mode receives the exact same
 * list of TaskSpecs for a given scenario and seed, so comparisons are fair.
 *
 * @param id        unique id within a workload (0..n-1)
 * @param kind      which kernel to run
 * @param size      kernel input size (meaning depends on kind, see {@link #workUnits()})
 * @param seed      seed for the task's input data (deterministic checksums)
 * @param arrivalMs when the producer submits this task, relative to run start
 */
public record TaskSpec(int id, TaskKind kind, int size, long seed, double arrivalMs) {

    /**
     * Input characteristic used by the execution-time predictor: an estimate of the number of
     * elementary operations, so that cost ≈ coefficient[kind] × workUnits.
     */
    public double workUnits() {
        double s = size;
        switch (kind) {
            case MATRIX: return s * s * s;                       // n^3 multiply-adds
            case PRIMES: return s * 1000.0;                       // sieve ~ n log log n ≈ n
            case SORT: { double n = s * 1000.0; return n * (Math.log(n) / Math.log(2)); } // n log n
            case IMAGE: return s * s;                             // per-pixel pipeline
            default: throw new IllegalStateException();
        }
    }
}
