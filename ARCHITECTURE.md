# OneDriveSync — Architecture

> **Status: DRAFT.** Requirements are still being discussed. No implementation starts until this document is approved.

## 1. Goal and scope

OneDriveSync is a Java 17 command-line application. It mirrors one or more local folders to folders in a **OneDrive for Business** account, and it can restore them.

- **Direction:** one-way, local → OneDrive. The local folder is the source of truth. There is no two-way sync.
- **Privacy:** file names and folder names are encoded with a substitution cipher. File extensions stay readable. File content is encrypted with AES-256, and content must never be decodable without the passphrase.
- **Approval:** the app computes a plan (uploads, updates, moves, deletes), shows it, and applies it only after the user approves.
- **Constraints:** fast, minimal dependencies, ready for a future UI.
- **Empty local folders are not mirrored.** Remote folders that become empty after deletes or moves are removed.

## 2. Build and structure

A **single-module** Maven project, built as one runnable jar (`OneDriveSync.jar`, maven-shade-plugin).

- `com.onedrivesync.*` (everything except `cli`): the core: crypto, file format, name encoding, scanning, diff, Graph client, auth. **No console I/O.**
- `com.onedrivesync.cli`: `Main`, argument parsing, plan printing, `[y/N]` approval. The only package that prints or reads the console. A future UI would be another package that reuses the core unchanged.
- `Recover.java`: a single source file that needs only the JDK (see §9). It will live outside `src/` (e.g. `recovery/`), since it is not compiled into the jar.

**Dependencies**
- Runtime: `jackson-databind` only. HTTP is the JDK's `java.net.http.HttpClient`, and crypto is the JDK's own JCA.
- Tests: JUnit 5.
- No GraalVM.

### Core API (shared by the CLI and a future UI)

```java
SyncPlan plan = syncService.plan(localRoot, remotePath, progressListener);
// a UI may let the user untick individual actions in plan.actions()
syncService.execute(plan, progressListener, cancellationToken);
restoreService.restore(remotePath, localRoot, progressListener, cancellationToken);
```

The caller supplies a `PasswordProvider` (which reads the key file) and an `AuthPrompter` (which opens the browser). The core reports progress, per-file errors and completion as events, and it never prints anything.

### Package layout (core, under `com.onedrivesync`)

| Package | Responsibility |
|---|---|
| `crypto` | Key derivation, `ContentCipher` (chunked AES-GCM streams), `NameCipher` (substitution) |
| `model` | `LocalEntry`, `RemoteEntry`, `RemoteName` (parse and format of the encoded name) |
| `local` | `LocalScanner` |
| `remote` | `GraphClient` (retries, throttling), `Auth`, `RemoteScanner`, and the `RemoteStore` interface |
| `plan` | `Differ`, `SyncPlan`, `Action` (a sealed interface: `Upload`, `Update`, `Move`, `Delete`, `DeleteFolder`) |
| `exec` | `Executor`: ordering, the parallel transfer pool, progress |

`RemoteStore` has two implementations: Microsoft Graph, and a local folder. The local-folder one lets the whole pipeline be tested offline.

## 3. CLI

```
OneDriveSync plan    <localPath> [<oneDrivePath>] [--out plan.txt] [--exclude glob] [--no-delete] [--only upload,update,move,retime,delete] [--hash]
OneDriveSync apply   [<plan.txt>] [--threads N] [--big-threads B] [--big-threshold-mb M] [--verbose]
OneDriveSync restore [<oneDrivePath>] <localPath> [--threads N] [--big-threads B] [--big-threshold-mb M] [--verbose]
OneDriveSync verify  <localPath> [<oneDrivePath>] [--sample N] [--path sub]
OneDriveSync init
```

`<oneDrivePath>` is optional for `plan`, `restore` and `verify`: when it is left out, `oneDrivePath` from `OneDriveSync.properties` is used, and an argument on the command line wins. `apply` uses the folder recorded in the plan file.

Syncing is split into two commands: **`plan`** (read-only) and **`apply`** (the only command that writes to OneDrive). There is no combined `sync` command. To sync several folders, run `plan` / `apply` once per folder pair.

