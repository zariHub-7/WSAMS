package os.sched.core;

/** Lifecycle / activity state of a worker slot. */
public enum WorkerState {
    /** Slot exists but its thread has never been created. */
    NOT_STARTED("not-started"),
    /** Active thread with nothing to run (searching for work or blocked waiting). */
    IDLE("idle"),
    /** Running a task. */
    EXECUTING("executing"),
    /** Active thread examining victims / moving tasks. */
    STEALING("stealing"),
    /** Thread alive but deactivated by the controller; blocked on a condition variable. */
    PARKED("parked"),
    /** Thread exited after being parked too long; will be re-created on demand. */
    RETIRED("retired");

    public final String id;

    WorkerState(String id) {
        this.id = id;
    }
}
