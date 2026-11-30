package com.onedrivesync;

import com.onedrivesync.crypto.ContentCipher;
import com.onedrivesync.crypto.FileHeader;
import com.onedrivesync.crypto.KeySet;
import com.onedrivesync.crypto.NameCipher;
import com.onedrivesync.crypto.PasswordProvider;
import com.onedrivesync.exec.ExecutionResult;
import com.onedrivesync.exec.LaneRunner;
import com.onedrivesync.exec.ProgressTracker;
import com.onedrivesync.exec.TransferOptions;
import com.onedrivesync.local.ExcludeMatcher;
import com.onedrivesync.model.Entries;
import com.onedrivesync.model.Entries.FileEntry;
import com.onedrivesync.model.NameCodec;
import com.onedrivesync.model.Stamp;
import com.onedrivesync.plan.PlanFile;
import com.onedrivesync.remote.RemoteScanner;
import com.onedrivesync.remote.RemoteStore;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Downloads a remote folder, decrypts names and content, and rebuilds it locally with the original
 * creation and modification times. Existing local files are never overwritten.
 */
public final class RestoreService {

    private static final String PART_SUFFIX = ".odsync-part";

    private final PasswordProvider passwords;
    private final RemoteStore remote;

    public RestoreService(PasswordProvider passwords, RemoteStore remote) {
        this.passwords = passwords;
        this.remote = remote;
    }

    public ExecutionResult restore(String remotePath, Path localRoot, int threads, ProgressListener listener,
                                   CancellationToken token) throws IOException {
        return restore(remotePath, localRoot, TransferOptions.withThreads(threads), listener, token);
    }

