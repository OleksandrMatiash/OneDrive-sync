package com.onedrivesync.plan;

import com.onedrivesync.model.Entries;
import com.onedrivesync.model.Entries.FileEntry;
import com.onedrivesync.plan.Action.Delete;
import com.onedrivesync.plan.Action.DeleteFolder;
import com.onedrivesync.plan.Action.Move;
import com.onedrivesync.plan.Action.MoveFolder;
import com.onedrivesync.plan.Action.Update;
import com.onedrivesync.plan.Action.Upload;
import com.onedrivesync.remote.RemoteScanner;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Computes the actions that make the remote tree match the local one (ARCHITECTURE.md section 8). */
public final class Differ {

    /** Files smaller than this are never treated as moves: too many would look identical. */
    static final long MIN_MOVE_SIZE = 1024;
    /** A file that looks like this many different new files is too ambiguous to guess a folder rename from. */
    private static final int MAX_FOLDER_CANDIDATES_PER_FILE = 20;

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

        Set<String> movedFrom = new HashSet<>();
        Set<String> movedTo = new HashSet<>();

        // 3a: a renamed or moved folder whose whole content turned up under a new path
        List<FolderMove> folderMoves = findFolderMoves(uploads, deletes, remote);
        List<String> movedFolderKeys = new ArrayList<>();
        for (FolderMove fm : folderMoves) {
            actions.add(new MoveFolder(fm.from(), fm.to(), fm.files().size(),
                    fm.files().stream().mapToLong(FileEntry::size).sum()));
            movedFolderKeys.add(Entries.key(fm.from()));
            for (FileEntry r : fm.files()) {
                movedFrom.add(Entries.key(r.path()));
                movedTo.add(Entries.key(fm.to() + r.path().substring(fm.from().length())));
            }
        }
        uploads.removeIf(u -> movedTo.contains(Entries.key(u.path())));
        deletes.removeIf(d -> movedFrom.contains(Entries.key(d.path())));

        // 3b: a unique delete candidate and a unique upload candidate with equal (size, stamp) are a file move.
        // The extension may differ: renaming "a.cer" to "a.cer2" is still a rename.
        Map<String, List<FileEntry>> deleteBySig = bySignature(deletes);
        Map<String, List<FileEntry>> uploadBySig = bySignature(uploads);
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
        folderMoves.forEach(fm -> addAncestors(alive, fm.to() + "/x"));
        alive.addAll(remote.keepFolders());

        Set<String> removable = new HashSet<>();
        for (String folder : remote.folders()) {
            String key = Entries.key(folder);
            if (!alive.contains(key) && !isUnder(key, movedFolderKeys)) {
                removable.add(key);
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
                inside.sort(Comparator.comparing(f -> f.path().toLowerCase(Locale.ROOT)));
                actions.add(new DeleteFolder(folder, inside.stream().mapToLong(FileEntry::size).sum(),
                        inside.stream().map(FileEntry::path).toList()));
            }
        }
        for (FileEntry d : looseDeletes) {
            actions.add(new Delete(d.path(), d.size()));
        }

