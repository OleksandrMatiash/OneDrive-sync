package com.onedrivesync.crypto;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ContentHashTest {

    private final KeySet keys = KeySet.derive("pw", new byte[16], 5);

    private static ByteArrayInputStream bytes(String s) {
        return new ByteArrayInputStream(s.getBytes());
    }

    @Test
    void hashIsSixteenLowerCaseHexCharactersAndDependsOnContentAndKey() throws IOException {
        String h = ContentHash.of(bytes("hello"), keys);
        assertEquals(16, h.length());
        assertTrue(h.matches("[0-9a-f]{16}"));
        assertEquals(h, ContentHash.of(bytes("hello"), keys));
        assertNotEquals(h, ContentHash.of(bytes("hellp"), keys));
        assertNotEquals(h, ContentHash.of(bytes("hello"), KeySet.derive("other", new byte[16], 5)));
    }

    @Test
    void verifyingStreamPassesDataAndFailsWhenTheContentDiffers() throws IOException {
        String h = ContentHash.of(bytes("hello"), keys);
        assertEquals("hello", new String(ContentHash.verifying(bytes("hello"), keys, h).readAllBytes()));
        assertThrows(IOException.class, () -> ContentHash.verifying(bytes("hellO"), keys, h).readAllBytes());
    }
}
