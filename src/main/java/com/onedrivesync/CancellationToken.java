package com.onedrivesync;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lets the caller stop a running {@code apply} or {@code restore}. Two levels, each reached by asking again:
 * <ol>
 *   <li><b>STOPPING</b> (graceful): nothing new is started, transfers already running finish.</li>
 *   <li><b>ABORTING</b> (force): the worker threads are interrupted, so running transfers end at once. A
 *       half-transferred file is never visible under its final name, so nothing needs cleaning up.</li>
 * </ol>
 */
public final class CancellationToken {

    public enum State { RUNNING, STOPPING, ABORTING }

    private volatile State state = State.RUNNING;
    private final Set<Thread> workers = ConcurrentHashMap.newKeySet();

    /** Escalates one level: RUNNING to STOPPING, STOPPING to ABORTING. Returns the new state. */
    public synchronized State requestStop() {
        if (state == State.RUNNING) {
            state = State.STOPPING;
        } else if (state == State.STOPPING) {
            state = State.ABORTING;
            interruptWorkers();
        }
        return state;
    }

    /** Graceful stop only (no escalation). Kept for callers that just want "stop starting new work". */
    public synchronized void cancel() {
        if (state == State.RUNNING) {
            state = State.STOPPING;
        }
    }

    /** Goes straight to ABORTING. */
    public synchronized void abort() {
        state = State.ABORTING;
        interruptWorkers();
    }

    public State state() {
        return state;
    }

    /** True once a stop or an abort was requested. */
    public boolean isCancelled() {
        return state != State.RUNNING;
    }

    public boolean isStopping() {
        return state != State.RUNNING;
    }

    public boolean isAborting() {
        return state == State.ABORTING;
    }

    /** Registers a worker thread that is interrupted on abort. Pair with {@link #untrack}. */
    public void track(Thread worker) {
        workers.add(worker);
        if (state == State.ABORTING) {
            worker.interrupt();
        }
    }

    public void untrack(Thread worker) {
        workers.remove(worker);
    }

    private void interruptWorkers() {
        for (Thread t : workers) {
            t.interrupt();
        }
    }
}
