package os.sched.gui;

import os.sched.analysis.StrategyKind;
import os.sched.analysis.WorkloadMetrics;
import os.sched.bench.RunResult;
import os.sched.bench.Runner;
import os.sched.bench.SystemStats;
import os.sched.core.Calibration;
import os.sched.core.Mode;
import os.sched.core.SchedulerConfig;
import os.sched.trace.Event;
import os.sched.trace.Recorder;
import os.sched.trace.Sample;
import os.sched.workload.Scenario;
import os.sched.workload.Workload;

import javax.swing.BorderFactory;
import javax.swing.BoxLayout;
import javax.swing.DefaultListCellRenderer;
import javax.swing.DefaultListModel;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JSlider;
import javax.swing.JSpinner;
import javax.swing.JSplitPane;
import javax.swing.JTabbedPane;
import javax.swing.JTable;
import javax.swing.JTextArea;
import javax.swing.ListSelectionModel;
import javax.swing.SpinnerNumberModel;
import javax.swing.SwingWorker;
import javax.swing.Timer;
import javax.swing.table.DefaultTableModel;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

/**
 * The whole GUI below the window frame (so it can also be rendered headless for screenshots).
 *
 * <p>Live run: the workload executes on a background thread with event recording on; a Swing timer
 * pulls new events from the {@link Recorder} and the view follows the newest time. Afterwards the
 * same trace can be replayed at any speed, stepped decision by decision, or scrubbed on the timeline.
 * Replay never re-executes anything: it only reads what the scheduler recorded.</p>
 */
final class MainView extends JPanel {
    private static final double[] SPEEDS = {0.01, 0.02, 0.05, 0.1, 0.25, 0.5, 1.0};

    private final JComboBox<Mode> modeBox = new JComboBox<>(Mode.values());
    private final JComboBox<Scenario> scenarioBox = new JComboBox<>(Scenario.values());
    private final JSpinner workers = new JSpinner(new SpinnerNumberModel(SystemStats.cores(), 1, 256, 1));
    private final JSpinner scale = new JSpinner(new SpinnerNumberModel(1.0, 0.1, 10.0, 0.1));
    private final JSpinner duration = new JSpinner(new SpinnerNumberModel(0, 0, 60000, 250));
    private final JCheckBox warm = new JCheckBox("JIT warm-up run first", true);
    private final JButton run = new JButton("Run ▶");
    private final JButton stopRun = new JButton("Stop");
    private final JLabel status = new JLabel(" ");
    private final JButton toStart = new JButton("⏮");
    private final JButton back = new JButton("◀ Step");
    private final JButton play = new JButton("▶ Play");
    private final JButton fwd = new JButton("Step ▶");
    private final JButton nextSwitch = new JButton("Next switch ⏭");
    private final JComboBox<String> speed = new JComboBox<>(new String[]{"0.01×", "0.02×", "0.05×", "0.1×", "0.25×", "0.5×", "1×"});
    private final JCheckBox stepAnalyses = new JCheckBox("steps include every analysis", false);
    private final JSlider slider = new JSlider(0, 10000, 0);
    private final JLabel timeLabel = new JLabel("0.0 ms");

    private final FlowPanel flow = new FlowPanel();
    private final StrategyPanel strategyPanel = new StrategyPanel();
    private final MetricsPanel metrics = new MetricsPanel();
    private final WorkerPanel workerPanel = new WorkerPanel();
    private final TimelinePanel timeline = new TimelinePanel();
    private final DefaultListModel<Event> logModel = new DefaultListModel<>();
    private final JList<Event> log = new JList<>(logModel);
    private final JComboBox<String> logFilter = new JComboBox<>(new String[]{"Strategy decisions", "All scheduling decisions",
            "Work stealing", "Thread pool", "Analyses (every period)"});
    private final DefaultTableModel transitions = new DefaultTableModel(new String[]{"#", "time ms", "from → to", "active ms",
            "switch µs", "benefit µs", "cost µs", "load CV", "fluct.", "util %", "tasks/s", "reason"}, 0) {
        @Override public boolean isCellEditable(int r, int c) { return false; }
    };
    private final JTable transTable = new JTable(transitions);
    private final JTextArea detail = new JTextArea();
    private final JLabel summary = new JLabel(" ");