- **`init`** creates `OneDriveSync.key` in the application folder with a strong random passphrase and reminds the user to back it up. It refuses to overwrite an existing key file. It touches nothing in OneDrive: the first `apply` creates the remote folder, generates the salt and uploads `Recover.java`.
  It also creates a template `OneDriveSync.properties` (`clientId`, `tenantId`) for the Entra ID app registration; `ONEDRIVESYNC_CLIENT_ID` / `ONEDRIVESYNC_TENANT_ID` override it. The application folder (where `OneDriveSync.key` and `OneDriveSync.properties` live) is the folder the program is run from, or `ONEDRIVESYNC_HOME` if set.
- **`plan`** scans both sides, computes the plan (§8) and writes it to a plan file (§8a). It changes nothing.
- **`--hash`** (off by default) makes `plan` compare keyed content hashes of the local files with the hashes in the remote names (§8, rule 1). It is slower, because every local file that exists on both sides is read, but it finds changes that keep size and modified time, and it turns "only the timestamp changed" (touched, copied or restored files) into a cheap rename instead of an upload. The plan file records the choice, so `apply` follows it.
- **`--exclude <pattern>`** (repeatable) skips files or folders during `plan`.
  - Patterns are globs relative to `<localPath>`, matched case-insensitively. A pattern ending in `/` excludes a whole folder. Examples: `--exclude "Temp/"`, `--exclude "**/*.tmp"`, `--exclude "Photos/2024/raw/"`.
  - Excluded paths are ignored **on both sides**: they are never uploaded, and copies already in OneDrive are never deleted or moved.
  - The plan file header records the patterns, and `apply` uses the same ones for its fresh scan.
- **`apply`** reads the plan file, does a **fresh scan** of both sides, and runs only the actions that are both in the file and in the fresh plan (§8a). It shows a summary and asks `[y/N]` before running anything. If no plan file is given, it asks for one in the console, offering the newest `OneDriveSync-plan-*.txt` of the current folder as the default (press Enter to accept; surrounding quotes from a dragged file are removed).   `--threads N` (1–16, default 4) sets the number of parallel transfers; `--big-threads B` (default 2) of them take big files first and `--big-threshold-mb M` (default 100) says what "big" is (§10). All three can also be set in `OneDriveSync.properties` (`threads`, `bigThreads`, `bigThresholdMb`) or by `ONEDRIVESYNC_THREADS` / `ONEDRIVESYNC_BIG_THREADS` / `ONEDRIVESYNC_BIG_THRESHOLD_MB`; the command-line option wins. Individual failures are reported at the end and do not stop the other actions; the exit code is 1 if anything failed or the run was stopped. While it runs, one status line is redrawn every 2 seconds (§10a), and **Ctrl-C once stops after the running transfers finish, Ctrl-C twice aborts at once**. `--verbose` also prints the per-file lines, which otherwise go only to the log file (§10a).
  - It refuses to run if the key file no longer matches the plan's `check`, or if the OneDrive data was created with a different salt than the plan expects (the plan was made while the folder was empty and another run initialised it since): run `plan` again.
  - **`Recover.java` is not uploaded yet.** That step is added together with the recovery tool (§9).
- **`plan`, `apply`, `restore` and `verify`** never create a missing key file; they stop with an error that suggests `init`.
- **`restore`** downloads everything below `<oneDrivePath>`, decrypts names and content, and rebuilds the folders under `<localPath>` (created if missing), setting both the created and modified time from the remote name. It needs no confirmation because it never overwrites: an existing local file with the same size and timestamp counts as already restored, one with different content is left alone and reported. Each file is written to a temporary `.odsync-part` file and renamed when complete and verified (the size must match the remote name; a corrupted file fails the AES-GCM check), so an interrupted run leaves no half-written files and can simply be repeated. Failures are reported per file and the exit code is 1; `--threads N` (1–16, default 4) sets the parallel downloads (with the same big-file lane as `apply`). Ctrl-C works as in `apply`. Empty remote folders are not recreated.
- **`verify`** is read-only. It downloads and decrypts the remote files that the plan would consider up to date and compares them byte by byte with the local files. It reports corrupted or undecryptable files, size mismatches, content that differs despite matching size and timestamp, and pending changes. `--sample N` checks N random files; `--path <sub>` checks one subfolder.

