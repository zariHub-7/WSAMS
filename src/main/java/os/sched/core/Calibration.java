package os.sched.core;

import java.util.Arrays;
import java.util.Locale;

/**
 * Per-kind cost coefficients (microseconds per work unit) measured on the current machine.
 * They seed the execution-time predictor and convert scenario "load" into arrival rates.
 */
public final class Calibration {
    public final double[] usPerUnit = new double[TaskKind.values().length];

    public static Calibration defaults() {
        Calibration c = new Calibration();
        c.usPerUnit[TaskKind.MATRIX.ordinal()] = 0.0012;
        c.usPerUnit[TaskKind.PRIMES.ordinal()] = 0.0035;
        c.usPerUnit[TaskKind.SORT.ordinal()] = 0.0045;
        c.usPerUnit[TaskKind.IMAGE.ordinal()] = 0.030;
        return c;
    }

    /**
     * Measures each kernel at a moderate size. A warm-up phase runs first so the JIT has
     * compiled the kernels; the median of several runs is used.
     */
    public static Calibration measure() {
        Calibration c = new Calibration();
        int[] sizes = {80, 400, 50, 200};
        for (int round = 0; round < 2; round++) {          // round 0 = JIT warm-up
            for (TaskKind k : TaskKind.values()) {
                int reps = round == 0 ? 12 : 7;
                double[] v = new double[reps];
                for (int i = 0; i < reps; i++) {
                    TaskSpec s = new TaskSpec(i, k, sizes[k.ordinal()], 1000 + i, 0);
                    long t0 = System.nanoTime();
                    Kernels.execute(s);
                    v[i] = (System.nanoTime() - t0) / 1000.0 / s.workUnits();
                }
                Arrays.sort(v);
                c.usPerUnit[k.ordinal()] = v[reps / 2];
            }
        }
        return c;
    }

    public double predictUs(TaskSpec s) {
        return usPerUnit[s.kind().ordinal()] * s.workUnits();
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < usPerUnit.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(String.format(Locale.ROOT, "%.6g", usPerUnit[i]));
        }
        return sb.toString();
    }

    public static Calibration parse(String s) {
        String[] p = s.split(",");
        Calibration c = new Calibration();
        for (int i = 0; i < c.usPerUnit.length; i++) c.usPerUnit[i] = Double.parseDouble(p[i].trim());
        return c;
    }
}
