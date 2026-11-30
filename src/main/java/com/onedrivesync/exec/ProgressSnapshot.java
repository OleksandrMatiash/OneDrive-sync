package com.onedrivesync.exec;

import java.util.List;

/**
 * An immutable view of a running transfer job.
 *
 * @param bytesDone     plain bytes of files that were sent so far (a file in flight counts its sent part)
 * @param bytesTotal    plain bytes to send in total (files that failed or were skipped are removed)
 * @param filesDone     uploaded or updated files that are completely on OneDrive
 * @param filesTotal    files to upload or update
 * @param otherDone     finished moves, renames and deletes
 * @param otherTotal    moves, renames and deletes to do
 * @param failed        actions that failed
 * @param skipped       actions that were not run (changed since the scan, stop requested, ...)
 * @param bytesPerSecond smoothed transfer speed
 * @param etaSeconds    estimated seconds to go, or -1 while it cannot be estimated yet
 * @param elapsedSeconds seconds since the job started
 * @param active        transfers that are running now
 * @param stopping      a graceful stop was requested (running transfers still finish)
 * @param aborting      an abort was requested
 */
public record ProgressSnapshot(long bytesDone, long bytesTotal, int filesDone, int filesTotal, int otherDone,
                               int otherTotal, int failed, int skipped, double bytesPerSecond, long etaSeconds,
                               long elapsedSeconds, List<Active> active, boolean stopping, boolean aborting) {

    /** One transfer in flight; {@code state} is "hashing" or "uploading" (or "downloading"). */
    public record Active(String path, long size, long sent, String state) {
    }

    /** Share of the bytes that are done, 0 to 100. Falls back to the item count when no bytes are involved. */
    public int percent() {
        if (bytesTotal > 0) {
            return (int) Math.min(100, bytesDone * 100 / bytesTotal);
        }
        int total = filesTotal + otherTotal;
        return total == 0 ? 100 : (int) Math.min(100, (long) (filesDone + otherDone) * 100 / total);
    }

    /** Bytes of the transfers that are running now and still have to be sent. */
    public long activeBytesLeft() {
        long left = 0;
        for (Active a : active) {
            left += Math.max(0, a.size() - a.sent());
        }
        return left;
    }
}
