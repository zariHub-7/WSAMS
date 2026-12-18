package os.sched.gui;

import os.sched.analysis.StrategyKind;

import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;

/** Colours and fonts shared by all panels (palette matches tools/plot_results.py). */
final class Theme {
    private Theme() {}

    static final Color BG = new Color(0xFAFAFA);
    static final Color PANEL = Color.WHITE;
    static final Color BORDER = new Color(0xD9D9D9);
    static final Color TEXT = new Color(0x222222);
    static final Color MUTED = new Color(0x6B6B6B);
    static final Color GRID = new Color(0xEDEDED);

    static final Color FIXED = new Color(0xF47230);
    static final Color ADAPTIVE = new Color(0x00A383);
    static final Color HYBRID = new Color(0xD9558F);

    static final Color EXEC = new Color(0x2E9E5B);
    static final Color IDLE = new Color(0xBDBDBD);
    static final Color PARKED = new Color(0x7A8FB3);
    static final Color RETIRED = new Color(0x4A4A4A);
    static final Color STEAL = new Color(0xE0A000);
    static final Color QUEUE = new Color(0x257DE0);
    static final Color REJECT = new Color(0xC0392B);

    static final Font BASE = new Font(Font.SANS_SERIF, Font.PLAIN, 12);
    static final Font SMALL = new Font(Font.SANS_SERIF, Font.PLAIN, 11);
    static final Font BOLD = new Font(Font.SANS_SERIF, Font.BOLD, 12);
    static final Font TITLE = new Font(Font.SANS_SERIF, Font.BOLD, 13);
    static final Font MONO = new Font(Font.MONOSPACED, Font.PLAIN, 12);

    static Color of(StrategyKind k) {
        if (k == null) return MUTED;
        switch (k) {
            case FIXED: return FIXED;
            case ADAPTIVE: return ADAPTIVE;
            default: return HYBRID;
        }
    }

    static StrategyKind kind(String id) {
        try { return id == null ? null : StrategyKind.byId(id); } catch (IllegalArgumentException e) { return null; }
    }

    static String strategyName(String id) {
        StrategyKind k = kind(id);
        return k == null ? "?" : k.label;
    }

    static Color tint(Color c, double alpha) {
        int r = (int) (255 - (255 - c.getRed()) * alpha), g = (int) (255 - (255 - c.getGreen()) * alpha),
                b = (int) (255 - (255 - c.getBlue()) * alpha);
        return new Color(r, g, b);
    }

    static Color stateColor(String st) {
        if (st == null) return IDLE;
        switch (st) {
            case "executing": return EXEC;
            case "parked": return PARKED;
            case "retired": return RETIRED;
            case "not-started": return Color.WHITE;
            case "stealing": return STEAL;
            default: return IDLE;
        }
    }

    static void aa(Graphics2D g) {
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
    }
}
