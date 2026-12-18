package os.sched.trace;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Thread-safe append-only event log. When disabled (timed benchmarks) {@link #on()} is false
 * and callers skip building events entirely, so instrumentation costs one branch.
 * Readers copy slices under the same lock.
 */
public final class Recorder {
    private final boolean enabled;
    private final ReentrantLock lock = new ReentrantLock();
    private final ArrayList<Event> events = new ArrayList<>(4096);
    private final ArrayList<Sample> samples = new ArrayList<>(1024);
    private volatile long t0Ns;

    public Recorder(boolean enabled) {
        this.enabled = enabled;
    }

    public static Recorder off() {
        return new Recorder(false);
    }

    public boolean on() {
        return enabled;
    }

    public void setT0(long t0Ns) {
        this.t0Ns = t0Ns;
    }

    public long t0() {
        return t0Ns;
    }

    public long us(long ns) {
        return (ns - t0Ns) / 1000;
    }

    public long nowUs() {
        return us(System.nanoTime());
    }

    public void add(Event e) {
        if (!enabled) return;
        lock.lock();
        try { events.add(e); } finally { lock.unlock(); }
    }

    public Event add(Event.Type type, int worker, String text) {
        Event e = new Event(nowUs(), type);
        e.worker = worker;
        e.text = text;
        add(e);
        return e;
    }

    public void addSample(Sample s) {
        lock.lock();
        try { samples.add(s); } finally { lock.unlock(); }
    }

    public List<Event> eventsSince(int from, int max) {
        lock.lock();
        try {
            int to = (int) Math.min(events.size(), (long) from + max);
            return from >= to ? List.of() : new ArrayList<>(events.subList(from, to));
        } finally { lock.unlock(); }
    }

    public List<Sample> samplesSince(int from) {
        lock.lock();
        try {
            return from >= samples.size() ? List.of() : new ArrayList<>(samples.subList(from, samples.size()));
        } finally { lock.unlock(); }
    }

    public int eventCount() {
        lock.lock();
        try { return events.size(); } finally { lock.unlock(); }
    }

    public List<Event> events() { return eventsSince(0, Integer.MAX_VALUE); }

    public List<Sample> samples() { return samplesSince(0); }
}