        actions.sort(Comparator.comparing((Action a) -> a.type())
                .thenComparing(a -> a.path().toLowerCase(Locale.ROOT)));
        return actions;
    }

    // ---- folder renames ----

    private record FolderMove(String from, String to, List<FileEntry> files) {
    }

    /**
     * Finds remote folders whose entire content is deleted remotely and reappears, file for file with
     * equal relative path, size and timestamp, under one new folder that does not exist remotely yet.
     * Topmost folders win; a folder inside a moved folder is part of that move.
     */
    private static List<FolderMove> findFolderMoves(List<FileEntry> uploads, List<FileEntry> deletes,
                                                    RemoteScanner.Snapshot remote) {
        if (uploads.isEmpty() || deletes.isEmpty()) {
            return List.of();
        }
        Map<String, FileEntry> uploadByKey = new HashMap<>();
        Map<String, List<FileEntry>> uploadsBySig = new HashMap<>();
        for (FileEntry u : uploads) {
            uploadByKey.put(Entries.key(u.path()), u);
            uploadsBySig.computeIfAbsent(folderSig(u), k -> new ArrayList<>()).add(u);
        }
        Set<String> deleteKeys = new HashSet<>();
        deletes.forEach(d -> deleteKeys.add(Entries.key(d.path())));

        Map<String, List<FileEntry>> remoteUnder = new HashMap<>();
        for (FileEntry r : remote.files().values()) {
            String p = r.path();
            int slash = p.lastIndexOf('/');
            while (slash > 0) {
                p = p.substring(0, slash);
                remoteUnder.computeIfAbsent(Entries.key(p), k -> new ArrayList<>()).add(r);
                slash = p.lastIndexOf('/');
            }
        }
        Set<String> remoteFolderKeys = new HashSet<>();
        remote.folders().forEach(f -> remoteFolderKeys.add(Entries.key(f)));

        // candidate (from, to) pairs: strip the common trailing path segments of a deleted and a new file
        // that agree in name, size and timestamp
        Set<String> seen = new HashSet<>();
        List<String[]> candidates = new ArrayList<>();
        for (FileEntry d : deletes) {
            List<FileEntry> same = uploadsBySig.get(folderSig(d));
            if (same == null || same.size() > MAX_FOLDER_CANDIDATES_PER_FILE) {
                continue;
            }
            String[] dp = d.path().split("/");
            for (FileEntry u : same) {
                String[] up = u.path().split("/");
                int common = 0;
                while (common < dp.length && common < up.length
                        && dp[dp.length - 1 - common].equalsIgnoreCase(up[up.length - 1 - common])) {
                    common++;
                }
                for (int k = 1; k <= common; k++) {
                    int fl = dp.length - k;
                    int gl = up.length - k;
                    if (fl < 1 || gl < 1) {
                        break;
                    }
                    String from = String.join("/", Arrays.copyOfRange(dp, 0, fl));
                    String to = String.join("/", Arrays.copyOfRange(up, 0, gl));
                    if (!from.equalsIgnoreCase(to) && seen.add(Entries.key(from) + "\0" + Entries.key(to))) {
                        candidates.add(new String[]{from, to});
                    }
                }
            }
        }
        candidates.sort(Comparator.<String[]>comparingInt(c -> c[0].split("/").length)
                .thenComparing(c -> Entries.key(c[0])).thenComparing(c -> Entries.key(c[1])));

        List<FolderMove> accepted = new ArrayList<>();
        List<String> acceptedFrom = new ArrayList<>();
        List<String> acceptedTo = new ArrayList<>();
        for (String[] c : candidates) {
            String fk = Entries.key(c[0]);
            String gk = Entries.key(c[1]);
            if (isUnder(fk, acceptedFrom) || overlaps(gk, acceptedTo)) {
                continue;
            }
            if (fk.startsWith(gk + "/") || gk.startsWith(fk + "/")
                    || remoteUnder.containsKey(gk) || remoteFolderKeys.contains(gk)
                    || remote.keepFolders().contains(fk) || remote.keepFolders().contains(gk)) {
                continue;
            }
            List<FileEntry> under = remoteUnder.get(fk);
            if (under == null || !allReappear(under, c[0], c[1], deleteKeys, uploadByKey)) {
                continue;
            }
            accepted.add(new FolderMove(c[0], c[1], under));
            acceptedFrom.add(fk);
            acceptedTo.add(gk);
        }
        return accepted;
    }

    private static boolean allReappear(List<FileEntry> under, String from, String to, Set<String> deleteKeys,
                                       Map<String, FileEntry> uploadByKey) {
        for (FileEntry r : under) {
            if (!deleteKeys.contains(Entries.key(r.path()))) {
                return false; // something in the folder stays, so the folder is not simply renamed
            }
            FileEntry u = uploadByKey.get(Entries.key(to + r.path().substring(from.length())));
            if (u == null || u.size() != r.size() || !u.stamp().equals(r.stamp())) {
                return false;
            }
        }
        return true;
    }

    private static String folderSig(FileEntry f) {
        String name = f.path().substring(f.path().lastIndexOf('/') + 1).toLowerCase(Locale.ROOT);
        return f.size() + "|" + f.stamp() + "|" + name;
    }

    private static boolean isUnder(String key, List<String> folders) {
        for (String f : folders) {
            if (key.equals(f) || key.startsWith(f + "/")) {
                return true;
            }
        }
        return false;
    }

    private static boolean overlaps(String key, List<String> folders) {
        for (String f : folders) {
            if (key.equals(f) || key.startsWith(f + "/") || f.startsWith(key + "/")) {
                return true;
            }
        }
        return false;
    }

    // ---- helpers ----

    private static Map<String, List<FileEntry>> bySignature(List<FileEntry> files) {
        Map<String, List<FileEntry>> map = new HashMap<>();
        for (FileEntry f : files) {
            map.computeIfAbsent(f.size() + "|" + f.stamp(), k -> new ArrayList<>()).add(f);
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
