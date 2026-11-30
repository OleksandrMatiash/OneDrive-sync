package com.onedrivesync.cli;

import com.onedrivesync.exec.ProgressSnapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConsoleTest {

    @TempDir
    Path tmp;

    private static ProgressSnapshot snapshot(long done, long total, int files, int filesTotal, boolean stopping) {
        return new ProgressSnapshot(done, total, files, filesTotal, 0, 0, 0, 0, 11.2 * 1024 * 1024, 872, 120,
                List.of(new ProgressSnapshot.Active("a/b.bin", 100, 50, "uploading")), stopping, false);
    }

    @Test
    void formatsSizesDurationsAndBar() {
        assertEquals("0:05", ProgressFormat.duration(5));
        assertEquals("1:02:03", ProgressFormat.duration(3723));
        assertEquals("--:--", ProgressFormat.duration(-1));
        assertEquals("[#####---------------]", ProgressFormat.bar(25, 20));
        assertEquals("[####################]", ProgressFormat.bar(150, 20));
        assertEquals("10.0/20.0 MB", ProgressFormat.sizes(10L << 20, 20L << 20));
        assertEquals("5/10 B", ProgressFormat.sizes(5, 10));
    }

    @Test
    void statusLineFitsTheWidthAndShowsThePieces() {
        String line = ProgressFormat.statusLine(snapshot(10L << 30, 20L << 30, 8412, 16100, false), ConsoleProgress.MAX_WIDTH);
        assertTrue(line.length() <= ConsoleProgress.MAX_WIDTH, line.length() + ": " + line);
        assertTrue(line.contains("50%"), line);
        assertTrue(line.contains("8,412/16,100"), line);
        assertTrue(line.contains("ETA 14:32"), line);
        assertTrue(line.chars().allMatch(c -> c < 128), "ASCII only, for the legacy console code page: " + line);

        String narrow = ProgressFormat.statusLine(snapshot(10L << 30, 20L << 30, 8412, 16100, false), 30);
        assertTrue(narrow.length() <= 30, narrow);
    }

    @Test
    void statusLineExplainsAStopAndHowToAbort() {
        String line = ProgressFormat.statusLine(snapshot(1, 2, 0, 1, true), 100);
        assertTrue(line.startsWith("Stopping"), line);
        assertTrue(line.contains("Ctrl+C again"), line);
    }

    @Test
    void redrawingLeavesNoLeftoverCharactersAndMessagesGoAboveTheStatus() {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(buf, true, StandardCharsets.UTF_8);
        ConsoleProgress c = new ConsoleProgress(out, out, null, true, false);

        c.progress(snapshot(1L << 30, 20L << 30, 5, 100, false));
        c.progress(snapshot(2L << 30, 20L << 30, 6, 100, true));
        c.warn("something odd");
        c.finish();

        String text = buf.toString(StandardCharsets.UTF_8);
        assertTrue(text.contains("Warning: something odd"));
        assertTrue(text.contains("\r"), "the line is redrawn in place");
        assertTrue(text.endsWith("\r"), "the status line is wiped at the end");
        // no message is glued to a status line
        for (String part : text.split("\n")) {
            if (part.contains("Warning:")) {
                assertTrue(part.endsWith("Warning: something odd") || part.contains("\r"), part);
            }
        }
    }

    @Test
    void whenOutputIsRedirectedNoCarriageReturnsAreUsed() {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(buf, true, StandardCharsets.UTF_8);
        ConsoleProgress c = new ConsoleProgress(out, out, null, false, false);
        c.progress(snapshot(1, 2, 0, 1, false));
        c.info("hello");
        c.finish();
        // println ends lines with \r\n on Windows; a redraw is a \r that is not followed by \n
        assertFalse(buf.toString(StandardCharsets.UTF_8).replace("\r\n", "\n").contains("\r"));
    }

    @Test
    void debugGoesOnlyToTheLogUnlessVerbose() throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(buf, true, StandardCharsets.UTF_8);
        FileLog log = FileLog.open(tmp, "apply", LocalDateTime.of(2026, 11, 30, 15, 50, 27));
        ConsoleProgress c = new ConsoleProgress(out, out, log, false, false);
        c.debug("Uploaded a.txt");
        c.info("Scanning");
        c.warn("careful");
        c.close();

        assertFalse(buf.toString(StandardCharsets.UTF_8).contains("Uploaded a.txt"));
        String file = Files.readString(log.path(), StandardCharsets.UTF_8);
        assertTrue(file.contains(" INFO Uploaded a.txt"), file);
        assertTrue(file.contains(" INFO Scanning"), file);
        assertTrue(file.contains(" WARN careful"), file);
    }

    @Test
    void theLogIsNamedAfterTheStartTimeNeverOverwritesAndHidesSecrets() throws IOException {
        LocalDateTime start = LocalDateTime.of(2026, 11, 30, 15, 50, 27);
        FileLog first = FileLog.open(tmp, "apply", start);
        FileLog second = FileLog.open(tmp, "apply", start);

        assertEquals("OneDriveSync-apply-2026-11-30_15-50-27.log", first.path().getFileName().toString());
        assertNotEquals(first.path(), second.path(), "a second run in the same second gets its own file");

        first.log("INFO", "PUT https://upload.example/session?tempauth=SECRET123 Authorization: Bearer abc.DEF-123");
        first.log("INFO", "line one\nline two");
        first.close();
        second.close();

        String text = Files.readString(first.path(), StandardCharsets.UTF_8);
        assertFalse(text.contains("SECRET123"), text);
        assertFalse(text.contains("abc.DEF-123"), text);
        assertTrue(text.contains("https://upload.example/session?<redacted>"), text);
        assertEquals(3, text.lines().count(), "a multi-line message becomes one timestamped line per line");
        assertTrue(text.lines().allMatch(l -> l.matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d{3} \\w+ .*")), text);
    }
}
