package com.onedrivesync.remote;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/** A {@link RemoteStore} backed by a local folder; lets the whole pipeline run offline. */
public final class LocalFolderStore implements RemoteStore {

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
                if (p.equals(root)) {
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
    public void createFile(String folderId, String name, long size, InputStream data) throws IOException {
        Path target = Path.of(folderId).resolve(name);
        long written = Files.copy(data, target); // fails if the file exists
        if (written != size) {
            Files.deleteIfExists(target);
            throw new IOException("Expected " + size + " bytes but got " + written);
        }
    }

    @Override
    public void replaceContent(Item file, long size, InputStream data) throws IOException {
        Path target = Path.of(file.id());
        long written = Files.copy(data, target, StandardCopyOption.REPLACE_EXISTING);
        if (written != size) {
            throw new IOException("Expected " + size + " bytes but got " + written);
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
