# Algorithms: pseudocode and flowcharts

Notation: all costs are **predicted** execution times in µs from `CostPredictor`, unless stated otherwise.

## 0. Execution-time prediction

```text
units(task)  = n³ (matrix) | n (primes) | n·log2 n (sort) | s² (image)
bucket(task) = floor(log2(units))

predict(task):
    if samples[kind][bucket] ≥ 3:  coef = coef[kind][bucket]       # learned for this size class
    else:                          coef = coef[kind]               # calibrated per-kind model
    return coef × units

observe(task, actual):                                             # called by the worker after execution
    ratio = actual / units
    coef[kind]         ← EWMA(coef[kind], ratio)          α = max(0.2, 1/(n+1))   (calibration = prior sample)
    coef[kind][bucket] ← EWMA(coef[kind][bucket], ratio)  α = max(0.2, 1/n)
    (each update is a lock-free compare-and-set loop on the double's bit pattern)
```

## 1. Worker loop (modes 4 and 5)

```text
loop until stop:
    if my_id ≥ activeTarget and my_deque is empty:
        park()                         # may return "retired" → thread exits
        continue
    task = my_deque.pop_front()        # oldest first (FIFO fairness)
    if task is null:
        task = steal_intelligent() if HYBRID else steal_random()
    if task is not null:
        execute(task); backoff = 50 µs
    else:
        idle_sleep(backoff); backoff = min(2·backoff, 2 ms)
```

```mermaid
flowchart TD
    A([loop]) --> B{"id ≥ activeTarget<br/>and own deque empty?"}
    B -- yes --> P["park(): wait on condition<br/>until reactivated"] --> P2{"parked longer than<br/>retireAfterMs?"}
    P2 -- "yes, deque empty" --> R([retire: thread exits])
    P2 -- "reactivated" --> A
    B -- no --> C{"pop own deque<br/>(front)"}
    C -- task --> E["execute: execCount++<br/>run kernel, time it<br/>predictor.observe()"] --> A
    C -- empty --> S{"mode?"}
    S -- hybrid --> I["intelligent steal<br/>(section 3)"]
    S -- random-steal --> RS["random steal:<br/>n−1 random probes,<br/>take 1 task"]
    I -- got tasks --> E
    RS -- got task --> E
    I -- nothing --> Z["idle sleep with backoff<br/>(no lost wake-up handshake)"] --> A
    RS -- nothing --> Z
```

## 2. Level 1: adaptive pool controller (modes 3 and 5)

Runs in the monitor thread every `tickMs` (default 2 ms).

```text
controller_tick(now):
    A        = activeTarget
    busy     = workers currently executing
    P        = pending task count
    W        = Σ predicted cost of pending tasks + Σ predicted remaining time of running tasks
    rate     = EWMA(predicted work submitted per unit time)            # incoming work, in "cores"
    idle     = EWMA((A − busy) / A)

    demand_backlog = W / scaleUpBacklog                 # workers needed to drain the backlog within the horizon
    demand_rate    = rate / targetUtilization           # workers needed to keep up with arrivals
    desired = ceil(max(demand_backlog, demand_rate, busy))
    desired = min(desired, busy + P)                    # never more workers than runnable work
    desired = clamp(desired, minWorkers, maxWorkers)    # maxWorkers defaults to the logical core count

    if desired > A and now − lastUp ≥ upCooldown:
        if (machine CPU − our CPU) > cpuGuard:  log "deferred: oversubscription"; return
        to = A + min(desired − A, maxStepUp)
        activeTarget = to
        for i in A … to−1:  activate(i)                 # signal parked thread, or create a thread
        explain("Workload increased above the scaling threshold …")
    else if desired < A and now − lastChange ≥ downCooldown and idle > scaleDownIdleFraction:
        to = A − min(A − desired, maxStepDown)
        activeTarget = to                               # workers ≥ to park once their deque is empty
        explain("Workload decreased …")
```

```mermaid
flowchart TD
    T([tick every 2 ms]) --> M["measure: A, busy, P,<br/>W = pending + running remainder,<br/>arrival rate, smoothed idle"]
    M --> D["desired = clamp(ceil(max(W/horizon,<br/>rate/targetUtil, busy)),<br/>min, min(max, busy+P))"]
    D --> U{desired > A?}
    U -- yes --> UC{"up-cooldown<br/>elapsed?"}
    UC -- no --> T
    UC -- yes --> G{"other processes'<br/>CPU > guard?"}
    G -- yes --> GL["defer and log reason"] --> T
    G -- no --> UP["activate min(desired−A, maxStepUp)<br/>parked → signal (reuse)<br/>retired/new → create thread"] --> T
    U -- no --> DN{"desired < A?"}
    DN -- no --> T
    DN -- yes --> DC{"down-cooldown elapsed<br/>and smoothed idle > threshold?"}
    DC -- no --> T
    DC -- yes --> PK["lower activeTarget by ≤ maxStepDown<br/>surplus workers park<br/>after draining their deque"] --> T
```

Anti-thrashing measures: separate up/down cooldowns, step limits, a smoothed idle fraction (not the instantaneous one), the `busy + P` cap, and the min/max limits.

## 3. Level 2: predictive, overhead-aware batch stealing (mode 5)

