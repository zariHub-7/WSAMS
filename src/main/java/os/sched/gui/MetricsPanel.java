package os.sched.gui;

import os.sched.analysis.WorkloadMetrics;
import os.sched.core.SchedulerConfig;
import os.sched.trace.Event;

import javax.swing.JComponent;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.util.Locale;

/**
 * Workload Analysis panel: the values the engine measured in its latest analysis (read from the
 * ANALYSIS event's metric vector), with bars against the classification thresholds.
 */
final class MetricsPanel extends JComponent {
    private Event analysis;
    private TraceModel.Snapshot snap;
    private SchedulerConfig cfg = new SchedulerConfig();
    private boolean auto;

    MetricsPanel() {
        setPreferredSize(new Dimension(360, 360));
    }

    void show(Event analysis, TraceModel.Snapshot snap, SchedulerConfig cfg, boolean auto) {
        this.analysis = analysis;
        this.snap = snap;
        this.cfg = cfg;
        this.auto = auto;
        repaint();
    }

    @Override
    protected void paintComponent(Graphics g0) {
        Graphics2D g = (Graphics2D) g0;
        Theme.aa(g);
        int w = getWidth(), h = getHeight();
        g.setColor(Theme.PANEL);
        g.fillRect(0, 0, w, h);
        g.setFont(Theme.TITLE);
        g.setColor(Theme.TEXT);
        g.drawString("Workload Analysis Engine", 10, 18);
        g.setFont(Theme.SMALL);
        g.setColor(Theme.MUTED);
        double[] v = analysis == null ? null : analysis.v;
        if (!auto) {
            g.drawString("The analysis engine runs only in mode AUTO.", 10, 34);
            g.drawString("Live pool state for this mode:", 10, 50);
            int y = 70;
            if (snap != null) {
                int pend = snap.centralQ;
                for (int q : snap.qlen) pend += q;
                int idle = 0;
                for (int i = 0; i < snap.state.length && i < Math.max(1, snap.active); i++) if (!"executing".equals(snap.state[i])) idle++;
                y = row(g, y, w, "Pending tasks", String.valueOf(pend), -1, 0);
                y = row(g, y, w, "Active workers", String.valueOf(snap.active), -1, 0);
                y = row(g, y, w, "Idle active workers", String.valueOf(idle), -1, 0);
                y = row(g, y, w, "Submitted / completed", snap.submitted + " / " + snap.completed, -1, 0);
            }
            return;
        }
        if (v == null) {
            g.drawString("Waiting for the first analysis…", 10, 34);
            return;
        }
        String label = analysis.text != null && analysis.text.contains(":") ? analysis.text.substring(0, analysis.text.indexOf(':')) : "";
        g.drawString(String.format(Locale.ROOT, "analysis at %.1f ms · window %.0f ms · cost %.1f µs",
                analysis.tUs / 1000.0, get(v, "windowMs"), get(v, "analysisUs")), 10, 33);
        int y = 52;
        g.setFont(Theme.BOLD);
        g.setColor(Theme.TEXT);
        g.drawString("A. Volume", 10, y); y += 15;
        y = row(g, y, w, "Incoming task rate", fmt("%.0f tasks/s", get(v, "arrivalRateTps")), -1, 0);
        y = row(g, y, w, "Work arriving", fmt("%.2f cores", get(v, "workRateCores")), -1, 0);
        y = row(g, y, w, "Pending tasks", fmt("%.0f", get(v, "pending")), -1, 0);
        y = row(g, y, w, "Est. remaining workload", fmt("%.1f ms", get(v, "remainingWorkMs")), -1, 0);
        y += 4;
        g.setFont(Theme.BOLD); g.setColor(Theme.TEXT); g.drawString("B. Complexity", 10, y); y += 15;
        y = row(g, y, w, "Average task cost", fmt("%.2f ms", get(v, "avgCostMs")), -1, 0);
        y = row(g, y, w, "Complexity variation (CV)", fmt("%.2f", get(v, "complexityCv")), get(v, "complexityCv"), cfg.complexityEnterCv);
        y = row(g, y, w, "Long-task work share", fmt("%.0f%%", 100 * get(v, "longTaskShare")), -1, 0);
        y += 4;
        g.setFont(Theme.BOLD); g.setColor(Theme.TEXT); g.drawString("C. Imbalance", 10, y); y += 15;
        y = row(g, y, w, "Imbalance score (load CV)", fmt("%.2f", get(v, "imbalanceCv")), get(v, "imbalanceCv"), cfg.unevenEnterCv);
        y = row(g, y, w, "Max − mean worker load", fmt("%.1f ms", get(v, "imbalanceGapMs")), -1, 0);
        y = row(g, y, w, "…of which pending (stealable)", fmt("%.1f ms", get(v, "stealableGapMs")), -1, 0);
        y = row(g, y, w, "Active / idle workers", fmt("%.0f", get(v, "activeWorkers")) + " / " + fmt("%.0f", get(v, "idleWorkers")), -1, 0);
        y += 4;
        g.setFont(Theme.BOLD); g.setColor(Theme.TEXT); g.drawString("D. Fluctuation", 10, y); y += 15;
        y = row(g, y, w, "Fluctuation score", fmt("%.2f", get(v, "fluctuationScore")) + (get(v, "spike") > 0 ? "  SPIKE" : ""),
                get(v, "fluctuationScore"), cfg.fluctEnter);
        y = row(g, y, w, "Needed vs active workers", fmt("%.1f", get(v, "demandWorkers")) + " vs " + fmt("%.0f", get(v, "activeWorkers")), -1, 0);
        y = row(g, y, w, "Worker utilisation", fmt("%.0f%%", 100 * get(v, "utilization")), get(v, "utilization"), cfg.fixedMinUtil);
        y += 4;
        g.setFont(Theme.BOLD); g.setColor(Theme.TEXT); g.drawString("E. Overhead (last period)", 10, y); y += 15;
        y = row(g, y, w, "Scheduling overhead", fmt("%.2f%% of worker time", get(v, "overheadPct")), -1, 0);
        y += 6;
        g.setColor(Theme.of(Theme.kind(analysis.state)));
        g.fillRoundRect(8, y - 12, w - 16, 22, 8, 8);
        g.setColor(Color.WHITE);
        g.setFont(Theme.BOLD);
        String k = Theme.kind(analysis.state) == null ? "?" : Theme.kind(analysis.state).letter;
        String txt = label + "  →  " + k + " · " + Theme.strategyName(analysis.state);
        while (g.getFontMetrics().stringWidth(txt) > w - 28 && txt.length() > 12) txt = txt.substring(0, txt.length() - 2);
        g.drawString(txt, 14, y + 3);
    }

