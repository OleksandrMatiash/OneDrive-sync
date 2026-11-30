package com.onedrivesync;

import com.onedrivesync.crypto.FileHeader;
import com.onedrivesync.crypto.KeySet;
import com.onedrivesync.crypto.NameCipher;
import com.onedrivesync.model.NameCodec;
import com.onedrivesync.model.Stamp;
import com.onedrivesync.plan.Action;
import com.onedrivesync.plan.PlanFile;
import com.onedrivesync.plan.PlanOptions;
import com.onedrivesync.plan.SyncPlan;
import com.onedrivesync.remote.LocalFolderStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SyncServiceTest {

    private static final int ITER = 10;
    private static final byte[] SALT = "0123456789abcdef".getBytes();

    @TempDir
    Path tmp;

    private Path local() throws IOException {
        return Files.createDirectories(tmp.resolve("local"));
    }

    private Path remoteBase() throws IOException {
        return Files.createDirectories(tmp.resolve("onedrive"));
    }

    private String stampOf(Path file) throws IOException {
        return Stamp.of(Files.readAttributes(file, BasicFileAttributes.class));
    }

    private void write(Path file, int size) throws IOException {
        Files.createDirectories(file.getParent());
        Files.write(file, new byte[size]);
    }

    private NameCodec codec(String pass) {
        return new NameCodec(new NameCipher(KeySet.derive(pass, SALT, ITER).nameKey()));
    }

    /** Creates a fake encrypted remote file: a valid header, padded to the stored size the name promises. */
    private void remoteFile(String pass, String relPath, long size, String stamp) throws IOException {
        KeySet keys = KeySet.derive(pass, SALT, ITER);
        Path target = remoteBase().resolve("Backup")
                .resolve(codec(pass).encodeFilePath(relPath, size, stamp, "0123456789abcdef"));
        Files.createDirectories(target.getParent());
        byte[] header = new FileHeader(1, 20, ITER, SALT, new byte[16], keys.check()).toBytes();
        byte[] stored = new byte[(int) com.onedrivesync.crypto.ContentCipher.encryptedSize(size)];
        System.arraycopy(header, 0, stored, 0, header.length);
        Files.write(target, stored);
    }

    private SyncPlan plan(String pass, PlanOptions options) throws IOException {
        return new SyncService(() -> pass, new LocalFolderStore(remoteBase()), null, ITER)
                .plan(local(), "/Backup", options, ProgressListener.NONE);
    }

    @Test
    void emptyRemoteMeansUploadsAndANewSalt() throws IOException {
        write(local().resolve("a.txt"), 10);
        write(local().resolve("docs/b.txt"), 20);
        Files.createDirectories(local().resolve("emptydir"));
        write(local().resolve("Thumbs.db"), 5);

        SyncPlan plan = plan("pw", PlanOptions.defaults());

        assertEquals(2, plan.count(Action.Type.UPLOAD));
        assertEquals(0, plan.count(Action.Type.DELETE));
        assertEquals(16, plan.kdfSalt().length);
        assertEquals(ITER, plan.kdfIterations());
    }

    @Test
    void mixedScenarioProducesMoveUpdateAndFolderDeletes() throws IOException {
        String pw = "pw";
        write(local().resolve("a.txt"), 2048);
        write(local().resolve("docs/b.txt"), 2048);
        write(local().resolve("new/c.bin"), 2048);
        remoteFile(pw, "a.txt", 2048, stampOf(local().resolve("a.txt")));
        remoteFile(pw, "docs/b.txt", 2048, "2000-01-01_00-00-00");
        remoteFile(pw, "old/c.bin", 2048, stampOf(local().resolve("new/c.bin")));
        remoteFile(pw, "stale/x.txt", 100, "2000-01-01_00-00-00");
        remoteFile(pw, "stale/sub/y.txt", 100, "2000-01-01_00-00-00");
        Files.writeString(remoteBase().resolve("Backup/Recover.java"), "// not encrypted");

        SyncPlan plan = plan(pw, PlanOptions.defaults());

        assertEquals(1, plan.count(Action.Type.MOVE));
        assertEquals(1, plan.count(Action.Type.UPDATE));
        assertEquals(0, plan.count(Action.Type.UPLOAD));
        assertEquals(2, plan.count(Action.Type.DELETE));
        assertTrue(plan.actions().contains(new Action.Move("old/c.bin", "new/c.bin", 2048,
                stampOf(local().resolve("new/c.bin")))));
        assertTrue(plan.actions().stream().anyMatch(a -> a instanceof Action.DeleteFolder f && f.path().equals("stale")
                && f.files().size() == 2));
        // "old" is empty once c.bin has moved out, so it is removed too
        assertTrue(plan.actions().stream().anyMatch(a -> a instanceof Action.DeleteFolder f && f.path().equals("old")));
        assertFalse(plan.warnings().isEmpty(), "40% of remote files are deleted");

        String text = PlanFile.render(plan);
        assertTrue(text.contains("## MOVE (1)"));
        assertTrue(text.contains("move\told/c.bin\t-> new/c.bin\t2.0 KB"));
        assertTrue(text.contains("delete-folder\tstale/\t2 files"));
        assertTrue(text.contains("#   stale/sub/y.txt"));
        assertTrue(text.contains("# check:   "));
    }

    @Test
    void wrongPassphraseIsDetected() throws IOException {
        remoteFile("right", "a.txt", 10, "2000-01-01_00-00-00");
        write(local().resolve("a.txt"), 10);
        assertThrows(WrongPassphraseException.class, () -> plan("wrong", PlanOptions.defaults()));
    }

    @Test
    void excludesApplyToBothSidesAndProtectRemoteContent() throws IOException {
        String pw = "pw";
        write(local().resolve("keep.txt"), 10);
        write(local().resolve("Temp/t.txt"), 10);
        remoteFile(pw, "Temp/old.txt", 10, "2000-01-01_00-00-00");
        remoteFile(pw, "keep.txt", 10, stampOf(local().resolve("keep.txt")));

        SyncPlan plan = plan(pw, new PlanOptions(List.of("Temp/"), false, null));

        assertTrue(plan.isEmpty(), plan.actions().toString());
    }

    @Test
    void noDeleteAndOnlyFilterThePlan() throws IOException {
        String pw = "pw";
        write(local().resolve("new.txt"), 10);
        remoteFile(pw, "gone.txt", 10, "2000-01-01_00-00-00");

        assertEquals(1, plan(pw, new PlanOptions(List.of(), true, null)).actions().size());
        SyncPlan onlyDelete = plan(pw, new PlanOptions(List.of(), false, Set.of(Action.Type.DELETE)));
        assertEquals(1, onlyDelete.actions().size());
        assertTrue(onlyDelete.actions().get(0) instanceof Action.Delete);
    }

    @Test
    void keyFileInsideTheSyncedFolderIsSkipped() throws IOException {
        write(local().resolve("a.txt"), 10);
        Path key = local().resolve("OneDriveSync.key");
        Files.writeString(key, "secret");
        SyncPlan plan = new SyncService(() -> "pw", new LocalFolderStore(remoteBase()), key, ITER)
                .plan(local(), "/Backup", PlanOptions.defaults(), ProgressListener.NONE);
        assertEquals(1, plan.actions().size());
        assertEquals("a.txt", plan.actions().get(0).path());
    }
}
