package com.onedrivesync.plan;

import java.time.LocalDateTime;
import java.util.List;

/**
 * The result of {@code plan}. The key-derivation parameters are not secret; they are kept so that
 * {@code apply} can use the same salt when the remote folder was empty at planning time.
 */
public record SyncPlan(String localRoot, String remotePath, LocalDateTime created, List<String> excludes,
                       int kdfIterations, byte[] kdfSalt, byte[] check,
                       List<Action> actions, List<String> warnings) {

    public long count(Action.Type type) {
        return actions.stream().filter(a -> a.type() == type).count();
    }

    public boolean isEmpty() {
        return actions.isEmpty();
    }
}