## 4. Authentication

- **Flow:** OAuth 2.0 authorization code with **PKCE**, as a public client. No client secret is needed. If the app registration is of the "Web" platform (a confidential client), Entra insists on a secret: an optional `clientSecret` property (or `ONEDRIVESYNC_CLIENT_SECRET`) is then sent with the token requests. The public-client registration is recommended, because it keeps no secret on disk.
- **Entra ID app registration:** platform "Mobile and desktop applications", redirect URI `http://localhost` (Entra accepts any port for this exact value). If the registration uses another URI (for example under the "Web" platform, or with a path), set `redirectUri` in `OneDriveSync.properties` (or `ONEDRIVESYNC_REDIRECT_URI`), e.g. `http://localhost:8080/callback`. It must match the registration exactly and point to `localhost` or `127.0.0.1`. The local server listens on that port and path; if no port is given it picks a free one.
- **Steps:**
  1. Start the JDK's `com.sun.net.httpserver.HttpServer` on a free port.
  2. Open the browser with `Desktop.browse` at `https://login.microsoftonline.com/<tenant-id>/oauth2/v2.0/authorize`.
  3. The redirect delivers the `code` to the local server, and the browser shows "You can close this tab".
  4. Exchange the code plus the `code_verifier` for tokens.
- **Scopes:** `Files.ReadWrite offline_access`.
- **Refresh token:** kept **in memory only**, never written to disk. The user logs in once per run, and long runs renew the access token silently.
- Upload-session URLs are pre-authenticated, so a large file already uploading doesn't depend on the access token.

## 5. Secret

- The passphrase is stored in **`OneDriveSync.key`** in the application's root folder. The user never types it.
- **This file is the only way to decrypt the data.** Back it up somewhere other than this PC, and never in the OneDrive account.
- If the key file lies inside a synced folder, the scanner skips it.

## 6. Content encryption (format v1)

Everything in this section and in §7 is fixed for format version 1 and will be documented in `FORMAT.md`, so that data can be recovered independently of this app.

### Key derivation

```
masterKey = PBKDF2-HMAC-SHA256(passphrase as UTF-8, kdfSalt, iterations, 32 bytes)   // once per run
fileKey   = HMAC-SHA256(masterKey, "file"  || fileSalt)
nameKey   = HMAC-SHA256(masterKey, "names")
hashKey   = HMAC-SHA256(masterKey, "hash")
check     = first 8 bytes of HMAC-SHA256(masterKey, "check")
```

### File layout (big-endian)

| Offset | Size | Field |
|---|---|---|
| 0 | 4 | magic `"ODS1"` |
| 4 | 1 | version = 1 |
| 5 | 1 | chunkSizeLog2 = 20 (1 MiB) |
| 6 | 4 | PBKDF2 iterations (≈ 600 000) |
| 10 | 16 | kdfSalt (the same for the whole sync root) |
| 26 | 16 | fileSalt (random per file) |
| 42 | 8 | check |
| 50 | … | chunks |

### Chunks
- Each chunk is `AES-256-GCM(fileKey, nonce, AAD = header bytes 0..49)`, with a 16-byte tag.
- `nonce (12 bytes) = chunkIndex (8 bytes) || lastFlag (4 bytes: 0 or 1)`.
- An empty file is a single empty last chunk.
- Truncating, reordering or tampering with chunks is detected.

### Properties
- Encryption and decryption both stream with constant memory, which matters because the JDK's single-shot GCM decryption buffers the whole input.
- The encrypted size is known in advance: `50 + size + 16 × max(1, ceil(size / 1 MiB))`. Data therefore streams straight into a Graph upload session, with no temp files.
- There is no compression.

### Password check (no config file)
- At startup, the app downloads the first 50 bytes of any one remote file (an HTTP `Range` request), reads `kdfSalt`, derives the key and compares `check`. If they differ, the run stops with "wrong passphrase".
- This prevents a wrong passphrase from producing a "delete everything, upload everything" plan.
- If the remote folder is empty, the app generates a new `kdfSalt`, and the first uploaded file carries it.

