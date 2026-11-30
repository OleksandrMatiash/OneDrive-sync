package com.onedrivesync.plan;

import java.util.List;
import java.util.Locale;

/**
 * A plan file read back by {@code apply}.
 *
 * @param hash    the plan compared content hashes, so {@code apply} must too
 * @param entries the action lines that are still active (not deleted or commented out)
 */
public record ParsedPlan(String localRoot, String remotePath, byte[] check, int kdfIterations, byte[] kdfSalt,
                         List<String> excludes, boolean hash, List<Entry> entries) {

    /**
     * One action line. {@code detail} is what must also match the fresh plan: the new timestamp of an
     * update or retime, the target path of a move, the file count of a folder delete, empty otherwise. The
     * path of a folder delete ends with '/'.
     */
    public record Entry(int line, Action.Type type, String path, String detail, String text) {

        /** Same kind of action on the same path, whatever the details. */
        public String identity() {
            return ParsedPlan.identity(type, path);
        }

        public String fullKey() {
            return identity() + "|" + detail.toLowerCase(Locale.ROOT);
        }
    }

    public static String identity(Action.Type type, String path) {
        return type + "|" + path.toLowerCase(Locale.ROOT);
    }

    /** The entry that a fresh action corresponds to, as it would appear in a plan file. */
    public static Entry entryOf(Action a) {
        if (a instanceof Action.Upload u) {
            return new Entry(0, u.type(), u.path(), "", "");
        } else if (a instanceof Action.Update u) {
            return new Entry(0, u.type(), u.path(), u.newStamp(), "");
        } else if (a instanceof Action.Retime r) {
            return new Entry(0, r.type(), r.path(), r.newStamp(), "");
        } else if (a instanceof Action.Move m) {
            return new Entry(0, m.type(), m.path(), m.to(), "");
        } else if (a instanceof Action.Delete d) {
            return new Entry(0, d.type(), d.path(), "", "");
        } else if (a instanceof Action.DeleteFolder f) {
            // the trailing slash keeps a folder delete apart from a file delete of the same name
            return new Entry(0, f.type(), f.path() + "/", String.valueOf(f.files().size()), "");
        }
        throw new IllegalArgumentException("Unknown action " + a);
    }
}
