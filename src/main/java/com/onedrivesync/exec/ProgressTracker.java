package com.onedrivesync.exec;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Counters behind the progress display. Workers report into it; a ticker calls {@link #tick()} every
 * couple of seconds to get a {@link ProgressSnapshot} with a smoothed speed and an ETA.
 * <p>
 * A file counts as done only when {@link Transfer#finish()} is called, that is after its last byte has
 * arrived. Bytes of a file that fails or is skipped are taken back, so the totals always describe the work
 * that is still possible.
 */
public final class ProgressTracker {

    /** Weight of the newest sample in the smoothed speed (about the last ten seconds count). */
    private static final double ALPHA = 0.2;
    /** No ETA is shown before this much time has passed: the early speed is too noisy. */
    private static final long WARMUP_NANOS = 10_000_000_000L;

    private final LongSupplier nanos;
    private final long startNanos;

    private final AtomicLong bytesTotal = new AtomicLong();
    private final AtomicLong bytesDone = new AtomicLong();
    private final AtomicInteger filesTotal = new AtomicInteger();
    private final AtomicInteger filesDone = new AtomicInteger();
    private final AtomicInteger otherTotal = new AtomicInteger();
    private final AtomicInteger otherDone = new AtomicInteger();
    private final AtomicInteger failed = new AtomicInteger();
    private final AtomicInteger skipped = new AtomicInteger();
    private final Set<Transfer> active = ConcurrentHashMap.newKeySet();

    private volatile boolean stopping;
    private volatile boolean aborting;

    // smoothing state, touched only by tick()
    private long lastNanos;
    private long lastBytes;
    private int lastFiles;
    private double byteRate = -1;
    private double fileRate = -1;

    public ProgressTracker(long totalBytes, int totalFiles, int totalOther) {
        this(totalBytes, totalFiles, totalOther, System::nanoTime);
    }

    /** @param nanos time source; tests pass a fake clock */
    public ProgressTracker(long totalBytes, int totalFiles, int totalOther, LongSupplier nanos) {
        this.nanos = nanos;
        this.startNanos = nanos.getAsLong();
        this.lastNanos = startNanos;
        bytesTotal.set(totalBytes);
        filesTotal.set(totalFiles);
        otherTotal.set(totalOther);
    }

    /** One file being uploaded (or downloaded). Create it with {@link #begin}. */
    public final class Transfer {
        private final String path;
        private final long size;
        private final AtomicLong sent = new AtomicLong();
        private volatile String state;
        private volatile boolean closed;

        private Transfer(String path, long size, String state) {
            this.path = path;
            this.size = size;
            this.state = state;
        }

        public void state(String newState) {
            this.state = newState;
        }

        /** Reports plain bytes that have reached the other side. */
        public void sent(long plainBytes) {
            long add = Math.min(plainBytes, Math.max(0, size - sent.get()));
            if (add > 0 && !closed) {
                sent.addAndGet(add);
                bytesDone.addAndGet(add);
            }
        }

        /** Reports that the first {@code cumulativePlainBytes} plain bytes have reached the other side. */
        public void sentUpTo(long cumulativePlainBytes) {
            long add = Math.min(cumulativePlainBytes, size) - sent.get();
            if (add > 0) {
                sent(add);
            }
        }

        /** The whole file is on the other side: it counts as done. */
        public void finish() {
            if (close()) {
                // top up in case the store reported fewer bytes than the file has (small PUTs, empty files)
                bytesDone.addAndGet(size - sent.getAndSet(size));
                filesDone.incrementAndGet();
            }
        }

        /** The transfer failed: its bytes are taken back and it leaves the totals. */
        public void fail() {
            if (close()) {
                withdraw();
                failed.incrementAndGet();
            }
        }

        /** The transfer was not carried out (file changed, stop requested): it leaves the totals. */
        public void skip() {
            if (close()) {
                withdraw();
                skipped.incrementAndGet();
            }
        }

        private boolean close() {
            synchronized (this) {
                if (closed) {
                    return false;
                }
                closed = true;
            }
            active.remove(this);
            return true;
        }

        private void withdraw() {
            bytesDone.addAndGet(-sent.get());
            bytesTotal.addAndGet(-size);
            filesTotal.decrementAndGet();
        }
    }

    /** Registers a file transfer that starts now. */
    public Transfer begin(String path, long size, String state) {
        Transfer t = new Transfer(path, size, state);
        active.add(t);
        return t;
    }

    /** A queued upload or update that will not run at all (stop requested before it started). */
    public void skipTransfer(long size) {
        bytesTotal.addAndGet(-size);
        filesTotal.decrementAndGet();
        skipped.incrementAndGet();
    }

    public void otherDone() {
        otherDone.incrementAndGet();
    }

    public void otherFailed() {
        otherTotal.decrementAndGet();
        failed.incrementAndGet();
    }

    public void otherSkipped() {
        otherTotal.decrementAndGet();
        skipped.incrementAndGet();
    }

    public void stopping(boolean stopping, boolean aborting) {
        this.stopping = stopping;
        this.aborting = aborting;
    }

    /** Samples the speed and returns the current snapshot. Call from one thread (the ticker). */
    public synchronized ProgressSnapshot tick() {
        long now = nanos.getAsLong();
        long bytes = bytesDone.get();
        int files = filesDone.get();
        long dt = now - lastNanos;
        if (dt > 0) {
            double seconds = dt / 1e9;
            double bSample = Math.max(0, bytes - lastBytes) / seconds;
            double fSample = Math.max(0, files - lastFiles) / seconds;
            byteRate = byteRate < 0 ? bSample : ALPHA * bSample + (1 - ALPHA) * byteRate;
            fileRate = fileRate < 0 ? fSample : ALPHA * fSample + (1 - ALPHA) * fileRate;
            lastNanos = now;
            lastBytes = bytes;
            lastFiles = files;
        }
        return build(now);
    }

    /** The current state without sampling (no speed update). */
    public synchronized ProgressSnapshot snapshot() {
        return build(nanos.getAsLong());
    }

    private ProgressSnapshot build(long now) {
        long bTotal = Math.max(0, bytesTotal.get());
        long bDone = Math.min(Math.max(0, bytesDone.get()), bTotal);
        int fTotal = Math.max(0, filesTotal.get());
        int fDone = filesDone.get();
        long elapsedNanos = now - startNanos;

        long eta = -1;
        if (bTotal - bDone <= 0 && fTotal - fDone <= 0) {
            eta = 0; // nothing left, however short the run was
        } else if (elapsedNanos >= WARMUP_NANOS) {
            double byEta = byteRate > 0 ? (bTotal - bDone) / byteRate : -1;
            double fileEta = fileRate > 0 ? (fTotal - fDone) / fileRate : -1;
            // many small files are limited by per-file overhead, so the slower of the two estimates wins
            double best = Math.max(byEta, fileEta);
            if (best >= 0) {
                eta = (long) Math.ceil(best);
            }
        }

        List<ProgressSnapshot.Active> list = new ArrayList<>();
        for (Transfer t : active) {
            list.add(new ProgressSnapshot.Active(t.path, t.size, t.sent.get(), t.state));
        }
        list.sort((a, b) -> a.path().compareToIgnoreCase(b.path()));
        return new ProgressSnapshot(bDone, bTotal, fDone, fTotal, otherDone.get(), Math.max(0, otherTotal.get()),
                failed.get(), skipped.get(), Math.max(0, byteRate), eta, elapsedNanos / 1_000_000_000L,
                List.copyOf(list), stopping, aborting);
    }
}
