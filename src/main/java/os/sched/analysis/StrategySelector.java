package os.sched.analysis;

import os.sched.core.SchedulerConfig;

import java.util.ArrayDeque;
import java.util.Locale;
import java.util.function.Supplier;

/**
 * Pure decision logic of WSAMS (no threads, no side effects except on the {@link SwitchState} the
 * caller passes in), so every rule can be unit-tested with synthetic metrics.
 *
 * <h3>1. Classification (with hysteresis)</h3>
 * <pre>
 *   imbS        = ½·imbS_prev + ½·CV(L)                 (smoothed worker-load CV; 0 unless the gap is material)
 *   material    = mean(L) ≥ 0.25 ms  and  stealable gap ≥ max(imbalanceMinTasks · avgCost, 0.5 ms)
 *                 stealable gap = max_i min(pendingCost_i, L_i − mean(L))   (running tasks cannot be moved)
 *   uneven      = material ∧ imbS ≥ (wasUneven ? unevenExitCv : unevenEnterCv)          measured imbalance
 *               ∨ complexityCv ≥ (wasUneven ? complexityExitCv : complexityEnterCv) ∧ pending ≥ active   cost variation with queued work
 *               ∨ idleWhileLoaded ≥ 1                                               idle workers while others hold work
 *   fluctuating = fluctuationScore ≥ (wasFluctuating ? fluctExit : fluctEnter)
 *   recommended = HYBRID   if uneven                   (Hybrid keeps adaptive sizing, so it also covers fluctuation)
 *                 ADAPTIVE if fluctuating, idle or under-utilised
 *                 FIXED    if stable, balanced and utilisation ≥ fixedMinUtil
 * </pre>
 *
 * <h3>2. Switching rules</h3>
 * <pre>
 *   cooldown   : no switch within autoSwitchCooldownMs of the previous one
 *   escalation : recommended by autoEscalateConfirm consecutive analyses
 *   simplify   : current strategy active ≥ autoMinResidenceMs  and  recommended continuously ≥ autoSimplifyHoldMs
 *   anti-thrash: ≤ autoMaxSwitchesPerSec switches in any rolling second
 *   cost/benefit: predicted benefit ≥ autoSwitchGain × max(autoMinSwitchCostUs, measured switch cost)
 * </pre>
 */
public final class StrategySelector {
    private final SchedulerConfig cfg;

    public StrategySelector(SchedulerConfig cfg) {
        this.cfg = cfg;
    }

    // ================================================================== classification

    /** Classifies and writes the human-readable reason. */
    public WorkloadProfile classify(WorkloadMetrics m, WorkloadProfile prev) {
        return classify(m, prev, true);
    }

    /**
     * @param text whether to build {@link WorkloadProfile#reason}. Text formatting costs far more than the
     *             classification itself, so the controller builds it only when it is recorded or a switch happens.
     */
    public WorkloadProfile classify(WorkloadMetrics m, WorkloadProfile prev, boolean text) {
        WorkloadProfile p = new WorkloadProfile();
        boolean wasUneven = prev != null && prev.uneven;
        boolean wasFluct = prev != null && prev.fluctuating;

        double minGap = Math.max(cfg.imbalanceMinTasks * m.avgCostMs, 0.5);
        boolean material = m.meanLoadMs >= 0.25 && m.stealableGapMs >= minGap;
        double cvNow = material ? m.imbalanceCv : 0;
        p.imbalanceSmoothed = prev == null ? cvNow : 0.5 * prev.imbalanceSmoothed + 0.5 * cvNow;

        p.idle = m.pending == 0 && m.running == 0 && m.incoming == 0 && m.arrivalRateTps == 0;
        p.measuredImbalance = material && p.imbalanceSmoothed >= (wasUneven ? cfg.unevenExitCv : cfg.unevenEnterCv);
        p.complexityRisk = m.complexityCv >= (wasUneven ? cfg.complexityExitCv : cfg.complexityEnterCv)
                && m.pending >= Math.max(1, m.activeWorkers);
        p.starving = m.idleWhileLoaded >= 1;
        p.uneven = !p.idle && (p.measuredImbalance || p.complexityRisk || p.starving);
        p.fluctuating = !p.idle && m.fluctuationScore >= (wasFluct ? cfg.fluctExit : cfg.fluctEnter);
        p.wellUtilised = m.utilization >= cfg.fixedMinUtil;
        p.lowLoad = m.lowLoad;

        if (p.idle) { p.recommended = StrategyKind.ADAPTIVE; p.label = "Idle (no work)"; }
        else if (p.uneven) { p.recommended = StrategyKind.HYBRID; p.label = p.fluctuating ? "Fluctuating + uneven" : "Uneven / imbalanced"; }
        else if (p.fluctuating) { p.recommended = StrategyKind.ADAPTIVE; p.label = "Fluctuating"; }
        else if (p.wellUtilised) { p.recommended = StrategyKind.FIXED; p.label = "Stable & balanced"; }
        else { p.recommended = StrategyKind.ADAPTIVE; p.label = p.lowLoad ? "Low workload" : "Stable, under-utilised"; }
        if (text) explain(p, m);
        return p;
    }