## 7. Name encoding

### Substitution cipher
- The cipher is monoalphabetic and **case-preserving**. Each character class has one permutation, applied identically to lowercase and uppercase.
- OneDrive is case-insensitive: `qQ` and `Qq` would be the same name, and one would overwrite the other. Because of the case-preserving rule, encoded names collide only if the original names already collide, which Windows doesn't allow.
- Character classes (alphabets are fixed for v1):
  - Latin: `abcdefghijklmnopqrstuvwxyz`
  - Digits: `0123456789`
  - Cyrillic (Ukrainian): `абвгґдеєёжзиіїйклмнопрстуфхцчшщъыьэюя`, which includes the Ukrainian `ґ є і ї`. Uppercase forms (`Ґ Є І Ї`…) map through the same table.
- All other characters (spaces, punctuation, other scripts) pass through unchanged. This includes the Ukrainian apostrophe in all its forms (`'` U+0027, `’` U+2019, `ʼ` U+02BC). It can't join a letter class, because it has no uppercase form: if `А` and `а` both mapped to `'`, decoding would be ambiguous.
- **The mapping itself is never stored or hardcoded.** The code contains only the fixed alphabets (which characters are substituted) and the shuffle algorithm. The actual letter-to-letter mapping is computed at runtime from the passphrase: a different passphrase gives a completely different mapping. So the code, including the public `Recover.java`, reveals nothing without the key file.
- Names are normalized to Unicode NFC before encoding.
- **Permutation:** a Fisher–Yates shuffle driven by the byte stream `HMAC-SHA256(nameKey, className || counter)`, counter = 0, 1, 2, … The tables are built once per run, and decoding uses the inverse table.
- Encoding preserves length, which helps with OneDrive's 400-character path limit.
- **Folder-name guards:** reserved names (`CON`, `PRN`, `AUX`, `NUL`, `COM1`…) and a leading `~$` get a `!` prefix; a name that already starts with `!` gets one too, so a leading `!` in an encoded folder name is always an escape. Names with trailing dots or spaces cannot exist on Windows and are rejected. File names get this protection from the metadata suffix.

### Remote file name format

```
<encodedBase><.ext> <size> <yyyy-MM-dd_HH-mm-ss> <hash>
```

Examples:
- `djksdvm.zip 2525300 2026-11-20_12-34-59 3fa9c07d11b2e456`
- `djksdvm 2525300 2026-11-20_12-34-59 3fa9c07d11b2e456` (no extension)

Parsing rules:
- Read the name **from the right**: the last space-separated token is the content hash, the one before it the timestamp (UTC), the one before that the size in bytes, and the rest is the name. Spaces inside the name are therefore fine.
- The **hash** is the first 8 bytes of `HMAC-SHA256(hashKey, plain content)` as 16 lower-case hex characters. It is keyed, so it tells nothing about the content without the key file. It is computed on every upload and update (the file is read once to hash it and once to upload it; the upload fails if the content changed in between).
- The extension is the text after the last dot of the name, unless that dot is the leading character (`.bashrc` has no extension). The extension is kept in plain form. `archive.tar.gz` → encoded `archive.tar` + `.gz`.
- Remote folder names are just the encoded original names.

### Timestamp
- The timestamp is the local file's **`lastModifiedTime` in UTC**, truncated to whole seconds. The creation time is not used: a copied file has a new creation time but the same content, and the content hash (below) is what recognises that.
- Because it is UTC, changing the PC's time zone or daylight saving does not change any stored value.
- It is compared as the formatted string, so no date is ever parsed.
- Restore sets both the created and modified times from this value.

## 8. Change detection (diff)

All lookups are O(n) hash maps keyed by the **lower-cased relative path** (NTFS and OneDrive are both case-insensitive).

1. **On both sides:**
   - *Default (no hashes):* size or timestamp string differs → `Update`. This reads no file content.
   - *With `plan --hash`:* a size difference → `Update`. For files of equal size the local file is read and hashed, and the hash is compared with the one in the remote name. Different hash → `Update` (even if the timestamp is equal, which finds changes that keep size and modified time). Same hash but different timestamp → `Retime`: only the remote file is renamed to carry the new timestamp, nothing is uploaded. Same hash and timestamp → unchanged. Costs one full read of every local file that exists on both sides.
2. **Local only** → candidate `Upload`. **Remote only** → candidate `Delete`.
3. **Move or rename detection.** Match deletion candidates to upload candidates by `(size, timestamp)`, or with `--hash` by `(size, hash)` (so the timestamp may differ; only uploads of the same size as a deleted file are hashed); the extension may differ, so changing it is still a rename. The file keeps its remote hash. When the match is unique (exactly one candidate on each side), emit `Move` (one PATCH of `parentReference` and `name`) instead of upload + delete. A renamed or moved folder is not a special case: each of its files becomes a `Move`, and the old folder, now empty, is removed by rule 4.
4. **Collapsing deletes.** A remote folder that has no local file under it (so it would be empty once the plan is applied) becomes one `DeleteFolder`, for its topmost level only. The files inside that were deleted are listed with it; files that were moved out are not. Folders that hold excluded or unrecognised remote items are never removed.
5. **Safety.** Warn loudly when the plan deletes more than X % of the remote files (wrong path, unmounted drive). Deleted items go to the OneDrive recycle bin.

`--no-delete` and `--only …` filter the plan before it is written.

## 8a. Plan file and the plan → apply flow

### Plan file
- `plan` writes the file to `--out`, or by default to `OneDriveSync-plan-<yyyy-MM-dd_HH-mm-ss>.txt` in the current folder, and prints the totals.
- It is plain UTF-8 text with **decoded** paths. Columns are tab-separated, so paths with spaces are safe.
- The header stores the local path, the remote path, the creation time and the key's `check` value. So `apply` needs only the file, and it refuses to run if the key file has changed since.
- The header also stores `kdf: <iterations> <kdfSalt hex>` (not secret), so `apply` uses the same salt when the remote folder was empty at planning time, one `exclude:` line per pattern, `hash: yes|no` (`apply` plans the same way as `plan` did, so its fresh plan matches), and `WARNING:` lines.
- **Editing:** the user may delete a line or put `#` in front of it to skip that action. Changing a line is not allowed; `apply` reports it with its line number and stops.

