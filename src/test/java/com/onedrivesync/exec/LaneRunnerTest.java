package com.onedrivesync.exec;

import com.onedrivesync.CancellationToken;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LaneRunnerTest {

    /** A job that records how many big and small jobs run at the same moment. */
    private static final class Probe {
        final AtomicInteger bigNow = new AtomicInteger();
        final AtomicInteger maxBig = new AtomicInteger();
        final AtomicInteger smallNow = new AtomicInteger();
        final AtomicInteger maxSmall = new AtomicInteger();
        final AtomicInteger ran = new AtomicInteger();
        final AtomicInteger skipped = new AtomicInteger();
        final List<String> names = Collections.synchronizedList(new ArrayList<>());

        LaneRunner.Job job(String name, boolean big, long millis) {
            return new LaneRunner.Job() {
                @Override
                public void run() throws Exception {
                    AtomicInteger now = big ? bigNow : smallNow;
                    AtomicInteger max = big ? maxBig : maxSmall;
                    int n = now.incrementAndGet();
                    max.accumulateAndGet(n, Math::max);
                    names.add(name);
                    try {
                        Thread.sleep(millis);
                    } finally {
                        now.decrementAndGet();
                        ran.incrementAndGet();
                    }
                }

                @Override
                public void skip() {
                    skipped.incrementAndGet();
                }
            };
        }
    }

    @Test
    void neverMoreBigJobsAtOnceThanBigWorkers() {
        Probe p = new Probe();
        List<LaneRunner.Job> big = new ArrayList<>();
        List<LaneRunner.Job> small = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            big.add(p.job("big" + i, true, 40));
        }
        for (int i = 0; i < 30; i++) {
            small.add(p.job("small" + i, false, 5));
        }

        LaneRunner.run(4, 1, big, small, new CancellationToken(), e -> { throw new AssertionError(e); });

        assertEquals(34, p.ran.get());
        assertEquals(1, p.maxBig.get(), "one big upload at a time");
        assertTrue(p.maxSmall.get() <= 3, "small jobs never use the big worker's slot while big work is queued");
    }

    @Test
    void bigWorkersHelpWithSmallJobsWhenNoBigJobIsLeft() {
        Probe p = new Probe();
        List<LaneRunner.Job> small = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            small.add(p.job("s" + i, false, 50));
        }

        LaneRunner.run(2, 1, List.of(), small, new CancellationToken(), e -> { throw new AssertionError(e); });

        assertEquals(8, p.ran.get());
        assertEquals(2, p.maxSmall.get(), "both workers process small jobs");
    }

    @Test
    void aSingleThreadStillRunsEverything() {
        Probe p = new Probe();
        LaneRunner.run(1, 1, List.of(p.job("b", true, 1)), List.of(p.job("s", false, 1)), new CancellationToken(),
                e -> { throw new AssertionError(e); });
        assertEquals(2, p.ran.get());
    }

    @Test
    void aStopRequestSkipsJobsThatHaveNotStartedAndLetsRunningOnesFinish() throws Exception {
        Probe p = new Probe();
        CancellationToken token = new CancellationToken();
        List<LaneRunner.Job> small = new ArrayList<>();
        CountDownLatch started = new CountDownLatch(1);
        small.add(new LaneRunner.Job() {
            @Override
            public void run() throws Exception {
                started.countDown();
                Thread.sleep(300);
                p.ran.incrementAndGet();
            }

            @Override
            public void skip() {
                p.skipped.incrementAndGet();
            }
        });
        for (int i = 0; i < 5; i++) {
            small.add(p.job("later" + i, false, 1));
        }
        Thread stopper = new Thread(() -> {
            try {
                started.await();
            } catch (InterruptedException ignored) {
                return;
            }
            token.requestStop();
        });
        stopper.start();

        LaneRunner.run(1, 0, List.of(), small, token, e -> { throw new AssertionError(e); });
        stopper.join();

        assertEquals(1, p.ran.get(), "the running job finished");
        assertEquals(5, p.skipped.get(), "the queued jobs were skipped");
    }

    @Test
    void anAbortInterruptsRunningJobs() throws Exception {
        CancellationToken token = new CancellationToken();
        AtomicInteger interrupted = new AtomicInteger();
        CountDownLatch started = new CountDownLatch(2);
        List<LaneRunner.Job> jobs = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            jobs.add(new LaneRunner.Job() {
                @Override
                public void run() throws Exception {
                    started.countDown();
                    try {
                        Thread.sleep(30_000);
                    } catch (InterruptedException e) {
                        interrupted.incrementAndGet();
                    }
                }

                @Override
                public void skip() {
                }
            });
        }
        Thread stopper = new Thread(() -> {
            try {
                started.await();
            } catch (InterruptedException ignored) {
                return;
            }
            token.requestStop();
            token.requestStop(); // the second request aborts
        });
        stopper.start();

        long t0 = System.nanoTime();
        LaneRunner.run(2, 0, List.of(), jobs, token, e -> { throw new AssertionError(e); });
        stopper.join();

        assertEquals(2, interrupted.get());
        assertTrue(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - t0) < 10, "the abort was immediate");
        assertTrue(token.isAborting());
    }

    @Test
    void optionsKeepAtLeastOneSmallWorker() {
        TransferOptions o = new TransferOptions(4, 9, 100);
        assertEquals(3, o.bigThreads());
        assertEquals(1, o.smallThreads());
        assertEquals(1, new TransferOptions(1, 1, 100).smallThreads() + new TransferOptions(1, 1, 100).bigThreads());
        assertTrue(!new TransferOptions(4, 0, 100).isBig(1_000_000), "no big lane, no big files");
    }
}
