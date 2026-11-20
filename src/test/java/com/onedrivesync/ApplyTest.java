package com.onedrivesync;

import com.onedrivesync.crypto.ContentCipher;
import com.onedrivesync.crypto.KeySet;
import com.onedrivesync.crypto.NameCipher;
import com.onedrivesync.exec.ExecutionResult;
import com.onedrivesync.model.NameCodec;
import com.onedrivesync.plan.ParsedPlan;
import com.onedrivesync.plan.PlanFile;
import com.onedrivesync.plan.PlanFormatException;
import com.onedrivesync.plan.PlanOptions;
import com.onedrivesync.plan.SyncPlan;
import com.onedrivesync.remote.LocalFolderStore;
import com.onedrivesync.remote.RemoteStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The whole plan -> plan file -> apply pipeline against a local folder that plays OneDrive. */
class ApplyTest {

    private static final int ITER = 10;
    private static final String PW = "pw";

    @TempDir
    Path tmp;

    private Path local() throws IOException {
        return Files.createDirectories(tmp.resolve("local"));
    }

    private Path remoteBase() throws IOException {
        return Files.createDirectories(tmp.resolve("onedrive"));
    }

    private void write(Path file, int size, long seed) throws IOException {
        byte[] b = new byte[size];
        new Random(seed).nextBytes(b);
        Files.createDirectories(file.getParent());
        Files.write(file, b);
    }

    private SyncService service(String pass) throws IOException {
        return new SyncService(() -> pass, new LocalFolderStore(remoteBase()), null, ITER);
    }

    private SyncPlan plan() throws IOException {
        return service(PW).plan(local(), "/Backup", PlanOptions.defaults(), ProgressListener.NONE);
    }

    private Path planFile(SyncPlan plan) throws IOException {
        Path file = tmp.resolve("plan.txt");
        PlanFile.write(plan, file);
        return file;
    }

    private SyncService.ApplyPreview preview(Path planFile, String pass) throws IOException {
        return service(pass).prepareApply(PlanFile.read(planFile), ProgressListener.NONE);
    }

    private ExecutionResult apply(SyncPlan plan) throws IOException {
        SyncService.ApplyPreview preview = preview(planFile(plan), PW);
        return service(PW).execute(preview, 3, ProgressListener.NONE, new CancellationToken());
    }

    private byte[] decryptRemote(SyncPlan plan, String relPath) throws IOException {
        KeySet keys = KeySet.derive(PW, plan.kdfSalt(), plan.kdfIterations());
        NameCodec codec = new NameCodec(new NameCipher(keys.nameKey()));
        for (RemoteStore.Item it : new LocalFolderStore(remoteBase()).listRecursive("/Backup")) {
            if (it.folder()) {
                continue;
            }
            int slash = it.path().lastIndexOf('/');
            String dir = slash < 0 ? "" : codec.decodeFolderPath(it.path().substring(0, slash));
            String name = codec.decodeFileName(it.name()).orElseThrow().name();
            if ((dir.isEmpty() ? name : dir + "/" + name).equalsIgnoreCase(relPath)) {
                try (InputStream in = ContentCipher.decrypt(Files.newInputStream(Path.of(it.id())), keys)) {
                    return in.readAllBytes();
                }
            }
        }
        throw new AssertionError("Not found in the remote folder: " + relPath);
    }

    @Test
    void applyUploadsEncryptedFilesAndThenThePlanIsEmpty() throws IOException {
        write(local().resolve("a.txt"), 3000, 1);
        write(local().resolve("docs/Звіт.bin"), 2_500_000, 2); // more than two chunks
        write(local().resolve("empty.dat"), 0, 3);

        SyncPlan plan = plan();
        ExecutionResult result = apply(plan);

        assertTrue(result.success(), result.failures().toString());
        assertEquals(3, result.done());
        assertArrayEquals(Files.readAllBytes(local().resolve("a.txt")), decryptRemote(plan, "a.txt"));
        assertArrayEquals(Files.readAllBytes(local().resolve("docs/Звіт.bin")), decryptRemote(plan, "docs/Звіт.bin"));
        assertEquals(0, decryptRemote(plan, "empty.dat").length);
        assertTrue(plan().isEmpty(), "nothing is left to do");
    }

    @Test
    void updateMoveAndFolderDeleteRoundTrip() throws IOException {
        write(local().resolve("a.txt"), 3000, 1);
        write(local().resolve("docs/b.txt"), 5000, 2);
        write(local().resolve("gone/x.txt"), 100, 3);
        assertTrue(apply(plan()).success());

        write(local().resolve("a.txt"), 4000, 4);                         // update
        Files.createDirectories(local().resolve("docs2"));
        Files.move(local().resolve("docs/b.txt"), local().resolve("docs2/b.txt")); // move
        Files.delete(local().resolve("docs"));
        Files.delete(local().resolve("gone/x.txt"));                      // delete, folder disappears
        Files.delete(local().resolve("gone"));
        write(local().resolve("c.txt"), 50, 5);                           // upload

        SyncPlan plan = plan();
        assertEquals(1, plan.count(com.onedrivesync.plan.Action.Type.MOVE));
        assertEquals(1, plan.count(com.onedrivesync.plan.Action.Type.UPDATE));
        assertEquals(1, plan.count(com.onedrivesync.plan.Action.Type.UPLOAD));

        ExecutionResult result = apply(plan);
        assertTrue(result.success(), result.failures().toString());
        assertArrayEquals(Files.readAllBytes(local().resolve("a.txt")), decryptRemote(plan, "a.txt"));
        assertArrayEquals(Files.readAllBytes(local().resolve("docs2/b.txt")), decryptRemote(plan, "docs2/b.txt"));
        assertTrue(plan().isEmpty(), "remote now mirrors local: " + plan().actions());
    }

