package com.onedrivesync.cli;

import com.onedrivesync.exec.ProgressSnapshot;
import com.onedrivesync.plan.PlanFile;

import java.util.List;
import java.util.Locale;

/** Text formatting for the progress line. Pure functions, so they are easy to test. */
final class ProgressFormat {

    private static final int BAR_WIDTH = 20;

    private ProgressFormat() {
    }

    /** {@code [#####---------------]} with the given number of cells. */
    static String bar(int percent, int cells) {
        int p = Math.max(0, Math.min(100, percent));
        int filled = p * cells / 100;
        return "[" + "#".repeat(filled) + "-".repeat(cells - filled) + "]";
    }

    /** {@code 1:02:03}, or {@code 4:05} below one hour; "--:--" when unknown. */
    static String duration(long seconds) {
        if (seconds < 0) {
            return "--:--";
        }
        long h = seconds / 3600;
        long m = seconds % 3600 / 60;
        long s = seconds % 60;
        return h > 0 ? String.format(Locale.ROOT, "%d:%02d:%02d", h, m, s) : String.format(Locale.ROOT, "%d:%02d", m, s);
    }

    /** {@code 10.4/19.9 GB}: both numbers in the unit that suits the total. */
    static String sizes(long done, long total) {
        String[] units = {"B", "KB", "MB", "GB", "TB"};
        int u = 0;
        double scale = 1;
        while (total / scale >= 1024 && u < units.length - 1) {
            scale *= 1024;
            u++;
        }
        String fmt = u == 0 ? "%.0f" : "%.1f";
        return String.format(Locale.ROOT, fmt + "/" + fmt + " %s", done / scale, total / scale, units[u]);
    }

    static String speed(double bytesPerSecond) {
        return PlanFile.humanSize((long) bytesPerSecond) + "/s";
    }

    /** One status line, shortened step by step until it fits {@code maxWidth}. */
    static String statusLine(ProgressSnapshot s, int maxWidth) {
        String count = String.format(Locale.ROOT, "%,d/%,d files", s.filesDone(), s.filesTotal());
        String eta = s.etaSeconds() < 0 ? "ETA calculating" : "ETA " + duration(s.etaSeconds());
        String active = s.active().isEmpty() ? "" : " (" + s.active().size() + " active)";
        String failed = s.failed() > 0 ? " " + s.failed() + " failed" : "";
        if (s.aborting()) {
            return fit("Aborting: stopping " + s.active().size() + " transfers ...", maxWidth);
        }
        if (s.stopping()) {
            return fit("Stopping: waiting for " + s.active().size() + " transfers ("
                    + PlanFile.humanSize(s.activeBytesLeft()) + " left). Ctrl+C again to abort.", maxWidth);
        }
        String pct = s.percent() + "%";
        String bar = bar(s.percent(), BAR_WIDTH);
        List<String> variants = List.of(
                bar + " " + pct + " " + sizes(s.bytesDone(), s.bytesTotal()) + " " + count + " "
                        + speed(s.bytesPerSecond()) + " " + eta + active + failed,
                bar + " " + pct + " " + sizes(s.bytesDone(), s.bytesTotal()) + " " + count + " "
                        + speed(s.bytesPerSecond()) + " " + eta + failed,
                bar(s.percent(), 10) + " " + pct + " " + sizes(s.bytesDone(), s.bytesTotal()) + " " + count + " "
                        + speed(s.bytesPerSecond()) + " " + eta + failed,
                bar(s.percent(), 10) + " " + pct + " " + count + " " + eta + failed,
                pct + " " + eta);
        for (String v : variants) {
            if (v.length() <= maxWidth) {
                return v;
            }
        }
        return fit(variants.get(variants.size() - 1), maxWidth);
    }

    private static String fit(String text, int maxWidth) {
        return text.length() <= maxWidth ? text : text.substring(0, Math.max(0, maxWidth - 3)) + "...";
    }
}
