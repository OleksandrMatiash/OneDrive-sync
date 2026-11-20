package com.onedrivesync;

import com.onedrivesync.exec.ExecutionResult;
import com.onedrivesync.model.Stamp;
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
import java.nio.file.attribute.BasicFileAttributes;
import java.util.List;
import java.util.Random;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RestoreTest {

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

    private String stampOf(Path file) throws IOException {
        return Stamp.of(Files.readAttributes(file, BasicFileAttributes.class));
    }

    /** Uploads the local folder to the fake OneDrive with plan + apply. */
    private void backup() throws IOException {
        SyncService service = new SyncService(() -> PW, new LocalFolderStore(remoteBase()), null, ITER);
        SyncPlan plan = service.plan(local(), "/Backup", PlanOptions.defaults(), ProgressListener.NONE);
        Path file = tmp.resolve("plan.txt");
        PlanFile.write(plan, file);
        SyncService.ApplyPreview preview = service.prepareApply(PlanFile.read(file), ProgressListener.NONE);
        ExecutionResult result = service.execute(preview, 2, ProgressListener.NONE, new CancellationToken());
        assertTrue(result.success(), result.failures().toString());
    }

    private ExecutionResult restore(String pass, Path target) throws IOException {
        return new RestoreService(() -> pass, new LocalFolderStore(remoteBase()))
                .restore("/Backup", target, 2, ProgressListener.NONE, new CancellationToken());
    }

    @Test
    void restoreRebuildsContentNamesAndTimestamps() throws IOException {
        write(local().resolve("a.txt"), 3000, 1);
        write(local().resolve("docs/Звіт 2024.bin"), 2_500_000, 2);
        write(local().resolve("empty.dat"), 0, 3);
        backup();
        Path target = tmp.resolve("restored");

        ExecutionResult result = restore(PW, target);

        assertTrue(result.success(), result.failures().toString());
        assertEquals(3, result.done());
        for (String rel : List.of("a.txt", "docs/Звіт 2024.bin", "empty.dat")) {
            assertArrayEquals(Files.readAllBytes(local().resolve(rel)), Files.readAllBytes(target.resolve(rel)), rel);
            assertEquals(stampOf(local().resolve(rel)), stampOf(target.resolve(rel)), "timestamp of " + rel);
        }
        try (Stream<Path> all = Files.walk(target)) {
            assertTrue(all.noneMatch(p -> p.toString().endsWith(".odsync-part")));
        }
    }

    @Test
    void runningRestoreAgainSkipsFinishedFilesAndNeverOverwrites() throws IOException {
        write(local().resolve("a.txt"), 3000, 1);
        write(local().resolve("b.txt"), 100, 2);
        backup();
        Path target = tmp.resolve("restored");
        assertEquals(2, restore(PW, target).done());

        byte[] mine = {1, 2, 3};
        Files.write(target.resolve("b.txt"), mine); // a different local file with the same name
        ExecutionResult again = restore(PW, target);

        assertEquals(0, again.done());
        assertEquals(2, again.skipped());
        assertTrue(again.failures().isEmpty());
        assertArrayEquals(mine, Files.readAllBytes(target.resolve("b.txt")));
    }

    @Test
    void wrongPassphraseAndEmptyRemoteAreRejected() throws IOException {
        write(local().resolve("a.txt"), 10, 1);
        assertThrows(IOException.class, () -> restore(PW, tmp.resolve("nothing"))); // nothing backed up yet
        backup();
        assertThrows(WrongPassphraseException.class, () -> restore("wrong", tmp.resolve("restored")));
    }

    @Test
    void aCorruptedRemoteFileIsReportedAndLeavesNoPartialFile() throws IOException {
        write(local().resolve("a.txt"), 3000, 1);
        write(local().resolve("b.txt"), 3000, 2);
        backup();
        RemoteStore.Item victim = new LocalFolderStore(remoteBase()).listRecursive("/Backup").stream()
                .filter(i -> !i.folder()).findFirst().orElseThrow();
        byte[] bytes = Files.readAllBytes(Path.of(victim.id()));
        bytes[100] ^= 1;
        Files.write(Path.of(victim.id()), bytes);
        Path target = tmp.resolve("restored");

        ExecutionResult result = restore(PW, target);

        assertEquals(1, result.done());
        assertEquals(1, result.failures().size());
        try (Stream<Path> all = Files.walk(target)) {
            assertEquals(1, all.filter(Files::isRegularFile).count(), "only the intact file exists");
        }
    }
}
