package com.onedrivesync.plan;

import com.onedrivesync.plan.Action.Delete;
import com.onedrivesync.plan.Action.DeleteFolder;
import com.onedrivesync.plan.Action.Move;
import com.onedrivesync.plan.Action.Update;
import com.onedrivesync.plan.Action.Upload;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Writes the plan file (ARCHITECTURE.md section 8a): UTF-8 text, tab-separated columns, decoded paths. */
public final class PlanFile {

    /** Most files listed as comments under one folder delete. */
    static final int MAX_LISTED_FILES = 50;

    private static final DateTimeFormatter CREATED = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter FILE_STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss");

    private PlanFile() {
    }

    private static final Pattern HEADER_LINE = Pattern.compile("^#\\s+(local|remote|check|kdf|exclude):\\s*(.*)$");
    private static final String SIZE = "\\d+(?:\\.\\d+)? (?:B|KB|MB|GB|TB)";
    private static final String STAMP = "\\d{4}-\\d{2}-\\d{2}_\\d{2}-\\d{2}-\\d{2}";
    private static final Pattern SIZE_COLUMN = Pattern.compile("^" + SIZE + "$");
    private static final Pattern UPDATE_COLUMN = Pattern.compile("^(" + STAMP + ") -> (" + STAMP + ")$");
    private static final Pattern FOLDER_COLUMN = Pattern.compile("^(\\d+) files, " + SIZE + "$");

