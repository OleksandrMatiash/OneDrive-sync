package com.onedrivesync.exec;

import com.onedrivesync.CancellationToken;
import com.onedrivesync.ProgressListener;
import com.onedrivesync.crypto.ContentCipher;
import com.onedrivesync.crypto.ContentHash;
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
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongConsumer;

/**
 * Carries out actions (ARCHITECTURE.md section 10). Order: moves, retimes, uploads and updates, deletes,
 * folder deletes; each group finishes before the next one starts. Uploads and updates run on two lanes
 * (see {@link TransferOptions}): a few workers take big files, the others small ones.
 * <p>
 * A failing action is reported and does not stop the others; re-running {@code plan} and {@code apply}
 * repeats whatever is left. Progress is reported to the listener every two seconds.
 * A stop request starts nothing new; an abort also interrupts the running transfers.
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
    private final AtomicInteger aborted = new AtomicInteger();
    private final AtomicLong bytesUploaded = new AtomicLong();
    private final List<String> failures = Collections.synchronizedList(new ArrayList<>());
    private final Set<String> failedMoveSources = ConcurrentHashMap.newKeySet();

    private long progressIntervalMillis = 2000;
    private ProgressTracker tracker;
    private CancellationToken token;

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

    /** How often {@link ProgressListener#progress} is called (default 2 seconds). */
    public Executor progressInterval(long millis) {
        this.progressIntervalMillis = Math.max(10, millis);
        return this;
    }

    public ExecutionResult execute(List<Action> actions, int threads, CancellationToken token) {
        return execute(actions, TransferOptions.withThreads(threads), token);
    }

    public ExecutionResult execute(List<Action> actions, TransferOptions options, CancellationToken token) {
        this.token = token;
        List<Action> transfers = actions.stream().filter(Executor::isTransfer).toList();
        long totalBytes = transfers.stream().mapToLong(Executor::sizeOf).sum();
        int others = actions.size() - transfers.size();
        this.tracker = new ProgressTracker(totalBytes, transfers.size(), others);

        ScheduledExecutorService ticker = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "progress-ticker");
            t.setDaemon(true);
            return t;
        });
        ticker.scheduleAtFixedRate(this::publishProgress, progressIntervalMillis, progressIntervalMillis,
                TimeUnit.MILLISECONDS);
        try {
            runOthers(options, token, actions.stream().filter(a -> a instanceof Action.Move).toList());
            runOthers(options, token, actions.stream().filter(a -> a instanceof Action.Retime).toList());
            runTransfers(options, token, transfers);
            runOthers(options, token, actions.stream().filter(a -> a instanceof Action.Delete).toList());
            runOthers(options, token, actions.stream().filter(a -> a instanceof Action.DeleteFolder).toList());
        } finally {
            ticker.shutdownNow();
            publishProgress();
        }
        return new ExecutionResult(done.get(), skipped.get(), List.copyOf(failures), bytesUploaded.get(),
                token.isCancelled(), aborted.get());
    }

    private void publishProgress() {
        try {
            tracker.stopping(token.isStopping(), token.isAborting());
            listener.progress(tracker.tick());
        } catch (RuntimeException e) {
            // progress is cosmetic: never let it disturb the transfers
        }
    }

    // ---- scheduling ----

    private static boolean isTransfer(Action a) {
        return a instanceof Action.Upload || a instanceof Action.Update;
    }

    private static long sizeOf(Action a) {
        return a instanceof Action.Upload u ? u.size() : a instanceof Action.Update u ? u.size() : 0;
    }

    private void runTransfers(TransferOptions options, CancellationToken token, List<Action> transfers) {
        List<TransferJob> big = new ArrayList<>();
        List<TransferJob> small = new ArrayList<>();
        for (Action a : transfers) {
            TransferJob job = new TransferJob(a);
            (options.isBig(job.size) ? big : small).add(job);
        }
        // big files: largest first, so the long ones start early; small files: by path, for folder locality
        big.sort(Comparator.comparingLong((TransferJob j) -> j.size).reversed());
        small.sort(Comparator.comparing(j -> j.action.path().toLowerCase()));
        LaneRunner.run(options.threads(), options.bigThreads(), big, small, token, this::crashed);
    }

    private void runOthers(TransferOptions options, CancellationToken token, List<Action> actions) {
        List<OtherJob> jobs = new ArrayList<>();
        for (Action a : actions) {
            jobs.add(new OtherJob(a));
        }
        LaneRunner.run(options.threads(), 0, List.of(), jobs, token, this::crashed);
    }

    private void crashed(Throwable e) {
        failures.add("Unexpected error: " + e);
        listener.warn("Unexpected error: " + e);
    }

    private final class TransferJob implements LaneRunner.Job {
        final Action action;
        final long size;

        TransferJob(Action action) {
            this.action = action;
            this.size = sizeOf(action);
        }

        @Override
        public void run() {
            runTransfer(action, size);
        }

        @Override
        public void skip() {
            skipped.incrementAndGet();
            tracker.skipTransfer(size);
        }
    }

    private final class OtherJob implements LaneRunner.Job {
        final Action action;

        OtherJob(Action action) {
            this.action = action;
        }

        @Override
        public void run() {
            runOther(action);
        }

        @Override
        public void skip() {
            skipped.incrementAndGet();
            tracker.otherSkipped();
        }
    }

    private void runTransfer(Action a, long size) {
        ProgressTracker.Transfer t = tracker.begin(a.path(), size, "hashing");
        try {
            boolean uploaded = a instanceof Action.Upload u ? upload(u, t) : update((Action.Update) a, t);
            if (!uploaded) {
                t.skip();
            }
        } catch (Exception e) {
            if (token.isAborting()) {
                aborted.incrementAndGet();
                listener.info("Aborted " + describe(a));
                t.skip();
            } else {
                String msg = describe(a) + ": " + e.getMessage();
                failures.add(msg);
                listener.warn("FAILED " + msg);
                t.fail();
            }
        }
    }

    private void runOther(Action a) {
        try {
            perform(a);
        } catch (Exception e) {
            if (token.isAborting()) {
                aborted.incrementAndGet();
                tracker.otherSkipped();
                listener.info("Aborted " + describe(a));
                return;
            }
            String msg = describe(a) + ": " + e.getMessage();
            failures.add(msg);
            listener.warn("FAILED " + msg);
            tracker.otherFailed();
        }
    }

    private void perform(Action a) throws IOException {
        if (a instanceof Action.Move m) {
            move(m);
        } else if (a instanceof Action.Retime r) {
            retime(r);
        } else if (a instanceof Action.Delete d) {
            delete(d);
        } else if (a instanceof Action.DeleteFolder f) {
            deleteFolder(f);
        }
    }

    // ---- actions ----

    /** @return false if the file was skipped (it changed since the scan) */
    private boolean upload(Action.Upload u, ProgressTracker.Transfer t) throws IOException {
        Path file = localFile(u.path());
        if (!unchanged(file, u.size(), u.stamp(), u.path())) {
            return false;
        }
        // the name carries the content hash, so the file is read once to hash it and once to upload it;
        // the upload fails if the content changed in between
        String hash = ContentHash.of(file, keys);
        String enc = codec.encodeFilePath(u.path(), u.size(), u.stamp(), hash);
        int slash = enc.lastIndexOf('/');
        String folder = slash < 0 ? "" : enc.substring(0, slash);
        String name = enc.substring(slash + 1);
        String folderId = store.ensureFolder(join(remoteRoot, folder));
        t.state("uploading");
        try (InputStream in = encrypted(file, u.size(), hash)) {
            store.createFile(folderId, name, ContentCipher.encryptedSize(u.size()), in, progressOf(t, u.size()));
        }
        t.finish();
        finished("Uploaded " + u.path() + " (" + PlanFile.humanSize(u.size()) + ")", u.size());
        warnIfChanged(file, u.size(), u.stamp(), u.path());
        return true;
    }

    /** @return false if the file was skipped (it changed since the scan) */
    private boolean update(Action.Update u, ProgressTracker.Transfer t) throws IOException {
        Path file = localFile(u.path());
        RemoteStore.Item item = snapshot.fileItems().get(Entries.key(u.path()));
        if (item == null) {
            throw new IOException("the remote file was not found");
        }
        if (!unchanged(file, u.size(), u.newStamp(), u.path())) {
            return false;
        }
        String hash = ContentHash.of(file, keys);
        String newName = codec.encodeFileName(fileName(u.path()), u.size(), u.newStamp(), hash);
        t.state("uploading");
        try (InputStream in = encrypted(file, u.size(), hash)) {
            store.replaceContent(item, ContentCipher.encryptedSize(u.size()), in, progressOf(t, u.size()));
        }
        // Only now does the name carry the new size and timestamp. If we crash before this, the old name
        // still describes the old state and the next run simply repeats the update.
        store.rename(item, newName);
        t.finish();
        finished("Updated " + u.path() + " (" + PlanFile.humanSize(u.size()) + ")", u.size());
        warnIfChanged(file, u.size(), u.newStamp(), u.path());
        return true;
    }

    /** Turns "stored bytes arrived" (encrypted size) into "plain bytes done" for the progress display. */
    private static LongConsumer progressOf(ProgressTracker.Transfer t, long plainSize) {
        long stored = ContentCipher.encryptedSize(plainSize);
        AtomicLong soFar = new AtomicLong();
        return n -> {
            long total = soFar.addAndGet(n);
            // a transfer is "done" only through finish(), so never report the full size from here
            long plain = (long) ((double) total / stored * plainSize);
            t.sentUpTo(Math.min(plain, Math.max(0, plainSize - 1)));
        };
    }

    private void move(Action.Move m) throws IOException {
        try {
            RemoteStore.Item item = snapshot.fileItems().get(Entries.key(m.path()));
            if (item == null) {
                throw new IOException("the remote file was not found");
            }
            // same content, so the hash in the name stays; size and timestamp are the local file's
            String hash = snapshot.files().get(Entries.key(m.path())).hash();
            String enc = codec.encodeFilePath(m.to(), m.size(), m.stamp(), hash);
            int slash = enc.lastIndexOf('/');
            String folder = slash < 0 ? "" : enc.substring(0, slash);
            String folderId = store.ensureFolder(join(remoteRoot, folder));
            store.moveAndRename(item, folderId, enc.substring(slash + 1));
            finishedOther("Moved " + m.path() + " -> " + m.to());
        } catch (IOException | RuntimeException e) {
            failedMoveSources.add(Entries.key(m.path()));
            throw e;
        }
    }

    /** Only the remote name changes: same content, new timestamp. */
    private void retime(Action.Retime r) throws IOException {
        RemoteStore.Item item = snapshot.fileItems().get(Entries.key(r.path()));
        if (item == null) {
            throw new IOException("the remote file was not found");
        }
        String hash = snapshot.files().get(Entries.key(r.path())).hash();
        store.rename(item, codec.encodeFileName(fileName(r.path()), r.size(), r.newStamp(), hash));
        finishedOther("Retimed " + r.path());
    }

    /** The encrypted content of a local file, checked against the hash that goes into its name. */
    private InputStream encrypted(Path file, long size, String hash) throws IOException {
        InputStream plain = ContentHash.verifying(Files.newInputStream(file), keys, hash);
        return ContentCipher.encrypt(plain, size, keys, iterations, kdfSalt);
    }

    private void delete(Action.Delete d) throws IOException {
        RemoteStore.Item item = snapshot.fileItems().get(Entries.key(d.path()));
        if (item != null) {
            store.delete(item);
        }
        finishedOther("Deleted " + d.path());
    }

    private void deleteFolder(Action.DeleteFolder f) throws IOException {
        String prefix = Entries.key(f.path()) + "/";
        for (String failed : failedMoveSources) {
            if (failed.startsWith(prefix)) {
                listener.warn("Not deleting folder " + f.path() + ": moving " + failed + " out of it failed");
                skipped.incrementAndGet();
                tracker.otherSkipped();
                return;
            }
        }
        RemoteStore.Item item = snapshot.folderItems().get(Entries.key(f.path()));
        if (item != null) {
            store.delete(item);
        }
        finishedOther("Deleted folder " + f.path() + " (" + f.files().size() + " files)");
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
        listener.debug(message);
    }

    private void finishedOther(String message) {
        done.incrementAndGet();
        tracker.otherDone();
        listener.debug(message);
    }

    private static String describe(Action a) {
        if (a instanceof Action.Move m) {
            return "move " + m.path() + " -> " + m.to();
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
