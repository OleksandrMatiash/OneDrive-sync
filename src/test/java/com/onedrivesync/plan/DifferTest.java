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
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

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
    void uniqueMatchInTheSameFolderBecomesFileMove() {
        var actions = Differ.diff(files(f("D/new.bin", 5000, T1), f("D/keep.txt", 1, T1)),
                remote(f("D/old.bin", 5000, T1), f("D/keep.txt", 1, T1)));
        assertEquals(List.of(new Move("D/old.bin", "D/new.bin", 5000, T1)), actions);
    }

    @Test
    void fileMovedIntoAnotherFolderLeavingTheFolderEmptyIsAFolderMove() {
        var actions = Differ.diff(files(f("B/pic.jpg", 5000, T1)), remote(f("A/pic.jpg", 5000, T1)));
        assertEquals(List.of(new MoveFolder("A", "B", 1, 5000)), actions);
    }

    @Test
    void renamedFolderIsOneFolderMoveEvenWithTinyFilesAndSubfolders() {
        var actions = Differ.diff(
                files(f("New/a.bin", 5000, T1), f("New/tiny.txt", 10, T1), f("New/sub/c.txt", 20, T2)),
                remote(f("Old/a.bin", 5000, T1), f("Old/tiny.txt", 10, T1), f("Old/sub/c.txt", 20, T2)));
        assertEquals(List.of(new MoveFolder("Old", "New", 3, 5030)), actions);
    }

    @Test
    void folderMovedUnderANewParentIsOneFolderMove() {
        var actions = Differ.diff(files(f("Archive/Old/a.bin", 5000, T1), f("Archive/Old/b.txt", 7, T1)),
                remote(f("Old/a.bin", 5000, T1), f("Old/b.txt", 7, T1)));
        assertEquals(List.of(new MoveFolder("Old", "Archive/Old", 2, 5007)), actions);
    }

    @Test
    void renamedFolderWithExtraNewFileStillMovesAndUploadsTheNewFile() {
        var actions = Differ.diff(files(f("New/a.bin", 5000, T1), f("New/extra.txt", 3, T2)),
                remote(f("Old/a.bin", 5000, T1)));
        assertEquals(List.of(new MoveFolder("Old", "New", 1, 5000), new Upload("New/extra.txt", 3, T2)), actions);
    }

    @Test
    void folderWithADifferentOrExtraRemoteFileIsNotRenamedAsAWhole() {
        // Old/extra.txt has no counterpart in the new folder, so the folder cannot simply be renamed
        var actions = Differ.diff(files(f("New/a.bin", 5000, T1)),
                remote(f("Old/a.bin", 5000, T1), f("Old/extra.txt", 3, T1)));
        assertTrue(actions.stream().noneMatch(a -> a instanceof MoveFolder), actions.toString());
        assertTrue(actions.contains(new Move("Old/a.bin", "New/a.bin", 5000, T1)), actions.toString());
        assertTrue(actions.stream().anyMatch(a -> a instanceof DeleteFolder d && d.path().equals("Old")),
                actions.toString());
    }

    @Test
    void renamingTheExtensionIsStillAMove() {
        var actions = Differ.diff(files(f("cert.cer2", 1500, T1)), remote(f("cert.cer", 1500, T1)));
        assertEquals(List.of(new Move("cert.cer", "cert.cer2", 1500, T1)), actions);
    }

    @Test
    void tinyOrAmbiguousMatchesAreNotMoves() {
        var tiny = Differ.diff(files(f("b.txt", 10, T1)), remote(f("a.txt", 10, T1)));
        assertEquals(List.of(new Upload("b.txt", 10, T1), new Delete("a.txt", 10)), tiny);

        var ambiguous = Differ.diff(files(f("n1.bin", 5000, T1), f("n2.bin", 5000, T1)),
                remote(f("o.bin", 5000, T1)));
        assertEquals(3, ambiguous.size());
        assertTrue(ambiguous.stream().noneMatch(a -> a instanceof Move));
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
