package com.onedrivesync.exec;

/**
 * How transfers are spread over threads. There are two lanes: a few threads reserved for big files, so one
 * huge upload never blocks the many small ones, and the rest for small files.
 *
 * @param threads           total number of parallel workers (1 to 16)
 * @param bigThreads        how many of them take big files first (0 = no separate lane)
 * @param bigThresholdBytes files of at least this plain size are "big"
 */
public record TransferOptions(int threads, int bigThreads, long bigThresholdBytes) {

    public static final int DEFAULT_THREADS = 4;
    public static final int DEFAULT_BIG_THREADS = 2;
    public static final long DEFAULT_BIG_THRESHOLD_BYTES = 100L * 1024 * 1024;

    public TransferOptions {
        threads = Math.max(1, threads);
        // at least one worker must stay for small files
        bigThreads = Math.max(0, Math.min(bigThreads, threads - 1));
        bigThresholdBytes = Math.max(1, bigThresholdBytes);
    }

    public static TransferOptions defaults() {
        return new TransferOptions(DEFAULT_THREADS, DEFAULT_BIG_THREADS, DEFAULT_BIG_THRESHOLD_BYTES);
    }

    public static TransferOptions withThreads(int threads) {
        return new TransferOptions(threads, DEFAULT_BIG_THREADS, DEFAULT_BIG_THRESHOLD_BYTES);
    }

    /** Workers that never take big files. */
    public int smallThreads() {
        return threads - bigThreads;
    }

    public boolean isBig(long size) {
        return bigThreads > 0 && size >= bigThresholdBytes;
    }
}
