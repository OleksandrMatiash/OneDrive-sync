package com.onedrivesync;

import com.onedrivesync.crypto.FileHeader;
import com.onedrivesync.crypto.KeySet;
import com.onedrivesync.crypto.NameCipher;
import com.onedrivesync.crypto.PasswordProvider;
import com.onedrivesync.local.ExcludeMatcher;
import com.onedrivesync.local.LocalScanner;
import com.onedrivesync.model.Entries.FileEntry;
import com.onedrivesync.model.NameCodec;
import com.onedrivesync.plan.Action;
import com.onedrivesync.plan.Differ;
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
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

/** Entry point of the core for the {@code plan} phase. */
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

    public SyncPlan plan(Path localRoot, String remotePath, PlanOptions options, ProgressListener listener)
            throws IOException {
        String passphrase = passwords.passphrase();
        ExcludeMatcher excludes = new ExcludeMatcher(options.excludes());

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

        List<Action> actions = new ArrayList<>(Differ.diff(local, snapshot));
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
        int remoteCount = snapshot.files().size();
        if (deleted > 0 && deleted * 100 > (long) MASS_DELETE_PERCENT * remoteCount) {
            warnings.add("The plan deletes " + deleted + " of " + remoteCount + " remote files ("
                    + (deleted * 100 / remoteCount) + "%). Check that the local and OneDrive paths are correct "
                    + "and that the drive is mounted.");
        }

        return new SyncPlan(localRoot.toAbsolutePath().normalize().toString(), remotePath,
                LocalDateTime.now().truncatedTo(ChronoUnit.SECONDS), options.excludes(),
                iterations, kdfSalt, keys.check(), List.copyOf(actions), List.copyOf(warnings));
    }
}
