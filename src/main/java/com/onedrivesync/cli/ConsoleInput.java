package com.onedrivesync.cli;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.BlockingDeque;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;

/**
 * The one reader of standard input. A single daemon thread reads lines into a queue, so several parts of
 * the program can take turns asking the user something (the plan file, the [y/N] question, a pasted login
 * address) without two threads blocking inside the same {@code readLine} and stealing each other's line.
 * A consumer that stops waiting simply stops polling; it never leaves a half-consumed line behind.
 */
final class ConsoleInput {

    private static final String EOF = new String("<eof>");
    private static final ConsoleInput SYSTEM = new ConsoleInput(
            new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)));

    private final BufferedReader reader;
    private final BlockingDeque<String> lines = new LinkedBlockingDeque<>();
    private boolean started;

    ConsoleInput(BufferedReader reader) {
        this.reader = reader;
    }

    static ConsoleInput system() {
        return SYSTEM;
    }

    private synchronized void start() {
        if (started) {
            return;
        }
        started = true;
        Thread t = new Thread(() -> {
            try {
                String line;
                while ((line = reader.readLine()) != null) {
                    lines.add(line);
                }
            } catch (IOException e) {
                // treat a read error like the end of the input
            }
            lines.add(EOF);
        }, "stdin-reader");
        t.setDaemon(true);
        t.start();
    }

    /** Waits for the next line; null at the end of the input. */
    String readLine() {
        start();
        try {
            String line = lines.takeFirst();
            if (line == EOF) {
                lines.addFirst(EOF); // every later call sees the end too
                return null;
            }
            return line;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    /**
     * Waits up to {@code millis} for a line.
     *
     * @return the line, {@code null} on timeout, or {@link #END} at the end of the input
     */
    String poll(long millis) throws InterruptedException {
        start();
        String line = lines.pollFirst(millis, TimeUnit.MILLISECONDS);
        if (line == EOF) {
            lines.addFirst(EOF);
            return END;
        }
        return line;
    }

    /** Returned by {@link #poll} when standard input is closed. */
    static final String END = new String("<end>");

    /** Gives a line back, so that the next {@link #readLine} gets it first. */
    void unread(String line) {
        lines.addFirst(line);
    }
}
