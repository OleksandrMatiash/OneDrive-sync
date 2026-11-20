package com.onedrivesync.crypto;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.SecureRandom;
import java.util.Base64;

/** The {@code OneDriveSync.key} file: its whole content (minus trailing line breaks) is the passphrase. */
public final class KeyFile implements PasswordProvider {

    public static final String FILE_NAME = "OneDriveSync.key";

    private final Path path;

    public KeyFile(Path path) {
        this.path = path;
    }

    public Path path() {
        return path;
    }

    @Override
    public String passphrase() throws IOException {
        String text;
        try {
            text = Files.readString(path, StandardCharsets.UTF_8);
        } catch (NoSuchFileException e) {
            throw new IOException("Key file not found: " + path + ". Run 'init' to create it.", e);
        }
        if (!text.isEmpty() && text.charAt(0) == '﻿') {
            text = text.substring(1);
        }
        int end = text.length();
        while (end > 0 && (text.charAt(end - 1) == '\n' || text.charAt(end - 1) == '\r')) {
            end--;
        }
        text = text.substring(0, end);
        if (text.isEmpty()) {
            throw new IOException("Key file is empty: " + path);
        }
        return text;
    }

    /**
     * Creates the key file with a random 256-bit passphrase.
     *
     * @throws java.nio.file.FileAlreadyExistsException if the file exists; it is never overwritten
     */
    public static KeyFile create(Path path) throws IOException {
        byte[] random = new byte[32];
        new SecureRandom().nextBytes(random);
        String passphrase = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        Files.writeString(path, passphrase + System.lineSeparator(), StandardCharsets.UTF_8,
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        return new KeyFile(path);
    }
}
