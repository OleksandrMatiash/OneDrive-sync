package com.onedrivesync.cli;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * The log file of one run: {@code OneDriveSync-<command>-<yyyy-MM-dd_HH-mm-ss>.log}, named after the start
 * of the process. Lines are queued and written by a background thread, so transfer threads never wait for
 * the disk; the file is flushed every second and when the log is closed, so little is lost on a crash.
 * Pre-authenticated URLs (their query part) and bearer tokens are removed before anything is written.
 */
final class FileLog implements AutoCloseable {

    private static final DateTimeFormatter NAME_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss", Locale.ROOT);
    private static final DateTimeFormatter LINE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT);
    private static final Pattern URL_QUERY = Pattern.compile("(https?://[^\\s?\"]+)\\?[^\\s\"]*");
    private static final Pattern BEARER = Pattern.compile("(?i)bearer\\s+[A-Za-z0-9._~+/=-]+");
    private static final String POISON = new String("<end>");

    private final Path path;
    private final BufferedWriter writer;
    private final BlockingQueue<String> queue = new LinkedBlockingQueue<>();
    private final Thread thread;
    private volatile boolean closed;

    private FileLog(Path path, BufferedWriter writer) {
        this.path = path;
        this.writer = writer;
        this.thread = new Thread(this::drain, "log-writer");
        this.thread.setDaemon(true);
        this.thread.start();
    }

    /**
     * Opens a new log file; an existing file is never overwritten.
     *
     * @return the log, or null if the file could not be created
     */
    static FileLog open(Path dir, String command, LocalDateTime start) {
        try {
            Files.createDirectories(dir);
            String base = "OneDriveSync-" + command + "-" + NAME_TIME.format(start);
            for (int i = 0; i < 100; i++) {
                Path file = dir.resolve(base + (i == 0 ? "" : "-" + i) + ".log");
                try {
                    BufferedWriter w = Files.newBufferedWriter(file, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW,
                            StandardOpenOption.WRITE);
                    return new FileLog(file, w);
                } catch (java.nio.file.FileAlreadyExistsException e) {
                    // another run started in the same second: try the next name
                }
            }
        } catch (IOException e) {
            // fall through: the caller continues without a log
        }
        return null;
    }

    Path path() {
        return path;
    }

    void log(String level, String message) {
        if (closed) {
            return;
        }
        String clean = redact(message);
        String stamp = LINE_TIME.format(LocalDateTime.now());
        for (String line : clean.split("\\R", -1)) {
            queue.add(stamp + " " + level + " " + line);
        }
    }

    static String redact(String text) {
        return BEARER.matcher(URL_QUERY.matcher(text).replaceAll("$1?<redacted>")).replaceAll("Bearer <redacted>");
    }

    private void drain() {
        try {
            while (true) {
                String line = queue.poll(1, TimeUnit.SECONDS);
                if (line == null) {
                    writer.flush();
                    continue;
                }
                if (line == POISON) {
                    break;
                }
                writer.write(line);
                writer.newLine();
            }
        } catch (IOException | InterruptedException e) {
            // the log is a convenience: stop writing, never disturb the run
        } finally {
            try {
                writer.flush();
                writer.close();
            } catch (IOException ignored) {
                // nothing more to do
            }
        }
    }

    /** Writes what is queued and closes the file. Safe to call more than once. */
    @Override
    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        queue.add(POISON);
        try {
            thread.join(5000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
