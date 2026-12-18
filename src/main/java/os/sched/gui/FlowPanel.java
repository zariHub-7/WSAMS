package os.sched.gui;

import os.sched.trace.Event;

import javax.swing.JComponent;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.geom.Path2D;

/**
 * The WSAMS decision loop drawn as a flow:
 * Incoming Workload → Workload Analysis Engine → Strategy Selection → Task Execution → Performance
 * Monitoring → (back to) continuous analysis. The stage that produced the current event is highlighted
 * and a caption explains what is happening in that step.
 */
final class FlowPanel extends JComponent {
    static final String[] STAGES = {"Incoming\nWorkload", "Workload\nAnalysis Engine", "Strategy\nSelection",
            "Task Execution\n(pool · stealing)", "Performance\nMonitoring"};
    private int stage = -1;
    private String caption = "Press Run to execute a workload, then replay it step by step.";

    FlowPanel() {
        setPreferredSize(new Dimension(900, 120));
        setFont(Theme.BASE);
    }

    /** Maps an event to its flow stage and step-by-step caption. */
    void show(Event e, String strategyLabel) {
        if (e == null) { stage = -1; repaint(); return; }
        String text = e.text == null ? "" : e.text;
        switch (e.type) {
            case SUBMIT: stage = 0; caption = "① Incoming workload: task #" + e.task + " submitted."; break;
            case ANALYSIS: {
                stage = 1;
                String label = text.contains(":") ? text.substring(0, text.indexOf(':')) : text;
                caption = "② Workload analysis: classified as \"" + label + "\" → recommends "
                        + Theme.strategyName(e.state) + (strategyLabel != null ? " (active: " + strategyLabel + ")" : "") + ".";
                break;
            }
            case STRATEGY: stage = 2; caption = "③ Strategy selection: switched to " + Theme.strategyName(e.state) + ".  " + first(text); break;
            case SHOLD: stage = 2; caption = "③ Strategy selection: change NOT applied.  " + first(text); break;
            case RESIZE: case GUARD: case CREATE: case RETIRE: case STATE:
                stage = 3; caption = "④ Thread-pool adjustment: " + first(text); break;
            case STEAL: case REJECT: stage = 3; caption = "⑤ Work-stealing decision: " + first(text); break;
            case START: stage = 3; caption = "⑥ Task execution: worker " + e.worker + " starts task #" + e.task + "."; break;
            case END: stage = 4; caption = String.format("⑦ Performance measurement: task #%d took %.2f ms (predicted %.2f ms); the predictor learns from it.",
                    e.task, e.a / 1000, e.b / 1000); break;
            default: stage = -1; caption = first(text);
        }
        repaint();
    }

    private static String first(String s) {
        return s.length() > 170 ? s.substring(0, 167) + "…" : s;
    }

    @Override
    protected void paintComponent(Graphics g0) {
        Graphics2D g = (Graphics2D) g0;
        Theme.aa(g);
        int w = getWidth(), h = getHeight();
        g.setColor(Theme.PANEL);
        g.fillRect(0, 0, w, h);
        int n = STAGES.length, gap = 26, top = 8, bh = 50;
        int bw = (w - 20 - gap * (n - 1)) / n;
        FontMetrics fm = g.getFontMetrics(Theme.BOLD);
        for (int i = 0; i < n; i++) {
            int x = 10 + i * (bw + gap);
            boolean on = i == stage;
            g.setColor(on ? Theme.tint(Theme.QUEUE, 0.18) : new Color(0xF4F4F4));
            g.fillRoundRect(x, top, bw, bh, 12, 12);
            g.setColor(on ? Theme.QUEUE : Theme.BORDER);
            g.setStroke(new BasicStroke(on ? 2.5f : 1f));
            g.drawRoundRect(x, top, bw, bh, 12, 12);
            g.setFont(on ? Theme.BOLD : Theme.BASE);
            g.setColor(on ? Theme.TEXT : Theme.MUTED);
            String[] lines = STAGES[i].split("\n");
            for (int l = 0; l < lines.length; l++) {
                int tw = g.getFontMetrics().stringWidth(lines[l]);
                g.drawString(lines[l], x + (bw - tw) / 2, top + 21 + l * 15);
            }
            if (i < n - 1) arrow(g, x + bw + 3, top + bh / 2, x + bw + gap - 3, top + bh / 2);
        }
        // feedback loop: performance monitoring → continuous analysis
        int x1 = 10 + (n - 1) * (bw + gap) + bw / 2, x0 = 10 + (bw + gap) + bw / 2, y = top + bh + 8;
        g.setColor(Theme.MUTED);
        g.setStroke(new BasicStroke(1.2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND, 1, new float[]{4, 3}, 0));
        Path2D p = new Path2D.Double();
        p.moveTo(x1, top + bh);
        p.lineTo(x1, y);
        p.lineTo(x0, y);
        p.lineTo(x0, top + bh + 2);
        g.draw(p);
        g.setStroke(new BasicStroke(1.2f));
        g.fillPolygon(new int[]{x0 - 4, x0 + 4, x0}, new int[]{top + bh + 8, top + bh + 8, top + bh + 1}, 3);
        g.setFont(Theme.SMALL);
        String loop = "continuous workload analysis (every analysis period)";
        int lw = g.getFontMetrics().stringWidth(loop);
        g.setColor(Theme.PANEL);
        g.fillRect((x0 + x1) / 2 - lw / 2 - 4, y - 6, lw + 8, 12);
        g.setColor(Theme.MUTED);
        g.drawString(loop, (x0 + x1) / 2 - lw / 2, y + 4);
        g.setFont(Theme.BASE);
        g.setColor(Theme.TEXT);
        String c = caption;
        FontMetrics f = g.getFontMetrics();
        while (f.stringWidth(c) > w - 20 && c.length() > 10) c = c.substring(0, c.length() - 4) + "…";
        g.drawString(c, 10, h - 8);
        if (fm == null) return;
    }

    private static void arrow(Graphics2D g, int x0, int y0, int x1, int y1) {
        g.setColor(Theme.MUTED);
        g.setStroke(new BasicStroke(1.5f));
        g.drawLine(x0, y0, x1 - 5, y1);
        g.fillPolygon(new int[]{x1, x1 - 7, x1 - 7}, new int[]{y1, y1 - 4, y1 + 4}, 3);
    }
}
