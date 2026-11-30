package com.onedrivesync.model;

import java.util.Optional;

/**
 * Remote file name: {@code <encodedBase><.ext> <size> <yyyy-MM-dd_HH-mm-ss> <hash>}.
 *
 * @param name  encoded name including the plain extension
 * @param size  plain content size in bytes
 * @param stamp last modified time in UTC
 * @param hash  keyed hash of the plain content, {@value #HASH_LENGTH} lower-case hex characters
 */
public record RemoteName(String name, long size, String stamp, String hash) {

    public static final int HASH_LENGTH = 16;

    public String format() {
        return name + " " + size + " " + stamp + " " + hash;
    }

    /** Parses from the right; empty if the name does not follow the format. */
    public static Optional<RemoteName> parse(String full) {
        int p3 = full.lastIndexOf(' ');
        if (p3 < 0) {
            return Optional.empty();
        }
        String hash = full.substring(p3 + 1);
        if (!isHash(hash)) {
            return Optional.empty();
        }
        int p2 = full.lastIndexOf(' ', p3 - 1);
        if (p2 < 0) {
            return Optional.empty();
        }
        String stamp = full.substring(p2 + 1, p3);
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
        return Optional.of(new RemoteName(full.substring(0, p1), Long.parseLong(sizeText), stamp, hash));
    }

    private static boolean isHash(String s) {
        if (s.length() != HASH_LENGTH) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
                return false;
            }
        }
        return true;
    }

    /** Index of the dot that starts the extension, or -1 (a leading dot does not count). */
    public static int extensionDot(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? dot : -1;
    }
}
