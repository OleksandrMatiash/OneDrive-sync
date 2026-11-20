package com.onedrivesync.crypto;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ContentCipherTest {

    private static final int CHUNK = ContentCipher.CHUNK_SIZE;
    private final KeySet keys = KeySet.derive("pw", new byte[16], 5);

    private byte[] encrypt(byte[] plain) throws IOException {
        return ContentCipher.encrypt(new ByteArrayInputStream(plain), plain.length, keys, 5, new byte[16]).readAllBytes();
    }

    private byte[] random(int size) {
        byte[] b = new byte[size];
        new Random(size).nextBytes(b);
        return b;
    }

    @Test
    void roundTripAndAnnouncedSizeForChunkBoundaries() throws IOException {
        for (int size : new int[]{0, 1, 1000, CHUNK - 1, CHUNK, CHUNK + 1, 2 * CHUNK, 2 * CHUNK + 17}) {
            byte[] plain = random(size);
            byte[] enc = encrypt(plain);
            assertEquals(ContentCipher.encryptedSize(size), enc.length, "encrypted size for " + size);
            byte[] back = ContentCipher.decrypt(new ByteArrayInputStream(enc), keys).readAllBytes();
            assertArrayEquals(plain, back, "round trip for " + size);
        }
    }

    @Test
    void tamperingAndTruncationAreDetected() throws IOException {
        byte[] enc = encrypt(random(2 * CHUNK + 5));

        byte[] flipped = enc.clone();
        flipped[FileHeader.LENGTH + 100] ^= 1;
        assertThrows(IOException.class,
                () -> ContentCipher.decrypt(new ByteArrayInputStream(flipped), keys).readAllBytes());

        // cut off after the first chunk: the new "last" chunk was not encrypted as last
        byte[] truncated = Arrays.copyOf(enc, FileHeader.LENGTH + CHUNK + ContentCipher.TAG_SIZE);
        assertThrows(IOException.class,
                () -> ContentCipher.decrypt(new ByteArrayInputStream(truncated), keys).readAllBytes());

        // header tampering is caught through the AAD (here: a bit of the iteration count)
        byte[] badHeader = enc.clone();
        badHeader[9] ^= 1;
        assertThrows(IOException.class,
                () -> ContentCipher.decrypt(new ByteArrayInputStream(badHeader), keys).readAllBytes());
    }

    @Test
    void wrongKeyIsRejected() throws IOException {
        byte[] enc = encrypt(random(100));
        KeySet other = KeySet.derive("other", new byte[16], 5);
        assertThrows(IOException.class, () -> ContentCipher.decrypt(new ByteArrayInputStream(enc), other));
    }

    @Test
    void sourceThatChangedLengthFailsInsteadOfProducingWrongData() {
        byte[] plain = random(10);
        assertThrows(IOException.class, () -> ContentCipher.encrypt(new ByteArrayInputStream(plain), 11, keys, 5,
                new byte[16]).readAllBytes());
        assertThrows(IOException.class, () -> ContentCipher.encrypt(new ByteArrayInputStream(plain), 9, keys, 5,
                new byte[16]).readAllBytes());
    }

    @Test
    void encryptingTwiceGivesDifferentCiphertext() throws IOException {
        byte[] plain = random(100);
        byte[] a = encrypt(plain);
        byte[] b = encrypt(plain);
        assertEquals(a.length, b.length);
        org.junit.jupiter.api.Assertions.assertFalse(Arrays.equals(a, b));
    }
}
