package com.onedrivesync.exec;

import java.util.List;

/**
 * Outcome of {@code apply} or {@code restore}.
 *
 * @param done          actions that completed
 * @param skipped       actions that were not run (a file changed since the scan, a stop was requested, ...)
 * @param failures      one message per failed action
 * @param bytesUploaded plain (unencrypted) bytes of the files that were uploaded or updated
 * @param cancelled     the run was stopped or aborted before all actions had been started
 * @param aborted       transfers that were cut off by a forced abort (they are not failures and not "done")
 */
public record ExecutionResult(int done, int skipped, List<String> failures, long bytesUploaded, boolean cancelled,
                              int aborted) {

    public ExecutionResult(int done, int skipped, List<String> failures, long bytesUploaded, boolean cancelled) {
        this(done, skipped, failures, bytesUploaded, cancelled, 0);
    }

    public boolean success() {
        return failures.isEmpty() && !cancelled;
    }
}