    @Test
    void renamedFolderMovesItsFilesAndRemovesTheOldFolderWithoutUploading() throws IOException {
        write(local().resolve("docs/a.bin"), 3000, 1);
        write(local().resolve("docs/tiny.txt"), 10, 2);
        write(local().resolve("docs/sub/c.txt"), 20, 3);
        assertTrue(apply(plan()).success());

        Files.move(local().resolve("docs"), local().resolve("Документи"));

        SyncPlan plan = plan();
        assertEquals(3, plan.count(com.onedrivesync.plan.Action.Type.MOVE), plan.actions().toString());
        assertEquals(1, plan.count(com.onedrivesync.plan.Action.Type.DELETE), plan.actions().toString());
        assertEquals(0, plan.count(com.onedrivesync.plan.Action.Type.UPLOAD));

        ExecutionResult result = apply(plan);
        assertTrue(result.success(), result.failures().toString());
        assertEquals(4, result.done());
        assertEquals(0, result.bytesUploaded());
        assertArrayEquals(Files.readAllBytes(local().resolve("Документи/tiny.txt")),
                decryptRemote(plan, "Документи/tiny.txt"));
        assertArrayEquals(Files.readAllBytes(local().resolve("Документи/sub/c.txt")),
                decryptRemote(plan, "Документи/sub/c.txt"));
        assertTrue(plan().isEmpty(), "remote now mirrors local");
    }

    @Test
    void linesThatAreCommentedOutOrNoLongerNeededDoNotRun() throws IOException {
        write(local().resolve("keep.txt"), 10, 1);
        write(local().resolve("skip.txt"), 10, 2);
        write(local().resolve("vanish.txt"), 10, 3);
        Path file = planFile(plan());

        String text = Files.readString(file, StandardCharsets.UTF_8);
        Files.writeString(file, text.replace("upload\tskip.txt", "#upload\tskip.txt"), StandardCharsets.UTF_8);
        Files.delete(local().resolve("vanish.txt"));

        SyncService.ApplyPreview preview = preview(file, PW);

        assertEquals(1, preview.toRun().size());
        assertEquals("keep.txt", preview.toRun().get(0).path());
        assertEquals(1, preview.skipped().size());
        assertTrue(preview.skipped().get(0).contains("no longer needed"), preview.skipped().get(0));
        assertEquals(1, preview.notInPlan(), "skip.txt is still a pending change");
    }

    @Test
    void aFileChangedAfterTheScanIsSkippedNotUploaded() throws IOException {
        write(local().resolve("a.txt"), 100, 1);
        SyncPlan plan = plan();
        SyncService.ApplyPreview preview = preview(planFile(plan), PW);

        write(local().resolve("a.txt"), 101, 2); // changes between the fresh scan and the transfer
        ExecutionResult result = service(PW).execute(preview, 1, ProgressListener.NONE, new CancellationToken());

        assertEquals(0, result.done());
        assertEquals(1, result.skipped());
        assertTrue(result.failures().isEmpty());
    }

    @Test
    void aCancelledRunStartsNothing() throws IOException {
        write(local().resolve("a.txt"), 100, 1);
        SyncService.ApplyPreview preview = preview(planFile(plan()), PW);
        CancellationToken token = new CancellationToken();
        token.cancel();

        ExecutionResult result = service(PW).execute(preview, 2, ProgressListener.NONE, token);

        assertEquals(0, result.done());
        assertTrue(result.cancelled());
        assertTrue(plan().actions().size() == 1, "the upload is still pending");
    }

    @Test
    void aChangedKeyOrEditedLineStopsApply() throws IOException {
        write(local().resolve("a.txt"), 100, 1);
        Path file = planFile(plan());

        assertThrows(IOException.class, () -> preview(file, "another passphrase"));

        String text = Files.readString(file, StandardCharsets.UTF_8);
        Files.writeString(file, text.replace("upload\ta.txt\t100 B", "upload\ta.txt\tlots"), StandardCharsets.UTF_8);
        PlanFormatException e = assertThrows(PlanFormatException.class, () -> PlanFile.read(file));
        assertTrue(e.getMessage().startsWith("Line "), e.getMessage());

        Files.writeString(file, text.replace("upload\ta.txt", "upload\t../a.txt"), StandardCharsets.UTF_8);
        assertThrows(PlanFormatException.class, () -> PlanFile.read(file));
    }

    @Test
    void planFileRoundTripKeepsHeaderAndActions() throws IOException {
        write(local().resolve("a.txt"), 2048, 1);
        write(local().resolve("d/b.txt"), 2048, 2);
        SyncPlan plan = plan();
        ParsedPlan parsed = PlanFile.read(planFile(plan));

        assertEquals(plan.remotePath(), parsed.remotePath());
        assertEquals(plan.localRoot(), parsed.localRoot());
        assertArrayEquals(plan.check(), parsed.check());
        assertArrayEquals(plan.kdfSalt(), parsed.kdfSalt());
        assertEquals(plan.kdfIterations(), parsed.kdfIterations());
        assertEquals(2, parsed.entries().size());
    }
}
