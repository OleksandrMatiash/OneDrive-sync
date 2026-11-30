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
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DifferTest {

    private static final String T1 = "2026-01-01_10-00-00";
    private static final String T2 = "2026-02-02_10-00-00";

    private static Map<String, FileEntry> files(FileEntry... entries) {
        Map<String, FileEntry> map = new LinkedHashMap<>();
        for (FileEntry e : entries) {
            map.put(Entries.key(e.path()), e);
        }
        return map;
    }

    private static FileEntry f(String path, long size, String stamp) {
        return new FileEntry(path, size, stamp);
    }

    private static RemoteScanner.Snapshot remote(Set<String> keep, FileEntry... entries) {
        Set<String> folders = new LinkedHashSet<>();
        for (FileEntry e : entries) {
            String p = e.path();
            while (p.contains("/")) {
                p = p.substring(0, p.lastIndexOf('/'));
                folders.add(p);
            }
        }
        return new RemoteScanner.Snapshot(files(entries), folders, keep, List.of());
    }

    private static RemoteScanner.Snapshot remote(FileEntry... entries) {
        return remote(Set.of(), entries);
    }

    @Test
    void identicalSidesGiveNoActions() {
        var l = files(f("a.txt", 5, T1));
        assertTrue(Differ.diff(l, remote(f("A.TXT", 5, T1))).isEmpty());
    }

    @Test
    void sizeOrStampChangeIsAnUpdate() {
        var actions = Differ.diff(files(f("a.txt", 6, T1), f("b.txt", 5, T2)),
                remote(f("a.txt", 5, T1), f("b.txt", 5, T1)));
        assertEquals(List.of(new Update("a.txt", 6, T1, T1), new Update("b.txt", 5, T1, T2)), actions);
    }

    @Test
    void localOnlyIsUploadAndRemoteOnlyIsDelete() {
        var actions = Differ.diff(files(f("new.txt", 3, T1)), remote(f("old.txt", 4, T1)));
        assertEquals(List.of(new Upload("new.txt", 3, T1), new Delete("old.txt", 4)), actions);
    }

    @Test
    void renamedFileIsAMoveEvenIfTheExtensionChangedOrTheFileIsSmall() {
        var actions = Differ.diff(files(f("D/new.cer2", 323, T1), f("D/keep.txt", 1, T1)),
                remote(f("D/old.cer", 323, T1), f("D/keep.txt", 1, T1)));
        assertEquals(List.of(new Move("D/old.cer", "D/new.cer2", 323, T1)), actions);
    }

    @Test
    void renamedFolderMovesEveryFileAndDeletesTheOldFolder() {
        var actions = Differ.diff(
                files(f("New/a.bin", 5000, T1), f("New/tiny.txt", 10, T2), f("New/sub/c.txt", 20, T1)),
                remote(f("Old/a.bin", 5000, T1), f("Old/tiny.txt", 10, T2), f("Old/sub/c.txt", 20, T1)));
        assertEquals(List.of(
                new Move("Old/a.bin", "New/a.bin", 5000, T1),
                new Move("Old/sub/c.txt", "New/sub/c.txt", 20, T1),
                new Move("Old/tiny.txt", "New/tiny.txt", 10, T2),
                new DeleteFolder("Old", 0, List.of())), actions);
    }

    @Test
    void renamingTheExtensionIsStillAMove() {
        var actions = Differ.diff(files(f("cert.cer2", 1500, T1)), remote(f("cert.cer", 1500, T1)));
        assertEquals(List.of(new Move("cert.cer", "cert.cer2", 1500, T1)), actions);
    }

    @Test
    void ambiguousMatchesAreNotMoves() {
        var ambiguous = Differ.diff(files(f("n1.bin", 5000, T1), f("n2.bin", 5000, T1)),
                remote(f("o.bin", 5000, T1)));
        assertEquals(3, ambiguous.size());
        assertTrue(ambiguous.stream().noneMatch(a -> a instanceof Move));
    }

    // ---- content hashes ----

    private static final String H1 = "1111111111111111";
    private static final String H2 = "2222222222222222";

    private static FileEntry fh(String path, long size, String stamp, String hash) {
        return new FileEntry(path, size, stamp, hash);
    }

    /** Local hashes by path; counts how many files had to be hashed. */
    private static LocalHashes hashes(Map<String, String> byPath, AtomicInteger hashed) {
        return files -> {
            Map<String, String> result = new HashMap<>();
            for (FileEntry f : files) {
                hashed.incrementAndGet();
                result.put(Entries.key(f.path()), byPath.get(f.path()));
            }
            return result;
        };
    }

    @Test
    void sameContentWithADifferentTimestampIsOnlyRetimed() throws IOException {
        var hashed = new AtomicInteger();
        var actions = Differ.diff(files(f("a.txt", 10, T2)), remote(fh("a.txt", 10, T1, H1)),
                hashes(Map.of("a.txt", H1), hashed));
        assertEquals(List.of(new Retime("a.txt", 10, T1, T2)), actions);
        assertEquals(1, hashed.get());
    }

    @Test
    void differentContentWithTheSameSizeAndTimestampIsAnUpdate() throws IOException {
        var actions = Differ.diff(files(f("a.txt", 10, T1)), remote(fh("a.txt", 10, T1, H1)),
                hashes(Map.of("a.txt", H2), new AtomicInteger()));
        assertEquals(List.of(new Update("a.txt", 10, T1, T1)), actions);
    }

    @Test
    void identicalFilesAreUnchangedAndDifferentSizesAreNotHashed() throws IOException {
        var hashed = new AtomicInteger();
        var actions = Differ.diff(files(f("same.txt", 10, T1), f("grown.txt", 11, T1)),
                remote(fh("same.txt", 10, T1, H1), fh("grown.txt", 10, T1, H1)),
                hashes(Map.of("same.txt", H1), hashed));
        assertEquals(List.of(new Update("grown.txt", 11, T1, T1)), actions);
        assertEquals(1, hashed.get(), "only same.txt needs a hash");
    }

    @Test
    void withHashesAMovedFileMayHaveANewTimestamp() throws IOException {
        var actions = Differ.diff(files(f("New/b.bin", 5000, T2)), remote(fh("Old/b.bin", 5000, T1, H1)),
                hashes(Map.of("New/b.bin", H1), new AtomicInteger()));
        assertEquals(List.of(new Move("Old/b.bin", "New/b.bin", 5000, T2), new DeleteFolder("Old", 0, List.of())),
                actions);
    }

    @Test
    void withHashesEqualSizeAndTimestampIsNotEnoughForAMove() throws IOException {
        var actions = Differ.diff(files(f("x.bin", 5000, T1)), remote(fh("y.bin", 5000, T1, H1)),
                hashes(Map.of("x.bin", H2), new AtomicInteger()));
        assertEquals(List.of(new Upload("x.bin", 5000, T1), new Delete("y.bin", 5000)), actions);
    }

    @Test
    void folderWithOnlyDeletedFilesCollapsesToOneFolderDelete() {
        var actions = Differ.diff(files(f("keep.txt", 1, T1)),
                remote(f("keep.txt", 1, T1), f("Old/a.txt", 10, T1), f("Old/Sub/b.txt", 20, T1)));
        assertEquals(List.of(new DeleteFolder("Old", 30, List.of("Old/Sub/b.txt", "Old/a.txt"))), actions.stream()
                .map(a -> a instanceof DeleteFolder d
                        ? new DeleteFolder(d.path(), d.totalSize(), d.files().stream().sorted().toList()) : a)
                .toList());
    }

    @Test
    void partiallyDeletedFolderKeepsIndividualDeletes() {
        var actions = Differ.diff(files(f("Old/keep.txt", 1, T1)),
                remote(f("Old/keep.txt", 1, T1), f("Old/gone.txt", 10, T1)));
        assertEquals(List.of(new Delete("Old/gone.txt", 10)), actions);
    }

    @Test
    void foldersHoldingExcludedItemsAreNeverRemoved() {
        var actions = Differ.diff(files(), remote(Set.of("photos", "photos/raw"), f("Photos/a.jpg", 10, T1)));
        assertEquals(List.of(new Delete("Photos/a.jpg", 10)), actions);
    }

    @Test
    void folderReceivingAnUploadIsNotRemoved() {
        var actions = Differ.diff(files(f("Old/new.txt", 3, T2)), remote(f("Old/a.txt", 10, T1)));
        assertEquals(List.of(new Upload("Old/new.txt", 3, T2), new Delete("Old/a.txt", 10)), actions);
    }
}
