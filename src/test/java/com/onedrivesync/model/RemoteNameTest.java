package com.onedrivesync.model;

import com.onedrivesync.crypto.KeySet;
import com.onedrivesync.crypto.NameCipher;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RemoteNameTest {

    private static final String HASH = "0123456789abcdef";

    @Test
    void parsesFromTheRightEvenWithSpacesInTheName() {
        RemoteName rn = RemoteName.parse("my big file.zip 2525300 2026-11-20_12-34-59 " + HASH).orElseThrow();
        assertEquals("my big file.zip", rn.name());
        assertEquals(2525300, rn.size());
        assertEquals("2026-11-20_12-34-59", rn.stamp());
        assertEquals(HASH, rn.hash());
        assertEquals("my big file.zip 2525300 2026-11-20_12-34-59 " + HASH, rn.format());
    }

    @Test
    void rejectsNamesWithoutMetadata() {
        assertFalse(RemoteName.parse("Recover.java").isPresent());
        assertFalse(RemoteName.parse("a 12 2026-11-20_12-34-59").isPresent()); // the old format, no hash
        assertFalse(RemoteName.parse("a 12 notastamp " + HASH).isPresent());
        assertFalse(RemoteName.parse("a x 2026-11-20_12-34-59 " + HASH).isPresent());
        assertFalse(RemoteName.parse(" 5 2026-11-20_12-34-59 " + HASH).isPresent());
        assertFalse(RemoteName.parse("a 5 2026-11-20_12-34-59 0123456789ABCDEF").isPresent()); // hex is lower case
        assertFalse(RemoteName.parse("a 5 2026-11-20_12-34-59 0123").isPresent());
    }

    @Test
    void extensionRules() {
        assertEquals(-1, RemoteName.extensionDot(".bashrc"));
        assertEquals(-1, RemoteName.extensionDot("README"));
        assertEquals(11, RemoteName.extensionDot("archive.tar.gz"));
    }

    @Test
    void codecRoundTripKeepsExtensionPlain() {
        NameCodec codec = new NameCodec(new NameCipher(KeySet.derive("pw", new byte[16], 5).nameKey()));
        String remote = codec.encodeFilePath("Docs/Звіт 2024/archive.tar.gz", 42, "2026-11-20_12-34-59", HASH);
        assertTrue(remote.endsWith(".gz 42 2026-11-20_12-34-59 " + HASH));
        String file = remote.substring(remote.lastIndexOf('/') + 1);
        String dir = remote.substring(0, remote.lastIndexOf('/'));
        assertEquals("Docs/Звіт 2024", codec.decodeFolderPath(dir));
        var decoded = codec.decodeFileName(file).orElseThrow();
        assertEquals("archive.tar.gz", decoded.name());
        assertEquals(42, decoded.size());
        assertEquals(HASH, decoded.hash());
    }

    @Test
    void stampIsUtcAndRoundTrips() {
        Instant t = Instant.parse("2026-11-20T12:34:59.789Z");
        assertEquals("2026-11-20_12-34-59", Stamp.format(t));
        assertEquals(Instant.parse("2026-11-20T12:34:59Z"), Stamp.toFileTime("2026-11-20_12-34-59").toInstant());
    }
}
