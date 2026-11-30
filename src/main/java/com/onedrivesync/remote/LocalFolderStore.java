package com.onedrivesync.remote;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.LongConsumer;
import java.util.stream.Stream;

/** A {@link RemoteStore} backed by a local folder; lets the whole pipeline run offline. */
public class LocalFolderStore implements RemoteStore {

    /** Suffix of a file that is still being written; such files are invisible to {@link #listRecursive}. */
    public static final String PART_SUFFIX = ".odsync-part";

    private final Path base;

    /** @param base folder that plays the role of the OneDrive root */
    public LocalFolderStore(Path base) {
        this.base = base.toAbsolutePath().normalize();
    }

    @Override
    public List<Item> listRecursive(String remotePath) throws IOException {
        Path root = resolve(remotePath);
        if (!Files.isDirectory(root)) {
            return List.of();
        }
        List<Item> items = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path p : (Iterable<Path>) walk::iterator) {
                if (p.equals(root) || p.getFileName().toString().endsWith(PART_SUFFIX)) {
                    continue;
                }
                String rel = root.relativize(p).toString().replace('\\', '/');
                boolean dir = Files.isDirectory(p);
                items.add(new Item(rel, dir, dir ? 0 : Files.size(p), p.toString()));
            }
        }
        return items;
    }

    @Override
    public byte[] readRange(Item file, long start, int length) throws IOException {
        try (InputStream in = Files.newInputStream(Path.of(file.id()))) {
            in.skipNBytes(start);
            return in.readNBytes(length);
        }
    }

    @Override
    public InputStream openRead(Item file) throws IOException {
        return Files.newInputStream(Path.of(file.id()));
    }

    @Override
    public String ensureFolder(String remotePath) throws IOException {
        return Files.createDirectories(resolve(remotePath)).toString();
    }

    @Override
    public void createFile(String folderId, String name, long size, InputStream data, LongConsumer onBytes)
            throws IOException {
        Path target = Path.of(folderId).resolve(name);
        if (Files.exists(target)) {
            throw new FileAlreadyExistsException(target.toString());
        }
        store(target, size, data, onBytes, false);
    }

    @Override
    public void replaceContent(Item file, long size, InputStream data, LongConsumer onBytes) throws IOException {
        store(Path.of(file.id()), size, data, onBytes, true);
    }

    /** Writes to a temporary file and renames it when complete, so a half-written file is never visible. */
    private static void store(Path target, long size, InputStream data, LongConsumer onBytes, boolean replace)
            throws IOException {
        Path part = target.resolveSibling(target.getFileName() + PART_SUFFIX);
        try {
            long written = 0;
            try (OutputStream out = Files.newOutputStream(part)) {
                byte[] buf = new byte[256 * 1024];
                int n;
                while ((n = data.read(buf)) != -1) {
                    out.write(buf, 0, n);
                    written += n;
                    onBytes.accept(n);
                }
            }
            if (written != size) {
                throw new IOException("Expected " + size + " bytes but got " + written);
            }
            if (replace) {
                Files.move(part, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } else {
                Files.move(part, target, StandardCopyOption.ATOMIC_MOVE);
            }
        } finally {
            Files.deleteIfExists(part);
        }
    }

    @Override
    public void rename(Item item, String newName) throws IOException {
        Path from = Path.of(item.id());
        Files.move(from, from.resolveSibling(newName));
    }

    @Override
    public void moveAndRename(Item file, String destFolderId, String newName) throws IOException {
        Files.move(Path.of(file.id()), Path.of(destFolderId).resolve(newName));
    }

    @Override
    public void delete(Item item) throws IOException {
        Path p = Path.of(item.id());
        if (!Files.exists(p)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(p)) {
            for (Path x : (Iterable<Path>) walk.sorted(Comparator.reverseOrder())::iterator) {
                Files.delete(x);
            }
        }
    }

    private Path resolve(String remotePath) {
        String p = remotePath.replace('\\', '/');
        while (p.startsWith("/")) {
            p = p.substring(1);
        }
        return p.isEmpty() ? base : base.resolve(p).normalize();
    }
}