    private static double get(double[] v, String k) {
        return WorkloadMetrics.get(v, k);
    }

    private static String fmt(String f, double x) {
        return Double.isNaN(x) ? "–" : String.format(Locale.ROOT, f, x);
    }

    /** One metric row; if threshold > 0, a bar shows value relative to the threshold (marker). */
    private int row(Graphics2D g, int y, int w, String name, String value, double val, double threshold) {
        g.setFont(Theme.SMALL);
        g.setColor(Theme.MUTED);
        g.drawString(name, 16, y);
        g.setColor(Theme.TEXT);
        g.setFont(Theme.BASE);
        int vx = w - 150;
        g.drawString(value, vx, y);
        if (threshold > 0 && !Double.isNaN(val)) {
            int bx = w - 58, bw = 48, by = y - 8;
            double full = threshold * 2;
            int fill = (int) Math.min(bw, bw * val / full);
            g.setColor(Theme.GRID);
            g.fillRect(bx, by, bw, 8);
            g.setColor(val >= threshold ? Theme.REJECT : Theme.QUEUE);
            g.fillRect(bx, by, fill, 8);
            g.setColor(Theme.TEXT);
            g.drawLine(bx + bw / 2, by - 2, bx + bw / 2, by + 10);
        }
        return y + 15;
    }
}
