package com.onedrivesync.plan;

import java.util.List;
import java.util.Set;

/**
 * @param excludes glob patterns (see {@code ExcludeMatcher})
 * @param noDelete drop all delete actions from the plan
 * @param only     keep only these action types; {@code null} or empty means all
 * @param hash     compare content hashes of local files (reads every local file that exists on both sides);
 *                 off by default
 */
public record PlanOptions(List<String> excludes, boolean noDelete, Set<Action.Type> only, boolean hash) {

    public PlanOptions(List<String> excludes, boolean noDelete, Set<Action.Type> only) {
        this(excludes, noDelete, only, false);
    }

    public static PlanOptions defaults() {
        return new PlanOptions(List.of(), false, null, false);
    }

    public boolean allows(Action.Type type) {
        if (noDelete && type == Action.Type.DELETE) {
            return false;
        }
        return only == null || only.isEmpty() || only.contains(type);
    }
}
