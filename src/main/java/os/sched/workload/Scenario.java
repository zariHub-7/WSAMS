package os.sched.workload;

/** Configurable workload scenarios. Batch scenarios submit everything at t=0; timed ones use arrival times. */
public enum Scenario {
    LIGHT("light", "Light", false, 1500, 0,
            "Many tiny tasks submitted at once. Scheduling and synchronisation overhead dominate."),
    HEAVY("heavy", "Heavy", false, 80, 0,
            "Few large tasks submitted at once. Computation dominates; overhead is negligible."),
    BALANCED("balanced", "Balanced", false, 400, 0,
            "Medium tasks of near-identical cost. Static round-robin placement is already balanced."),
    UNEVEN("uneven", "Highly uneven", false, 500, 0,
            "Mostly tiny tasks with a few very large ones in random order. Queues become imbalanced."),
    SPIKE("spike", "Sudden spikes", true, 0, 1500,
            "Light background stream with two sudden bursts of heavy tasks."),
    DECREASING("decreasing", "Gradually decreasing", true, 0, 1500,
            "Arrival rate starts above machine capacity and decays exponentially."),
    CONTINUOUS("continuous", "Continuous arrivals", true, 0, 1500,
            "Poisson arrivals of mixed tasks at ≈70% of machine capacity."),
    DYNAMIC("dynamic", "Dynamic mixed workload — automatic strategy switching", true, 0, 3000,
            "Five phases of real tasks: stable & balanced → sudden surge → highly uneven costs → gradually "
                    + "decreasing → stable again. Built to show why different strategies suit different moments; "
                    + "the phases are NOT communicated to the scheduler.");

    public final String id;
    public final String label;
    public final boolean timed;
    public final int defaultCount;
    public final double defaultDurationMs;
    public final String description;

    Scenario(String id, String label, boolean timed, int defaultCount, double defaultDurationMs, String description) {
        this.id = id;
        this.label = label;
        this.timed = timed;
        this.defaultCount = defaultCount;
        this.defaultDurationMs = defaultDurationMs;
        this.description = description;
    }

    public static Scenario byId(String s) {
        for (Scenario x : values()) if (x.id.equalsIgnoreCase(s) || x.name().equalsIgnoreCase(s)) return x;
        throw new IllegalArgumentException("unknown scenario: " + s);
    }
}
