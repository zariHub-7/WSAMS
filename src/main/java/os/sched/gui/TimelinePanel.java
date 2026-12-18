package os.sched.gui;

import os.sched.analysis.StrategyKind;
import os.sched.trace.Event;
import os.sched.trace.Sample;

import javax.swing.JComponent;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.List;
import java.util.Locale;
import java.util.function.LongConsumer;

/**
 * Chronological strategy timeline: coloured strategy segments, active/busy worker counts, pool
 * resizes, work-stealing events and held-back switches, with the replay playhead. Click to seek;
 * hover a segment for why it started.
 */
final class TimelinePanel extends JComponent {
    private TraceModel model;
    private long playUs;
    private LongConsumer seek = t -> {};
    private static final int L = 64, R = 12;

    TimelinePanel() {
        setPreferredSize(new Dimension(640, 150));
        setToolTipText("");
        MouseAdapter ma = new MouseAdapter() {
            @Override public void mousePressed(MouseEvent e) { seekTo(e.getX()); }
            @Override public void mouseDragged(MouseEvent e) { seekTo(e.getX()); }
        };
        addMouseListener(ma);
        addMouseMotionListener(ma);
    }

    void setModel(TraceModel m) { model = m; repaint(); }
    void setPlayhead(long t) { playUs = t; repaint(); }
    void onSeek(LongConsumer c) { seek = c; }

    private long end() { return model == null ? 1 : Math.max(1, model.endUs()); }

    private void seekTo(int x) {
        if (model == null) return;
        double f = (x - L) / (double) Math.max(1, getWidth() - L - R);
        seek.accept((long) (Math.max(0, Math.min(1, f)) * end()));
    }

    private int xOf(long t) {
        return L + (int) ((getWidth() - L - R) * (t / (double) end()));
    }

    @Override
    public String getToolTipText(MouseEvent ev) {
        if (model == null) return null;
        long t = (long) ((ev.getX() - L) / (double) Math.max(1, getWidth() - L - R) * end());
        Event s = TraceModel.lastAt(model.strategies(), t);
        if (s == null || s.text == null) return null;
        String txt = s.text.length() > 400 ? s.text.substring(0, 400) + "…" : s.text;
        return "<html><body style='width:420px'><b>" + Theme.strategyName(s.state) + "</b> from "
                + String.format(Locale.ROOT, "%.1f ms", s.tUs / 1000.0) + "<br>" + txt + "</body></html>";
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
        g.drawString("Strategy transition timeline", 10, 16);
        if (model == null) return;
        long end = end();
        int y0 = 26, bandH = 22;
        g.setFont(Theme.SMALL);
        g.setColor(Theme.MUTED);
        g.drawString("strategy", 8, y0 + 15);
        // strategy band
        List<Event> st = model.strategies();
        if (st.isEmpty()) {
            g.setColor(Theme.tint(Theme.MUTED, 0.3));
            g.fillRect(L, y0, w - L - R, bandH);
            g.setColor(Theme.TEXT);
            g.drawString(model.mode.label + " (single strategy for the whole run)", L + 6, y0 + 15);
        }
        for (int i = 0; i < st.size(); i++) {
            Event e = st.get(i);
            long t1 = i + 1 < st.size() ? st.get(i + 1).tUs : end;
            int x0 = xOf(e.tUs), x1 = xOf(t1);
            StrategyKind k = Theme.kind(e.state);
            g.setColor(Theme.tint(Theme.of(k), 0.85));
            g.fillRect(x0, y0, Math.max(1, x1 - x0), bandH);
            g.setColor(Color.WHITE);
            g.drawLine(x0, y0, x0, y0 + bandH);
            if (x1 - x0 > 26 && k != null) {
                g.setFont(Theme.BOLD);
                String lab = x1 - x0 > 120 ? k.label : k.letter;
                g.drawString(lab, x0 + 4, y0 + 15);
                g.setFont(Theme.SMALL);
            }
        }
        // held-back / rejected switches
        int yh = y0 + bandH + 2;
        for (Event e : model.decisions()) {
            if (e.type != Event.Type.SHOLD) continue;
            int x = xOf(e.tUs);
            boolean rej = e.text != null && e.text.contains("rejected");
            g.setColor(rej ? Theme.REJECT : Theme.tint(Theme.MUTED, 0.7));
            g.drawLine(x, yh, x, yh + 4);
        }
        // workers band: active target (line) and busy (area)
        int wy = yh + 8, wh = h - wy - 34;
        g.setColor(Theme.MUTED);
        g.drawString("workers", 8, wy + 12);
        g.setColor(Theme.GRID);
        g.drawRect(L, wy, w - L - R, wh);
        int nW = Math.max(1, model.workers);
        List<Sample> ss = model.samples;
        int px = -1, pa = -1;
        for (Sample s : ss) {
            int x = xOf(s.tUs);
            int yb = wy + wh - (int) (wh * s.busy / (double) nW);
            g.setColor(Theme.tint(Theme.EXEC, 0.35));
            g.drawLine(x, yb, x, wy + wh);
            int ya = wy + wh - (int) (wh * s.active / (double) nW);
            if (px >= 0) {
                g.setColor(Theme.TEXT);
                g.setStroke(new BasicStroke(1.5f));
                g.drawLine(px, pa, x, pa);
                g.drawLine(x, pa, x, ya);
                g.setStroke(new BasicStroke(1f));
            }
            px = x;
            pa = ya;
        }
        g.setColor(Theme.MUTED);
        g.drawString(String.valueOf(nW), L - 16, wy + 10);
        g.drawString("0", L - 12, wy + wh);
        // markers: resizes and steals
        int my = h - 24;
        for (Event e : model.decisions()) {
            int x = xOf(e.tUs);
            if (e.type == Event.Type.RESIZE) {
                boolean up = e.b > e.a;
                g.setColor(up ? Theme.EXEC : Theme.PARKED);
                if (up) g.fillPolygon(new int[]{x - 3, x + 3, x}, new int[]{my + 4, my + 4, my - 2}, 3);
                else g.fillPolygon(new int[]{x - 3, x + 3, x}, new int[]{my - 2, my - 2, my + 4}, 3);
            } else if (e.type == Event.Type.STEAL) {
                g.setColor(e.text != null && e.text.startsWith("Basic") ? Theme.tint(Theme.MUTED, 0.6) : Theme.STEAL);
                g.drawLine(x, my + 7, x, my + 12);
            }
        }
        g.setColor(Theme.MUTED);
        g.drawString("resize ▲▼ / steals", 4, my + 6);
        // time axis
        int ty = h - 4;
        for (int k = 0; k <= 5; k++) {
            long t = end * k / 5;
            String lab = String.format(Locale.ROOT, "%.0f ms", t / 1000.0);
            int x = xOf(t);
            g.drawString(lab, Math.min(w - R - g.getFontMetrics().stringWidth(lab), Math.max(L, x - 14)), ty);
        }
        // playhead
        int x = xOf(Math.min(playUs, end));
        g.setColor(Theme.TEXT);
        g.setStroke(new BasicStroke(2f));
        g.drawLine(x, y0 - 4, x, h - 16);
        g.setStroke(new BasicStroke(1f));
    }
}
