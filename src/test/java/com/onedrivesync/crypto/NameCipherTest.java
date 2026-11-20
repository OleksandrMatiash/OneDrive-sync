package com.onedrivesync.crypto;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NameCipherTest {

    private static NameCipher cipher(String pass) {
        return new NameCipher(KeySet.derive(pass, new byte[16], 10).nameKey());
    }

    @Test
    void roundTripPreservesCaseAndPassesThroughOtherCharacters() {
        NameCipher c = cipher("secret");
        String[] samples = {"Report 2024 (final)", "ПрИвІт Ґанок Єнот Їжак", "O'Brien ’s ʼx", "a-b_c.d", "日本語 ok", ""};
        for (String s : samples) {
            assertEquals(s, c.decode(c.encode(s)), s);
        }
    }

    @Test
    void encodingKeepsLengthAndCaseShape() {
        NameCipher c = cipher("secret");
        String in = "AbC dEf 123 ЖиТтЯ";
        String enc = c.encode(in);
        assertEquals(in.length(), enc.length());
        for (int i = 0; i < in.length(); i++) {
            assertEquals(Character.isUpperCase(in.charAt(i)), Character.isUpperCase(enc.charAt(i)));
            assertEquals(Character.isDigit(in.charAt(i)), Character.isDigit(enc.charAt(i)));
        }
        assertEquals(' ', enc.charAt(3));
        assertNotEquals(in, enc);
    }

    @Test
    void equalOriginalsOnlyDifferingInCaseStayEqualIgnoringCase() {
        NameCipher c = cipher("secret");
        assertEquals(c.encode("Hello").toLowerCase(), c.encode("hELLO").toLowerCase());
    }

    @Test
    void differentPassphrasesGiveDifferentMappingsAndSamePassphraseIsStable() {
        String text = "abcdefghijklmnopqrstuvwxyz0123456789";
        assertEquals(cipher("one").encode(text), cipher("one").encode(text));
        assertNotEquals(cipher("one").encode(text), cipher("two").encode(text));
    }

    @Test
    void mappingIsAPermutationOfEachAlphabet() {
        NameCipher c = cipher("perm");
        String latin = "abcdefghijklmnopqrstuvwxyz";
        assertEquals(26, c.encode(latin).chars().distinct().count());
        String cyr = "абвгґдеєёжзиіїйклмнопрстуфхцчшщъыьэюя";
        assertEquals(cyr.length(), c.encode(cyr).chars().distinct().count());
        assertTrue(c.encode(cyr).chars().allMatch(ch -> cyr.indexOf(ch) >= 0));
    }

    @Test
    void foldersAreEscapedWhenEncodingIsRejectedByWindows() {
        NameCipher c = cipher("secret");
        // "!x" must survive a round trip even though it starts with the escape character
        assertEquals("!x", c.decodeFolder(c.encodeFolder("!x")));
        assertEquals("Docs", c.decodeFolder(c.encodeFolder("Docs")));
        assertThrows(IllegalArgumentException.class, () -> c.encodeFolder("bad."));
        // find a name that encodes to a reserved word: decode "con" as if it were encoded
        String original = c.decode("con");
        String enc = c.encodeFolder(original);
        assertEquals("!con", enc);
        assertEquals(original, c.decodeFolder(enc));
    }

    @Test
    void checkAndKeysAreDeterministic() {
        KeySet a = KeySet.derive("pw", "0123456789abcdef".getBytes(StandardCharsets.US_ASCII), 5);
        KeySet b = KeySet.derive("pw", "0123456789abcdef".getBytes(StandardCharsets.US_ASCII), 5);
        assertEquals(8, a.check().length);
        assertEquals(java.util.Arrays.toString(a.check()), java.util.Arrays.toString(b.check()));
        assertNotEquals(java.util.Arrays.toString(a.nameKey()), java.util.Arrays.toString(a.fileKey(new byte[16])));
    }

    @Test
    void headerRoundTrip() {
        byte[] salt = new byte[16];
        salt[0] = 7;
        FileHeader h = new FileHeader(1, 20, 600000, salt, new byte[16], new byte[8]);
        byte[] bytes = h.toBytes();
        assertEquals(FileHeader.LENGTH, bytes.length);
        FileHeader p = FileHeader.parse(bytes);
        assertEquals(600000, p.iterations());
        assertEquals(7, p.kdfSalt()[0]);
        assertThrows(IllegalArgumentException.class, () -> FileHeader.parse(new byte[50]));
    }
}
