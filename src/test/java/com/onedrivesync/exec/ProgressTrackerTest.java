package com.onedrivesync.exec;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProgressTrackerTest {

    private static final long SEC = 1_000_000_000L;

    @Test
    void aFileCountsAsDoneOnlyWhenItIsFinished() {
        ProgressTracker p = new ProgressTracker(1000, 2, 0);
        ProgressTracker.Transfer t = p.begin("a", 600, "uploading");
        t.sentUpTo(599);

        ProgressSnapshot s = p.snapshot();
        assertEquals(0, s.filesDone());
        assertEquals(599, s.bytesDone());
        assertEquals(1, s.active().size());

        t.finish();
        s = p.snapshot();
        assertEquals(1, s.filesDone());
        assertEquals(600, s.bytesDone());
        assertTrue(s.active().isEmpty());
    }

    @Test
    void aFailedFileGivesItsBytesBackAndLeavesTheTotals() {
        ProgressTracker p = new ProgressTracker(1000, 2, 0);
        ProgressTracker.Transfer t = p.begin("a", 600, "uploading");
        t.sentUpTo(500);
        t.fail();

        ProgressSnapshot s = p.snapshot();
        assertEquals(0, s.bytesDone());
        assertEquals(400, s.bytesTotal());
        assertEquals(1, s.filesTotal());
        assertEquals(1, s.failed());
        assertEquals(0, s.filesDone());
    }

    @Test
    void aSkippedFileLeavesTheTotalsAndLateByteReportsAreIgnored() {
        ProgressTracker p = new ProgressTracker(1000, 2, 0);
        ProgressTracker.Transfer t = p.begin("a", 600, "hashing");
        t.skip();
        t.sent(100); // after the end: ignored
        t.finish();  // a second end is ignored too

        ProgressSnapshot s = p.snapshot();
        assertEquals(0, s.bytesDone());
        assertEquals(400, s.bytesTotal());
        assertEquals(1, s.skipped());
        assertEquals(0, s.filesDone());
    }

    @Test
    void percentFollowsBytesAndFallsBackToCounts() {
        ProgressTracker p = new ProgressTracker(200, 2, 0);
        p.begin("a", 100, "uploading").finish();
        assertEquals(50, p.snapshot().percent());

        ProgressTracker q = new ProgressTracker(0, 0, 2);
        q.otherDone();
        assertEquals(50, q.snapshot().percent());
    }

    @Test
    void etaIsUnknownDuringWarmUpThenFollowsTheSmoothedSpeed() {
        AtomicLong clock = new AtomicLong();
        ProgressTracker p = new ProgressTracker(10_000, 10, 0, clock::get);

        clock.addAndGet(2 * SEC);
        for (int i = 0; i < 2; i++) {
            p.begin("f" + i, 1000, "uploading").finish(); // 1000 B/s
        }
        assertEquals(-1, p.tick().etaSeconds(), "no ETA in the first ten seconds");

        for (int i = 0; i < 5; i++) {
            clock.addAndGet(2 * SEC);
            p.begin("g" + i, 1000, "uploading").finish();
            // 500 B/s and 0.5 files/s
            p.tick();
        }
        ProgressSnapshot s = p.tick();
        assertTrue(s.etaSeconds() > 0, "an ETA is shown after warm-up");
        assertTrue(s.bytesPerSecond() > 0);
        assertEquals(7, s.filesDone());
    }

    @Test
    void manySmallFilesAreLimitedByTheFileRateNotTheByteRate() {
        AtomicLong clock = new AtomicLong();
        // 1000 tiny files of 1 byte plus one huge: bytes look nearly finished, files are not
        ProgressTracker p = new ProgressTracker(1_000_000, 1000, 0, clock::get);
        for (int round = 0; round < 6; round++) {
            clock.addAndGet(2 * SEC);
            for (int i = 0; i < 2; i++) {
                p.begin("x" + round + "_" + i, 400_000L / 12, "uploading").finish();
            }
            p.tick();
        }
        ProgressSnapshot s = p.tick();
        // bytes: ~400 KB of 1 MB done in 12 s -> about 18 s left; files: 12 of 1000 in 12 s -> over 900 s left
        assertTrue(s.etaSeconds() > 500, "ETA must reflect the remaining file count, was " + s.etaSeconds());
    }
}
