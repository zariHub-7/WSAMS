package os.sched.gui;

import os.sched.analysis.StrategyKind;
import os.sched.core.TaskSpec;
import os.sched.trace.Event;

import javax.swing.JComponent;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.geom.QuadCurve2D;
import java.util.List;
import java.util.Locale;

/**
 * One row per worker: state, the task it is running (with predicted progress), its pending queue
 * (count and predicted cost), utilisation so far, and arrows for recent steals (victim → thief).
 */
final class WorkerPanel extends JComponent {
    private static final String[] KIND = {"matrix", "primes", "sort", "image"};
    private TraceModel.Snapshot s;
    private List<TaskSpec> specs;
    private StrategyKind strategy;
    private boolean perWorkerQueues = true;

    WorkerPanel() {
        setPreferredSize(new Dimension(640, 300));
    }

    void show(TraceModel.Snapshot s, List<TaskSpec> specs, StrategyKind strategy, boolean perWorkerQueues) {
        this.s = s;
        this.specs = specs;
        this.strategy = strategy;
        this.perWorkerQueues = perWorkerQueues;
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
        g.drawString("Workers", 10, 18);
        if (s == null) return;
        g.setFont(Theme.SMALL);
        g.setColor(Theme.MUTED);
        String hint = strategy == null ? "" : strategy == StrategyKind.HYBRID
                ? "Hybrid: idle workers use intelligent batch stealing (arrows)"
                : strategy == StrategyKind.ADAPTIVE ? "Adaptive: controller parks/activates workers; basic sharing only"
                : "Fixed: worker count frozen; basic sharing only";
        g.drawString(String.format(Locale.ROOT, "t = %.1f ms · active target %d · submitted %d · completed %d   %s",
                s.tUs / 1000.0, s.active, s.submitted, s.completed, hint), 80, 18);
        int n = s.qlen.length;
        int top = 30 + (perWorkerQueues ? 0 : 22);
        if (!perWorkerQueues) {
            g.setColor(Theme.TEXT);
            g.drawString(String.format(Locale.ROOT, "Shared central queue: %d pending (≈%.1f ms)", s.centralQ, s.centralCostUs / 1000), 10, 44);
            int bw = (int) Math.min(w - 300, Math.sqrt(s.centralQ) * 12);
            g.setColor(Theme.QUEUE);
            g.fillRect(280, 35, bw, 10);
        }
        int rowH = Math.max(12, Math.min(30, (h - top - 22) / Math.max(1, n)));
        int xState = 10, xRun = 78, wRun = 170, xQ = xRun + wRun + 14, xUtil = w - 70;
        int wQ = xUtil - xQ - 60;
        double maxCost = 1;
        for (double c : s.qcostUs) maxCost = Math.max(maxCost, c);
        for (int i = 0; i < n; i++) {
            int y = top + i * rowH;
            boolean inactive = i >= s.active && s.active > 0;
            if (i % 2 == 0) { g.setColor(new Color(0xF8F8F8)); g.fillRect(0, y, w, rowH); }
            String st = s.state[i];
            g.setColor(Theme.stateColor(st));
            g.fillRoundRect(xState, y + 3, 16, rowH - 6, 4, 4);
            g.setColor(Theme.BORDER);
            g.drawRoundRect(xState, y + 3, 16, rowH - 6, 4, 4);
            g.setColor(inactive ? Theme.MUTED : Theme.TEXT);
            g.setFont(Theme.BOLD);
            g.drawString("W" + i, xState + 22, y + rowH / 2 + 4);
            // running task with predicted progress
            g.setFont(Theme.SMALL);
            if (s.running[i] >= 0) {
                double el = s.tUs - s.runStartUs[i], pr = Math.max(1, s.runPredUs[i]);
                int pw = (int) (wRun * Math.min(1, el / pr));
                g.setColor(Theme.tint(Theme.EXEC, 0.25));
                g.fillRect(xRun, y + 3, wRun, rowH - 6);
                g.setColor(Theme.tint(Theme.EXEC, 0.7));
                g.fillRect(xRun, y + 3, pw, rowH - 6);
                g.setColor(Theme.TEXT);
                int id = s.running[i];
                String kind = specs != null && id < specs.size() ? KIND[specs.get(id).kind().ordinal()] : "";
                g.drawString(String.format(Locale.ROOT, "#%d %s %.1f ms", id, kind, pr / 1000), xRun + 4, y + rowH / 2 + 4);
            } else {
                g.setColor(Theme.MUTED);
                g.drawString(st, xRun + 4, y + rowH / 2 + 4);
            }
            // queue
            if (perWorkerQueues) {
                int q = s.qlen[i];
                int bw = (int) (wQ * Math.sqrt(s.qcostUs[i] / maxCost));
                g.setColor(Theme.tint(Theme.QUEUE, inactive ? 0.35 : 0.75));
                g.fillRect(xQ, y + 5, Math.max(q > 0 ? 2 : 0, bw), rowH - 10);
                g.setColor(Theme.TEXT);
                if (q > 0) g.drawString(String.format(Locale.ROOT, "%d · %.1f ms", q, s.qcostUs[i] / 1000), xQ + Math.max(2, bw) + 4, y + rowH / 2 + 4);
            }
            // utilisation so far
            double util = s.tUs > 0 ? s.busyUs[i] / s.tUs : 0;
            g.setColor(Theme.MUTED);
            g.drawString(String.format(Locale.ROOT, "%3.0f%% busy", 100 * util), xUtil, y + rowH / 2 + 4);
        }
        // steal arrows (victim → thief), drawn in the queue column
        for (Event e : s.recentSteals) {
            if (e.worker < 0 || e.other < 0 || e.worker >= n || e.other >= n) continue;
            int yv = top + e.other * rowH + rowH / 2, yt = top + e.worker * rowH + rowH / 2;
            double age = (s.tUs - e.tUs);
            float alpha = (float) Math.max(0.25, 1 - age / 4000.0);
            Color c = e.text != null && e.text.startsWith("Basic") ? Theme.MUTED : Theme.STEAL;
            g.setColor(new Color(c.getRed(), c.getGreen(), c.getBlue(), (int) (255 * alpha)));
            g.setStroke(new BasicStroke(2f));
            int x = xQ + 6;
            QuadCurve2D q = new QuadCurve2D.Double(x, yv, x - 60, (yv + yt) / 2.0, x, yt);
            g.draw(q);
            g.fillPolygon(new int[]{x, x - 8, x - 7}, new int[]{yt, yt - 5 * Integer.signum(yt - yv), yt + 3 * Integer.signum(yt - yv)}, 3);
            g.setFont(Theme.SMALL);
            g.drawString((e.tasks == null ? 1 : e.tasks.length) + "", x - 46, (yv + yt) / 2 + 4);
        }
        // legend
        int ly = h - 4;
        g.setFont(Theme.SMALL);
        int lx = 10;
        String[][] leg = {{"executing", "executing"}, {"idle", "idle"}, {"parked", "parked"}, {"retired", "retired"}};
        for (String[] l : leg) {
            g.setColor(Theme.stateColor(l[0]));
            g.fillRect(lx, ly - 9, 10, 10);
            g.setColor(Theme.MUTED);
            g.drawString(l[1], lx + 13, ly);
            lx += 13 + g.getFontMetrics().stringWidth(l[1]) + 12;
        }
        g.setColor(Theme.STEAL);
        g.drawString("— intelligent steal", lx, ly);
        lx += g.getFontMetrics().stringWidth("— intelligent steal") + 12;
        g.setColor(Theme.MUTED);
        g.drawString("— basic sharing   blue bar = pending work", lx, ly);
    }
}