    /** Builds (once) the measured-value explanation of a classification. */
    public String explain(WorkloadProfile p, WorkloadMetrics m) {
        if (p.reason != null) return p.reason;
        StringBuilder why = new StringBuilder();
        if (p.idle) {
            why.append("No pending, running or arriving tasks: an adaptive pool parks the idle workers.");
        } else if (p.uneven) {
            why.append(unevenWhy(m, p));
            if (p.fluctuating)
                why.append(String.format(Locale.ROOT, " The arrival rate also fluctuates (score %.2f); the Hybrid strategy keeps adaptive pool sizing on, so both problems are handled.",
                        m.fluctuationScore));
        } else if (p.fluctuating) {
            why.append(fluctWhy(m));
        } else if (p.wellUtilised) {
            why.append(String.format(Locale.ROOT,
                    "Workload is stable and balanced: arrival-rate variation %.2f above noise, worker-load CV %.2f, workers %.0f%% utilised, %.1f workers needed vs %d active.",
                    m.rateCvExcess, p.imbalanceSmoothed, m.utilization * 100, m.demandWorkers, m.activeWorkers));
        } else {
            why.append(String.format(Locale.ROOT,
                    "Workload is stable but workers are only %.0f%% utilised (Fixed needs ≥ %.0f%%; %.1f workers needed, %d active): an adaptive pool keeps only the workers that are needed.",
                    m.utilization * 100, cfg.fixedMinUtil * 100, m.demandWorkers, m.activeWorkers));
        }
        p.reason = why.toString();
        return p.reason;
    }

    private String unevenWhy(WorkloadMetrics m, WorkloadProfile p) {
        StringBuilder b = new StringBuilder("High workload imbalance detected:");
        if (p.measuredImbalance)
            b.append(String.format(Locale.ROOT, " worker-load CV %.2f (threshold %.2f), heaviest worker %.1f ms vs mean %.1f ms, %.1f ms of it pending and movable;",
                    p.imbalanceSmoothed, cfg.unevenEnterCv, m.maxLoadMs, m.meanLoadMs, m.stealableGapMs));
        if (p.starving)
            b.append(String.format(Locale.ROOT, " %d idle worker%s while another worker holds %.1f ms of pending work;",
                    m.idleWhileLoaded, m.idleWhileLoaded == 1 ? "" : "s", m.maxLoadMs));
        if (p.complexityRisk)
            b.append(String.format(Locale.ROOT, " task costs vary strongly (CV %.2f, %.0f%% of the work in long tasks) with %d tasks queued;",
                    m.complexityCv, m.longTaskShare * 100, m.pending));
        b.setLength(b.length() - 1);
        b.append(". Intelligent work stealing can move pending work to idle workers.");
        return b.toString();
    }