    public ExecutionResult restore(String remotePath, Path localRoot, TransferOptions options,
                                   ProgressListener listener, CancellationToken token) throws IOException {
        String passphrase = passwords.passphrase();
        listener.info("Listing OneDrive folder " + remotePath + " ...");
        List<RemoteStore.Item> items = remote.listRecursive(remotePath);
        RemoteStore.Item sample = RemoteScanner.findFirstFile(items);
        if (sample == null) {
            throw new IOException("Nothing to restore: no encrypted files found in " + remotePath);
        }
        FileHeader header;
        try {
            header = FileHeader.parse(remote.readRange(sample, 0, FileHeader.LENGTH));
        } catch (IllegalArgumentException e) {
            throw new IOException("Cannot read the header of remote file " + sample.path() + ": " + e.getMessage(), e);
        }
        KeySet keys = KeySet.derive(passphrase, header.kdfSalt(), header.iterations());
        if (!Arrays.equals(keys.check(), header.check())) {
            throw new WrongPassphraseException();
        }
        NameCodec codec = new NameCodec(new NameCipher(keys.nameKey()));
        RemoteScanner.Snapshot snapshot =
                new RemoteScanner(() -> codec, new ExcludeMatcher(List.of()), listener).decode(items);

        List<FileEntry> files = new ArrayList<>(snapshot.files().values());
        files.sort(Comparator.comparing(f -> f.path().toLowerCase()));
        long total = files.stream().mapToLong(FileEntry::size).sum();
        listener.info("Restoring " + files.size() + " files (" + PlanFile.humanSize(total) + ") to " + localRoot);

        Path root = localRoot.toAbsolutePath().normalize();
        Files.createDirectories(root);
        ProgressTracker tracker = new ProgressTracker(total, files.size(), 0);
        Run run = new Run(root, keys, listener, tracker, token);

        List<RestoreJob> big = new ArrayList<>();
        List<RestoreJob> small = new ArrayList<>();
        for (FileEntry f : files) {
            RemoteStore.Item item = snapshot.fileItems().get(Entries.key(f.path()));
            RestoreJob job = new RestoreJob(run, f, item);
            (options.isBig(f.size()) ? big : small).add(job);
        }
        big.sort(Comparator.comparingLong((RestoreJob j) -> j.entry.size()).reversed());

        ScheduledExecutorService ticker = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "progress-ticker");
            t.setDaemon(true);
            return t;
        });
        Runnable publish = () -> {
            try {
                tracker.stopping(token.isStopping(), token.isAborting());
                listener.progress(tracker.tick());
            } catch (RuntimeException e) {
                // progress is cosmetic
            }
        };
        ticker.scheduleAtFixedRate(publish, 2, 2, TimeUnit.SECONDS);
        try {
            LaneRunner.run(options.threads(), options.bigThreads(), big, small, token,
                    e -> run.failures.add("Unexpected error: " + e));
        } finally {
            ticker.shutdownNow();
            publish.run();
        }
        return new ExecutionResult(run.done.get(), run.skipped.get(), List.copyOf(run.failures), run.bytes.get(),
                token.isCancelled(), run.aborted.get());
    }

    private static final class RestoreJob implements LaneRunner.Job {
        final Run run;
        final FileEntry entry;
        final RemoteStore.Item item;

        RestoreJob(Run run, FileEntry entry, RemoteStore.Item item) {
            this.run = run;
            this.entry = entry;
            this.item = item;
        }

        @Override
        public void run() {
            run.one(entry, item);
        }

        @Override
        public void skip() {
            run.skipped.incrementAndGet();
            run.tracker.skipTransfer(entry.size());
        }
    }

    /** Counters and the per-file work of one restore. */
    private final class Run {
        final Path root;
        final KeySet keys;
        final ProgressListener listener;
        final ProgressTracker tracker;
        final CancellationToken token;
        final AtomicInteger done = new AtomicInteger();
        final AtomicInteger skipped = new AtomicInteger();
        final AtomicInteger aborted = new AtomicInteger();
        final AtomicLong bytes = new AtomicLong();
        final List<String> failures = Collections.synchronizedList(new ArrayList<>());

        Run(Path root, KeySet keys, ProgressListener listener, ProgressTracker tracker, CancellationToken token) {
            this.root = root;
            this.keys = keys;
            this.listener = listener;
            this.tracker = tracker;
            this.token = token;
        }

        void one(FileEntry e, RemoteStore.Item item) {
            ProgressTracker.Transfer t = tracker.begin(e.path(), e.size(), "downloading");
            try {
                if (restoreFile(e, item, t)) {
                    t.finish();
                } else {
                    t.skip();
                }
            } catch (Exception ex) {
                if (token.isAborting()) {
                    aborted.incrementAndGet();
                    listener.info("Aborted " + e.path());
                    t.skip();
                    return;
                }
                String msg = e.path() + ": " + ex.getMessage();
                failures.add(msg);
                listener.warn("FAILED " + msg);
                t.fail();
            }
        }

        /** @return false if the file was not restored because it exists already */
        private boolean restoreFile(FileEntry e, RemoteStore.Item item, ProgressTracker.Transfer t)
                throws IOException {
            Path target = safeTarget(e.path());
            if (Files.exists(target)) {
                BasicFileAttributes a = Files.readAttributes(target, BasicFileAttributes.class);
                skipped.incrementAndGet();
                if (a.size() == e.size() && Stamp.of(a).equals(e.stamp())) {
                    listener.debug("Already restored: " + e.path());
                } else {
                    listener.warn("Not overwriting the existing file " + e.path() + " (its content differs)");
                }
                return false;
            }
            Files.createDirectories(target.getParent());
            Path part = target.resolveSibling(target.getFileName() + PART_SUFFIX);
            try {
                long written = 0;
                try (InputStream raw = remote.openRead(item);
                     InputStream plain = ContentCipher.decrypt(raw, keys);
                     OutputStream out = Files.newOutputStream(part)) {
                    byte[] buf = new byte[256 * 1024];
                    int n;
                    while ((n = plain.read(buf)) != -1) {
                        out.write(buf, 0, n);
                        written += n;
                        t.sentUpTo(Math.min(written, Math.max(0, e.size() - 1)));
                    }
                }
                if (written != e.size()) {
                    throw new IOException("the name says " + e.size() + " bytes but the content has " + written);
                }
                FileTime time = Stamp.toFileTime(e.stamp());
                Files.getFileAttributeView(part, BasicFileAttributeView.class).setTimes(time, time, time);
                Files.move(part, target);
                done.incrementAndGet();
                bytes.addAndGet(written);
                listener.debug("Restored " + e.path() + " (" + PlanFile.humanSize(written) + ")");
                return true;
            } catch (IOException | RuntimeException ex) {
                try {
                    Files.deleteIfExists(part);
                } catch (IOException ignored) {
                    // the partial file is harmless and will be replaced by the next attempt
                }
                throw ex;
            }
        }

        /** Resolves a decoded relative path below the restore root, refusing anything that could escape it. */
        private Path safeTarget(String relPath) throws IOException {
            if (relPath.contains("\\") || relPath.contains(":")) {
                throw new IOException("unsafe path in the remote data");
            }
            Path target = root.resolve(relPath).normalize();
            if (!target.startsWith(root) || target.equals(root)) {
                throw new IOException("unsafe path in the remote data");
            }
            return target;
        }
    }
}
