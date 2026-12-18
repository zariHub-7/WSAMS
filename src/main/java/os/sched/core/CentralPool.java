package os.sched.core;

import os.sched.trace.Recorder;

/**
 * Modes 1–3: sequential (one worker), conventional fixed pool, and adaptive pool without work
 * stealing. All workers consume from a single shared FIFO ({@link CentralQueue}); in adaptive
 * mode the inherited controller changes how many of them are allowed to consume.
 */
final class CentralPool extends Pool {
    private final CentralQueue queue = new CentralQueue(sync);

    CentralPool(SchedulerConfig cfg, CostPredictor predictor, Recorder rec) {
        super(cfg, predictor, rec);
    }

    @Override
    public void submit(Task t) {
        prepare(t);
        t.originWorker = -1;
        recordSubmit(t, -1);
        queue.push(t);
    }

    @Override
    protected void runLoop(WorkerSlot s) {
        long pollNs = ms(20);
        while (!stop) {
            if (s.id >= activeTarget.get()) {
                if (!park(s)) return;
                continue;
            }
            s.state = WorkerState.IDLE;
            Task t = queue.poll(pollNs);
            if (t != null) execute(s, t);
        }
    }

    @Override
    protected void onDeactivate(int from, int to) {
        queue.wakeAll();          // blocked consumers re-check whether they should park
    }

    @Override
    protected void onStop() {
        queue.wakeAll();
    }

    @Override
    public int pendingCount() {
        return queue.size();
    }

    @Override
    public long pendingCostNs() {
        return queue.costNs();
    }
}
