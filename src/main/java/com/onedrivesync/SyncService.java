package com.onedrivesync;

import com.onedrivesync.crypto.ContentHash;
import com.onedrivesync.crypto.FileHeader;
import com.onedrivesync.crypto.KeySet;
import com.onedrivesync.crypto.NameCipher;
import com.onedrivesync.crypto.PasswordProvider;
import com.onedrivesync.exec.ExecutionResult;
import com.onedrivesync.exec.Executor;
import com.onedrivesync.exec.TransferOptions;
import com.onedrivesync.local.ExcludeMatcher;
import com.onedrivesync.local.LocalScanner;
import com.onedrivesync.model.Entries;
import com.onedrivesync.model.Entries.FileEntry;
import com.onedrivesync.model.NameCodec;
import com.onedrivesync.plan.Action;
import com.onedrivesync.plan.Differ;
import com.onedrivesync.plan.LocalHashes;
import com.onedrivesync.plan.ParsedPlan;
import com.onedrivesync.plan.PlanOptions;
import com.onedrivesync.plan.SyncPlan;
import com.onedrivesync.remote.RemoteScanner;
import com.onedrivesync.remote.RemoteStore;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;

/** Entry point of the core for the {@code plan} and {@code apply} phases. */
public final class SyncService {

    public static final int DEFAULT_KDF_ITERATIONS = 600_000;
    /** The plan warns when it deletes more than this share of the remote files. */
    static final int MASS_DELETE_PERCENT = 30;

    private final PasswordProvider passwords;
    private final RemoteStore remote;
    private final Path keyFile;
    private final int newKdfIterations;

    /**
     * @param keyFile            skipped by the local scan if it lies inside the synced folder (may be null)
     * @param newKdfIterations   PBKDF2 iterations for a new sync root (when the remote folder is empty)
     */
    public SyncService(PasswordProvider passwords, RemoteStore remote, Path keyFile, int newKdfIterations) {
        this.passwords = passwords;
        this.remote = remote;
        this.keyFile = keyFile;
        this.newKdfIterations = newKdfIterations;
    }

    /** Both sides scanned, with the keys that belong to the remote data. */
    private record Scan(KeySet keys, int iterations, byte[] kdfSalt, NameCodec codec,
                        Map<String, FileEntry> local, RemoteScanner.Snapshot snapshot) {
    }

    /**
     * Scans both sides and checks the passphrase against the remote data.
     *
     * @param fixedSalt when not null (apply), the salt and iterations the plan was made with: remote
     *                  data created with a different salt means the plan is stale
     */
    private Scan scan(Path localRoot, String remotePath, List<String> excludePatterns, int fixedIterations,
                      byte[] fixedSalt, ProgressListener listener) throws IOException {
        String passphrase = passwords.passphrase();
        ExcludeMatcher excludes = new ExcludeMatcher(excludePatterns);

        listener.info("Scanning local folder " + localRoot + " ...");
        CompletableFuture<Map<String, FileEntry>> localFuture = CompletableFuture.supplyAsync(() -> {
            try {
                return new LocalScanner(excludes, keyFile, listener).scan(localRoot);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        });

        listener.info("Listing OneDrive folder " + remotePath + " ...");
        List<RemoteStore.Item> items = remote.listRecursive(remotePath);

        // Password check against any one remote file; a fresh sync root gets a new salt.
        int iterations;
        byte[] kdfSalt;
        RemoteStore.Item sample = RemoteScanner.findFirstFile(items);
        KeySet keys;
        if (sample != null) {
            FileHeader header;
            try {
                header = FileHeader.parse(remote.readRange(sample, 0, FileHeader.LENGTH));
            } catch (IllegalArgumentException e) {
                throw new IOException("Cannot read the header of remote file " + sample.path() + ": " + e.getMessage(), e);
            }
            iterations = header.iterations();
            kdfSalt = header.kdfSalt();
            keys = KeySet.derive(passphrase, kdfSalt, iterations);
            if (!Arrays.equals(keys.check(), header.check())) {
                throw new WrongPassphraseException();
            }
            if (fixedSalt != null && (iterations != fixedIterations || !Arrays.equals(kdfSalt, fixedSalt))) {
                throw new IOException("The data in OneDrive was created with a different salt than the plan "
                        + "expects (the plan was made while the folder was empty). Run plan again.");
            }
        } else if (fixedSalt != null) {
            iterations = fixedIterations;
            kdfSalt = fixedSalt;
            keys = KeySet.derive(passphrase, kdfSalt, iterations);
        } else {
            iterations = newKdfIterations;
            kdfSalt = new byte[FileHeader.SALT_LENGTH];
            new SecureRandom().nextBytes(kdfSalt);
            keys = KeySet.derive(passphrase, kdfSalt, iterations);
            listener.info("The remote folder has no encrypted data yet; a new salt will be used.");
        }

        NameCodec codec = new NameCodec(new NameCipher(keys.nameKey()));
        RemoteScanner.Snapshot snapshot = new RemoteScanner(() -> codec, excludes, listener).decode(items);

        Map<String, FileEntry> local;
        try {
            local = localFuture.join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof UncheckedIOException u) {
                throw u.getCause();
            }
            throw e;
        }
        listener.info("Local files: " + local.size() + ", remote files: " + snapshot.files().size());
        return new Scan(keys, iterations, kdfSalt, codec, local, snapshot);
    }

