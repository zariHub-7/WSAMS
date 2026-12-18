package os.sched.analysis;

/**
 * The three scheduling strategies AUTO switches between, ordered from simplest (cheapest to run)
 * to most complex. Moving up the order is an <i>escalation</i>; moving down is a <i>simplification</i>.
 */
public enum StrategyKind {
    FIXED("fixed", "Fixed Thread Pool", "A",
            "Constant worker count, Level-1 controller paused, cheap count-based sharing only."),
    ADAPTIVE("adaptive", "Adaptive Thread Pool", "B",
            "Level-1 controller activates/parks/retires workers; cheap count-based sharing only."),
    HYBRID("hybrid", "Hybrid Intelligent Work Stealing", "C",
            "Level-1 controller plus predictive victim selection, adaptive batch stealing and cost-benefit checks.");

    public final String id;
    public final String label;
    public final String letter;
    public final String description;

    StrategyKind(String id, String label, String letter, String description) {
        this.id = id;
        this.label = label;
        this.letter = letter;
        this.description = description;
    }

    public static StrategyKind byId(String s) {
        for (StrategyKind k : values()) if (k.id.equalsIgnoreCase(s) || k.name().equalsIgnoreCase(s)) return k;
        throw new IllegalArgumentException("unknown strategy: " + s + " (use fixed|adaptive|hybrid)");
    }
}
