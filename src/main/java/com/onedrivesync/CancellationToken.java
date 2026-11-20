package com.onedrivesync;

import java.util.concurrent.atomic.AtomicBoolean;

/** Lets the caller stop a running {@code apply}: actions that have not started are skipped. */
public final class CancellationToken {

    private final AtomicBoolean cancelled = new AtomicBoolean();

    public void cancel() {
        cancelled.set(true);
    }

    public boolean isCancelled() {
        return cancelled.get();
    }
}
