package os.sched.core;

/** The six independent scheduling modes compared by the project (AUTO added by the WSAMS upgrade). */
public enum Mode {
    SEQUENTIAL("sequential", "Sequential",
            "One worker thread executes every task in submission order. Baseline for speedup."),
    FIXED("fixed", "Fixed thread pool",
            "Conventional pool: N always-on workers share one mutex-protected FIFO queue."),
    ADAPTIVE("adaptive", "Adaptive pool (no stealing)",
            "Shared FIFO queue; a controller activates/parks/retires workers from estimated load."),
    RANDOM_STEAL("random-steal", "Fixed pool + random stealing",
            "N workers with private deques; idle workers steal one task from a random victim."),
    HYBRID("hybrid", "Hybrid adaptive + intelligent stealing (proposed)",
            "Adaptive pool size plus predictive, overhead-aware, batch work stealing."),
    AUTO("auto", "AUTO: workload-aware self-adaptive (WSAMS)",
            "A Workload Analysis Engine measures the workload at run time and switches between the Fixed, Adaptive "
                    + "and Hybrid strategies (one unified pool; workers and queues are reused across switches).");

    public final String id;
    public final String label;
    public final String description;

    Mode(String id, String label, String description) {
        this.id = id;
        this.label = label;
        this.description = description;
    }

    public boolean adaptive() {
        return this == ADAPTIVE || this == HYBRID || this == AUTO;
    }

    public boolean perWorkerQueues() {
        return this == RANDOM_STEAL || this == HYBRID || this == AUTO;
    }

    public static Mode byId(String s) {
        for (Mode m : values()) if (m.id.equalsIgnoreCase(s) || m.name().equalsIgnoreCase(s)) return m;
        throw new IllegalArgumentException("unknown mode: " + s + " (use sequential|fixed|adaptive|random-steal|hybrid|auto)");
    }
}
