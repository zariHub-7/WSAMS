package os.sched.analysis;

import os.sched.core.SchedulerConfig;
import os.sched.trace.Event;
import os.sched.trace.Recorder;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.LongAdder;

/**
 * The WSAMS decision loop. Runs on the pool's monitor thread every {@code autoAnalysisMs}:
 * <pre>
 *   metrics  = analyzer.analyze(now)                 Level 1: workload intelligence
 *   profile  = selector.classify(metrics, previous)  balanced / fluctuating / uneven (combinable)
 *   decision = selector.decide(profile, ...)         hysteresis, residence, cooldown, cost-benefit
 *   if SWITCH: transitions.apply(from, to)           Level 2/3 mechanisms are turned on or off
 * </pre>
 * Every analysis, switch and held-back switch is recorded as an event (when recording), so each
 * explanation in the GUI comes from an actual decision taken during the run.
 */
public final class AdaptiveStrategyController {
    private final SchedulerConfig cfg;
    private final Recorder rec;
    private final WorkloadAnalyzer analyzer;
    private final StrategySelector selector;
    private final StrategyTransitionManager transitions;
    private StrategySelector.SwitchState state;
    private WorkloadProfile profile;
    private long t0Ns, nextNs, periodNs;
    private volatile StrategyKind current;

    /** Wall-clock time spent analysing + deciding (includes any preemption of the monitor thread). */
    public final LongAdder analysisNs = new LongAdder();
    /** CPU time of the same work (monitor thread CPU clock), i.e. the engine's real computational cost. */
    public final LongAdder analysisCpuNs = new LongAdder();
    private static final java.lang.management.ThreadMXBean TMX = java.lang.management.ManagementFactory.getThreadMXBean();
    private final boolean cpuClock = TMX.isCurrentThreadCpuTimeSupported();
    public final LongAdder analyses = new LongAdder();
    public final LongAdder rejects = new LongAdder();
    public final LongAdder holds = new LongAdder();

    // hold/reject log rate limiting
    private String lastHoldKey;
    private long lastHoldLogNs;

    /** One interval during which a strategy was active. */
    public static final class Segment {
        public final StrategyKind strategy;
        public final long startUs;
        public long endUs = -1;
        public final String reason;

        Segment(StrategyKind s, long startUs, String reason) {
            this.strategy = s;
            this.startUs = startUs;
            this.reason = reason;
        }
    }

    private final List<Segment> segments = new ArrayList<>();

    public AdaptiveStrategyController(SchedulerConfig cfg, Recorder rec, PoolProbe probe, StrategyTransitionManager.Host host) {
        this.cfg = cfg;
        this.rec = rec;
        this.analyzer = new WorkloadAnalyzer(probe, cfg);
        this.selector = new StrategySelector(cfg);
        this.transitions = new StrategyTransitionManager(host);
        this.current = StrategyKind.byId(cfg.autoInitial);
    }

    public StrategyKind current() {
        return current;
    }

    public StrategyTransitionManager transitions() {
        return transitions;
    }

    /** Called once before the workers start. */
    public void begin(long t0Ns) {
        this.t0Ns = t0Ns;
        this.periodNs = (long) (cfg.autoAnalysisMs * 1e6);
        this.nextNs = t0Ns + periodNs;
        this.state = new StrategySelector.SwitchState(current, t0Ns);
        analyzer.begin(t0Ns);
        String why = String.format(Locale.ROOT, "AUTO starts with the %s: nothing has been measured yet, so the engine starts from a safe general-purpose strategy and analyses the workload every %.0f ms over a %.0f ms rolling window.",
                current.label, cfg.autoAnalysisMs, cfg.autoAnalysisMs * cfg.autoWindow);
        synchronized (segments) { segments.add(new Segment(current, 0, why)); }
        if (rec.on()) {
            Event e = new Event(0, Event.Type.STRATEGY);
            e.state = current.id;
            e.a = -1;
            e.b = current.ordinal();
            e.text = why;
            rec.add(e);
        }
    }

