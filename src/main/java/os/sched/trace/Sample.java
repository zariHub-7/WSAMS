package os.sched.trace;

/** Periodic snapshot of the pool (always collected; per-worker arrays only when recording). */
public final class Sample {
    public long tUs;
    public int active;          // controller's active-worker target
    public int alive;           // threads not parked/retired/not-started
    public int busy;            // workers executing a task
    public int pending;         // tasks waiting in queues
    public double pendingUs;    // predicted cost of pending tasks
    public double backlogMsPerWorker;
    public double sysCpuPct;    // whole machine, all processes
    public double procCpuPct;   // this JVM process, % of all logical cores
    public double heapMb;
    public long completed;
    public int[] qlen;          // per-worker pending count (recording only)
    public double[] qcostUs;    // per-worker pending predicted cost
    public double[] loadUs;     // per-worker estimated remaining load (pending + running remainder)
    public String[] state;      // per-worker state id

    public void write(Json j) {
        j.obj().kv("t", tUs).kv("act", active).kv("alive", alive).kv("busy", busy).kv("pend", pending)
                .key("pendUs").num(pendingUs, 0).key("blog").num(backlogMsPerWorker, 3)
                .key("sys").num(sysCpuPct, 1).key("proc").num(procCpuPct, 1).key("heap").num(heapMb, 1)
                .kv("done", completed);
        if (qlen != null) {
            j.key("q").any(qlen);
            j.key("qc").arr(); for (double v : qcostUs) j.num(v, 0); j.endArr();
            j.key("ld").arr(); for (double v : loadUs) j.num(v, 0); j.endArr();
            j.key("st").arr(); for (String s : state) j.val(s); j.endArr();
        }
        j.end();
    }
}
