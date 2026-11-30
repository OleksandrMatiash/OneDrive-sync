package com.onedrivesync.crypto;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.HexFormat;

/**
 * The content hash stored in remote file names: the first 8 bytes of {@code HMAC-SHA256(hashKey, content)},
 * as 16 lower-case hex characters. It is keyed, so a name reveals nothing about the content without the
 * key file.
 */
public final class ContentHash {

    private static final int BYTES = 8;

    private ContentHash() {
    }

    private static Mac newMac(KeySet keys) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(keys.hashKey(), "HmacSHA256"));
            return mac;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is not available", e);
        }
    }

    private static String hex(Mac mac) {
        return HexFormat.of().formatHex(mac.doFinal(), 0, BYTES);
    }

    /** Hashes a whole stream (the stream is not closed). */
    public static String of(InputStream in, KeySet keys) throws IOException {
        Mac mac = newMac(keys);
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) != -1) {
            mac.update(buf, 0, n);
        }
        return hex(mac);
    }

    public static String of(Path file, KeySet keys) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            return of(in, keys);
        }
    }

    /**
     * Passes the stream through and hashes it on the way; at the end of the stream it fails if the hash
     * differs from {@code expected}, which means the file changed after it was hashed.
     */
    public static InputStream verifying(InputStream in, KeySet keys, String expected) {
        return new Verifying(in, newMac(keys), expected);
    }

    private static final class Verifying extends FilterInputStream {
        private final Mac mac;
        private final String expected;
        private boolean checked;

        Verifying(InputStream in, Mac mac, String expected) {
            super(in);
            this.mac = mac;
            this.expected = expected;
        }

        @Override
        public int read() throws IOException {
            int b = in.read();
            if (b == -1) {
                finish();
            } else {
                mac.update((byte) b);
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = in.read(b, off, len);
            if (n == -1) {
                finish();
            } else {
                mac.update(b, off, n);
            }
            return n;
        }

        private void finish() throws IOException {
            if (!checked) {
                checked = true;
                if (!hex(mac).equals(expected)) {
                    throw new IOException("The file changed while it was being uploaded");
                }
            }
        }
    }
}
