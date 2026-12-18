#!/usr/bin/env python3
"""Optional: render PNG charts from benchmark/trace JSON (needs matplotlib).

  python3 tools/plot_results.py results/bench.json            -> results/charts/*.png
  python3 tools/plot_results.py --trace results/trace.json     -> Gantt chart of one run
"""
import json, os, sys

import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt

# Validated categorical palette (fixed order; dark-on-light variant)
MODE_COL = {"sequential": "#257de0", "fixed": "#f47230", "adaptive": "#00b894",
            "random-steal": "#f2a600", "hybrid": "#ee7fac", "auto": "#6c4fd6",
            "steal-fixed": "#b08a00"}
MODE_SHORT = {"sequential": "Sequential", "fixed": "Fixed pool", "adaptive": "Adaptive pool",
              "random-steal": "Random steal", "hybrid": "Hybrid (proposed)", "auto": "AUTO (WSAMS)",
              "steal-fixed": "Stealing, fixed size"}
KIND_COL = ["#257de0", "#f47230", "#00b894", "#f2a600"]
KINDS = ["matrix", "primes", "sort", "image"]

plt.rcParams.update({"font.size": 9, "axes.spines.top": False, "axes.spines.right": False,
                     "axes.grid": True, "grid.color": "#e7e7e7", "axes.axisbelow": True,
                     "axes.edgecolor": "#c2c2c2", "figure.dpi": 130})


def grouped(ax, cats, series, ylabel, ref=None):
    n = len(series)
    w = 0.8 / n
    for i, (name, vals) in enumerate(series):
        xs = [c + (i - (n - 1) / 2) * w for c in range(len(cats))]
        ax.bar(xs, vals, w * 0.92, label=MODE_SHORT.get(name, name), color=MODE_COL.get(name, "#888"))
    ax.set_xticks(range(len(cats)), cats)
    ax.set_ylabel(ylabel)
    if ref is not None:
        ax.axhline(ref, color="#666", ls="--", lw=1)
    ax.legend(frameon=False, ncol=min(5, n), fontsize=8, loc="upper left", bbox_to_anchor=(0, 1.13))


def bench(path):
    d = json.load(open(path))
    out = os.path.join(os.path.dirname(path) or ".", "charts")
    os.makedirs(out, exist_ok=True)
    scs = d["scenarios"]
    cats = [s["label"] for s in scs]
    modes = [m["mode"] for m in scs[0]["modes"]]

    def col(metric, fn=None):
        res = []
        for m in modes:
            vals = []
            for s in scs:
                mm = next((x for x in s["modes"] if x["mode"] == m), None)
                v = (fn(mm) if fn else mm["median"][metric]) if mm else float("nan")
                vals.append(v)
            res.append((m, vals))
        return res

    machine = f'{d["machine"]["cores"]} logical cores, Java {d["machine"]["java"]}, medians of {d["options"]["repeats"]} runs'

    def save(fig, name, title):
        fig.suptitle(title + "\n" + machine, fontsize=10, y=1.02)
        fig.savefig(os.path.join(out, name), bbox_inches="tight")
        plt.close(fig)
        print("wrote", os.path.join(out, name))

    fig, ax = plt.subplots(figsize=(11, 4))
    grouped(ax, cats, col("wallMs"), "median execution time (ms)")
    save(fig, "01_execution_time.png", "Execution time per scenario")

    fig, ax = plt.subplots(figsize=(11, 4))
    grouped(ax, cats, col(None, lambda m: m["speedupVsSequential"]), "speedup vs sequential (×)", ref=1)
    save(fig, "02_speedup.png", "Speedup = sequential time / mode time")

    fig, ax = plt.subplots(figsize=(11, 4))
    grouped(ax, cats, col(None, lambda m: m["speedupVsFixed"]), "fixed-pool time / mode time (×)", ref=1)
    save(fig, "03_vs_fixed_pool.png", "Relative to the conventional fixed pool (above 1 = faster)")

    fig, axs = plt.subplots(1, 2, figsize=(12, 4))
    grouped(axs[0], cats, col("cpuUtilPct"), "process CPU utilisation (% of all cores)")
    grouped(axs[1], cats, col("workerUtilPct"), "worker utilisation (% of active time)")
    save(fig, "04_utilisation.png", "CPU utilisation (OS-measured) vs worker utilisation (scheduler view)")

    fig, axs = plt.subplots(1, 2, figsize=(12, 4))
    grouped(axs[0], cats, col("avgWaitMs"), "average waiting time (ms)")
    grouped(axs[1], cats, col("avgActiveWorkers"), "average active workers")
    save(fig, "05_wait_and_workers.png", "Task waiting time and active worker count")

    fig, axs = plt.subplots(1, 3, figsize=(13, 3.8))
    grouped(axs[0], cats, col("steals"), "successful steals")
    grouped(axs[1], cats, col(None, lambda m: m["median"]["stealRejected"] + m["median"]["stealFailedEmpty"]), "unsuccessful attempts")
    grouped(axs[2], cats, col("syncOverheadMs"), "lock wait + steal time (ms)")
    for a in axs:
        a.tick_params(axis="x", rotation=30)
    save(fig, "06_stealing_and_sync.png", "Work stealing and synchronisation overhead")

    timed = [s for s in scs if s["id"] in ("spike", "decreasing", "continuous")]
    if timed:
        fig, axs = plt.subplots(1, len(timed), figsize=(5 * len(timed), 3.6), sharey=True)
        axs = axs if len(timed) > 1 else [axs]
        for ax, s in zip(axs, timed):
            for m in s["modes"]:
                ser = m["representative"].get("series", [])
                if not ser:
                    continue
                ax.step([p[0] / 1000 for p in ser], [p[1] for p in ser], where="post", lw=1.6,
                        color=MODE_COL.get(m["mode"]), label=MODE_SHORT.get(m["mode"]))
            ax.set_title(s["label"])
            ax.set_xlabel("time (ms)")
        axs[0].set_ylabel("active workers (controller target)")
        fig.legend(*axs[0].get_legend_handles_labels(), frameon=False, ncol=5, fontsize=8,
                   loc="lower center", bbox_to_anchor=(0.5, -0.08))
        save(fig, "07_active_workers_over_time.png", "Active worker count over time (median run)")