    private Calibration cal;
    private TraceModel model;
    private SchedulerConfig runCfg = new SchedulerConfig();
    private volatile Recorder liveRec;
    private int recEv, recSm;
    private boolean liveRunning, playing, follow;
    private volatile boolean cancelRun;
    private long playUs;
    private Event focus;                 // event shown in flow/detail (step or click)
    private int logBuiltFor = -1, transBuiltFor = -1, stepBuiltFor = -1;
    private List<Event> stepList = new ArrayList<>();
    private final Timer timer = new Timer(40, e -> tick());
    private boolean adjustingSlider;

    MainView(Map<String, String> o) {
        super(new BorderLayout());
        setBackground(Theme.BG);
        modeBox.setSelectedItem(Mode.byId(o.getOrDefault("mode", "auto")));
        scenarioBox.setSelectedItem(Scenario.byId(o.getOrDefault("scenario", "dynamic")));
        if (o.containsKey("workers")) workers.setValue(Integer.parseInt(o.get("workers")));
        if (o.containsKey("scale")) scale.setValue(Double.parseDouble(o.get("scale")));
        if (o.containsKey("duration")) duration.setValue((int) Double.parseDouble(o.get("duration")));
        speed.setSelectedIndex(2);
        modeBox.setRenderer(new DefaultListCellRenderer() {
            @Override public Component getListCellRendererComponent(JList<?> l, Object v, int i, boolean s, boolean f) {
                return super.getListCellRendererComponent(l, v instanceof Mode m ? m.label : v, i, s, f);
            }
        });
        scenarioBox.setRenderer(new DefaultListCellRenderer() {
            @Override public Component getListCellRendererComponent(JList<?> l, Object v, int i, boolean s, boolean f) {
                return super.getListCellRendererComponent(l, v instanceof Scenario sc ? sc.label : v, i, s, f);
            }
        });

        JTabbedPane tabs = new JTabbedPane();
        tabs.addTab("Live run & step-by-step replay", liveTab());
        tabs.addTab("Benchmark & ablation", new BenchmarkPanel(() -> calibration()));
        add(controls(), BorderLayout.NORTH);
        add(tabs, BorderLayout.CENTER);

        run.addActionListener(e -> startRun());
        stopRun.addActionListener(e -> cancelRun = true);
        toStart.addActionListener(e -> { playing = false; seek(0); });
        play.addActionListener(e -> { if (model == null) return; if (playUs >= model.endUs()) seek(0); playing = !playing; follow = false; updateButtons(); });
        fwd.addActionListener(e -> step(+1));
        back.addActionListener(e -> step(-1));
        nextSwitch.addActionListener(e -> {
            if (model == null) return;
            Event n = TraceModel.firstAfter(model.strategies(), playUs);
            if (n != null) { focus = n; playing = false; seek(n.tUs); }
        });
        slider.addChangeListener(e -> { if (!adjustingSlider && model != null) { follow = false; seek((long) (slider.getValue() / 10000.0 * model.endUs())); } });
        timeline.onSeek(t -> { follow = false; playing = false; seek(t); });
        logFilter.addActionListener(e -> { logBuiltFor = -1; refresh(); });
        stepAnalyses.addActionListener(e -> stepBuiltFor = -1);
        log.addListSelectionListener(e -> {
            if (e.getValueIsAdjusting() || adjustingSlider) return;
            Event ev = log.getSelectedValue();
            if (ev != null && ev != focus) { focus = ev; playing = false; follow = false; seek(ev.tUs); }
        });
        transTable.getSelectionModel().addListSelectionListener(e -> {
            int r = transTable.getSelectedRow();
            if (e.getValueIsAdjusting() || r < 0 || model == null || adjustingSlider) return;
            int i = transTable.convertRowIndexToModel(r);
            if (i < model.strategies().size()) { focus = model.strategies().get(i); playing = false; follow = false; seek(focus.tUs); }
        });
        updateButtons();
    }

    // ------------------------------------------------------------------ layout

