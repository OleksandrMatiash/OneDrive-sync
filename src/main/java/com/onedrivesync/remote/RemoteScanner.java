package com.onedrivesync.remote;

import com.onedrivesync.ProgressListener;
import com.onedrivesync.local.ExcludeMatcher;
import com.onedrivesync.model.Entries;
import com.onedrivesync.model.Entries.FileEntry;
import com.onedrivesync.model.NameCodec;
import com.onedrivesync.remote.RemoteStore.Item;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Lists the remote tree and decodes it into {@code lower-cased path -> FileEntry}. */
public final class RemoteScanner {

    /** Name of the recovery tool that the app stores unencrypted in the sync root. */
    public static final String RECOVER_FILE = "Recover.java";

    /**
     * @param files       decoded files by lower-cased path
     * @param folders     decoded folder paths (original case), excluding the root and excluded folders
     * @param keepFolders lower-cased decoded folders that hold excluded or unrecognised items and so
     *                    must never be removed
     * @param ignored     remote paths that are not part of the encrypted tree
     * @param fileItems   the remote item of each file, by lower-cased decoded path
     * @param folderItems the remote item of each folder in {@code folders}, by lower-cased decoded path
     */
    public record Snapshot(Map<String, FileEntry> files, Set<String> folders, Set<String> keepFolders,
                           List<String> ignored, Map<String, Item> fileItems, Map<String, Item> folderItems) {

        /** Without the remote handles (enough for diffing). */
        public Snapshot(Map<String, FileEntry> files, Set<String> folders, Set<String> keepFolders,
                        List<String> ignored) {
            this(files, folders, keepFolders, ignored, Map.of(), Map.of());
        }
    }

    private final NameCodecProvider codecs;
    private final ExcludeMatcher excludes;
    private final ProgressListener listener;

    /** Supplies the codec lazily: the name key is only known after the header has been read. */
    public interface NameCodecProvider {
        NameCodec codec() throws IOException;
    }

    public RemoteScanner(NameCodecProvider codecs, ExcludeMatcher excludes, ProgressListener listener) {
        this.codecs = codecs;
        this.excludes = excludes;
        this.listener = listener;
    }

    /** Finds any one file that looks like encrypted data, without needing any key. */
    public static Item findFirstFile(List<Item> items) {
        for (Item it : items) {
            if (!it.folder() && !isIgnoredAtRoot(it) && com.onedrivesync.model.RemoteName.parse(it.name()).isPresent()) {
                return it;
            }
        }
        return null;
    }

    private static boolean isIgnoredAtRoot(Item it) {
        return it.path().equalsIgnoreCase(RECOVER_FILE);
    }

    public Snapshot decode(List<Item> items) throws IOException {
        NameCodec codec = codecs.codec();
        Map<String, FileEntry> files = new LinkedHashMap<>();
        Set<String> folders = new LinkedHashSet<>();
        Set<String> keep = new LinkedHashSet<>();
        List<String> ignored = new ArrayList<>();
        Map<String, Item> fileItems = new LinkedHashMap<>();
        Map<String, Item> folderItems = new LinkedHashMap<>();
        for (Item it : items) {
            if (isIgnoredAtRoot(it)) {
                continue;
            }
            if (it.folder()) {
                String decoded = codec.decodeFolderPath(it.path());
                if (excludes.isExcluded(decoded, true)) {
                    addWithAncestors(keep, decoded);
                } else {
                    folders.add(decoded);
                    folderItems.put(Entries.key(decoded), it);
                }
                continue;
            }
            int slash = it.path().lastIndexOf('/');
            String dir = slash < 0 ? "" : codec.decodeFolderPath(it.path().substring(0, slash));
            var file = codec.decodeFileName(it.name());
            if (file.isEmpty()) {
                ignored.add(it.path());
                listener.warn("Ignoring unrecognised remote file: " + it.path());
                addWithAncestors(keep, dir);
                continue;
            }
            String path = dir.isEmpty() ? file.get().name() : dir + "/" + file.get().name();
            if (excludes.isExcluded(path, false)) {
                addWithAncestors(keep, dir);
                continue;
            }
            fileItems.put(Entries.key(path), it);
            FileEntry prev = files.put(Entries.key(path),
                    new FileEntry(path, file.get().size(), file.get().stamp(), file.get().hash()));
            if (prev != null) {
                listener.warn("Remote has two versions of the same file: " + path
                        + " (an earlier interrupted update?)");
            }
        }
        return new Snapshot(files, folders, keep, ignored, fileItems, folderItems);
    }

    private static void addWithAncestors(Set<String> keep, String folderPath) {
        String p = folderPath;
        while (!p.isEmpty()) {
            keep.add(Entries.key(p));
            int slash = p.lastIndexOf('/');
            p = slash < 0 ? "" : p.substring(0, slash);
        }
    }
}
