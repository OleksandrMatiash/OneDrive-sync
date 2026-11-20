package com.onedrivesync.local;

import com.onedrivesync.ProgressListener;
import com.onedrivesync.model.Entries;
import com.onedrivesync.model.Entries.FileEntry;
import com.onedrivesync.model.Stamp;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.text.Normalizer;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** Scans a local folder into {@code lower-cased path -> FileEntry}. */
public final class LocalScanner {

    private final ExcludeMatcher excludes;
    private final Path keyFile;
    private final ProgressListener listener;

    /**
     * @param keyFile the key file, skipped if it lies inside the scanned tree (may be null)
     */
    public LocalScanner(ExcludeMatcher excludes, Path keyFile, ProgressListener listener) {
        this.excludes = excludes;
        this.keyFile = keyFile == null ? null : keyFile.toAbsolutePath().normalize();
        this.listener = listener;
    }

    /** Built-in exclusion by file name: junk files and Office lock files. */
    public static boolean isJunkName(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        return n.equals("thumbs.db") || n.equals("desktop.ini") || n.startsWith("~$");
    }

    public Map<String, FileEntry> scan(Path root) throws IOException {
        Path absRoot = root.toAbsolutePath().normalize();
        if (!Files.isDirectory(absRoot)) {
            throw new IOException("Local folder does not exist: " + absRoot);
        }
        Map<String, FileEntry> result = new LinkedHashMap<>();
        Files.walkFileTree(absRoot, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                if (dir.equals(absRoot)) {
                    return FileVisitResult.CONTINUE;
                }
                if (attrs.isSymbolicLink()) {
                    return FileVisitResult.SKIP_SUBTREE;
                }
                return excludes.isExcluded(rel(absRoot, dir), true)
                        ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (!attrs.isRegularFile()) {
                    return FileVisitResult.CONTINUE;
                }
                if (isJunkName(file.getFileName().toString())
                        || (keyFile != null && file.equals(keyFile))) {
                    return FileVisitResult.CONTINUE;
                }
                String rel = rel(absRoot, file);
                if (excludes.isExcluded(rel, false)) {
                    return FileVisitResult.CONTINUE;
                }
                result.put(Entries.key(rel), new FileEntry(rel, attrs.size(), Stamp.of(attrs)));
                return FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFileFailed(Path file, IOException exc) {
                listener.warn("Cannot read " + file + ": " + exc.getMessage());
                return FileVisitResult.CONTINUE;
            }
        });
        return result;
    }

    private static String rel(Path root, Path p) {
        String s = root.relativize(p).toString().replace('\\', '/');
        return Normalizer.normalize(s, Normalizer.Form.NFC);
    }
}
