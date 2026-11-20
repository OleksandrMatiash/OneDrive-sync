package com.onedrivesync.model;

/** Small value types shared by scanners and the differ. */
public final class Entries {

    private Entries() {
    }

    /**
     * A file on one side, identified by its decoded relative path ('/' separated, original case).
     */
    public record FileEntry(String path, long size, String stamp) {

        public String extension() {
            String name = path.substring(path.lastIndexOf('/') + 1);
            int dot = RemoteName.extensionDot(name);
            return dot < 0 ? "" : name.substring(dot).toLowerCase(java.util.Locale.ROOT);
        }
    }

    /** Lower-cased lookup key of a relative path (NTFS and OneDrive are case-insensitive). */
    public static String key(String path) {
        return path.toLowerCase(java.util.Locale.ROOT);
    }
}
