package com.onedrivesync.remote;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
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

    private Path resolve(String remotePath) {
        String p = remotePath.replace('\\', '/');
        while (p.startsWith("/")) {
            p = p.substring(1);
        }
        return p.isEmpty() ? base : base.resolve(p).normalize();
    }
}
