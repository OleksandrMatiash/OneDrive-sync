package com.onedrivesync.exec;

import com.onedrivesync.CancellationToken;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Consumer;

/**
 * Runs jobs on a fixed number of worker threads with two lanes. The first {@code bigWorkers} workers take
 * big jobs first and help with the small ones when no big job is left; the other workers take small jobs
 * only. So at most {@code bigWorkers} big jobs run at the same time, and small jobs never wait behind them.
 * <p>
 * Jobs are started in queue order. Once the token asks to stop, jobs that have not started are handed to
 * {@link Job#skip()} instead of being run. On an abort the token interrupts the workers, which ends the
 * jobs that are running.
 */
public final class LaneRunner {

    public interface Job {
        /** Does the work. Expected to handle its own errors; a thrown exception goes to the crash handler. */
        void run() throws Exception;

        /** Called instead of {@link #run()} when a stop was requested before the job started. */
        void skip();
    }

    private LaneRunner() {
    }

    /**
     * Runs all jobs and returns when every one has run or been skipped.
     *
     * @param big       jobs for the big lane, in the order they should start (may be empty)
     * @param small     jobs for everybody
     * @param onCrash   receives an exception that escaped from {@link Job#run()}
     */
    public static void run(int threads, int bigWorkers, List<? extends Job> big, List<? extends Job> small,
                           CancellationToken token, Consumer<Throwable> onCrash) {
        if (big.isEmpty() && small.isEmpty()) {
            return;
        }
        int workers = Math.max(1, threads);
        int bigLane = bigWorkers <= 0 || big.isEmpty() ? 0 : Math.min(bigWorkers, workers);
        // with no small workers left the big workers must handle the small queue as well (they do anyway)
        if (bigLane == 0 && !big.isEmpty()) {
            // no big lane configured: everything is simply shared
            List<Job> all = new ArrayList<>(big);
            all.addAll(small);
            runShared(workers, all, token, onCrash);
            return;
        }
        Queue<Job> bigQueue = new ConcurrentLinkedQueue<>(big);
        Queue<Job> smallQueue = new ConcurrentLinkedQueue<>(small);
        List<Thread> threadList = new ArrayList<>();
        for (int i = 0; i < workers; i++) {
            boolean takesBig = i < bigLane;
            Thread t = new Thread(() -> work(takesBig ? bigQueue : null, smallQueue, token, onCrash),
                    "transfer-" + (takesBig ? "big-" : "small-") + i);
            t.setDaemon(true);
            threadList.add(t);
        }
        start(threadList, token);
        join(threadList, token);
        // anything still queued (all workers interrupted, or none could take it) counts as skipped
        drainSkipped(bigQueue);
        drainSkipped(smallQueue);
    }

    private static void runShared(int workers, List<Job> all, CancellationToken token, Consumer<Throwable> onCrash) {
        Queue<Job> queue = new ConcurrentLinkedQueue<>(all);
        List<Thread> threadList = new ArrayList<>();
        for (int i = 0; i < workers; i++) {
            Thread t = new Thread(() -> work(null, queue, token, onCrash), "transfer-" + i);
            t.setDaemon(true);
            threadList.add(t);
        }
        start(threadList, token);
        join(threadList, token);
        drainSkipped(queue);
    }

    private static void start(List<Thread> threads, CancellationToken token) {
        for (Thread t : threads) {
            token.track(t);
            t.start();
        }
    }

    private static void join(List<Thread> threads, CancellationToken token) {
        boolean interrupted = false;
        for (Thread t : threads) {
            while (true) {
                try {
                    t.join();
                    break;
                } catch (InterruptedException e) {
                    // the caller itself was interrupted: treat it as an abort and keep waiting for the workers
                    interrupted = true;
                    token.abort();
                }
            }
            token.untrack(t);
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static void work(Queue<Job> bigQueue, Queue<Job> smallQueue, CancellationToken token,
                             Consumer<Throwable> onCrash) {
        while (true) {
            Job job = bigQueue != null ? bigQueue.poll() : null;
            if (job == null) {
                job = smallQueue.poll();
            }
            if (job == null) {
                return;
            }
            if (token.isCancelled()) {
                job.skip();
                continue;
            }
            try {
                job.run();
            } catch (Throwable e) {
                onCrash.accept(e);
            }
        }
    }

    private static void drainSkipped(Queue<Job> queue) {
        Job job;
        while ((job = queue.poll()) != null) {
            job.skip();
        }
    }
}
