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
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

/** Writes the plan file (ARCHITECTURE.md section 8a): UTF-8 text, tab-separated columns, decoded paths. */
public final class PlanFile {

    /** Most files listed as comments under one folder delete. */
    static final int MAX_LISTED_FILES = 50;

    private static final DateTimeFormatter CREATED = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter FILE_STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss");

    private PlanFile() {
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