    public SyncPlan plan(Path localRoot, String remotePath, PlanOptions options, ProgressListener listener)
            throws IOException {
        Scan scan = scan(localRoot, remotePath, options.excludes(), 0, null, listener);

        List<Action> actions = new ArrayList<>(Differ.diff(scan.local(), scan.snapshot(),
                options.hash() ? localHashes(localRoot, scan.keys(), listener) : null));
        actions.removeIf(a -> !options.allows(a.type()));

        List<String> warnings = new ArrayList<>();
        long deleted = 0;
        for (Action a : actions) {
            if (a instanceof Action.Delete) {
                deleted++;
            } else if (a instanceof Action.DeleteFolder f) {
                deleted += f.files().size();
            }
        }
        int remoteCount = scan.snapshot().files().size();
        if (deleted > 0 && deleted * 100 > (long) MASS_DELETE_PERCENT * remoteCount) {
            warnings.add("The plan deletes " + deleted + " of " + remoteCount + " remote files ("
                    + (deleted * 100 / remoteCount) + "%). Check that the local and OneDrive paths are correct "
                    + "and that the drive is mounted.");
        }

        return new SyncPlan(localRoot.toAbsolutePath().normalize().toString(), remotePath,
                LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS), options.excludes(),
                scan.iterations(), scan.kdfSalt(), scan.keys().check(), List.copyOf(actions), List.copyOf(warnings),
                options.hash());
    }

    /** Hashes local files in parallel (the work is mostly disk reads). */
    private static LocalHashes localHashes(Path localRoot, KeySet keys, ProgressListener listener) {
        return files -> {
            Map<String, String> result = new ConcurrentHashMap<>();
            if (files.isEmpty()) {
                return result;
            }
            listener.info("Hashing " + files.size() + " local files ...");
            try {
                files.parallelStream().forEach(f -> {
                    try {
                        result.put(Entries.key(f.path()), ContentHash.of(localRoot.resolve(f.path()), keys));
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                });
            } catch (UncheckedIOException e) {
                throw e.getCause();
            }
            return result;
        };
    }

    /**
     * What {@code apply} is about to do: the plan file's actions that are still valid after a fresh scan.
     */
    public static final class ApplyPreview {
        private final List<Action> toRun;
        private final List<String> skipped;
        private final int notInPlan;
        private final Path localRoot;
        private final String remotePath;
        private final Scan scan;

        private ApplyPreview(List<Action> toRun, List<String> skipped, int notInPlan, Path localRoot,
                             String remotePath, Scan scan) {
            this.toRun = toRun;
            this.skipped = skipped;
            this.notInPlan = notInPlan;
            this.localRoot = localRoot;
            this.remotePath = remotePath;
            this.scan = scan;
        }

        /** Fresh actions (with current sizes and timestamps) that are in the plan file and still valid. */
        public List<Action> toRun() {
            return toRun;
        }

        /** Plan file lines that will not run, each with the reason. */
        public List<String> skipped() {
            return skipped;
        }

        /** Actions in the fresh plan that are not in the plan file (new changes, or lines the user removed). */
        public int notInPlan() {
            return notInPlan;
        }

        public Path localRoot() {
            return localRoot;
        }
    }

    /**
     * Validates the plan against the key, scans both sides again and decides which of the plan file's
     * actions can still run (ARCHITECTURE.md section 8a). Changes nothing.
     */
    public ApplyPreview prepareApply(ParsedPlan plan, ProgressListener listener) throws IOException {
        KeySet planKeys = KeySet.derive(passwords.passphrase(), plan.kdfSalt(), plan.kdfIterations());
        if (!Arrays.equals(planKeys.check(), plan.check())) {
            throw new IOException("The key file has changed since the plan was made. Run plan again.");
        }
        Path localRoot = Path.of(plan.localRoot());
        Scan scan = scan(localRoot, plan.remotePath(), plan.excludes(), plan.kdfIterations(), plan.kdfSalt(), listener);

        List<Action> fresh = Differ.diff(scan.local(), scan.snapshot(),
                plan.hash() ? localHashes(localRoot, scan.keys(), listener) : null);
        Map<String, Action> byFullKey = new HashMap<>();
        Set<String> identities = new HashSet<>();
        for (Action a : fresh) {
            ParsedPlan.Entry e = ParsedPlan.entryOf(a);
            byFullKey.put(e.fullKey(), a);
            identities.add(e.identity());
        }

        List<Action> toRun = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (ParsedPlan.Entry e : plan.entries()) {
            String text = e.text().replace('\t', ' ');
            Action match = byFullKey.get(e.fullKey());
            if (match != null) {
                if (seen.add(e.fullKey())) {
                    toRun.add(match);
                }
            } else if (identities.contains(e.identity())) {
                skipped.add("Line " + e.line() + ": changed since the plan was made: " + text);
            } else {
                skipped.add("Line " + e.line() + ": no longer needed: " + text);
            }
        }
        return new ApplyPreview(toRun, skipped, fresh.size() - toRun.size(), localRoot, plan.remotePath(), scan);
    }

    /** Runs the actions of a preview that the user has approved. */
    public ExecutionResult execute(ApplyPreview preview, int threads, ProgressListener listener,
                                   CancellationToken token) throws IOException {
        return execute(preview, TransferOptions.withThreads(threads), listener, token);
    }

    /** Runs the actions of a preview that the user has approved. */
    public ExecutionResult execute(ApplyPreview preview, TransferOptions options, ProgressListener listener,
                                   CancellationToken token) throws IOException {
        Scan s = preview.scan;
        Executor executor = new Executor(remote, preview.localRoot, preview.remotePath, s.keys(), s.iterations(),
                s.kdfSalt(), s.codec(), s.snapshot(), listener);
        return executor.execute(preview.toRun, options, token);
    }
}
