package com.onedrivesync.exec;

import com.onedrivesync.CancellationToken;
import com.onedrivesync.ProgressListener;
import com.onedrivesync.crypto.ContentCipher;
import com.onedrivesync.crypto.KeySet;
import com.onedrivesync.model.Entries;
import com.onedrivesync.model.NameCodec;
import com.onedrivesync.model.Stamp;
import com.onedrivesync.plan.Action;
import com.onedrivesync.plan.PlanFile;
import com.onedrivesync.remote.RemoteScanner;
import com.onedrivesync.remote.RemoteStore;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Carries out actions (ARCHITECTURE.md section 10). Order: moves, uploads, updates, deletes, folder
 * deletes; each group runs on a pool of parallel workers and finishes before the next one starts.
 * A failing action is reported and does not stop the others; re-running {@code plan} and {@code apply}
 * repeats whatever is left.
 */
public final class Executor {

    private final RemoteStore store;
    private final Path localRoot;
    private final String remoteRoot;
    private final KeySet keys;
    private final int iterations;
    private final byte[] kdfSalt;
    private final NameCodec codec;
    private final RemoteScanner.Snapshot snapshot;
    private final ProgressListener listener;

    private final AtomicInteger done = new AtomicInteger();
    private final AtomicInteger skipped = new AtomicInteger();
    private final AtomicLong bytesUploaded = new AtomicLong();
    private final List<String> failures = Collections.synchronizedList(new ArrayList<>());
    private final Set<String> failedMoveSources = ConcurrentHashMap.newKeySet();

    public Executor(RemoteStore store, Path localRoot, String remotePath, KeySet keys, int iterations,
                    byte[] kdfSalt, NameCodec codec, RemoteScanner.Snapshot snapshot, ProgressListener listener) {
        this.store = store;
        this.localRoot = localRoot;
        this.remoteRoot = trimSlashes(remotePath);
        this.keys = keys;
        this.iterations = iterations;
        this.kdfSalt = kdfSalt;
        this.codec = codec;
        this.snapshot = snapshot;
        this.listener = listener;
    }

