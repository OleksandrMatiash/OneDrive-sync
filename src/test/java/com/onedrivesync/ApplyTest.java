package com.onedrivesync;

import com.onedrivesync.crypto.ContentCipher;
import com.onedrivesync.crypto.KeySet;
import com.onedrivesync.crypto.NameCipher;
import com.onedrivesync.exec.ExecutionResult;
import com.onedrivesync.exec.ProgressSnapshot;
import com.onedrivesync.exec.TransferOptions;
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
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
    void withHashesATouchedFileIsOnlyRetimedAndAHiddenChangeIsFound() throws IOException {
        Path a = local().resolve("a.txt");
        Path b = local().resolve("b.txt");
        write(a, 3000, 1);
        write(b, 3000, 2);
        assertTrue(apply(plan()).success());

        // a.txt: same content, only the modified time changes
        Files.setLastModifiedTime(a, FileTime.fromMillis(Files.getLastModifiedTime(a).toMillis() + 3_600_000));
        // b.txt: different content, same size, same modified time (invisible to size + timestamp)
        FileTime keep = Files.getLastModifiedTime(b);
        write(b, 3000, 99);
        Files.setLastModifiedTime(b, keep);

        SyncPlan withoutHashes = plan();
        assertEquals(1, withoutHashes.actions().size());
        assertEquals("a.txt", withoutHashes.actions().get(0).path());

        SyncPlan withHashes = service(PW).plan(local(), "/Backup",
                new PlanOptions(List.of(), false, null, true), ProgressListener.NONE);
        assertEquals(1, withHashes.count(com.onedrivesync.plan.Action.Type.RETIME));
        assertEquals(1, withHashes.count(com.onedrivesync.plan.Action.Type.UPDATE));
        assertEquals("b.txt", withHashes.actions().stream()
                .filter(x -> x.type() == com.onedrivesync.plan.Action.Type.UPDATE).findFirst().orElseThrow().path());
        assertTrue(PlanFile.read(planFile(withHashes)).hash(), "the plan file records that hashes were compared");

        ExecutionResult result = apply(withHashes);

        assertTrue(result.success(), result.failures().toString());
        assertEquals(2, result.done());
        assertEquals(3000, result.bytesUploaded(), "only b.txt is uploaded");
        assertArrayEquals(Files.readAllBytes(a), decryptRemote(withHashes, "a.txt"));
        assertArrayEquals(Files.readAllBytes(b), decryptRemote(withHashes, "b.txt"));
        assertTrue(plan().isEmpty());
        assertTrue(service(PW).plan(local(), "/Backup", new PlanOptions(List.of(), false, null, true),
                ProgressListener.NONE).isEmpty());
    }

    @Test
    void theHashInTheNameMatchesTheContentThatWasStored() throws IOException {
        write(local().resolve("a.txt"), 3000, 1);
        write(local().resolve("big.bin"), 2_500_000, 2);
        assertTrue(apply(plan()).success());

        // a plan that compares hashes finds nothing to do only if every name carries the right hash
        SyncPlan withHashes = service(PW).plan(local(), "/Backup", new PlanOptions(List.of(), false, null, true),
                ProgressListener.NONE);
        assertTrue(withHashes.isEmpty(), withHashes.actions().toString());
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
    void progressIsReportedAndEndsComplete() throws IOException {
        for (int i = 0; i < 6; i++) {
            write(local().resolve("d/f" + i + ".bin"), 300_000 + i, i);
        }
        SyncService.ApplyPreview preview = preview(planFile(plan()), PW);
        List<ProgressSnapshot> seen = new java.util.concurrent.CopyOnWriteArrayList<>();
        ProgressListener listener = new ProgressListener() {
            @Override
            public void info(String message) {
            }

            @Override
            public void warn(String message) {
            }

            @Override
            public void progress(ProgressSnapshot s) {
                seen.add(s);
            }
        };

        ExecutionResult result = service(PW).execute(preview, 3, listener, new CancellationToken());

        assertTrue(result.success(), result.failures().toString());
        assertFalse(seen.isEmpty(), "at least the final snapshot is published");
        ProgressSnapshot last = seen.get(seen.size() - 1);
        assertEquals(6, last.filesDone());
        assertEquals(6, last.filesTotal());
        assertEquals(last.bytesTotal(), last.bytesDone());
        assertEquals(100, last.percent());
        assertTrue(last.active().isEmpty());
        long before = -1;
        for (ProgressSnapshot s : seen) {
            assertTrue(s.bytesDone() >= before, "bytes never go backwards");
            before = s.bytesDone();
        }
    }

    /** A store that stops a transfer midway, like a killed process or a dropped connection. */
    private static final class DyingStore extends LocalFolderStore {
        DyingStore(Path base) {
            super(base);
        }

        @Override
        public void createFile(String folderId, String name, long size, InputStream data,
                               java.util.function.LongConsumer onBytes) throws IOException {
            byte[] some = data.readNBytes((int) Math.min(size / 2, 100_000));
            onBytes.accept(some.length);
            throw new IOException("connection lost after " + some.length + " bytes");
        }
    }

    @Test
    void aTransferThatDiesHalfwayIsNeitherDoneNorVisibleAndTheNextRunUploadsItAgain() throws IOException {
        write(local().resolve("big.bin"), 600_000, 1);
        write(local().resolve("small.txt"), 50, 2);
        SyncService.ApplyPreview preview = preview(planFile(plan()), PW);
        SyncService dying = new SyncService(() -> PW, new DyingStore(remoteBase()), null, ITER);
        // the dying store is a fresh instance, but it talks to the same folder; use the preview of the real one
        ExecutionResult result = dying.execute(preview, 2, ProgressListener.NONE, new CancellationToken());

        assertEquals(0, result.done());
        assertEquals(2, result.failures().size());
        List<RemoteStore.Item> files = new LocalFolderStore(remoteBase()).listRecursive("/Backup").stream()
                .filter(i -> !i.folder()).toList();
        assertTrue(files.isEmpty(), "nothing is visible under a final name: " + files);

        SyncPlan again = plan();
        assertEquals(2, again.count(com.onedrivesync.plan.Action.Type.UPLOAD), "both files are still pending");
        ExecutionResult second = apply(again);
        assertTrue(second.success(), second.failures().toString());
        assertEquals(2, second.done());
        assertTrue(plan().isEmpty());
    }

    /** A store whose uploads are slow and can be observed. */
    private static final class SlowStore extends LocalFolderStore {
        final java.util.concurrent.CountDownLatch firstStarted = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicInteger finished = new java.util.concurrent.atomic.AtomicInteger();

        SlowStore(Path base) {
            super(base);
        }

        @Override
        public void createFile(String folderId, String name, long size, InputStream data,
                               java.util.function.LongConsumer onBytes) throws IOException {
            firstStarted.countDown();
            try {
                Thread.sleep(400);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted", e);
            }
            super.createFile(folderId, name, size, data, onBytes);
            finished.incrementAndGet();
        }
    }

    @Test
    void aGracefulStopFinishesTheRunningUploadAndStartsNoNewOne() throws Exception {
        for (int i = 0; i < 6; i++) {
            write(local().resolve("f" + i + ".txt"), 100 + i, i);
        }
        SlowStore slow = new SlowStore(remoteBase());
        SyncService service = new SyncService(() -> PW, slow, null, ITER);
        SyncService.ApplyPreview preview = service.prepareApply(PlanFile.read(planFile(plan())), ProgressListener.NONE);
        CancellationToken token = new CancellationToken();
        Thread stopper = new Thread(() -> {
            try {
                slow.firstStarted.await();
            } catch (InterruptedException e) {
                return;
            }
            token.requestStop();
        });
        stopper.start();

        ExecutionResult result = service.execute(preview, 1, ProgressListener.NONE, token);
        stopper.join();

        assertTrue(result.cancelled());
        assertEquals(1, result.done(), "the running upload completed");
        assertEquals(5, result.skipped(), "the rest never started");
        assertEquals(0, result.aborted());
        assertEquals(1, slow.finished.get());
        assertEquals(5, plan().count(com.onedrivesync.plan.Action.Type.UPLOAD), "five files are still pending");
    }

    @Test
    void anAbortInterruptsRunningUploadsAndLeavesNothingHalfDone() throws Exception {
        for (int i = 0; i < 4; i++) {
            write(local().resolve("f" + i + ".txt"), 100 + i, i);
        }
        SlowStore slow = new SlowStore(remoteBase());
        SyncService service = new SyncService(() -> PW, slow, null, ITER);
        SyncService.ApplyPreview preview = service.prepareApply(PlanFile.read(planFile(plan())), ProgressListener.NONE);
        CancellationToken token = new CancellationToken();
        Thread stopper = new Thread(() -> {
            try {
                slow.firstStarted.await();
            } catch (InterruptedException e) {
                return;
            }
            token.requestStop();
            token.requestStop();
        });
        stopper.start();

        ExecutionResult result = service.execute(preview, 2, ProgressListener.NONE, token);
        stopper.join();

        assertTrue(result.cancelled());
        assertEquals(0, result.done());
        assertTrue(result.aborted() >= 1, "the running uploads were cut off");
        assertTrue(result.failures().isEmpty(), "aborted transfers are not failures: " + result.failures());
        assertEquals(4, plan().count(com.onedrivesync.plan.Action.Type.UPLOAD));
    }

    @Test
    void bigFilesUseTheirOwnLaneButEverythingIsUploaded() throws IOException {
        write(local().resolve("big1.bin"), 400_000, 1);
        write(local().resolve("big2.bin"), 410_000, 2);
        for (int i = 0; i < 5; i++) {
            write(local().resolve("s" + i + ".txt"), 100, 10 + i);
        }
        SyncService.ApplyPreview preview = preview(planFile(plan()), PW);

        ExecutionResult result = service(PW).execute(preview, new TransferOptions(3, 1, 300_000),
                ProgressListener.NONE, new CancellationToken());

        assertTrue(result.success(), result.failures().toString());
        assertEquals(7, result.done());
        assertTrue(plan().isEmpty());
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