    /** Monitor-thread tick (synchronized only against the test hook {@link #force}; uncontended in normal runs). */
    public synchronized void tick(long now) {
        if (now < nextNs) return;
        nextNs = now + periodNs;
        long c0 = cpuClock ? TMX.getCurrentThreadCpuTime() : 0;
        long a0 = System.nanoTime();
        WorkloadMetrics m = analyzer.analyze(now, t0Ns);
        boolean text = rec.on();
        WorkloadProfile p = selector.classify(m, profile, text);
        profile = p;
        StrategySelector.Decision d = selector.decide(p, m, state, now, text);
        long a1 = System.nanoTime();
        if (cpuClock) analysisCpuNs.add(TMX.getCurrentThreadCpuTime() - c0);
        analysisNs.add(a1 - a0);
        analyses.increment();

        if (rec.on()) {
            Event e = new Event(m.tUs, Event.Type.ANALYSIS);
            e.state = p.recommended.id;
            e.other = current.ordinal();
            e.v = m.toArray();
            e.text = p.label + ": " + selector.explain(p, m);
            rec.add(e);
        }

        switch (d.verdict) {
            case SWITCH: {
                double us = transitions.apply(d.from, d.to);
                state.switched(d.to, now, us);
                current = d.to;
                long tUs = (now - t0Ns) / 1000;
                synchronized (segments) {
                    if (!segments.isEmpty()) segments.get(segments.size() - 1).endUs = tUs;
                    segments.add(new Segment(d.to, tUs, d.reason));
                }
                if (rec.on()) {
                    Event e = new Event(tUs, Event.Type.STRATEGY);
                    e.state = d.to.id;
                    e.a = d.from.ordinal();
                    e.b = d.to.ordinal();
                    e.c = us;
                    e.d = d.benefitUs;
                    e.e = d.costUs;
                    e.v = m.toArray();
                    e.text = d.reason;
                    rec.add(e);
                }
                lastHoldKey = null;
                break;
            }
            case HOLD:
            case REJECT: {
                if (d.verdict == StrategySelector.Verdict.REJECT) rejects.increment(); else holds.increment();
                String key = d.to + "/" + d.block;
                if (rec.on() && (!key.equals(lastHoldKey) || now - lastHoldLogNs > 50_000_000L)) {
                    lastHoldKey = key;
                    lastHoldLogNs = now;
                    Event e = new Event((now - t0Ns) / 1000, Event.Type.SHOLD);
                    e.state = d.to.id;
                    e.other = d.from.ordinal();
                    e.a = d.benefitUs;
                    e.b = d.costUs;
                    e.text = d.reason;
                    rec.add(e);
                }
                break;
            }
            default:
                lastHoldKey = null;
        }
    }

    /**
     * Test/demo hook: forces a strategy immediately (bypasses the rules), through the same transition
     * path as a normal switch. Must be called from one thread at a time.
     */
    public synchronized void force(StrategyKind to, long now, String why) {
        StrategyKind from = current;
        double us = transitions.apply(from, to);
        current = to;
        if (state != null) state.switched(to, now, us);
        long tUs = (now - t0Ns) / 1000;
        synchronized (segments) {
            if (!segments.isEmpty()) segments.get(segments.size() - 1).endUs = tUs;
            segments.add(new Segment(to, tUs, why));
        }
        if (rec.on()) {
            Event e = new Event(tUs, Event.Type.STRATEGY);
            e.state = to.id;
            e.a = from.ordinal();
            e.b = to.ordinal();
            e.c = us;
            e.text = "FORCED (test): " + why;
            rec.add(e);
        }
    }

    public WorkloadMetrics lastMetrics() {
        return analyzer.last();
    }

    /** Copy of the strategy timeline, open segment closed at {@code endUs}. */
    public List<Segment> segments(long endUs) {
        List<Segment> out = new ArrayList<>();
        synchronized (segments) {
            for (Segment s : segments) {
                Segment c = new Segment(s.strategy, s.startUs, s.reason);
                c.endUs = s.endUs < 0 ? Math.max(s.startUs, endUs) : s.endUs;
                out.add(c);
            }
        }
        return out;
    }

    /** Milliseconds spent in each strategy up to {@code endUs} (index = StrategyKind ordinal). */
    public double[] timeInStrategyMs(long endUs) {
        double[] t = new double[StrategyKind.values().length];
        for (Segment s : segments(endUs)) t[s.strategy.ordinal()] += Math.max(0, s.endUs - s.startUs) / 1000.0;
        return t;
    }
}
