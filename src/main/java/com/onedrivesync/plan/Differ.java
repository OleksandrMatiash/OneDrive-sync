package com.onedrivesync.plan;

import com.onedrivesync.model.Entries;
import com.onedrivesync.model.Entries.FileEntry;
import com.onedrivesync.plan.Action.Delete;
import com.onedrivesync.plan.Action.DeleteFolder;
import com.onedrivesync.plan.Action.Move;
import com.onedrivesync.plan.Action.Retime;
import com.onedrivesync.plan.Action.Update;
import com.onedrivesync.plan.Action.Upload;
import com.onedrivesync.remote.RemoteScanner;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Computes the actions that make the remote tree match the local one (ARCHITECTURE.md section 8).
 * <ol>
 *   <li>Files on both sides: update if the size differs, or if the timestamp differs. With content
 *       hashes: update if the content hash differs; if only the timestamp differs, retime (rename).</li>
 *   <li>Files only local: upload. Files only remote: delete.</li>
 *   <li>A deleted and an uploaded file that are the same file (same size and timestamp, or with hashes
 *       the same size and hash), each the only one of its kind: move.</li>
 *   <li>Remote folders left without any file: deleted, topmost folder only.</li>
 * </ol>
 */
public final class Differ {

    private Differ() {
    }

    /** Diff without content hashes: size and timestamp decide. */
    public static List<Action> diff(Map<String, FileEntry> local, RemoteScanner.Snapshot remote) {
        try {
            return diff(local, remote, null);
        } catch (IOException e) {
            throw new UncheckedIOException(e); // cannot happen without hashing
        }
    }

    /** @param hashes computes local content hashes; {@code null} means hashes are not used */
    public static List<Action> diff(Map<String, FileEntry> local, RemoteScanner.Snapshot remote, LocalHashes hashes)
            throws IOException {
        List<Action> actions = new ArrayList<>();
        List<FileEntry> uploads = new ArrayList<>();
        List<FileEntry> deletes = new ArrayList<>();

        // 1 + 2
        List<FileEntry> sameSize = new ArrayList<>();
        for (FileEntry l : local.values()) {
            FileEntry r = remote.files().get(Entries.key(l.path()));
            if (r == null) {
                uploads.add(l);
            } else if (remote.damaged().contains(Entries.key(l.path()))) {
                // the stored bytes do not match the name: never "synced", whatever size and time say
                actions.add(new Update(l.path(), l.size(), r.stamp(), l.stamp()));
            } else if (l.size() != r.size()) {
                actions.add(new Update(l.path(), l.size(), r.stamp(), l.stamp()));
            } else if (hashes != null) {
                sameSize.add(l); // equal size: only the hash can tell
            } else if (!l.stamp().equals(r.stamp())) {
                actions.add(new Update(l.path(), l.size(), r.stamp(), l.stamp()));
            }
        }
        if (hashes != null) {
            Map<String, String> localHash = hashes.hash(sameSize);
            for (FileEntry l : sameSize) {
                FileEntry r = remote.files().get(Entries.key(l.path()));
                if (!localHash.get(Entries.key(l.path())).equals(r.hash())) {
                    actions.add(new Update(l.path(), l.size(), r.stamp(), l.stamp()));
                } else if (!l.stamp().equals(r.stamp())) {
                    actions.add(new Retime(l.path(), l.size(), r.stamp(), l.stamp()));
                }
            }
        }
        for (FileEntry r : remote.files().values()) {
            if (!local.containsKey(Entries.key(r.path()))) {
                deletes.add(r);
            }
        }

        // 3 (a damaged remote file must not be moved: its content is not worth keeping)
        List<FileEntry> movable = new ArrayList<>(deletes);
        movable.removeIf(d -> remote.damaged().contains(Entries.key(d.path())));
        List<Move> moves = extractMoves(uploads, movable, hashes);
        for (Move m : moves) {
            deletes.removeIf(d -> d.path().equals(m.path()));
        }
        actions.addAll(moves);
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
    private static List<Move> extractMoves(List<FileEntry> uploads, List<FileEntry> deletes, LocalHashes hashes)
            throws IOException {
        Function<FileEntry, String> deleteSig;
        Function<FileEntry, String> uploadSig;
        if (hashes == null) {
            deleteSig = f -> f.size() + "|" + f.stamp();
            uploadSig = deleteSig;
        } else {
            // only uploads that have the size of some deleted file can be one of them
            Set<Long> deletedSizes = new HashSet<>();
            deletes.forEach(d -> deletedSizes.add(d.size()));
            Map<String, String> hashed = hashes.hash(uploads.stream().filter(u -> deletedSizes.contains(u.size())).toList());
            deleteSig = d -> d.size() + "|" + d.hash();
            uploadSig = u -> u.size() + "|" + hashed.get(Entries.key(u.path()));
        }

        Map<String, List<FileEntry>> uploadsBySig = group(uploads, uploadSig);
        Map<String, List<FileEntry>> deletesBySig = group(deletes, deleteSig);
        List<Move> moves = new ArrayList<>();
        for (Map.Entry<String, List<FileEntry>> e : deletesBySig.entrySet()) {
            List<FileEntry> ups = uploadsBySig.get(e.getKey());
            if (e.getValue().size() == 1 && ups != null && ups.size() == 1) {
                FileEntry from = e.getValue().get(0);
                FileEntry to = ups.get(0);
                moves.add(new Move(from.path(), to.path(), from.size(), to.stamp()));
                deletes.remove(from);
                uploads.remove(to);
            }
        }
        return moves;
    }

    private static Map<String, List<FileEntry>> group(List<FileEntry> files, Function<FileEntry, String> signature) {
        Map<String, List<FileEntry>> map = new HashMap<>();
        for (FileEntry f : files) {
            map.computeIfAbsent(signature.apply(f), k -> new ArrayList<>()).add(f);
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