```text
steal_intelligent(thief):
    # 1. lock-free snapshot (hints only)
    for each worker v ≠ thief with pending(v) > 0:
        cand[v] = (pending, pendingCost, runningRemaining, orphaned = owner parked/retired)
    if no candidates: return null                       # not counted as an attempt

    # 2. intelligent victim selection
    ranked = sort cand by (orphaned first, then L_v = pendingCost + runningRemaining desc,
                           then pending desc); keep the top victimsPerAttempt

    for v in ranked:
        attempts++
        lock(v.deque)                                   # only lock held
            costs = predicted costs of v's newest ≤ maxBatch pending tasks
            plan  = PLAN(costs, v.pendingCost, v.runningRemaining, orphaned,
                         O_fixed = measured EWMA steal cost, O_task = 0.3 µs + migrationPenalty)
            if plan.accept: remove plan.k tasks from the back
        unlock(v.deque)
        if the deque emptied in the meantime:  failedEmpty++; continue
        if not plan.accept:                    rejected++; log reason (rate-limited); continue
        record STEAL event with before/after loads, benefit and overhead
        push the batch into the thief's own deque (separate lock)
        update O_fixed ← EWMA(measured duration of lock + plan + extract + push)
        return own_deque.pop_front()
    return null

PLAN(costs[1..m], pendingTotal, R, orphaned, O_fixed, O_task, maxBatch, gainFactor):
    L = R + pendingTotal                                # victim's estimated remaining workload
    if orphaned: accept all m (≤ maxBatch)              # nobody else will run them
    for k in 1..min(m, maxBatch):
        S_k = costs[1] + … + costs[k]                   # stolen work
        O_k = O_fixed + k·O_task                        # stealing overhead
        B_k = L − max(L − S_k, S_k + O_k)               # reduction of the pair's completion time
    k* = argmax B_k   (ties → smaller k)                # adaptive batch size
    accept iff B_k* > 0 and B_k* ≥ gainFactor · O_k*     # overhead-aware
```

Why this formula works: before the steal, the victim finishes its work at time L and the idle thief at 0, so the pair completes at L. After stealing k tasks, the victim finishes at L − S_k and the thief at S_k + O_k. B_k is how much earlier the later of the two finishes. The formula captures three properties:

* **Balance.** B_k grows until S_k ≈ (L − O_k)/2, then shrinks. That turning point is the best batch size.
* **The victim will get there soon.** Take one pending task c behind a running task with remaining time R. Then B = R − O when R < c + O, so the steal is accepted only if the victim's current task still has more than the overhead left to run.
* **Tiny tasks.** When S_k is around O_k, B_k ≤ O_k and the steal is rejected.

```mermaid
flowchart TD
    A([own deque empty]) --> B["snapshot all workers lock-free:<br/>pending, pending cost,<br/>running remainder, owner parked?"]
    B --> C{"any worker with<br/>pending tasks?"}
    C -- no --> Z([return: idle sleep])
    C -- yes --> D["rank: orphaned first,<br/>then highest L = pending + running"]
    D --> E["lock best remaining victim"]
    E --> F{"deque still<br/>non-empty?"}
    F -- no --> F2["failed (race) → next victim"] --> H
    F -- yes --> G["for k = 1..maxBatch:<br/>B_k = L − max(L−S_k, S_k+O_k)<br/>choose k* = argmax"]
    G --> I{"B_k* > 0 and<br/>B_k* ≥ gain·O_k*?"}
    I -- no --> J["unlock; rejected++<br/>log why (rate-limited)"] --> H{"more ranked<br/>victims?"}
    I -- yes --> K["remove k* newest tasks; unlock<br/>record STEAL (before/after, benefit, overhead)<br/>push into own deque; learn overhead"]
    K --> L([execute oldest stolen task])
    H -- yes --> E
    H -- no --> Z
```

## 4. Randomized stealing (mode 4, the baseline for Level 2)

```text
steal_random(thief):
    repeat n−1 times:
        v = uniformly random worker ≠ thief
        attempts++
        t = v.deque.pop_back()            # under v's lock
        if t: steals++; return t
        failedEmpty++
    return null
```

## 5. Completion and shutdown

```text
execute(task) … completed++  → if completed == expected: lock(doneLock); signalAll

shutdown():
    stop = true
    wake the central queue's consumers; signal every slot's condition (bump epoch)
    join every worker thread (5 s limit each) and the monitor
    report any thread that failed to stop (the tests assert there are none)
```

## 6. WSAMS (mode 6): analysis, selection, switching

```
every autoAnalysisMs on the monitor thread:
    m = analyzer.analyze(now)                 // volume, complexity, imbalance, fluctuation, overhead
    p = selector.classify(m, prevProfile)     // hysteresis thresholds → recommended strategy
    d = selector.decide(p, m, state, now)     // cooldown, confirmation, residence, stability, anti-thrash, cost/benefit
    if d.verdict == SWITCH:
        transitions.apply(state.current, d.to)    // strategy = d.to (volatile); wake idle workers if HYBRID
        state.switched(d.to, now, measuredCost)
    record events (when recording)

worker, own deque empty:
    switch stealKind():
        INTELLIGENT: original Level-2 stealing (section 3)
        BASIC:       take one task from an orphaned deque, or from the deque with the most tasks if it has ≥ 2

monitor tick:
    if mode is adaptive and poolResizing and resizingAllowed():   // resizingAllowed() = strategy != FIXED
        Level-1 controller tick (section 2)
```

Formulas, thresholds and flowcharts: [WSAMS.md](WSAMS.md).
