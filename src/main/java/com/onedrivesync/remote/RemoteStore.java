package com.onedrivesync.remote;

import java.io.IOException;
import java.util.List;

/**
 * Read access to the remote side. Implementations: Microsoft Graph and a local folder (for offline tests).
 * Write operations are added with the apply phase.
 */
public interface RemoteStore {

    /**
     * One item below the remote root.
     *
     * @param path   '/'-separated path relative to the remote root, still encoded
     * @param folder true for a folder
     * @param size   stored size in bytes (0 for folders)
     * @param id     store-specific handle used to read the item
     */
    record Item(String path, boolean folder, long size, String id) {

        public String name() {
            return path.substring(path.lastIndexOf('/') + 1);
        }
    }

    /** Lists everything below {@code remotePath} recursively; an absent folder yields an empty list. */
    List<Item> listRecursive(String remotePath) throws IOException;

    /** Reads up to {@code length} bytes starting at {@code start} from a file item. */
    byte[] readRange(Item file, long start, int length) throws IOException;
}