    private String fluctWhy(WorkloadMetrics m) {
        if (m.spike)
            return String.format(Locale.ROOT, "Task arrival rate has increased significantly: %.1f cores of work arriving, %.1f× the recent baseline (%d tasks in the last %.0f ms). The worker count must follow demand (≈%.1f needed, %d active).",
                    m.workRateCores, m.spikeRatio, m.incoming, m.periodMs, m.demandWorkers, m.activeWorkers);
        double top = Math.max(m.scoreRateCv, Math.max(m.scoreSwing, m.scoreMismatch));
        if (top == m.scoreMismatch)
            return String.format(Locale.ROOT, "Demand changed: ≈%.1f workers are needed but %d are active (%.0f%% mismatch); arrival rate %.0f tasks/s, %.1f ms of remaining work. The worker count must be adjusted.",
                    m.demandWorkers, m.activeWorkers, m.mismatch * 100, m.arrivalRateTps, m.remainingWorkMs);
        if (top == m.scoreSwing)
            return String.format(Locale.ROOT, "Processing demand is changing: the number of needed workers swung by %.0f%% of the pool within the last %.0f ms (now ≈%.1f needed, %d active).",
                    m.demandSwing * 100, m.windowMs, m.demandWorkers, m.activeWorkers);
        return String.format(Locale.ROOT, "Arrival rate fluctuates: CV of arrivals per %.0f ms is %.2f, %.2f above Poisson noise, over the last %.0f ms.",
                m.periodMs, m.rateCv, m.rateCvExcess, m.windowMs);
    }

    // ================================================================== switching

    public enum Verdict { STAY, SWITCH, HOLD, REJECT }

    public static final class Decision {
        public Verdict verdict;
        public StrategyKind from, to;
        public double benefitUs, costUs;
        /** Short category of a HOLD/REJECT (used to rate-limit logging): cooldown, confirm, residence, stability, thrash, cost. */
        public String block;
        public String reason;
    }

    /** Mutable switching state, owned by the controller (monitor thread). */
    public static final class SwitchState {
        public StrategyKind current;
        public long enteredNs;
        public long lastSwitchNs;
        public StrategyKind candidate;
        public boolean candidateEscalates;
        public long candidateSinceNs;
        public int candidateCount;
        public double switchCostEwmaUs = -1;
        public final ArrayDeque<Long> recentSwitches = new ArrayDeque<>();

        public SwitchState(StrategyKind initial, long now) {
            current = initial;
            enteredNs = now;
            lastSwitchNs = now - 3_600_000_000_000L;
        }

        public void switched(StrategyKind to, long now, double measuredCostUs) {
            current = to;
            enteredNs = now;
            lastSwitchNs = now;
            candidate = null;
            candidateCount = 0;
            recentSwitches.addLast(now);
            switchCostEwmaUs = switchCostEwmaUs < 0 ? measuredCostUs : 0.7 * switchCostEwmaUs + 0.3 * measuredCostUs;
        }
    }

    public double estimatedSwitchCostUs(SwitchState s) {
        return Math.max(cfg.autoMinSwitchCostUs, s.switchCostEwmaUs < 0 ? 0 : s.switchCostEwmaUs);
    }

    /** Predicted benefit (µs) of moving from {@code from} to {@code to} given the current measurements. */
    public double benefitUs(StrategyKind from, StrategyKind to, WorkloadProfile p, WorkloadMetrics m) {
        double perMs = 1.0 / Math.max(1e-3, m.periodMs);
        double H = cfg.autoHorizonMs;
        switch (to) {
            case HYBRID: {
                double gapMs = m.stealableGapMs;
                if (p.complexityRisk) gapMs = Math.max(gapMs, m.complexityCv * m.avgCostMs);
                if (p.starving) gapMs = Math.max(gapMs, cfg.imbalanceMinTasks * m.avgCostMs);
                return gapMs * 1000 - m.stealOverheadEstUs * Math.max(1, m.idleWorkers);
            }
            case ADAPTIVE:
                if (from == StrategyKind.FIXED) {
                    double target = p.idle ? Math.max(1, cfg.minWorkers) : m.demandWorkers;
                    return Math.abs(target - m.activeWorkers) * H * 1000;          // worker-µs of latency or idle capacity
                }
                return m.stealDecisionUs * perMs * H;                               // HYBRID → ADAPTIVE: stealing decisions avoided
            case FIXED:
            default: {
                double saved = m.controllerUs + m.threadMgmtUs + (from == StrategyKind.HYBRID ? m.stealDecisionUs : 0);
                return saved * perMs * H;
            }
        }
    }

    public Decision decide(WorkloadProfile p, WorkloadMetrics m, SwitchState s, long now) {
        return decide(p, m, s, now, true);
    }

