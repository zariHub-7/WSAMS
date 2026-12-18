package os.sched.trace;

/**
 * One recorded scheduler event. Field meaning depends on the type:
 *
 * <pre>
 * SUBMIT  worker=target queue (-1 central)  task           a=predicted µs
 * START   worker  task  a=wait µs
 * END     worker  task  a=actual µs  b=predicted µs
 * STEAL   worker=thief  other=victim  tasks[]  a=victim load before µs  b=victim after
 *         c=thief after  d=overhead µs  e=benefit µs  text
 * REJECT  worker=thief  other=victim (-1 none)  a=victim load  b=benefit  c=overhead  text
 * RESIZE  a=from  b=to  c=backlog per worker ms  d=desired  text
 * GUARD   (scale-up blocked by CPU guard) text
 * STATE   worker  state  text
 * CREATE  worker  a=thread start latency µs
 * RETIRE  worker  text
 * NOTE    text
 * ANALYSIS (WSAMS) state=recommended strategy  v[]=WorkloadMetrics.KEYS values  text=classification
 * STRATEGY (WSAMS) state=new strategy  a=from ordinal  b=to ordinal  c=switch overhead µs  d=predicted
 *          benefit µs  e=estimated switching cost µs  v[]=metrics at the switch  text=reason
 * SHOLD    (WSAMS) a recommended switch that did NOT happen: state=recommended strategy  a=benefit µs
 *          b=cost µs  other=current strategy ordinal  text=why it was held back or rejected
 * </pre>
 */
public final class Event {
    public enum Type {
        SUBMIT("submit"), START("start"), END("end"), STEAL("steal"), REJECT("reject"), RESIZE("resize"),
        GUARD("guard"), STATE("state"), CREATE("create"), RETIRE("retire"), NOTE("note"),
        ANALYSIS("analysis"), STRATEGY("strategy"), SHOLD("strategy-hold");
        public final String id;
        Type(String id) { this.id = id; }
    }

    public long tUs;
    public Type type;
    public int worker = -1;
    public int other = -1;
    public int task = -1;
    public int[] tasks;
    public double a, b, c, d, e;
    public String state;
    public String text;
    /** Metric vector (ANALYSIS / STRATEGY events), layout = WorkloadMetrics.KEYS. */
    public double[] v;

    public Event(long tUs, Type type) {
        this.tUs = tUs;
        this.type = type;
    }

    public void write(Json j) {
        j.obj().kv("t", tUs).kv("ty", type.id);
        if (worker >= 0) j.kv("w", worker);
        if (other >= 0) j.kv("o", other);
        if (task >= 0) j.kv("k", task);
        if (tasks != null) j.key("ks").any(tasks);
        switch (type) {
            case SUBMIT: case START: j.key("a").num(a, 1); break;
            case END: j.key("a").num(a, 1).key("b").num(b, 1); break;
            case STEAL: j.key("a").num(a, 1).key("b").num(b, 1).key("c").num(c, 1).key("d").num(d, 2).key("e").num(e, 1); break;
            case REJECT: j.key("a").num(a, 1).key("b").num(b, 1).key("c").num(c, 2); break;
            case RESIZE: j.key("a").num(a, 0).key("b").num(b, 0).key("c").num(c, 3).key("d").num(d, 2); break;
            case CREATE: j.key("a").num(a, 1); break;
            case STRATEGY: j.key("a").num(a, 0).key("b").num(b, 0).key("c").num(c, 2).key("d").num(d, 1).key("e").num(e, 1); break;
            case SHOLD: j.key("a").num(a, 1).key("b").num(b, 1); break;
            default: break;
        }
        if (state != null) j.kv("s", state);
        if (text != null) j.kv("x", text);
        if (v != null) { j.key("v").arr(); for (double x : v) j.num(x, 4); j.endArr(); }
        j.end();
    }
}
