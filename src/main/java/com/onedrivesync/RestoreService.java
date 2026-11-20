package com.onedrivesync;

import com.onedrivesync.crypto.ContentCipher;
import com.onedrivesync.crypto.FileHeader;
import com.onedrivesync.crypto.KeySet;
import com.onedrivesync.crypto.NameCipher;
import com.onedrivesync.crypto.PasswordProvider;
import com.onedrivesync.exec.ExecutionResult;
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
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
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
        Run run = new Run(root, keys, listener);
        ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, threads));
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (FileEntry f : files) {
                RemoteStore.Item item = snapshot.fileItems().get(Entries.key(f.path()));
                futures.add(pool.submit(() -> run.one(f, item, token)));
            }
            for (Future<?> fut : futures) {
                try {
                    fut.get();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (ExecutionException e) {
                    run.failures.add("Unexpected error: " + e.getCause());
                }
            }
        } finally {
            pool.shutdownNow();
        }
        return new ExecutionResult(run.done.get(), run.skipped.get(), List.copyOf(run.failures), run.bytes.get(),
                token.isCancelled());
    }

    /** Counters and the per-file work of one restore. */
    private final class Run {
        final Path root;
        final KeySet keys;
        final ProgressListener listener;
        final AtomicInteger done = new AtomicInteger();
        final AtomicInteger skipped = new AtomicInteger();
        final AtomicLong bytes = new AtomicLong();
        final List<String> failures = Collections.synchronizedList(new ArrayList<>());

        Run(Path root, KeySet keys, ProgressListener listener) {
            this.root = root;
            this.keys = keys;
            this.listener = listener;
        }

        void one(FileEntry e, RemoteStore.Item item, CancellationToken token) {
            if (token.isCancelled()) {
                skipped.incrementAndGet();
                return;
            }
            try {
                restoreFile(e, item);
            } catch (Exception ex) {
                String msg = e.path() + ": " + ex.getMessage();
                failures.add(msg);
                listener.warn("FAILED " + msg);
            }
        }

        private void restoreFile(FileEntry e, RemoteStore.Item item) throws IOException {
            Path target = safeTarget(e.path());
            if (Files.exists(target)) {
                BasicFileAttributes a = Files.readAttributes(target, BasicFileAttributes.class);
                skipped.incrementAndGet();
                if (a.size() == e.size() && Stamp.of(a).equals(e.stamp())) {
                    listener.info("Already restored: " + e.path());
                } else {
                    listener.warn("Not overwriting the existing file " + e.path() + " (its content differs)");
                }
                return;
            }
            Files.createDirectories(target.getParent());
            Path part = target.resolveSibling(target.getFileName() + PART_SUFFIX);
            try {
                long written;
                try (InputStream raw = remote.openRead(item); InputStream plain = ContentCipher.decrypt(raw, keys)) {
                    written = Files.copy(plain, part, StandardCopyOption.REPLACE_EXISTING);
                }
                if (written != e.size()) {
                    throw new IOException("the name says " + e.size() + " bytes but the content has " + written);
                }
                FileTime time = Stamp.toFileTime(e.stamp());
                Files.getFileAttributeView(part, BasicFileAttributeView.class).setTimes(time, time, time);
                Files.move(part, target);
                done.incrementAndGet();
                bytes.addAndGet(written);
                listener.info("Restored " + e.path() + " (" + PlanFile.humanSize(written) + ")");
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
