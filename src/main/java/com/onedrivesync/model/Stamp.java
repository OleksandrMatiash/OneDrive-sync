package com.onedrivesync.model;

import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * File timestamp as stored in remote names: {@code max(creationTime, lastModifiedTime)} in the
 * machine's local time, formatted {@code yyyy-MM-dd_HH-mm-ss}. Stamps are compared as strings.
 */
public final class Stamp {

    private static final DateTimeFormatter FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss");

    private Stamp() {
    }

    public static String of(BasicFileAttributes attrs) {
        Instant created = attrs.creationTime().toInstant();
        Instant modified = attrs.lastModifiedTime().toInstant();
        return format(created.isAfter(modified) ? created : modified);
    }

    public static String format(Instant instant) {
        return FORMAT.format(instant.atZone(ZoneId.systemDefault()));
    }

    /** The instant a stamp stands for, in the machine's local time zone (the reverse of {@link #format}). */
    public static FileTime toFileTime(String stamp) {
        return FileTime.from(LocalDateTime.parse(stamp, FORMAT).atZone(ZoneId.systemDefault()).toInstant());
    }

    /** Cheap shape check: {@code yyyy-MM-dd_HH-mm-ss}. */
    public static boolean isValid(String s) {
        if (s.length() != 19) {
            return false;
        }
        for (int i = 0; i < 19; i++) {
            char c = s.charAt(i);
            boolean ok = switch (i) {
                case 4, 7, 13, 16 -> c == '-';
                case 10 -> c == '_';
                default -> c >= '0' && c <= '9';
            };
            if (!ok) {
                return false;
            }
        }
        return true;
    }
}
