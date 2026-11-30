package com.onedrivesync.model;

/** Small value types shared by scanners and the differ. */
public final class Entries {

    private Entries() {
    }

    /**
     * A file on one side, identified by its decoded relative path ('/' separated, original case).
     *
     * @param stamp last modified time in UTC, see {@link Stamp}
     * @param hash  keyed content hash; known for remote files (it is in the name), empty for local files
     */
    public record FileEntry(String path, long size, String stamp, String hash) {

        /** A file whose content hash is not known. */
        public FileEntry(String path, long size, String stamp) {
            this(path, size, stamp, "");
        }
    }

    /** Lower-cased lookup key of a relative path (NTFS and OneDrive are both case-insensitive). */
    public static String key(String path) {
        return path.toLowerCase(java.util.Locale.ROOT);
    }
}
