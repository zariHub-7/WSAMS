package os.sched.gui;

import os.sched.analysis.StrategyKind;
import os.sched.core.Mode;

import javax.swing.JComponent;
import java.awt.BasicStroke;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.util.Locale;

/** The three strategies as cards; the active one is highlighted, with time spent in each so far. */
final class StrategyPanel extends JComponent {
    private StrategyKind current, recommended;
    private Mode mode;
    private double[] timeMs = new double[3];
    private int switches;

    StrategyPanel() {
        setPreferredSize(new Dimension(360, 190));
    }

    void show(Mode mode, StrategyKind current, StrategyKind recommended, double[] timeMs, int switches) {
        this.mode = mode;
        this.current = current;
        this.recommended = recommended;
        this.timeMs = timeMs;
        this.switches = switches;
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
        g.drawString("Strategy selection", 10, 18);
        g.setFont(Theme.SMALL);
        g.setColor(Theme.MUTED);
        String sub = mode == null ? "" : mode == Mode.AUTO
                ? String.format(Locale.ROOT, "AUTO chooses at run time · %d switch%s so far", switches, switches == 1 ? "" : "es")
                : "Mode " + mode.id + " uses one strategy for the whole run (no analysis engine)";
        g.drawString(sub, 10, 33);
        StrategyKind[] ks = StrategyKind.values();
        int top = 42, gap = 6, ch = (h - top - 6 - gap * 2) / 3;
        for (int i = 0; i < ks.length; i++) {
            StrategyKind k = ks[i];
            int y = top + i * (ch + gap);
            boolean on = k == current;
            g.setColor(on ? Theme.tint(Theme.of(k), 0.16) : Theme.PANEL);
            g.fillRoundRect(8, y, w - 16, ch, 10, 10);
            g.setColor(on ? Theme.of(k) : Theme.BORDER);
            g.setStroke(new BasicStroke(on ? 3f : 1f));
            g.drawRoundRect(8, y, w - 16, ch, 10, 10);
            g.setColor(Theme.of(k));
            g.fillOval(16, y + 8, 22, 22);
            g.setColor(java.awt.Color.WHITE);
            g.setFont(Theme.BOLD);
            g.drawString(k.letter, 23, y + 24);
            g.setColor(Theme.TEXT);
            g.drawString(k.label + (on ? "  ◀ ACTIVE" : ""), 46, y + 18);
            g.setFont(Theme.SMALL);
            g.setColor(Theme.MUTED);
            String d = k.description;
            int maxW = w - 60;
            while (g.getFontMetrics().stringWidth(d) > maxW && d.length() > 8) d = d.substring(0, d.length() - 2);
            if (!d.equals(k.description)) d = d.substring(0, d.length() - 1) + "…";
            g.drawString(d, 46, y + 33);
            if (mode == Mode.AUTO && timeMs != null) {
                String t = String.format(Locale.ROOT, "%.0f ms", timeMs[i]);
                if (k == recommended && k != current) t = "recommended · " + t;
                g.setColor(k == recommended && k != current ? Theme.REJECT : Theme.MUTED);
                g.drawString(t, w - 16 - g.getFontMetrics().stringWidth(t), y + 18);
            }
        }
    }
}