```
# OneDriveSync plan
# created: 2026-11-20 14:02:11
# local:   D:\Docs
# remote:  /Backup/Docs
# check:   9f3a1c07e2b4d856
# kdf:     600000 1c54b9f759b202ca9e0fbb7be6923316
# hash:    yes
# Delete a line or put # in front of it to skip that action. Don't edit the lines themselves.
## MOVE (1)
move	Photos/2024/img_001.jpg	-> Photos/Archive/img_001.jpg	3.2 MB
## RETIME (1)
retime	Photos/2024/img_002.jpg	3.1 MB	2026-11-19_10-00-01 -> 2026-11-20_09-12-44
## UPLOAD (1, 2.4 MB)
upload	Docs/report.pdf	2.4 MB
## UPDATE (1)
update	Docs/budget.xlsx	120 KB	2026-11-19_10-00-01 -> 2026-11-20_09-12-44
## DELETE (2)
delete	Old/notes.txt	1 KB
delete-folder	Old/Drafts/	14 files, 23 MB
#   Old/Drafts/a.docx
#   Old/Drafts/b.docx
#   ...
```

- **Folder deletes** are a single `delete-folder` line, carried out with one request. The files inside the folder follow it as `#` comment lines, so the user can see what will be deleted; they are for information only. Keeping one file means skipping the whole folder line.

### Apply
1. Read and validate the plan file: the header, the key `check`, and line syntax.
2. Do a **fresh scan** of both sides and compute a fresh plan.
3. Match actions by **(type, path)**, plus the target path for moves and the new timestamp for updates:
   - **in the file and in the fresh plan, identical** → run it;
   - **in the file, but no longer in the fresh plan** (for example the file was already deleted) → skipped and reported as "no longer needed";
   - **in the file, but different in the fresh plan** (for example an update whose timestamp changed again) → skipped and reported as "changed since plan";
   - **in the fresh plan, but not in the file** (new changes, or lines the user removed) → not run. New changes are reported, with a suggestion to run `plan` again.
