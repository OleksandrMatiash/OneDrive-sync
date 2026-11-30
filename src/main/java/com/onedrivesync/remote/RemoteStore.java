package com.onedrivesync.remote;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.function.LongConsumer;

/**
 * Access to the remote side. Implementations: Microsoft Graph and a local folder (for offline tests).
 * Folders are addressed by path from the drive root; files and folders that already exist by the
 * {@link Item#id() id} returned from a listing or {@link #ensureFolder}.
 */
public interface RemoteStore {

    /**
     * One item below the remote root.
     *
     * @param path   '/'-separated path relative to the remote root, still encoded
     * @param folder true for a folder
     * @param size   stored size in bytes (0 for folders)
     * @param id     store-specific handle used to read or change the item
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

    /** Streams the whole stored content of a file. The caller must close the stream. */
    InputStream openRead(Item file) throws IOException;

    /** Creates the folder and any missing parents; returns the folder's id. Safe to call repeatedly. */
    String ensureFolder(String remotePath) throws IOException;

    /**
     * Creates a new file in a folder from exactly {@code size} bytes of {@code data}. Fails if a file
     * of that name exists. Nothing is visible until the whole content has arrived.
     */
    default void createFile(String folderId, String name, long size, InputStream data) throws IOException {
        createFile(folderId, name, size, data, n -> { });
    }

    /**
     * Like {@link #createFile(String, String, long, InputStream)}; {@code onBytes} is told how many stored
     * bytes have reached the other side (called after each fragment that was accepted, not when read).
     */
    void createFile(String folderId, String name, long size, InputStream data, LongConsumer onBytes)
            throws IOException;

    /** Replaces the content of an existing file (its id stays the same). */
    default void replaceContent(Item file, long size, InputStream data) throws IOException {
        replaceContent(file, size, data, n -> { });
    }

    void replaceContent(Item file, long size, InputStream data, LongConsumer onBytes) throws IOException;

    /** Renames a file or folder in place. */
    void rename(Item item, String newName) throws IOException;

    /** Moves a file into another folder and gives it a new name, in one step. */
    void moveAndRename(Item file, String destFolderId, String newName) throws IOException;

    /** Deletes a file or a whole folder (OneDrive keeps it in the recycle bin). A missing item is not an error. */
    void delete(Item item) throws IOException;
}