    /** @param text build the reason of a HOLD/REJECT (a SWITCH always gets its reason). */
    public Decision decide(WorkloadProfile p, WorkloadMetrics m, SwitchState s, long now, boolean text) {
        Decision d = new Decision();
        d.from = s.current;
        d.to = p.recommended;
        if (d.to == s.current) {
            s.candidate = null;
            s.candidateCount = 0;
            d.verdict = Verdict.STAY;
            return d;
        }
        boolean escalate = d.to.ordinal() > s.current.ordinal();
        if (s.candidate == null || s.candidateEscalates != escalate) {
            s.candidateSinceNs = now;
            s.candidateCount = 0;
        }
        s.candidate = d.to;
        s.candidateEscalates = escalate;
        s.candidateCount++;

        d.costUs = estimatedSwitchCostUs(s);
        d.benefitUs = benefitUs(s.current, d.to, p, m);
        double sinceSwitch = (now - s.lastSwitchNs) / 1e6;
        double resident = (now - s.enteredNs) / 1e6;
        double held = (now - s.candidateSinceNs) / 1e6;

        if (sinceSwitch < cfg.autoSwitchCooldownMs)
            return hold(d, "cooldown", text, () -> String.format(Locale.ROOT, "%s recommended, but the switching cooldown is active (%.0f of %.0f ms since the last switch).",
                    d.to.label, sinceSwitch, cfg.autoSwitchCooldownMs));
        if (escalate) {
            if (s.candidateCount < cfg.autoEscalateConfirm)
                return hold(d, "confirm", text, () -> String.format(Locale.ROOT, "%s recommended; confirming with the next analysis before switching (%d of %d).",
                        d.to.label, s.candidateCount, cfg.autoEscalateConfirm));
        } else {
            if (resident < cfg.autoMinResidenceMs)
                return hold(d, "residence", text, () -> String.format(Locale.ROOT, "%s recommended, but %s has been active only %.0f ms (minimum residence %.0f ms).",
                        d.to.label, s.current.label, resident, cfg.autoMinResidenceMs));
            if (held < cfg.autoSimplifyHoldMs)
                return hold(d, "stability", text, () -> String.format(Locale.ROOT, "Workload looks simpler (%s recommended); waiting until it stays stable for %.0f ms (%.0f ms so far) before simplifying.",
                        d.to.label, cfg.autoSimplifyHoldMs, held));
        }
        while (!s.recentSwitches.isEmpty() && now - s.recentSwitches.peekFirst() > 1_000_000_000L) s.recentSwitches.pollFirst();
        if (s.recentSwitches.size() >= cfg.autoMaxSwitchesPerSec) {
            d.verdict = Verdict.REJECT;
            d.block = "thrash";
            if (text) d.reason = String.format(Locale.ROOT, "Strategy change to %s rejected: %d switches already happened in the last second (limit %d), so switching again would thrash.",
                    d.to.label, s.recentSwitches.size(), cfg.autoMaxSwitchesPerSec);
            return d;
        }
        if (d.benefitUs < cfg.autoSwitchGain * d.costUs) {
            d.verdict = Verdict.REJECT;
            d.block = "cost";
            if (text) d.reason = String.format(Locale.ROOT, "Strategy change to %s rejected because the predicted improvement (%.1f µs) does not justify the switching overhead (%.1f µs × gain %.1f). Staying with %s.",
                    d.to.label, d.benefitUs, d.costUs, cfg.autoSwitchGain, s.current.label);
            return d;
        }
        d.verdict = Verdict.SWITCH;
        String action;
        if (!escalate) action = String.format(Locale.ROOT, "Workload has stabilised (simpler strategy recommended for %.0f ms, %s active %.0f ms). Returning to %s after the switching cooldown period.",
                held, s.current.label, resident, d.to.label);
        else if (d.to == StrategyKind.HYBRID) action = "Enabling intelligent work stealing (Hybrid).";
        else action = "Switching to " + d.to.label + ".";
        String act = d.to == StrategyKind.FIXED ? " Fixed Thread Pool selected to minimise scheduling overhead: the controller is paused at "
                + m.activeWorkers + " workers and no execution-time prediction is used for balancing." : "";
        d.reason = explain(p, m) + " " + action + act + String.format(Locale.ROOT, " (predicted benefit %.1f µs vs switching cost %.1f µs)", d.benefitUs, d.costUs);
        return d;
    }

    private static Decision hold(Decision d, String block, boolean text, Supplier<String> reason) {
        d.verdict = Verdict.HOLD;
        d.block = block;
        if (text) d.reason = reason.get();
        return d;
    }
}