4. Show the summary of what will actually run and ask `[y/N]`.
5. Execute (§10).

### Skipping semantics
- **A skipped upload, update or delete** means nothing happens this time; the action appears again in the next plan.
- **A skipped move** means the file stays at its old remote path. No upload and no delete happen in its place.

## 9. Recovery tool (`Recover.java`)

- A single source file that needs only the JDK and no build:
  `java Recover.java <keyFile> <downloadedEncryptedDir> <outputDir> [--names-only]`
- **The app uploads it, unencrypted, to the OneDrive sync root**, next to the encrypted data. It contains no secrets.
- It works on a downloaded copy (a zip from the OneDrive web UI, or a folder synced by the OneDrive client), so it contains no Graph or login code.
- **Steps:**
  1. Read the passphrase and take `kdfSalt` from the header of any file.
  2. Derive `masterKey` and `nameKey`, and verify `check`.
  3. Rebuild the substitution tables from `nameKey` as in §7 and invert them. No mapping is hardcoded in the tool, so publishing it next to the data is safe.
  4. For each path segment: decode folder names. For files, split from the right into name / size / timestamp / hash, keep the extension, and decode the base name.
  5. Decrypt the chunks, verify the size against the name, and set the created and modified times from the timestamp.
- `--names-only` prints the decoded paths without decrypting, which helps find a single file.

## 10. Execution

### Order
Moves → retimes → uploads and updates → deletes → folder deletes. A move always runs before any delete that could remove its source, and a folder is never deleted if moving a file out of it failed.

### Two lanes for transfers
Uploads and updates run on `--threads N` workers (default 4), split into two lanes:
- **Big lane:** `--big-threads B` workers (default 2, clamped so that at least one worker is left for small files; 0 turns the lane off). They take files of at least `--big-threshold-mb` (default 100) first, largest first, so a long upload starts early. When no big file is left they help with the small ones.
- **Small lane:** the other `N − B` workers take small files only, in path order (folder locality helps the folder cache). So at most B big uploads run at once, and a huge file never blocks the small ones.
Moves, retimes and deletes run on all N workers. Memory use is about N × (one 5 MiB fragment plus the encryption read-ahead).

### Stop and abort (Ctrl-C)
`CancellationToken` has three states:
1. **Running.**
2. **Stopping** (first Ctrl-C): nothing new is started, queued actions are counted as skipped, and the transfers that are running finish. The later phases (deletes) do not start. The status line says how many transfers are being waited for and how much is left.
3. **Aborting** (second Ctrl-C): the worker threads are interrupted, so running transfers end at once and are reported as "aborted" (not as failures). A third Ctrl-C ends the process immediately.
Closing the console window or killing the process is the same as an abort that does not get to clean up, and it is safe for the same reason as below.

### Crash safety
- **A file counts as synced only when an item with its final name exists and its stored size is `encryptedSize(size in the name)`.** The app guarantees this on both sides:
  - Files under 4 MiB are one atomic `PUT`; larger ones go through an upload session, whose item appears only when the last fragment has arrived. A transfer that is stopped, aborted, killed or loses its connection therefore leaves nothing under a final name, and its unfinished session expires by itself (it is also deleted on a clean failure).
  - After the last request the app compares the stored size reported by OneDrive with the expected one; a new file with a wrong size is deleted again and the action fails.
  - **Placeholders:** an upload session that was aborted or killed can leave an invisible placeholder under the final name (not listed by the scan). New files are therefore created with `conflictBehavior=replace`, never `fail`: the name carries size, timestamp and hash, so an item with that name can only hold this content. If the server still answers `409 nameAlreadyExists`, the app looks the name up and uploads over that item by id. On a failure or abort the session is cancelled with a `DELETE` on its URL, sent from a helper thread because the aborted worker thread is already interrupted.
  - Whatever happens, `plan` compares the stored size of every remote file with the size in its name. A mismatch (a partial copy, a damaged file) is reported, never counts as synced, becomes an `update`, and is never used as the source of a `move`.
  - The offline test store (`LocalFolderStore`) writes to a `.odsync-part` file and renames it, so it has the same property.
