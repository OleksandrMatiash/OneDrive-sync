package com.onedrivesync.model;

import java.util.Optional;

/**
 * Remote file name: {@code <encodedBase><.ext> <size> <yyyy-MM-dd_HH-mm-ss>}.
 *
 * @param name  encoded name including the plain extension
 * @param size  plain content size in bytes
 * @param stamp timestamp string
 */
public record RemoteName(String name, long size, String stamp) {

    public String format() {
        return name + " " + size + " " + stamp;
    }

    /** Parses from the right; empty if the name does not follow the format. */
    public static Optional<RemoteName> parse(String full) {
        int p2 = full.lastIndexOf(' ');
        if (p2 < 0) {
            return Optional.empty();
        }
        String stamp = full.substring(p2 + 1);
        if (!Stamp.isValid(stamp)) {
            return Optional.empty();
        }
        int p1 = full.lastIndexOf(' ', p2 - 1);
        if (p1 <= 0) {
            return Optional.empty();
        }
        String sizeText = full.substring(p1 + 1, p2);
        if (sizeText.isEmpty() || sizeText.length() > 18 || !sizeText.chars().allMatch(c -> c >= '0' && c <= '9')) {
            return Optional.empty();
        }
        return Optional.of(new RemoteName(full.substring(0, p1), Long.parseLong(sizeText), stamp));
    }

    /** Index of the dot that starts the extension, or -1 (a leading dot does not count). */
    public static int extensionDot(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? dot : -1;
    }
}