    /**
     * Reads and validates a plan file. Deleted and {@code #}-commented lines are skipped; a line that
     * does not have the exact syntax that {@link #render} produces is an error with its line number.
     */
    public static ParsedPlan read(Path file) throws IOException {
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        String local = null;
        String remote = null;
        String check = null;
        String kdf = null;
        List<String> excludes = new ArrayList<>();
        List<ParsedPlan.Entry> entries = new ArrayList<>();
        boolean actionSeen = false;
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            int no = i + 1;
            if (line.isBlank()) {
                continue;
            }
            if (line.startsWith("#")) {
                Matcher m = actionSeen ? null : HEADER_LINE.matcher(line);
                if (m != null && m.matches()) {
                    String value = m.group(2).trim();
                    switch (m.group(1)) {
                        case "local" -> local = value;
                        case "remote" -> remote = value;
                        case "check" -> check = value;
                        case "kdf" -> kdf = value;
                        default -> excludes.add(value);
                    }
                }
                continue;
            }
            actionSeen = true;
            entries.add(parseLine(line, no));
        }
        if (local == null || remote == null || check == null || kdf == null) {
            throw new PlanFormatException("The plan file header is incomplete (needs local, remote, check and kdf lines)");
        }
        try {
            String[] kdfParts = kdf.split("\\s+");
            if (kdfParts.length != 2) {
                throw new IllegalArgumentException("kdf must be '<iterations> <salt>'");
            }
            HexFormat hex = HexFormat.of();
            return new ParsedPlan(local, remote, hex.parseHex(check), Integer.parseInt(kdfParts[0]),
                    hex.parseHex(kdfParts[1]), List.copyOf(excludes), List.copyOf(entries));
        } catch (IllegalArgumentException e) {
            throw new PlanFormatException("The plan file header is invalid: " + e.getMessage());
        }
    }

    private static ParsedPlan.Entry parseLine(String line, int no) throws PlanFormatException {
        String[] p = line.split("\t", -1);
        switch (p[0]) {
            case "upload" -> {
                expect(p.length == 3 && SIZE_COLUMN.matcher(p[2]).matches(), no, line);
                return entry(no, Action.Type.UPLOAD, path(p[1], no, line), "", line);
            }
            case "update" -> {
                Matcher m = p.length == 4 ? UPDATE_COLUMN.matcher(p[3]) : null;
                expect(m != null && SIZE_COLUMN.matcher(p[2]).matches() && m.matches(), no, line);
                return entry(no, Action.Type.UPDATE, path(p[1], no, line), m.group(2), line);
            }
            case "move" -> {
                expect(p.length == 4 && p[2].startsWith("-> ") && SIZE_COLUMN.matcher(p[3]).matches(), no, line);
                return entry(no, Action.Type.MOVE, path(p[1], no, line), path(p[2].substring(3), no, line), line);
            }
            case "move-folder" -> {
                Matcher m = p.length == 4 ? FOLDER_COLUMN.matcher(p[3]) : null;
                expect(m != null && m.matches() && p[1].endsWith("/") && p[2].startsWith("-> ") && p[2].endsWith("/"),
                        no, line);
                path(p[1].substring(0, p[1].length() - 1), no, line);
                path(p[2].substring(3, p[2].length() - 1), no, line);
                return entry(no, Action.Type.MOVE, p[1], p[2].substring(3), line);
            }
            case "delete" -> {
                expect(p.length == 3 && SIZE_COLUMN.matcher(p[2]).matches(), no, line);
                return entry(no, Action.Type.DELETE, path(p[1], no, line), "", line);
            }
            case "delete-folder" -> {
                Matcher m = p.length == 3 ? FOLDER_COLUMN.matcher(p[2]) : null;
                expect(m != null && m.matches() && p[1].endsWith("/"), no, line);
                path(p[1].substring(0, p[1].length() - 1), no, line);
                return entry(no, Action.Type.DELETE, p[1], m.group(1), line);
            }
            default -> throw new PlanFormatException("Line " + no + ": unknown action '" + p[0] + "'");
        }
    }

    private static ParsedPlan.Entry entry(int no, Action.Type type, String path, String detail, String line) {
        return new ParsedPlan.Entry(no, type, path, detail, line);
    }

    private static void expect(boolean ok, int no, String line) throws PlanFormatException {
        if (!ok) {
            throw new PlanFormatException("Line " + no + " does not have the expected format and may have been edited: "
                    + line.replace('\t', ' '));
        }
    }

    private static String path(String p, int no, String line) throws PlanFormatException {
        boolean bad = p.isEmpty() || p.startsWith("/") || p.contains("\\") || p.contains(":");
        for (String seg : p.split("/", -1)) {
            if (seg.isEmpty() || seg.equals(".") || seg.equals("..")) {
                bad = true;
            }
        }
        expect(!bad, no, line);
        return p;
    }

    public static String defaultFileName(SyncPlan plan) {
        return "OneDriveSync-plan-" + FILE_STAMP.format(plan.created()) + ".txt";
    }

    public static void write(SyncPlan plan, Path file) throws IOException {
        Files.writeString(file, render(plan), StandardCharsets.UTF_8);
    }

    public static String render(SyncPlan plan) {
        StringBuilder sb = new StringBuilder();
        HexFormat hex = HexFormat.of();
        sb.append("# OneDriveSync plan\n");
        sb.append("# created: ").append(CREATED.format(plan.created())).append('\n');
        sb.append("# local:   ").append(plan.localRoot()).append('\n');
        sb.append("# remote:  ").append(plan.remotePath()).append('\n');
        sb.append("# check:   ").append(hex.formatHex(plan.check())).append('\n');
        sb.append("# kdf:     ").append(plan.kdfIterations()).append(' ').append(hex.formatHex(plan.kdfSalt())).append('\n');
        for (String ex : plan.excludes()) {
            sb.append("# exclude: ").append(ex).append('\n');
        }
        for (String w : plan.warnings()) {
            sb.append("# WARNING: ").append(w).append('\n');
        }
        sb.append("# Delete a line or put # in front of it to skip that action. Don't edit the lines themselves.\n");

        if (plan.isEmpty()) {
            sb.append("# Nothing to do: OneDrive is up to date.\n");
            return sb.toString();
        }

        section(sb, plan, Action.Type.MOVE, "MOVE", false);
        section(sb, plan, Action.Type.UPLOAD, "UPLOAD", true);
        section(sb, plan, Action.Type.UPDATE, "UPDATE", false);
        section(sb, plan, Action.Type.DELETE, "DELETE", false);
        return sb.toString();
    }

    private static void section(StringBuilder sb, SyncPlan plan, Action.Type type, String title, boolean withTotal) {
        List<Action> list = plan.actions().stream().filter(a -> a.type() == type).toList();
        if (list.isEmpty()) {
            return;
        }
        sb.append("## ").append(title).append(" (").append(list.size());
        if (withTotal) {
            sb.append(", ").append(humanSize(list.stream().mapToLong(a -> ((Upload) a).size()).sum()));
        }
        sb.append(")\n");
        for (Action a : list) {
            line(sb, a);
        }
    }

    private static void line(StringBuilder sb, Action a) {
        if (a instanceof Move m) {
            sb.append("move\t").append(m.path()).append("\t-> ").append(m.to()).append('\t')
                    .append(humanSize(m.size())).append('\n');
        } else if (a instanceof Action.MoveFolder m) {
            sb.append("move-folder\t").append(m.path()).append("/\t-> ").append(m.to()).append("/\t")
                    .append(m.fileCount()).append(" files, ").append(humanSize(m.totalSize())).append('\n');
        } else if (a instanceof Upload u) {
            sb.append("upload\t").append(u.path()).append('\t').append(humanSize(u.size())).append('\n');
        } else if (a instanceof Update u) {
            sb.append("update\t").append(u.path()).append('\t').append(humanSize(u.size())).append('\t')
                    .append(u.oldStamp()).append(" -> ").append(u.newStamp()).append('\n');
        } else if (a instanceof Delete d) {
            sb.append("delete\t").append(d.path()).append('\t').append(humanSize(d.size())).append('\n');
        } else if (a instanceof DeleteFolder f) {
            sb.append("delete-folder\t").append(f.path()).append("/\t").append(f.files().size()).append(" files, ")
                    .append(humanSize(f.totalSize())).append('\n');
            int shown = Math.min(MAX_LISTED_FILES, f.files().size());
            for (int i = 0; i < shown; i++) {
                sb.append("#   ").append(f.files().get(i)).append('\n');
            }
            if (f.files().size() > shown) {
                sb.append("#   ... and ").append(f.files().size() - shown).append(" more\n");
            }
        }
    }

    public static String humanSize(long bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        String[] units = {"KB", "MB", "GB", "TB"};
        double v = bytes;
        int i = -1;
        do {
            v /= 1024;
            i++;
        } while (v >= 1024 && i < units.length - 1);
        return String.format(Locale.ROOT, v >= 100 ? "%.0f %s" : "%.1f %s", v, units[i]);
    }
}