- **No resume inside a file.** An interrupted large file is uploaded again from the beginning on the next `apply`.
- **Update:** upload the new content to the existing item id, then rename it to the new `size timestamp hash` suffix. If the app crashes in between, the old name still carries the old metadata, so the next run simply repeats the update. OneDrive keeps the version history.
- **Before each upload**, check the local size and timestamp again. If the file changed since the scan, skip it and report it. If the content changes while it is being read, the upload fails before the last fragment is sent.
- **Re-running is safe.** After any failure, stop or abort, run `apply` with the same plan file (or `plan` and `apply`) again: finished actions are "no longer needed", and the rest is done.

### 10a. Progress and log
- **Progress:** the core keeps counters (`ProgressTracker`) and publishes an immutable `ProgressSnapshot` to `ProgressListener.progress` every 2 seconds and once at the end. A file counts as done only when it is complete; the bytes of a file that fails or is skipped are taken back from the totals. Bytes are counted when OneDrive has accepted a fragment, not when they are read. The snapshot has bytes done/total, files done/total, percent, speed (smoothed over about 10 s), elapsed time, the transfers in flight, and an ETA. The ETA is the larger of "bytes left / byte rate" and "files left / file rate" (many small files are limited by per-file overhead), and it is not shown for the first 10 seconds.
- **Console (`cli.ConsoleProgress`, the only code that prints):** one ASCII status line redrawn in place with `\r` (works in cmd, PowerShell and Windows Terminal; at most 78 characters, so it never wraps), e.g. `[##########----------] 52% 10.4/19.9 GB 8,412/16,100 files 11.2 MB/s ETA 0:14:32 (4 active)`. Messages are printed above it under one lock. When the output is redirected, no redraw happens and a plain line is printed every 30 seconds. In classic cmd, clicking into the window starts text selection (QuickEdit) and pauses the output; the app prints a reminder.
- **Log file:** every run of `plan`, `apply` and `restore` writes `OneDriveSync-<command>-<yyyy-MM-dd_HH-mm-ss>.log` (start time of the process) to the `logs` folder of the application folder (`logDir` / `ONEDRIVESYNC_LOG_DIR` change it). It is never overwritten, written by a background thread and flushed every second. It holds the command line, the settings, every message including one line per uploaded, updated, moved or deleted file, skips with their reasons, failures with stack traces, retries and throttling, Ctrl-C events, a progress line every 30 seconds and the summary. Upload URLs (query part) and bearer tokens are removed; the passphrase and the tokens are never logged. The console shows only warnings, failures and the status line, unless `--verbose` is given.

## 11. Performance

| Area | Approach |
|---|---|
| Local scan | `Files.walkFileTree` (on Windows, attributes come with the directory listing). Exclusions: `Thumbs.db`, `desktop.ini`, `~$*`, the key file, and `--exclude` globs. |
| Remote scan | On Business, delta queries have historically worked only on the drive root. Default: a recursive `children` listing, 8 folders in parallel, with `$select=id,name,size,folder,parentReference`. Optional: a root delta with a cached `deltaLink`. Verify which works on the target tenant. |
| Transfers | `--threads` workers in two lanes (§10). Files under 4 MiB use a single `PUT`; larger ones use an upload session with 5 MiB fragments (a multiple of 320 KiB), which also gives smooth progress. |
| Folders | Parent folders are created explicitly (one `POST children` per missing level, remembered for the run), and files are then uploaded by parent id: `PUT /items/{parentId}:/{name}:/content`. |
| Small operations | Moves, renames and deletes are single requests that run on the same parallel pool. (`$batch`, 20 requests per call, is a possible later optimisation.) |
| Throttling | Honor `Retry-After` on 429 and 503, with exponential backoff. |

## 12. Open items

- Confirm whether delta queries work on a subfolder in the target tenant.
- The threshold X % for the mass-delete warning.
- Default exclusion list.
- Permanent exclusions (an exclusion list kept between runs): postponed. For now only `--exclude` on `plan`.
