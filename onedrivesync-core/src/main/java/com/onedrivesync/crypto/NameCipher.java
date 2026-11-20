package com.onedrivesync.crypto;

import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.Locale;
import java.util.Set;

/**
 * Case-preserving monoalphabetic substitution cipher for names (ARCHITECTURE.md section 7).
 * <p>
 * Only the alphabets are fixed in code; the letter-to-letter mapping is computed at runtime from the
 * name key with a Fisher-Yates shuffle driven by {@code HMAC-SHA256(nameKey, className || counter)}
 * (counter = 4-byte big-endian, starting at 0). Random indexes use 32-bit unsigned values with
 * rejection sampling, so the shuffle is unbiased and reproducible by an independent implementation.
 */
public final class NameCipher {

    private static final String LATIN = "abcdefghijklmnopqrstuvwxyz";
    private static final String DIGITS = "0123456789";
    private static final String CYRILLIC = "абвгґдеєёжзиіїйклмнопрстуфхцчшщъыьэюя";

    private static final Set<String> RESERVED = Set.of(
            "con", "prn", "aux", "nul",
            "com1", "com2", "com3", "com4", "com5", "com6", "com7", "com8", "com9",
            "lpt1", "lpt2", "lpt3", "lpt4", "lpt5", "lpt6", "lpt7", "lpt8", "lpt9");

    /** Prefix that marks an escaped folder name. */
    private static final char ESCAPE = '!';

    private final Table[] tables;

    public NameCipher(byte[] nameKey) {
        this.tables = new Table[]{
                new Table("latin", LATIN, nameKey),
                new Table("digits", DIGITS, nameKey),
                new Table("cyrillic", CYRILLIC, nameKey)
        };
    }

    /** Encodes one path segment's text (a base name, without the extension). */
    public String encode(String text) {
        return map(Normalizer.normalize(text, Normalizer.Form.NFC), true);
    }

    public String decode(String text) {
        return map(text, false);
    }

    /**
     * Encodes a folder name. Names that Windows or OneDrive would reject after encoding get a
     * leading {@code !}; a name that already starts with {@code !} gets one too, so decoding is
     * unambiguous: a leading {@code !} is always an escape.
     */
    public String encodeFolder(String name) {
        if (name.endsWith(".") || name.endsWith(" ")) {
            throw new IllegalArgumentException("Folder names ending with a dot or a space are not supported: " + name);
        }
        String enc = encode(name);
        if (needsEscape(enc)) {
            return ESCAPE + enc;
        }
        return enc;
    }

    public String decodeFolder(String name) {
        if (!name.isEmpty() && name.charAt(0) == ESCAPE) {
            name = name.substring(1);
        }
        return decode(name);
    }

    private static boolean needsEscape(String enc) {
        if (enc.startsWith("~$") || enc.charAt(0) == ESCAPE) {
            return true;
        }
        int dot = enc.indexOf('.');
        String stem = (dot < 0 ? enc : enc.substring(0, dot)).toLowerCase(Locale.ROOT);
        return RESERVED.contains(stem);
    }

    private String map(String text, boolean forward) {
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            char out = c;
            for (Table t : tables) {
                char r = t.map(c, forward);
                if (r != c || t.contains(c)) {
                    out = r;
                    break;
                }
            }
            sb.append(out);
        }
        return sb.toString();
    }

    private static final class Table {
        private final String alphabet;
        private final char[] forward;
        private final char[] inverse;

        Table(String className, String alphabet, byte[] nameKey) {
            this.alphabet = alphabet;
            int n = alphabet.length();
            int[] perm = new int[n];
            for (int i = 0; i < n; i++) {
                perm[i] = i;
            }
            ByteStream rnd = new ByteStream(nameKey, className);
            for (int i = n - 1; i >= 1; i--) {
                int j = rnd.uniform(i + 1);
                int tmp = perm[i];
                perm[i] = perm[j];
                perm[j] = tmp;
            }
            forward = new char[n];
            inverse = new char[n];
            for (int i = 0; i < n; i++) {
                forward[i] = alphabet.charAt(perm[i]);
                inverse[perm[i]] = alphabet.charAt(i);
            }
        }

        boolean contains(char c) {
            return alphabet.indexOf(Character.toLowerCase(c)) >= 0;
        }

        char map(char c, boolean fwd) {
            char lower = Character.toLowerCase(c);
            int idx = alphabet.indexOf(lower);
            if (idx < 0) {
                return c;
            }
            char r = fwd ? forward[idx] : inverse[idx];
            return lower != c ? Character.toUpperCase(r) : r;
        }
    }

    private static final class ByteStream {
        private final byte[] key;
        private final byte[] className;
        private int counter;
        private byte[] block = new byte[0];
        private int pos;

        ByteStream(byte[] key, String className) {
            this.key = key;
            this.className = className.getBytes(StandardCharsets.UTF_8);
        }

        private int nextByte() {
            if (pos >= block.length) {
                byte[] msg = new byte[className.length + 4];
                System.arraycopy(className, 0, msg, 0, className.length);
                msg[className.length] = (byte) (counter >>> 24);
                msg[className.length + 1] = (byte) (counter >>> 16);
                msg[className.length + 2] = (byte) (counter >>> 8);
                msg[className.length + 3] = (byte) counter;
                counter++;
                block = KeySet.hmacSha256(key, msg);
                pos = 0;
            }
            return block[pos++] & 0xff;
        }

        private long nextUInt32() {
            long v = 0;
            for (int i = 0; i < 4; i++) {
                v = (v << 8) | nextByte();
            }
            return v;
        }

        /** Uniform value in [0, bound) by rejection sampling. */
        int uniform(int bound) {
            long range = 1L << 32;
            long limit = range - (range % bound);
            long v;
            do {
                v = nextUInt32();
            } while (v >= limit);
            return (int) (v % bound);
        }
    }
}
