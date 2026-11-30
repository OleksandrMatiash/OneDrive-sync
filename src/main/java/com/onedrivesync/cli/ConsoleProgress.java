package com.onedrivesync.cli;

import com.onedrivesync.ProgressListener;
import com.onedrivesync.exec.ProgressSnapshot;

import java.io.PrintStream;

/**
 * The console side of a run: one status line that is redrawn in place (carriage return, works in cmd,
 * PowerShell and Windows Terminal), and messages that are printed above it. All console output goes
 * through one lock, so lines from different threads (and stdout and stderr) do not get mixed up.
 * <p>
 * Everything is also written to the {@link FileLog}. The screen shows only {@code info}, warnings and the
 * status; per-file detail ({@code debug}) goes to the file, unless {@code verbose} is set.
 * When the output is redirected (not interactive) there is no redrawing: a plain progress line is printed
 * every {@value #PLAIN_INTERVAL_MILLIS} ms.
 */
final class ConsoleProgress implements ProgressListener {

    /** Lines stay below this width so they never wrap (the redraw would leave garbage when they do). */
    static final int MAX_WIDTH = 78;
    private static final long PLAIN_INTERVAL_MILLIS = 30_000;
    private static final long LOG_INTERVAL_MILLIS = 30_000;

    private final PrintStream out;
    private final PrintStream err;
    private final FileLog log;
    private final boolean interactive;
    private final boolean verbose;

    private String status = "";
    private boolean statusShown;
    private int shownWidth;
    private long lastPlain;
    private long lastLogged;

    ConsoleProgress(PrintStream out, PrintStream err, FileLog log, boolean interactive, boolean verbose) {
        this.out = out;
        this.err = err;
        this.log = log;
        this.interactive = interactive;
        this.verbose = verbose;
    }

    @Override
    public void info(String message) {
        toLog("INFO", message);
        print(out, message);
    }

    @Override
    public void warn(String message) {
        toLog("WARN", message);
        print(err, "Warning: " + message);
    }

    @Override
    public void debug(String message) {
        toLog("INFO", message);
        if (verbose) {
            print(out, message);
        }
    }

    /** Writes to the log file only. */
    void logOnly(String level, String message) {
        toLog(level, message);
    }

    /** The log file, or null if none could be created. */
    java.nio.file.Path logPath() {
        return log == null ? null : log.path();
    }

    /** Flushes and closes the log file. */
    void close() {
        finish();
        if (log != null) {
            log.close();
        }
    }

    @Override
    public void progress(ProgressSnapshot s) {
        long now = System.currentTimeMillis();
        String line = ProgressFormat.statusLine(s, MAX_WIDTH);
        boolean logIt;
        synchronized (this) {
            logIt = now - lastLogged >= LOG_INTERVAL_MILLIS || s.stopping();
            if (logIt) {
                lastLogged = now;
            }
            if (interactive) {
                status = line;
                redraw();
            } else if (now - lastPlain >= PLAIN_INTERVAL_MILLIS) {
                lastPlain = now;
                out.println(line);
            }
        }
        if (logIt) {
            toLog("PROGRESS", line + " | " + s.filesDone() + " files, " + s.bytesDone() + " bytes done, "
                    + s.failed() + " failed, " + s.skipped() + " skipped");
        }
    }

    /** Removes the status line, so that the final summary starts on a clean line. */
    synchronized void finish() {
        if (statusShown) {
            out.print("\r" + " ".repeat(shownWidth) + "\r");
            out.flush();
            statusShown = false;
            shownWidth = 0;
        }
        status = "";
    }

    private synchronized void print(PrintStream stream, String message) {
        clearStatus();
        stream.println(message);
        stream.flush();
        redraw();
    }

    private void clearStatus() {
        if (interactive && statusShown) {
            out.print("\r" + " ".repeat(shownWidth) + "\r");
            statusShown = false;
        }
    }

    private void redraw() {
        if (!interactive || status.isEmpty()) {
            return;
        }
        // pad to the previous width so no characters of a longer line are left over
        String padded = status.length() < shownWidth ? status + " ".repeat(shownWidth - status.length()) : status;
        out.print("\r" + padded);
        out.flush();
        shownWidth = status.length();
        statusShown = true;
    }

    private void toLog(String level, String message) {
        if (log != null) {
            log.log(level, message);
        }
    }
}
