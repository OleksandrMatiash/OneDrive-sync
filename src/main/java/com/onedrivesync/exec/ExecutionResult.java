package com.onedrivesync.exec;

import java.util.List;

/**
 * Outcome of {@code apply}.
 *
 * @param done          actions that completed
 * @param skipped       actions that were not run (a file changed since the scan, cancellation, ...)
 * @param failures      one message per failed action
 * @param bytesUploaded plain (unencrypted) bytes of the files that were uploaded or updated
 * @param cancelled     the run was cancelled before all actions had been started
 */
public record ExecutionResult(int done, int skipped, List<String> failures, long bytesUploaded, boolean cancelled) {

    public boolean success() {
        return failures.isEmpty() && !cancelled;
    }
}
