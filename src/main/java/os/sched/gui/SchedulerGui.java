package os.sched.gui;

import os.sched.trace.Event;

import javax.imageio.ImageIO;
import javax.swing.JFrame;
import javax.swing.SwingUtilities;
import javax.swing.ToolTipManager;
import javax.swing.UIManager;
import java.awt.Component;
import java.awt.Container;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.util.List;
import java.util.Map;

/**
 * Entry point of the Swing GUI ({@code java -jar adaptive-scheduler.jar gui}).
 *
 * <pre>
 *   gui                                   open the window (defaults: --mode auto --scenario dynamic)
 *   gui --snapshot out.png [--at 0.4]     headless: run once, render the window at 40% of the run to a PNG
 *       [--switch N]                      … focused on the N-th strategy switch instead
 *       [--size 1600x1000]
 * </pre>
 */
public final class SchedulerGui {
    private SchedulerGui() {}

    public static void launch(Map<String, String> o) throws Exception {
        if (o.containsKey("snapshot")) {
            snapshot(o);
            return;
        }
        SwingUtilities.invokeAndWait(() -> {
            try { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()); } catch (Exception ignored) { }
            ToolTipManager.sharedInstance().setDismissDelay(30_000);
            JFrame f = new JFrame("Adaptive Multicore Scheduler — WSAMS (Workload-Aware Self-Adaptive Multicore Scheduling)");
            MainView v = new MainView(o);
            f.setContentPane(v);
            f.setSize(1500, 960);
            f.setLocationRelativeTo(null);
            f.setDefaultCloseOperation(JFrame.EXIT_ON_CLOSE);
            f.setVisible(true);
            v.startup(o);
        });
    }

    private static void snapshot(Map<String, String> o) throws Exception {
        System.setProperty("java.awt.headless", "true");
        String[] size = o.getOrDefault("size", "1600x1000").split("x");
        int w = Integer.parseInt(size[0]), h = Integer.parseInt(size[1]);
        MainView[] holder = new MainView[1];
        SwingUtilities.invokeAndWait(() -> holder[0] = new MainView(o));
        MainView v = holder[0];
        System.err.println("running workload for the snapshot…");
        v.runSync();
        SwingUtilities.invokeAndWait(() -> {
            if (o.containsKey("filter")) v.showTab(Integer.parseInt(o.get("filter")));
            if (o.containsKey("switch")) {
                List<Event> st = v.model().strategies();
                int n = Math.min(st.size() - 1, Integer.parseInt(o.get("switch")));
                v.focusOn(st.get(Math.max(0, n)));
            } else {
                v.seekFraction(Double.parseDouble(o.getOrDefault("at", "0.4")));
            }
            v.setSize(w, h);
            layout(v);
            layout(v);
        });
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        SwingUtilities.invokeAndWait(() -> {
            Graphics2D g = img.createGraphics();
            v.printAll(g);
            g.dispose();
        });
        File out = new File(o.get("snapshot"));
        if (out.getParentFile() != null) out.getParentFile().mkdirs();
        ImageIO.write(img, "png", out);
        System.out.println("snapshot written: " + out);
    }

    private static void layout(Component c) {
        if (c instanceof Container ct) {
            ct.doLayout();
            for (Component ch : ct.getComponents()) layout(ch);
        }
    }
}
