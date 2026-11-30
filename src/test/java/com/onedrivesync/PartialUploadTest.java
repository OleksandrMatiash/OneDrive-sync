package com.onedrivesync;

import com.onedrivesync.exec.ExecutionResult;
import com.onedrivesync.plan.Action;
import com.onedrivesync.plan.PlanFile;
import com.onedrivesync.plan.PlanOptions;
import com.onedrivesync.plan.SyncPlan;
import com.onedrivesync.remote.LocalFolderStore;
import com.onedrivesync.remote.RemoteStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A remote file whose stored size does not match its name (a partial upload) never counts as synced. */
class PartialUploadTest {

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

    private SyncService service() throws IOException {
        return new SyncService(() -> PW, new LocalFolderStore(remoteBase()), null, ITER);
    }

    private void write(Path file, int size, long seed) throws IOException {
        byte[] b = new byte[size];
        new Random(seed).nextBytes(b);
        Files.createDirectories(file.getParent());
        Files.write(file, b);
    }

    private ExecutionResult apply(SyncPlan plan) throws IOException {
        Path file = tmp.resolve("plan.txt");
        PlanFile.write(plan, file);
        SyncService s = service();
        return s.execute(s.prepareApply(PlanFile.read(file), ProgressListener.NONE), 2, ProgressListener.NONE,
                new CancellationToken());
    }

    @Test
    void aTruncatedRemoteFileIsPlannedForUpdateEvenThoughNameSizeAndTimeMatch() throws IOException {
        write(local().resolve("a.bin"), 300_000, 1);
        write(local().resolve("b.bin"), 300_000, 2);
        assertTrue(apply(service().plan(local(), "/Backup", PlanOptions.defaults(), ProgressListener.NONE)).success());

        // simulate a partial copy under the final name: cut the stored bytes short
        RemoteStore.Item victim = new LocalFolderStore(remoteBase()).listRecursive("/Backup").stream()
                .filter(i -> !i.folder()).findFirst().orElseThrow();
        byte[] bytes = Files.readAllBytes(Path.of(victim.id()));
        Files.write(Path.of(victim.id()), java.util.Arrays.copyOf(bytes, bytes.length / 2));

        SyncPlan plan = service().plan(local(), "/Backup", PlanOptions.defaults(), ProgressListener.NONE);
        assertEquals(1, plan.count(Action.Type.UPDATE), plan.actions().toString());

        ExecutionResult result = apply(plan);
        assertTrue(result.success(), result.failures().toString());
        assertTrue(service().plan(local(), "/Backup", PlanOptions.defaults(), ProgressListener.NONE).isEmpty());
    }

    @Test
    void aDamagedFileIsNotMovedOnARename() throws IOException {
        write(local().resolve("a.bin"), 300_000, 1);
        assertTrue(apply(service().plan(local(), "/Backup", PlanOptions.defaults(), ProgressListener.NONE)).success());
        RemoteStore.Item victim = new LocalFolderStore(remoteBase()).listRecursive("/Backup").stream()
                .filter(i -> !i.folder()).findFirst().orElseThrow();
        byte[] bytes = Files.readAllBytes(Path.of(victim.id()));
        Files.write(Path.of(victim.id()), java.util.Arrays.copyOf(bytes, 1000));

        Files.move(local().resolve("a.bin"), local().resolve("renamed.bin"));
        SyncPlan plan = service().plan(local(), "/Backup", PlanOptions.defaults(), ProgressListener.NONE);

        assertEquals(0, plan.count(Action.Type.MOVE), "the damaged copy is not worth moving");
        assertEquals(1, plan.count(Action.Type.UPLOAD));
        assertEquals(1, plan.count(Action.Type.DELETE));
    }
}
