package com.onedrivesync.model;

/** Small value types shared by scanners and the differ. */
public final class Entries {

    private Entries() {
    }

    /**
     * A file on one side, identified by its decoded relative path ('/' separated, original case).
     */
    public record FileEntry(String path, long size, String stamp) {
    }

    /** Lower-cased lookup key of a relative path (NTFS and OneDrive are case-insensitive). */
    public static String key(String path) {
        return path.toLowerCase(java.util.Locale.ROOT);
    }
}
