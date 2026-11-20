package com.onedrivesync.plan;

import com.onedrivesync.model.Entries;
import com.onedrivesync.model.Entries.FileEntry;
import com.onedrivesync.plan.Action.Delete;
import com.onedrivesync.plan.Action.DeleteFolder;
import com.onedrivesync.plan.Action.Move;
import com.onedrivesync.plan.Action.Update;
import com.onedrivesync.plan.Action.Upload;
import com.onedrivesync.remote.RemoteScanner;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Computes the actions that make the remote tree match the local one (ARCHITECTURE.md section 8). */
public final class Differ {

    /** Files smaller than this are never treated as moves: too many would look identical. */
    static final long MIN_MOVE_SIZE = 1024;

    private Differ() {
    }

    public static List<Action> diff(Map<String, FileEntry> local, RemoteScanner.Snapshot remote) {
        Map<String, FileEntry> remoteFiles = remote.files();
        List<Action> actions = new ArrayList<>();
        List<FileEntry> uploads = new ArrayList<>();
        List<FileEntry> deletes = new ArrayList<>();

        // 1 + 2: compare both sides
        for (Map.Entry<String, FileEntry> e : local.entrySet()) {
            FileEntry l = e.getValue();
            FileEntry r = remoteFiles.get(e.getKey());
            if (r == null) {
                uploads.add(l);
            } else if (l.size() != r.size() || !l.stamp().equals(r.stamp())) {
                actions.add(new Update(l.path(), l.size(), r.stamp(), l.stamp()));
            }
        }
        for (Map.Entry<String, FileEntry> e : remoteFiles.entrySet()) {
            if (!local.containsKey(e.getKey())) {
                deletes.add(e.getValue());
            }
        }

        // 3: moves = a unique delete candidate and a unique upload candidate with equal (size, stamp, extension)
        Map<String, List<FileEntry>> deleteBySig = bySignature(deletes);
        Map<String, List<FileEntry>> uploadBySig = bySignature(uploads);
        Set<String> movedFrom = new HashSet<>();
        Set<String> movedTo = new HashSet<>();
        List<Move> moves = new ArrayList<>();
        for (Map.Entry<String, List<FileEntry>> e : deleteBySig.entrySet()) {
            List<FileEntry> ups = uploadBySig.get(e.getKey());
            FileEntry from = e.getValue().get(0);
            if (ups != null && e.getValue().size() == 1 && ups.size() == 1 && from.size() >= MIN_MOVE_SIZE) {
                FileEntry to = ups.get(0);
                moves.add(new Move(from.path(), to.path(), from.size(), from.stamp()));
                movedFrom.add(Entries.key(from.path()));
                movedTo.add(Entries.key(to.path()));
            }
        }
        actions.addAll(moves);
        List<FileEntry> realUploads = uploads.stream().filter(u -> !movedTo.contains(Entries.key(u.path()))).toList();
        List<FileEntry> realDeletes = deletes.stream().filter(d -> !movedFrom.contains(Entries.key(d.path()))).toList();
        for (FileEntry u : realUploads) {
            actions.add(new Upload(u.path(), u.size(), u.stamp()));
        }

        // 4: collapse deletes into folder deletes where a folder ends up with no files at all
        Set<String> alive = new HashSet<>();
        Set<String> deletedKeys = new HashSet<>();
        realDeletes.forEach(d -> deletedKeys.add(Entries.key(d.path())));
        for (Map.Entry<String, FileEntry> e : remoteFiles.entrySet()) {
            if (!deletedKeys.contains(e.getKey()) && !movedFrom.contains(e.getKey())) {
                addAncestors(alive, e.getValue().path());
            }
        }
        realUploads.forEach(u -> addAncestors(alive, u.path()));
        moves.forEach(m -> addAncestors(alive, m.to()));
        alive.addAll(remote.keepFolders());

        Set<String> removable = new HashSet<>();
        for (String folder : remote.folders()) {
            if (!alive.contains(Entries.key(folder))) {
                removable.add(Entries.key(folder));
            }
        }
        List<FileEntry> looseDeletes = new ArrayList<>();
        Map<String, List<FileEntry>> filesInFolder = new HashMap<>();
        for (String folder : remote.folders()) {
            String key = Entries.key(folder);
            if (removable.contains(key) && !parentRemovable(key, removable)) {
                filesInFolder.put(key, new ArrayList<>());
            }
        }
        for (FileEntry d : realDeletes) {
            String top = topRemovableAncestor(Entries.key(d.path()), filesInFolder.keySet());
            if (top == null) {
                looseDeletes.add(d);
            } else {
                filesInFolder.get(top).add(d);
            }
        }
        for (String folder : remote.folders()) {
            List<FileEntry> inside = filesInFolder.get(Entries.key(folder));
            if (inside != null) {
                inside.sort(Comparator.comparing(f -> f.path().toLowerCase()));
                actions.add(new DeleteFolder(folder, inside.stream().mapToLong(FileEntry::size).sum(),
                        inside.stream().map(FileEntry::path).toList()));
            }
        }
        for (FileEntry d : looseDeletes) {
            actions.add(new Delete(d.path(), d.size()));
        }

        actions.sort(Comparator.comparing((Action a) -> a.type())
                .thenComparing(a -> a.path().toLowerCase()));
        return actions;
    }

    private static Map<String, List<FileEntry>> bySignature(List<FileEntry> files) {
        Map<String, List<FileEntry>> map = new HashMap<>();
        for (FileEntry f : files) {
            map.computeIfAbsent(f.size() + "|" + f.stamp() + "|" + f.extension(), k -> new ArrayList<>()).add(f);
        }
        return map;
    }

    private static void addAncestors(Set<String> set, String filePath) {
        int slash = filePath.lastIndexOf('/');
        while (slash > 0) {
            filePath = filePath.substring(0, slash);
            set.add(Entries.key(filePath));
            slash = filePath.lastIndexOf('/');
        }
    }

    private static boolean parentRemovable(String folderKey, Set<String> removable) {
        int slash = folderKey.lastIndexOf('/');
        return slash > 0 && removable.contains(folderKey.substring(0, slash));
    }

    /** The folder in {@code tops} that is an ancestor of the file, or null. */
    private static String topRemovableAncestor(String fileKey, Set<String> tops) {
        int slash = fileKey.lastIndexOf('/');
        while (slash > 0) {
            String parent = fileKey.substring(0, slash);
            if (tops.contains(parent)) {
                return parent;
            }
            slash = parent.lastIndexOf('/');
        }
        return null;
    }
}
