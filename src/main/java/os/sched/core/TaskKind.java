package os.sched.core;

/** The four families of real computational work the scheduler executes. */
public enum TaskKind {
    MATRIX("matrix", "Matrix multiplication (N×N doubles, cache-friendly i-k-j loop)"),
    PRIMES("primes", "Prime counting with a sieve of Eratosthenes up to size×1000"),
    SORT("sort", "Sorting size×1000 pseudo-random integers"),
    IMAGE("image", "Image pipeline: grayscale → 5×5 Gaussian blur → Sobel edges → histogram");

    public final String id;
    public final String description;

    TaskKind(String id, String description) {
        this.id = id;
        this.description = description;
    }

    public static TaskKind byId(String s) {
        for (TaskKind k : values()) if (k.id.equalsIgnoreCase(s) || k.name().equalsIgnoreCase(s)) return k;
        throw new IllegalArgumentException("unknown task kind: " + s);
    }
}