    private JComponent controls() {
        JPanel p = new JPanel();
        p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS));
        p.setBorder(BorderFactory.createMatteBorder(0, 0, 1, 0, Theme.BORDER));
        JPanel r1 = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 4));
        r1.add(new JLabel("Mode"));
        r1.add(modeBox);
        r1.add(new JLabel("Scenario"));
        r1.add(scenarioBox);
        r1.add(new JLabel("Workers (max)"));
        r1.add(workers);
        r1.add(new JLabel("Task scale"));
        r1.add(scale);
        r1.add(new JLabel("Duration ms (0 = default)"));
        r1.add(duration);
        r1.add(warm);
        run.setFont(Theme.BOLD);
        r1.add(run);
        r1.add(stopRun);
        r1.add(status);
        JPanel r2 = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 2));
        r2.add(new JLabel("Replay:"));
        r2.add(toStart);
        r2.add(back);
        r2.add(play);
        r2.add(fwd);
        r2.add(nextSwitch);
        r2.add(new JLabel("speed"));
        r2.add(speed);
        r2.add(stepAnalyses);
        slider.setPreferredSize(new Dimension(360, 20));
        r2.add(slider);
        timeLabel.setFont(Theme.MONO);
        r2.add(timeLabel);
        p.add(r1);
        p.add(r2);
        return p;
    }

    private JComponent liveTab() {
        JPanel root = new JPanel(new BorderLayout(4, 4));
        root.setBorder(BorderFactory.createEmptyBorder(4, 4, 4, 4));
        flow.setBorder(BorderFactory.createLineBorder(Theme.BORDER));
        root.add(flow, BorderLayout.NORTH);

        JPanel left = new JPanel(new BorderLayout(0, 4));
        strategyPanel.setBorder(BorderFactory.createLineBorder(Theme.BORDER));
        metrics.setBorder(BorderFactory.createLineBorder(Theme.BORDER));
        left.add(strategyPanel, BorderLayout.NORTH);
        left.add(metrics, BorderLayout.CENTER);
        left.setPreferredSize(new Dimension(380, 600));

        log.setCellRenderer(new DefaultListCellRenderer() {
            @Override public Component getListCellRendererComponent(JList<?> l, Object v, int i, boolean sel, boolean f) {
                Event e = (Event) v;
                String t = e.text == null ? "" : e.text;
                if (t.length() > 190) t = t.substring(0, 187) + "…";
                String tag = e.type == Event.Type.SHOLD ? (t.contains("rejected") ? "REJECTED" : "HOLD") : e.type.id.toUpperCase(Locale.ROOT);
                Component c = super.getListCellRendererComponent(l, String.format(Locale.ROOT, "%9.2f ms  %-9s %s", e.tUs / 1000.0, tag, t), i, sel, f);
                c.setFont(Theme.MONO.deriveFont(11f));
                if (!sel) c.setForeground(e.type == Event.Type.STRATEGY ? Theme.of(Theme.kind(e.state)).darker()
                        : e.type == Event.Type.SHOLD || e.type == Event.Type.REJECT ? Theme.REJECT : Theme.TEXT);
                return c;
            }
        });
        log.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        JPanel logPanel = new JPanel(new BorderLayout());
        JPanel lf = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
        lf.add(new JLabel("Show:"));
        lf.add(logFilter);
        logPanel.add(lf, BorderLayout.NORTH);
        logPanel.add(new JScrollPane(log), BorderLayout.CENTER);
        transTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        transTable.getColumnModel().getColumn(11).setPreferredWidth(700);
        transTable.setAutoResizeMode(JTable.AUTO_RESIZE_LAST_COLUMN);
        JTabbedPane lower = new JTabbedPane();
        lower.addTab("Decision log (explanations)", logPanel);
        lower.addTab("Strategy transitions", new JScrollPane(transTable));

        detail.setEditable(false);
        detail.setLineWrap(true);
        detail.setWrapStyleWord(true);
        detail.setFont(Theme.BASE);
        detail.setBorder(BorderFactory.createEmptyBorder(6, 8, 6, 8));
        JScrollPane detailScroll = new JScrollPane(detail);
        detailScroll.setBorder(BorderFactory.createTitledBorder("Decision explanation (from the recorded event)"));
        detailScroll.setPreferredSize(new Dimension(600, 150));

        workerPanel.setBorder(BorderFactory.createLineBorder(Theme.BORDER));
        timeline.setBorder(BorderFactory.createLineBorder(Theme.BORDER));
        JSplitPane wt = new JSplitPane(JSplitPane.VERTICAL_SPLIT, workerPanel, timeline);
        wt.setResizeWeight(0.62);
        JSplitPane lowerSplit = new JSplitPane(JSplitPane.VERTICAL_SPLIT, lower, detailScroll);
        lowerSplit.setResizeWeight(0.55);
        JSplitPane right = new JSplitPane(JSplitPane.VERTICAL_SPLIT, wt, lowerSplit);
        right.setResizeWeight(0.58);
        JSplitPane main = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, left, right);
        main.setResizeWeight(0);
        main.setDividerLocation(390);
        left.setMinimumSize(new Dimension(340, 300));
        root.add(main, BorderLayout.CENTER);
        summary.setFont(Theme.SMALL);
        summary.setBorder(BorderFactory.createEmptyBorder(2, 6, 2, 6));
        root.add(summary, BorderLayout.SOUTH);
        return root;
    }

    // ------------------------------------------------------------------ run

    Calibration calibration() {
        synchronized (this) {
            if (cal == null) cal = Calibration.measure();
            return cal;
        }
    }

    /** Called once the window is visible: calibrates in the background. */
    void startup(Map<String, String> o) {
        if (o.containsKey("calibration")) { cal = Calibration.parse(o.get("calibration")); return; }
        run.setEnabled(false);
        status.setText("calibrating kernels on this machine…");
        new SwingWorker<Calibration, Void>() {
            @Override protected Calibration doInBackground() { return calibration(); }
            @Override protected void done() { run.setEnabled(true); status.setText("ready"); }
        }.execute();
    }

    private SchedulerConfig configFromControls() {
        SchedulerConfig c = new SchedulerConfig();
        c.mode = (Mode) modeBox.getSelectedItem();
        c.maxWorkers = (Integer) workers.getValue();
        c.record = true;
        c.sampleMs = 5;
        return c;
    }

    private Workload workloadFromControls(Calibration c) {
        Scenario sc = (Scenario) scenarioBox.getSelectedItem();
        return Workload.generate(sc, 42, (Double) scale.getValue(), 0, (Integer) duration.getValue(), c, SystemStats.cores());
    }

    private void startRun() {
        if (liveRunning) return;
        Calibration c = calibration();
        SchedulerConfig cfg = configFromControls();
        Workload wl = workloadFromControls(c);
        runCfg = cfg;
        model = new TraceModel(cfg.mode, wl.scenario.label, cfg.slots(), wl.tasks);
        timeline.setModel(model);
        recEv = recSm = 0;
        logBuiltFor = transBuiltFor = stepBuiltFor = -1;
        focus = null;
        liveRunning = true;
        follow = true;
        playing = false;
        cancelRun = false;
        liveRec = null;
        updateButtons();
        boolean doWarm = warm.isSelected();
        status.setText(doWarm ? "JIT warm-up run (not shown)…" : "running…");
        timer.start();
        new SwingWorker<Runner.Run, Void>() {
            @Override protected Runner.Run doInBackground() {
                if (doWarm) { SchedulerConfig w = cfg.copy(); w.record = false; Runner.run(wl, w, c); }
                Recorder rec = new Recorder(true);
                liveRec = rec;
                return Runner.execute(wl, cfg, c, rec, () -> cancelRun);
            }

            @Override protected void done() {
                try {
                    Runner.Run r = get();
                    pull();
                    model.result = r.result;
                    model.finished = true;
                    summary.setText(summaryText(r.result));
                    status.setText(r.result.correct() ? "finished · every task executed exactly once" : "finished · CORRECTNESS FAILURE");
                } catch (Exception ex) {
                    status.setText("run failed: " + ex);
                }
                liveRunning = false;
                follow = false;
                playUs = model.endUs();
                logBuiltFor = transBuiltFor = stepBuiltFor = -1;
                updateButtons();
                refresh();
            }
        }.execute();
    }

    /** Synchronous run for headless snapshots. */
    void runSync() {
        Calibration c = calibration();
        SchedulerConfig cfg = configFromControls();
        Workload wl = workloadFromControls(c);
        runCfg = cfg;
        model = new TraceModel(cfg.mode, wl.scenario.label, cfg.slots(), wl.tasks);
        timeline.setModel(model);
        SchedulerConfig w = cfg.copy();
        w.record = false;
        Runner.run(wl, w, c);
        Recorder rec = new Recorder(true);
        liveRec = rec;
        Runner.Run r = Runner.execute(wl, cfg, c, rec, () -> false);
        recEv = recSm = 0;
        pull();
        model.result = r.result;
        model.finished = true;
        summary.setText(summaryText(r.result));
        status.setText(r.result.correct() ? "finished · every task executed exactly once" : "finished · CORRECTNESS FAILURE");
        updateButtons();
    }

    private static String summaryText(RunResult r) {
        return String.format(Locale.ROOT, "Result: %s · %.1f ms wall · %.0f tasks/s · avg wait %.2f ms · max response %.1f ms · worker util %.0f%% · "
                        + "%.2f worker-s · %.0f steals (%.0f failed, %.0f rejected) · decision overhead %.2f ms · %.0f strategy switches · %s",
                r.mode.label, r.wallMs(), r.get("throughputTps"), r.get("avgWaitMs"), r.get("maxResponseMs"), r.get("workerUtilPct"),
                r.get("activeWorkerMs") / 1000, r.get("steals"), r.get("stealFailedEmpty"), r.get("stealRejected"), r.get("schedDecisionMs"),
                r.get("strategyTransitions"), r.correct() ? "correct (exactly once)" : "INCORRECT");
    }

    private void pull() {
        Recorder rec = liveRec;
        if (rec == null || model == null) return;
        List<Event> evs = rec.eventsSince(recEv, Integer.MAX_VALUE);
        List<Sample> ss = rec.samplesSince(recSm);
        recEv += evs.size();
        recSm += ss.size();
        model.append(evs, ss);
    }

    // ------------------------------------------------------------------ replay

    private void tick() {
        if (model == null) return;
        if (liveRunning) {
            pull();
            if (follow) playUs = model.endUs();
            status.setText(liveRec == null ? status.getText() : String.format(Locale.ROOT, "running live… %.0f ms, %d events", model.endUs() / 1000.0, model.events.size()));
        } else if (playing) {
            playUs += (long) (40_000 * SPEEDS[speed.getSelectedIndex()]);
            if (playUs >= model.endUs()) { playUs = model.endUs(); playing = false; updateButtons(); }
            focus = null;
        } else if (!liveRunning) {
            timer.stop();
        }
        refresh();
    }

    void seek(long t) {
        if (model == null) return;
        playUs = Math.max(0, Math.min(t, model.endUs()));
        refresh();
    }

    void seekFraction(double f) {
        if (model != null) seek((long) (f * model.endUs()));
    }

    private void step(int dir) {
        if (model == null) return;
        playing = false;
        follow = false;
        List<Event> sl = stepList();
        Event e;
        if (dir > 0) {
            e = null;
            for (Event x : sl) if (x.tUs > playUs || (x.tUs == playUs && focus != null && sl.indexOf(x) > sl.indexOf(focus))) { e = x; break; }
        } else {
            e = null;
            for (int i = sl.size() - 1; i >= 0; i--) if (sl.get(i).tUs < playUs) { e = sl.get(i); break; }
        }
        if (e != null) { focus = e; seek(e.tUs); }
        updateButtons();
    }

    private List<Event> stepList() {
        if (stepBuiltFor == model.events.size()) return stepList;
        stepBuiltFor = model.events.size();
        List<Event> out = new ArrayList<>();
        boolean an = stepAnalyses.isSelected();
        Event prevA = null;
        for (Event e : model.events) {
            switch (e.type) {
                case SUBMIT: case START: case END: case CREATE: break;
                case ANALYSIS:
                    // without "every analysis": keep the analyses whose recommendation changed
                    if (an || prevA == null || !e.state.equals(prevA.state)) out.add(e);
                    prevA = e;
                    break;
                default: out.add(e);
            }
        }
        stepList = out;
        return out;
    }

    private void updateButtons() {
        boolean has = model != null && !liveRunning;
        for (JButton b : new JButton[]{toStart, back, play, fwd, nextSwitch}) b.setEnabled(has);
        slider.setEnabled(model != null);
        run.setEnabled(!liveRunning);
        stopRun.setEnabled(liveRunning);
        play.setText(playing ? "⏸ Pause" : "▶ Play");
        if (playing || liveRunning) timer.start();
    }

    // ------------------------------------------------------------------ refresh all panels

    private void refresh() {
        if (model == null) return;
        long end = Math.max(1, model.endUs());
        adjustingSlider = true;
        slider.setValue((int) (10000.0 * playUs / end));
        timeLabel.setText(String.format(Locale.ROOT, "%8.2f / %.1f ms", playUs / 1000.0, end / 1000.0));
        double sp = SPEEDS[speed.getSelectedIndex()];
        long stealWindow = Math.max(1500, (long) (40_000 * sp * 4));
        TraceModel.Snapshot s = model.at(playUs, stealWindow);
        StrategyKind cur = model.mode == Mode.AUTO ? s.strategy : fixedStrategy(model.mode);
        workerPanel.show(s, model.specs, cur, model.mode.perWorkerQueues());
        timeline.setPlayhead(playUs);
        double[] tIn = new double[3];
        if (model.mode == Mode.AUTO) {
            List<Event> st = model.strategies();
            for (int i = 0; i < st.size(); i++) {
                Event e = st.get(i);
                if (e.tUs > playUs) break;
                long t1 = Math.min(playUs, i + 1 < st.size() ? st.get(i + 1).tUs : playUs);
                StrategyKind k = Theme.kind(e.state);
                if (k != null) tIn[k.ordinal()] += Math.max(0, t1 - e.tUs) / 1000.0;
            }
        }
        int switches = 0;
        for (Event e : model.strategies()) if (e.tUs <= playUs && e.a >= 0) switches++;
        StrategyKind rec = s.lastAnalysis == null ? null : Theme.kind(s.lastAnalysis.state);
        strategyPanel.show(model.mode, cur, rec, tIn, switches);
        metrics.show(s.lastAnalysis, s, runCfg, model.mode == Mode.AUTO);

        Event shown = focus != null ? focus : latest(s);
        flow.show(shown, cur == null ? null : cur.label);
        detail.setText(describe(shown));
        detail.setCaretPosition(0);
        rebuildLog();
        rebuildTransitions();
        // highlight the current decision in the log
        Event cd = focus != null ? focus : s.lastDecision;
        if (cd != null && logModel.size() > 0) {
            int idx = logModel.indexOf(cd);
            if (idx < 0) {
                for (int i = logModel.size() - 1; i >= 0; i--) if (logModel.get(i).tUs <= playUs) { idx = i; break; }
            }
            if (idx >= 0 && log.getSelectedIndex() != idx) { log.setSelectedIndex(idx); log.ensureIndexIsVisible(idx); }
        }
        adjustingSlider = false;
    }

    private static StrategyKind fixedStrategy(Mode m) {
        switch (m) {
            case FIXED: return StrategyKind.FIXED;
            case ADAPTIVE: return StrategyKind.ADAPTIVE;
            case HYBRID: return StrategyKind.HYBRID;
            default: return null;
        }
    }

    private Event latest(TraceModel.Snapshot s) {
        Event a = s.lastDecision, b = s.lastAnalysis;
        if (a == null) return b;
        if (b == null) return a;
        return a.tUs >= b.tUs ? a : b;
    }

    private void rebuildLog() {
        int key = model.events.size() * 8 + logFilter.getSelectedIndex();
        if (key == logBuiltFor) return;
        logBuiltFor = key;
        List<Event> src = logFilter.getSelectedIndex() == 4 ? model.analyses() : model.decisions();
        List<Event> out = new ArrayList<>();
        for (Event e : src) {
            boolean keep;
            switch (logFilter.getSelectedIndex()) {
                case 0: keep = e.type == Event.Type.STRATEGY || e.type == Event.Type.SHOLD; break;
                case 2: keep = e.type == Event.Type.STEAL || e.type == Event.Type.REJECT; break;
                case 3: keep = e.type == Event.Type.RESIZE || e.type == Event.Type.STATE || e.type == Event.Type.RETIRE || e.type == Event.Type.GUARD; break;
                default: keep = true;
            }
            if (keep) out.add(e);
        }
        logModel.clear();
        logModel.addAll(out);
    }

    private void rebuildTransitions() {
        List<Event> st = model.strategies();
        int key = st.size() * 2 + (model.finished ? 1 : 0);
        if (key == transBuiltFor) return;
        transBuiltFor = key;
        transitions.setRowCount(0);
        for (int i = 0; i < st.size(); i++) {
            Event e = st.get(i);
            long t1 = i + 1 < st.size() ? st.get(i + 1).tUs : model.endUs();
            double[] v = e.v;
            String from = e.a < 0 ? "start" : StrategyKind.values()[(int) e.a].letter;
            transitions.addRow(new Object[]{i, f("%.1f", e.tUs / 1000.0), from + " → " + Theme.kind(e.state).letter + " " + Theme.strategyName(e.state),
                    f("%.0f", (t1 - e.tUs) / 1000.0), e.a < 0 ? "–" : f("%.2f", e.c), e.a < 0 ? "–" : f("%.0f", e.d), e.a < 0 ? "–" : f("%.1f", e.e),
                    v == null ? "–" : f("%.2f", WorkloadMetrics.get(v, "imbalanceCv")), v == null ? "–" : f("%.2f", WorkloadMetrics.get(v, "fluctuationScore")),
                    v == null ? "–" : f("%.0f", 100 * WorkloadMetrics.get(v, "utilization")), v == null ? "–" : f("%.0f", WorkloadMetrics.get(v, "arrivalRateTps")),
                    e.text});
        }
    }

    private static String f(String fmt, double v) {
        return Double.isNaN(v) ? "–" : String.format(Locale.ROOT, fmt, v);
    }

    private String describe(Event e) {
        if (e == null) return "Run a workload. Then use Step ▶ / Next switch ⏭ to walk through every scheduling decision, or Play to replay it slowly.";
        StringBuilder b = new StringBuilder();
        String head;
        switch (e.type) {
            case STRATEGY: head = e.a < 0 ? "INITIAL STRATEGY → " + Theme.strategyName(e.state)
                    : "STRATEGY SWITCH  " + StrategyKind.values()[(int) e.a].label + " → " + Theme.strategyName(e.state)
                    + String.format(Locale.ROOT, "   (switch took %.2f µs; predicted benefit %.0f µs vs cost %.1f µs)", e.c, e.d, e.e); break;
            case SHOLD: head = (e.text != null && e.text.contains("rejected") ? "SWITCH REJECTED" : "SWITCH HELD BACK")
                    + " (recommended: " + Theme.strategyName(e.state) + ")"; break;
            case ANALYSIS: head = "WORKLOAD ANALYSIS → recommends " + Theme.strategyName(e.state); break;
            default: head = e.type.id.toUpperCase(Locale.ROOT) + (e.worker >= 0 ? "  worker " + e.worker : "");
        }
        b.append(String.format(Locale.ROOT, "[%.3f ms]  %s%n%n", e.tUs / 1000.0, head));
        if (e.text != null) b.append(e.text).append('\n');
        if (e.v != null) {
            double[] v = e.v;
            b.append(String.format(Locale.ROOT,
                    "%nMeasured: arrival %.0f tasks/s (%.2f cores of work) · pending %.0f · remaining work %.1f ms · avg cost %.2f ms · cost CV %.2f%n"
                            + "          worker-load CV %.2f · max−mean %.1f ms · idle workers %.0f (idle-while-loaded %.0f) · fluctuation %.2f · utilisation %.0f%% · needed workers %.1f of %.0f active%n"
                            + "          overhead in last period: controller %.1f µs · stealing decisions %.1f µs · lock wait %.1f µs · analysis %.1f µs",
                    WorkloadMetrics.get(v, "arrivalRateTps"), WorkloadMetrics.get(v, "workRateCores"), WorkloadMetrics.get(v, "pending"),
                    WorkloadMetrics.get(v, "remainingWorkMs"), WorkloadMetrics.get(v, "avgCostMs"), WorkloadMetrics.get(v, "complexityCv"),
                    WorkloadMetrics.get(v, "imbalanceCv"), WorkloadMetrics.get(v, "imbalanceGapMs"), WorkloadMetrics.get(v, "idleWorkers"),
                    WorkloadMetrics.get(v, "idleWhileLoaded"), WorkloadMetrics.get(v, "fluctuationScore"), 100 * WorkloadMetrics.get(v, "utilization"),
                    WorkloadMetrics.get(v, "demandWorkers"), WorkloadMetrics.get(v, "activeWorkers"), WorkloadMetrics.get(v, "controllerUs"),
                    WorkloadMetrics.get(v, "stealDecisionUs"), WorkloadMetrics.get(v, "syncWaitUs"), WorkloadMetrics.get(v, "analysisUs")));
        }
        return b.toString();
    }

    /** Selects the log/strategy filter used in screenshots. */
    void showTab(int filter) {
        logFilter.setSelectedIndex(filter);
    }

    void focusOn(Event e) {
        focus = e;
        if (e != null) seek(e.tUs);
    }

    TraceModel model() {
        return model;
    }

    static void forEachComponent(Component c, Consumer<Component> f) {
        f.accept(c);
        if (c instanceof java.awt.Container ct) for (Component ch : ct.getComponents()) forEachComponent(ch, f);
    }

    static final Color UNUSED = Color.BLACK;
}
