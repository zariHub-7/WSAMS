package os.sched.trace;

import java.util.Collection;
import java.util.Locale;
import java.util.Map;

/** Minimal dependency-free JSON writer. */
public final class Json {
    private final StringBuilder sb;
    private final boolean[] first = new boolean[64];
    private int depth = 0;
    private boolean afterKey = false;

    public Json() {
        this(new StringBuilder(1024));
    }

    public Json(StringBuilder sb) {
        this.sb = sb;
    }

    private void sep() {
        if (afterKey) { afterKey = false; return; }
        if (depth > 0) {
            if (!first[depth]) sb.append(',');
            first[depth] = false;
        }
    }

    public Json obj() { sep(); sb.append('{'); first[++depth] = true; return this; }
    public Json end() { sb.append('}'); depth--; return this; }
    public Json arr() { sep(); sb.append('['); first[++depth] = true; return this; }
    public Json endArr() { sb.append(']'); depth--; return this; }

    public Json key(String k) {
        sep();
        str0(k);
        sb.append(':');
        afterKey = true;
        return this;
    }

    public Json val(String s) { sep(); if (s == null) sb.append("null"); else str0(s); return this; }
    public Json val(long v) { sep(); sb.append(v); return this; }
    public Json val(boolean v) { sep(); sb.append(v); return this; }

    public Json val(double v) {
        sep();
        if (Double.isNaN(v) || Double.isInfinite(v)) sb.append("null");
        else if (v == Math.rint(v) && Math.abs(v) < 1e15) sb.append((long) v);
        else sb.append(String.format(Locale.ROOT, "%.4g", v).replace("e+", "e"));
        return this;
    }

    /** Fixed decimals (compact for traces). */
    public Json num(double v, int decimals) {
        sep();
        if (Double.isNaN(v) || Double.isInfinite(v)) { sb.append("null"); return this; }
        if (decimals == 0) { sb.append(Math.round(v)); return this; }
        String s = String.format(Locale.ROOT, "%." + decimals + "f", v);
        if (s.indexOf('.') >= 0) {
            int e = s.length();
            while (s.charAt(e - 1) == '0') e--;
            if (s.charAt(e - 1) == '.') e--;
            s = s.substring(0, e);
        }
        sb.append(s.equals("-0") ? "0" : s);
        return this;
    }

    public Json raw(String json) { sep(); sb.append(json); return this; }

    public Json kv(String k, String v) { return key(k).val(v); }
    public Json kv(String k, long v) { return key(k).val(v); }
    public Json kv(String k, double v) { return key(k).val(v); }
    public Json kv(String k, boolean v) { return key(k).val(v); }

    @SuppressWarnings("unchecked")
    public Json any(Object o) {
        if (o == null) { sep(); sb.append("null"); }
        else if (o instanceof String s) val(s);
        else if (o instanceof Integer || o instanceof Long || o instanceof Short) val(((Number) o).longValue());
        else if (o instanceof Number n) val(n.doubleValue());
        else if (o instanceof Boolean b) val(b);
        else if (o instanceof Map<?, ?> m) {
            obj();
            for (Map.Entry<?, ?> e : m.entrySet()) { key(String.valueOf(e.getKey())); any(e.getValue()); }
            end();
        } else if (o instanceof Collection<?> c) {
            arr();
            for (Object x : c) any(x);
            endArr();
        } else if (o instanceof double[] d) { arr(); for (double x : d) val(x); endArr(); }
        else if (o instanceof long[] d) { arr(); for (long x : d) val(x); endArr(); }
        else if (o instanceof int[] d) { arr(); for (int x : d) val(x); endArr(); }
        else val(o.toString());
        return this;
    }

    private void str0(String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        sb.append('"');
    }

    @Override
    public String toString() {
        return sb.toString();
    }
}
