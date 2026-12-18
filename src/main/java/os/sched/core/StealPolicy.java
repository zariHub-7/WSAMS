package os.sched.core;

import java.util.Arrays;
import java.util.Comparator;

/**
 * Pure (side-effect free) decision logic of the proposed intelligent work stealing. Kept
 * separate from the threading code so it can be unit-tested and explained in isolation.
 *
 * <h3>Load model</h3>
 * For a victim v: L_v = R_v + P_v, where R_v is the predicted remaining time of the task it is
 * currently executing and P_v the predicted cost of its pending (stealable) tasks. The idle
 * thief has load 0.
 *
 * <h3>Benefit of stealing k tasks</h3>
 * Stealing the k newest tasks with total cost S_k at overhead O_k = O_fixed + k·O_task changes
 * the finish time of the pair (victim, thief) from L_v to max(L_v − S_k, S_k + O_k):
 * <pre>   B_k = L_v − max(L_v − S_k, S_k + O_k)</pre>
 * The policy picks k* = argmax B_k (adaptive batch size) and accepts only if
 * B_k* ≥ gainFactor · O_k* (overhead-aware). This rejects steals when the victim will reach
 * the task soon anyway (e.g., one short pending task behind an almost-finished task).
 *
 * <h3>Victim selection</h3>
 * Candidates with at least one pending task are ranked by L_v (highest first). Workers whose
 * owner is parked/retired are "orphaned" and ranked first: their pending tasks would otherwise
 * never run, so rescuing them is always beneficial.
 */
public final class StealPolicy {
    private StealPolicy() {}

    public record Candidate(int worker, int pending, double pendingUs, double runningRemainingUs, boolean orphaned) {
        public double loadUs() {
            return pendingUs + runningRemainingUs;
        }
    }

    /** Ranked victim order (best first), excluding the thief and workers with nothing pending. */
    public static Candidate[] rank(int thief, Candidate[] all, int limit) {
        return Arrays.stream(all)
                .filter(c -> c != null && c.worker() != thief && c.pending() > 0)
                .sorted(Comparator.comparing((Candidate c) -> !c.orphaned())
                        .thenComparing(Comparator.comparingDouble(Candidate::loadUs).reversed())
                        .thenComparing(Comparator.comparingInt(Candidate::pending).reversed()))
                .limit(limit)
                .toArray(Candidate[]::new);
    }

    public record Plan(boolean accept, int batch, double stolenUs, double victimBeforeUs, double victimAfterUs,
                       double thiefAfterUs, double overheadUs, double benefitUs, boolean orphaned) {}

    /**
     * Chooses the batch size under the victim's lock.
     *
     * @param costsFromBackUs     predicted costs of the victim's newest pending tasks (newest first)
     * @param pendingTotalUs      total predicted pending cost of the victim
     * @param runningRemainingUs  predicted remaining time of the victim's running task
     * @param orphaned            victim's owner is parked/retired
     */
    public static Plan plan(double[] costsFromBackUs, double pendingTotalUs, double runningRemainingUs,
                            boolean orphaned, double fixedOverheadUs, double perTaskOverheadUs,
                            int maxBatch, double gainFactor) {
        int n = Math.min(costsFromBackUs.length, maxBatch);
        double L = runningRemainingUs + pendingTotalUs;
        if (n == 0) return new Plan(false, 0, 0, L, L, 0, 0, 0, orphaned);

        if (orphaned) {
            double s = 0;
            for (int i = 0; i < n; i++) s += costsFromBackUs[i];
            double o = fixedOverheadUs + perTaskOverheadUs * n;
            return new Plan(true, n, s, pendingTotalUs, pendingTotalUs - s, s + o, o, s, true);
        }

        int bestK = 0;
        double bestB = Double.NEGATIVE_INFINITY, bestS = 0, bestO = 0;
        double s = 0;
        for (int k = 1; k <= n; k++) {
            s += costsFromBackUs[k - 1];
            double o = fixedOverheadUs + perTaskOverheadUs * k;
            double after = Math.max(L - s, s + o);
            double b = L - after;
            if (b > bestB + 1e-9) {        // strict improvement ⇒ ties keep the smaller batch
                bestB = b; bestK = k; bestS = s; bestO = o;
            }
        }
        boolean accept = bestB > 0 && bestB >= gainFactor * bestO;
        return new Plan(accept, accept ? bestK : 0, bestS, L, L - bestS, bestS + bestO, bestO, bestB, false);
    }
}
