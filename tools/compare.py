"""Compare median metrics in a six-mode WSAMS benchmark CSV."""
import csv
import sys

with open(sys.argv[1], encoding="utf-8") as source:
    groups = {}
    for row in csv.DictReader(source):
        if row["allCorrect"] != "true":
            raise ValueError("Check failed trials before interpreting timings")
        groups.setdefault(row["scenario"], {})[row["mode"]] = row
print("Scenario      Seq ms   Fixed ms   AUTO ms   Speedup   Time saved   Wait saved   Rate gain")
for name, modes in groups.items():
    seq, fixed, auto = (modes[m] for m in ("sequential", "fixed", "auto"))
    s, f, a = (float(r["wallMs"]) for r in (seq, fixed, auto))
    wait = float(fixed["avgWaitMs"])
    delta = 1 - float(auto["avgWaitMs"])/wait if wait else float("nan")
    rate = float(auto["throughputTps"])/float(fixed["throughputTps"]) - 1
    print(f"{name:11} {s:8.2f} {f:10.2f} {a:9.2f} {s/a:8.2f}x {1-a/f:11.2%} {delta:12.2%} {rate:11.2%}")
