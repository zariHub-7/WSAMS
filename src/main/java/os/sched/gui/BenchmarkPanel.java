package os.sched.gui;

import os.sched.bench.Benchmark;
import os.sched.core.Calibration;
import os.sched.core.SchedulerConfig;
import os.sched.workload.Scenario;

import javax.swing.BorderFactory;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.JScrollPane;
import javax.swing.JSpinner;
import javax.swing.JTable;
import javax.swing.JTextArea;
import javax.swing.SpinnerNumberModel;
import javax.swing.SwingUtilities;
import javax.swing.SwingWorker;
import javax.swing.table.DefaultTableModel;
import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Timed benchmark and ablation study from the GUI. These runs are separate from the visual replay:
 * event recording is off, each configuration gets a warm-up run, repeats are interleaved, medians
 * and variability are shown. Nothing here is simulated: every number comes from {@link Benchmark}.
 */
final class BenchmarkPanel extends JPanel {
    private final Supplier<Calibration> cal;
    private final List<JCheckBox> boxes = new ArrayList<>();
    private final JSpinner repeats = new JSpinner(new SpinnerNumberModel(3, 1, 20, 1));
    private final JButton runBench = new JButton("Run benchmark (6 modes)");
    private final JButton runAbl = new JButton("Run ablation study (5 configurations)");
    private final JProgressBar progress = new JProgressBar();
    private final DefaultTableModel table = new DefaultTableModel(new String[]{"scenario", "configuration", "wall ms (median)",
            "±CV %", "speedup", "avg wait ms", "max resp ms", "worker util %", "worker-sec", "steals", "failed+rejected",
            "decision ms", "switches", "F/A/H ms", "correct"}, 0) {
        @Override public boolean isCellEditable(int r, int c) { return false; }
    };
    private final JTextArea notes = new JTextArea(3, 80);
    private volatile boolean cancel;

    BenchmarkPanel(Supplier<Calibration> cal) {
        super(new BorderLayout(6, 6));
        this.cal = cal;
        setBorder(BorderFactory.createEmptyBorder(8, 8, 8, 8));
        JPanel top = new JPanel();
        top.setLayout(new BoxLayout(top, BoxLayout.Y_AXIS));
        JPanel sc = new JPanel(new FlowLayout(FlowLayout.LEFT));
        sc.add(new JLabel("Scenarios:"));
        for (Scenario s : Scenario.values()) {
            JCheckBox b = new JCheckBox(s.id, s == Scenario.BALANCED || s == Scenario.UNEVEN || s == Scenario.SPIKE || s == Scenario.DYNAMIC);
            b.setToolTipText(s.description);
            boxes.add(b);
            sc.add(b);
        }
        JPanel ctl = new JPanel(new FlowLayout(FlowLayout.LEFT));
        ctl.add(new JLabel("Timed repeats per configuration:"));
        ctl.add(repeats);
        ctl.add(runBench);
        ctl.add(runAbl);
        JButton stop = new JButton("Cancel");
        stop.addActionListener(e -> cancel = true);
        ctl.add(stop);
        progress.setStringPainted(true);
        progress.setString("idle");
        ctl.add(progress);
        top.add(sc);
        top.add(ctl);
        add(top, BorderLayout.NORTH);
        JTable t = new JTable(table);
        t.setAutoCreateRowSorter(true);
        t.setFillsViewportHeight(true);
        add(new JScrollPane(t), BorderLayout.CENTER);
        notes.setEditable(false);
        notes.setLineWrap(true);
        notes.setWrapStyleWord(true);
        notes.setText("Benchmarks run with event recording off, one discarded warm-up per configuration, interleaved repeats and medians "
                + "(identical workloads for every configuration). The GUI replay is never used for timing. Results are printed exactly as measured; "
                + "expect noise of several percent between runs on a laptop. The CLI (bench / ablation) writes JSON and CSV files.");
        add(new JScrollPane(notes), BorderLayout.SOUTH);
        runBench.addActionListener(e -> start(false));
        runAbl.addActionListener(e -> start(true));
    }

    private void start(boolean ablation) {
        Benchmark.Options o = new Benchmark.Options();
        o.scenarios = new ArrayList<>();
        for (int i = 0; i < boxes.size(); i++) if (boxes.get(i).isSelected()) o.scenarios.add(Scenario.values()[i]);
        if (o.scenarios.isEmpty()) return;
        o.repeats = (Integer) repeats.getValue();
        o.base = new SchedulerConfig();
        if (ablation) o.variants = Benchmark.ablationVariants();
        runBench.setEnabled(false);
        runAbl.setEnabled(false);
        cancel = false;
        table.setRowCount(0);
        new SwingWorker<Benchmark.Result, Void>() {
            @Override protected Benchmark.Result doInBackground() {
                Calibration c = cal.get();
                return Benchmark.run(o, c, (d, t, msg) -> SwingUtilities.invokeLater(() -> {
                    progress.setMaximum(t);
                    progress.setValue(d);
                    progress.setString(d + "/" + t + "  " + msg);
                }), () -> cancel);
            }

            @Override protected void done() {
                runBench.setEnabled(true);
                runAbl.setEnabled(true);
                try {
                    fill(get());
                    progress.setString(cancel ? "cancelled" : "done");
                } catch (Exception ex) {
                    progress.setString("failed: " + ex.getMessage());
                }
            }
        }.execute();
    }

    private void fill(Benchmark.Result r) {
        for (Benchmark.ScenarioResult sr : r.scenarios)
            for (Benchmark.ModeStats ms : sr.modes.values()) {
                if (ms.median.isEmpty()) continue;
                Map<String, Double> m = ms.median;
                table.addRow(new Object[]{sr.scenario.id, ms.variant.label, f("%.1f", m.get("wallMs")), f("%.1f", ms.wallCvPct),
                        Double.isNaN(ms.speedupVsSequential) ? "–" : f("%.2f", ms.speedupVsSequential), f("%.2f", m.get("avgWaitMs")),
                        f("%.1f", m.get("maxResponseMs")), f("%.1f", m.get("workerUtilPct")), f("%.2f", m.get("activeWorkerMs") / 1000),
                        f("%.0f", m.get("steals")), f("%.0f", m.get("stealFailedEmpty") + m.get("stealRejected")),
                        f("%.2f", m.get("schedDecisionMs")), f("%.0f", m.get("strategyTransitions")),
                        f("%.0f/%.0f/%.0f", m.get("timeFixedMs"), m.get("timeAdaptiveMs"), m.get("timeHybridMs")),
                        ms.allCorrect ? "yes" : "NO"});
            }
    }

    private static String f(String fmt, double... v) {
        Object[] o = new Object[v.length];
        for (int i = 0; i < v.length; i++) o[i] = v[i];
        return String.format(Locale.ROOT, fmt, o);
    }
}