    public ExecutionResult execute(List<Action> actions, int threads, CancellationToken token) {
        ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, threads));
        try {
            // folders first: later moves and uploads may target a folder that has just been renamed
            runPhase(pool, token, actions.stream().filter(a -> a instanceof Action.MoveFolder).toList());
            runPhase(pool, token, actions.stream().filter(a -> a instanceof Action.Move).toList());
            runPhase(pool, token, actions.stream().filter(a -> a instanceof Action.Upload).toList());
            runPhase(pool, token, actions.stream().filter(a -> a instanceof Action.Update).toList());
            runPhase(pool, token, actions.stream().filter(a -> a instanceof Action.Delete).toList());
            runPhase(pool, token, actions.stream().filter(a -> a instanceof Action.DeleteFolder).toList());
        } finally {
            pool.shutdownNow();
        }
        return new ExecutionResult(done.get(), skipped.get(), List.copyOf(failures), bytesUploaded.get(),
                token.isCancelled());
    }

    private void runPhase(ExecutorService pool, CancellationToken token, List<Action> actions) {
        List<Future<?>> futures = new ArrayList<>();
        for (Action a : actions) {
            futures.add(pool.submit(() -> runOne(a, token)));
        }
        for (Future<?> f : futures) {
            try {
                f.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (ExecutionException e) {
                failures.add("Unexpected error: " + e.getCause());
            }
        }
    }

    private void runOne(Action a, CancellationToken token) {
        if (token.isCancelled()) {
            skipped.incrementAndGet();
            return;
        }
        try {
            perform(a);
        } catch (Exception e) {
            String msg = describe(a) + ": " + e.getMessage();
            failures.add(msg);
            listener.warn("FAILED " + msg);
        }
    }

    private void perform(Action a) throws IOException {
        if (a instanceof Action.Upload u) {
            upload(u);
        } else if (a instanceof Action.Update u) {
            update(u);
        } else if (a instanceof Action.Move m) {
            move(m);
        } else if (a instanceof Action.MoveFolder m) {
            moveFolder(m);
        } else if (a instanceof Action.Delete d) {
            delete(d);
        } else if (a instanceof Action.DeleteFolder f) {
            deleteFolder(f);
        }
    }

    private void upload(Action.Upload u) throws IOException {
        Path file = localFile(u.path());
        if (!unchanged(file, u.size(), u.stamp(), u.path())) {
            return;
        }
        String enc = codec.encodeFilePath(u.path(), u.size(), u.stamp());
        int slash = enc.lastIndexOf('/');
        String folder = slash < 0 ? "" : enc.substring(0, slash);
        String name = enc.substring(slash + 1);
        String folderId = store.ensureFolder(join(remoteRoot, folder));
        try (InputStream in = ContentCipher.encrypt(Files.newInputStream(file), u.size(), keys, iterations, kdfSalt)) {
            store.createFile(folderId, name, ContentCipher.encryptedSize(u.size()), in);
        }
        finished("Uploaded " + u.path() + " (" + PlanFile.humanSize(u.size()) + ")", u.size());
        warnIfChanged(file, u.size(), u.stamp(), u.path());
    }

    private void update(Action.Update u) throws IOException {
        Path file = localFile(u.path());
        RemoteStore.Item item = snapshot.fileItems().get(Entries.key(u.path()));
        if (item == null) {
            throw new IOException("the remote file was not found");
        }
        if (!unchanged(file, u.size(), u.newStamp(), u.path())) {
            return;
        }
        String newName = codec.encodeFileName(fileName(u.path()), u.size(), u.newStamp());
        try (InputStream in = ContentCipher.encrypt(Files.newInputStream(file), u.size(), keys, iterations, kdfSalt)) {
            store.replaceContent(item, ContentCipher.encryptedSize(u.size()), in);
        }
        // Only now does the name carry the new size and timestamp. If we crash before this, the old name
        // still describes the old state and the next run simply repeats the update.
        store.rename(item, newName);
        finished("Updated " + u.path() + " (" + PlanFile.humanSize(u.size()) + ")", u.size());
        warnIfChanged(file, u.size(), u.newStamp(), u.path());
    }

    private void move(Action.Move m) throws IOException {
        try {
            RemoteStore.Item item = snapshot.fileItems().get(Entries.key(m.path()));
            if (item == null) {
                throw new IOException("the remote file was not found");
            }
            String enc = codec.encodeFilePath(m.to(), m.size(), m.stamp());
            int slash = enc.lastIndexOf('/');
            String folder = slash < 0 ? "" : enc.substring(0, slash);
            String folderId = store.ensureFolder(join(remoteRoot, folder));
            store.moveAndRename(item, folderId, enc.substring(slash + 1));
            finished("Moved " + m.path() + " -> " + m.to(), 0);
        } catch (IOException | RuntimeException e) {
            failedMoveSources.add(Entries.key(m.path()));
            throw e;
        }
    }

    private void moveFolder(Action.MoveFolder m) throws IOException {
        try {
            RemoteStore.Item item = snapshot.folderItems().get(Entries.key(m.path()));
            if (item == null) {
                throw new IOException("the remote folder was not found");
            }
            String enc = codec.encodeFolderPath(m.to());
            int slash = enc.lastIndexOf('/');
            String parent = slash < 0 ? "" : enc.substring(0, slash);
            String parentId = store.ensureFolder(join(remoteRoot, parent));
            store.moveAndRename(item, parentId, enc.substring(slash + 1));
            finished("Moved folder " + m.path() + " -> " + m.to() + " (" + m.fileCount() + " files)", 0);
        } catch (IOException | RuntimeException e) {
            failedMoveSources.add(Entries.key(m.path()));
            throw e;
        }
    }

    private void delete(Action.Delete d) throws IOException {
        RemoteStore.Item item = snapshot.fileItems().get(Entries.key(d.path()));
        if (item != null) {
            store.delete(item);
        }
        finished("Deleted " + d.path(), 0);
    }

    private void deleteFolder(Action.DeleteFolder f) throws IOException {
        String prefix = Entries.key(f.path()) + "/";
        for (String failed : failedMoveSources) {
            if (failed.startsWith(prefix)) {
                listener.warn("Not deleting folder " + f.path() + ": moving " + failed + " out of it failed");
                skipped.incrementAndGet();
                return;
            }
        }
        RemoteStore.Item item = snapshot.folderItems().get(Entries.key(f.path()));
        if (item != null) {
            store.delete(item);
        }
        finished("Deleted folder " + f.path() + " (" + f.files().size() + " files)", 0);
    }

    // ---- helpers ----

    private Path localFile(String relPath) {
        return localRoot.resolve(relPath);
    }

    /** Re-checks the local file right before it is read; a file that changed since the scan is skipped. */
    private boolean unchanged(Path file, long size, String stamp, String path) throws IOException {
        BasicFileAttributes a = Files.readAttributes(file, BasicFileAttributes.class);
        if (a.size() != size || !Stamp.of(a).equals(stamp)) {
            listener.warn("Skipped " + path + ": it changed since the scan. Run plan again.");
            skipped.incrementAndGet();
            return false;
        }
        return true;
    }

    private void warnIfChanged(Path file, long size, String stamp, String path) {
        try {
            BasicFileAttributes a = Files.readAttributes(file, BasicFileAttributes.class);
            if (a.size() != size || !Stamp.of(a).equals(stamp)) {
                listener.warn(path + " changed while it was uploaded; the next plan will update it.");
            }
        } catch (IOException ignored) {
            // the file vanished; the next plan will notice
        }
    }

    private void finished(String message, long uploadedBytes) {
        done.incrementAndGet();
        bytesUploaded.addAndGet(uploadedBytes);
        listener.info(message);
    }

    private static String describe(Action a) {
        if (a instanceof Action.Move m) {
            return "move " + m.path() + " -> " + m.to();
        } else if (a instanceof Action.MoveFolder m) {
            return "move folder " + m.path() + " -> " + m.to();
        } else if (a instanceof Action.DeleteFolder f) {
            return "delete folder " + f.path();
        }
        return a.type().name().toLowerCase() + " " + a.path();
    }

    private static String fileName(String path) {
        return path.substring(path.lastIndexOf('/') + 1);
    }

    private static String trimSlashes(String p) {
        String s = p.replace('\\', '/');
        while (s.startsWith("/")) {
            s = s.substring(1);
        }
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    private static String join(String a, String b) {
        return a.isEmpty() ? b : b.isEmpty() ? a : a + "/" + b;
    }
}