def trace(path):
    d = json.load(open(path))
    tasks = {t[0]: {"kind": t[1]} for t in d["tasks"]}
    n = d["meta"]["workers"]
    steals = []
    resizes = []
    for e in d["events"]:
        ty = e["ty"]
        if ty == "start":
            tasks[e["k"]]["s"] = e["t"]; tasks[e["k"]]["w"] = e["w"]
        elif ty == "end":
            tasks[e["k"]]["e"] = e["t"]
        elif ty == "steal":
            steals.append(e)
            for k in e["ks"]:
                tasks[k]["stolen"] = True
        elif ty == "resize":
            resizes.append(e)
    fig, ax = plt.subplots(figsize=(13, 0.45 * n + 1.8))
    for t in tasks.values():
        if "s" not in t or "e" not in t:
            continue
        ax.barh(t["w"], (t["e"] - t["s"]) / 1000, left=t["s"] / 1000, height=0.7,
                color=KIND_COL[t["kind"]], edgecolor="black" if t.get("stolen") else "none", lw=0.6)
    for e in steals:
        ax.annotate("", xy=(e["t"] / 1000, e["w"]), xytext=(e["t"] / 1000, e["o"]),
                    arrowprops=dict(arrowstyle="->", color="#6a4ce2", lw=0.8))
    for e in resizes:
        ax.axvline(e["t"] / 1000, color="#666", ls=":", lw=0.8)
        ax.text(e["t"] / 1000 + 2, -0.42, f'{int(e["a"])}→{int(e["b"])}', fontsize=7, color="#444")
    ax.set_yticks(range(n), [f"W{i}" for i in range(n)])
    ax.set_ylim(n - 0.5, -0.6)
    ax.set_xlabel("time (ms)")
    handles = [plt.Rectangle((0, 0), 1, 1, color=c) for c in KIND_COL]
    ax.legend(handles, KINDS, frameon=False, ncol=4, fontsize=8, loc="upper center", bbox_to_anchor=(0.5, -0.12 - 0.3 / n))
    ax.set_title(f'{d["meta"]["modeLabel"]} · {d["meta"]["scenarioLabel"]}\nblack outline = stolen task · '
                 f'arrows = steals (victim → thief) · dotted lines = pool resize (from→to)', fontsize=9, loc="left")
    outp = os.path.splitext(path)[0] + "_gantt.png"
    fig.savefig(outp, bbox_inches="tight")
    print("wrote", outp)


if __name__ == "__main__":
    if len(sys.argv) >= 3 and sys.argv[1] == "--trace":
        trace(sys.argv[2])
    elif len(sys.argv) == 2:
        bench(sys.argv[1])
    else:
        print(__doc__)
