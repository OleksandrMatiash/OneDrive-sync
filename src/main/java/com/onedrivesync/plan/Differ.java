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
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Computes the actions that make the remote tree match the local one (ARCHITECTURE.md section 8).
 * <ol>
 *   <li>Files on both sides with a different size or timestamp: update.</li>
 *   <li>Files only local: upload. Files only remote: delete.</li>
 *   <li>A deleted and an uploaded file with the same size and timestamp, each the only one of its kind:
 *       move (so a renamed file or folder is not uploaded again).</li>
 *   <li>Remote folders left without any file: deleted, topmost folder only.</li>
 * </ol>
 */
public final class Differ {

    private Differ() {
    }

    public static List<Action> diff(Map<String, FileEntry> local, RemoteScanner.Snapshot remote) {
        List<Action> actions = new ArrayList<>();
        List<FileEntry> uploads = new ArrayList<>();
        List<FileEntry> deletes = new ArrayList<>();

        // 1 + 2
        for (FileEntry l : local.values()) {
            FileEntry r = remote.files().get(Entries.key(l.path()));
            if (r == null) {
                uploads.add(l);
            } else if (l.size() != r.size() || !l.stamp().equals(r.stamp())) {
                actions.add(new Update(l.path(), l.size(), r.stamp(), l.stamp()));
            }
        }
        for (FileEntry r : remote.files().values()) {
            if (!local.containsKey(Entries.key(r.path()))) {
                deletes.add(r);
            }
        }

        // 3
        actions.addAll(extractMoves(uploads, deletes));
        for (FileEntry u : uploads) {
            actions.add(new Upload(u.path(), u.size(), u.stamp()));
        }

        // 4
        actions.addAll(deleteActions(deletes, local, remote));

        actions.sort(Comparator.comparing((Action a) -> a.type())
                .thenComparing(a -> a.path().toLowerCase(Locale.ROOT)));
        return actions;
    }

    /** Pairs up deleted and uploaded files; the paired files are removed from both lists. */
    private static List<Move> extractMoves(List<FileEntry> uploads, List<FileEntry> deletes) {
        Map<String, List<FileEntry>> uploadsBySig = bySignature(uploads);
        Map<String, List<FileEntry>> deletesBySig = bySignature(deletes);
        List<Move> moves = new ArrayList<>();
        for (Map.Entry<String, List<FileEntry>> e : deletesBySig.entrySet()) {
            List<FileEntry> ups = uploadsBySig.get(e.getKey());
            if (e.getValue().size() == 1 && ups != null && ups.size() == 1) {
                FileEntry from = e.getValue().get(0);
                FileEntry to = ups.get(0);
                moves.add(new Move(from.path(), to.path(), from.size(), from.stamp()));
                deletes.remove(from);
                uploads.remove(to);
            }
        }
        return moves;
    }

    private static Map<String, List<FileEntry>> bySignature(List<FileEntry> files) {
        Map<String, List<FileEntry>> map = new HashMap<>();
        for (FileEntry f : files) {
            map.computeIfAbsent(f.size() + "|" + f.stamp(), k -> new ArrayList<>()).add(f);
        }
        return map;
    }

    /**
     * A remote folder is removed when no local file lives under it (so after the plan it would be
     * empty), unless it holds excluded or unrecognised items. Files inside a removed folder are listed
     * with the folder instead of being deleted one by one; the other deleted files are deleted singly.
     */
    private static List<Action> deleteActions(List<FileEntry> deletes, Map<String, FileEntry> local,
                                              RemoteScanner.Snapshot remote) {
        Set<String> occupied = new HashSet<>(remote.keepFolders());
        for (FileEntry l : local.values()) {
            String path = l.path();
            for (int slash = path.indexOf('/'); slash > 0; slash = path.indexOf('/', slash + 1)) {
                occupied.add(Entries.key(path.substring(0, slash)));
            }
        }
        Set<String> removable = new HashSet<>();
        for (String folder : remote.folders()) {
            if (!occupied.contains(Entries.key(folder))) {
                removable.add(Entries.key(folder));
            }
        }

        // the topmost removable folder of each deleted file, if any
        Map<String, List<FileEntry>> filesInFolder = new HashMap<>();
        List<Action> actions = new ArrayList<>();
        for (FileEntry d : deletes) {
            String top = topmostRemovable(Entries.key(d.path()), removable);
            if (top == null) {
                actions.add(new Delete(d.path(), d.size()));
            } else {
                filesInFolder.computeIfAbsent(top, k -> new ArrayList<>()).add(d);
            }
        }
        for (String folder : remote.folders()) {
            String key = Entries.key(folder);
            if (removable.contains(key) && topmostRemovable(key, removable).equals(key)) {
                List<FileEntry> inside = filesInFolder.getOrDefault(key, List.of());
                actions.add(new DeleteFolder(folder, inside.stream().mapToLong(FileEntry::size).sum(),
                        inside.stream().map(FileEntry::path).sorted(String.CASE_INSENSITIVE_ORDER).toList()));
            }
        }
        return actions;
    }

    /** The shortest prefix of {@code key}'s folders that is removable, or null. */
    private static String topmostRemovable(String key, Set<String> removable) {
        for (int slash = key.indexOf('/'); slash > 0; slash = key.indexOf('/', slash + 1)) {
            String prefix = key.substring(0, slash);
            if (removable.contains(prefix)) {
                return prefix;
            }
        }
        return removable.contains(key) ? key : null;
    }
}
