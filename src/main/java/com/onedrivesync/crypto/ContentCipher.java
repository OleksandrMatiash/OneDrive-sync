package com.onedrivesync.crypto;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;

/**
 * Chunked AES-256-GCM streams (format v1, ARCHITECTURE.md section 6). Both directions stream with
 * constant memory (a few MiB), so large files never need temp files.
 * <p>
 * Chunk {@code i}: {@code AES-GCM(fileKey, nonce = i (8 bytes) || last (4 bytes), AAD = header)}, 16-byte tag.
 * An empty file is a single empty last chunk.
 */
public final class ContentCipher {

    public static final int CHUNK_LOG2 = 20;
    public static final int CHUNK_SIZE = 1 << CHUNK_LOG2;
    public static final int TAG_SIZE = 16;

    private static final SecureRandom RANDOM = new SecureRandom();

    private ContentCipher() {
    }

    /** Size of the encrypted file for a plain size, known before encrypting. */
    public static long encryptedSize(long plainSize) {
        long chunks = Math.max(1, (plainSize + CHUNK_SIZE - 1) >>> CHUNK_LOG2);
        return FileHeader.LENGTH + plainSize + (long) TAG_SIZE * chunks;
    }

    /**
     * Returns the encrypted form of {@code plain}: header followed by the chunks.
     *
     * @param expectedSize the plain size announced to the server; if the source turns out to have a
     *                     different length (the file changed while being read), reading fails
     */
    public static InputStream encrypt(InputStream plain, long expectedSize, KeySet keys, int iterations,
                                      byte[] kdfSalt) {
        byte[] fileSalt = new byte[FileHeader.SALT_LENGTH];
        RANDOM.nextBytes(fileSalt);
        byte[] header = new FileHeader(1, CHUNK_LOG2, iterations, kdfSalt, fileSalt, keys.check()).toBytes();
        return new Encrypting(plain, expectedSize, header, new SecretKeySpec(keys.fileKey(fileSalt), "AES"));
    }

    /** Decrypts a whole encrypted file; fails on a wrong key, tampering, reordering or truncation. */
    public static InputStream decrypt(InputStream encrypted, KeySet keys) throws IOException {
        byte[] header = encrypted.readNBytes(FileHeader.LENGTH);
        FileHeader parsed;
        try {
            parsed = FileHeader.parse(header);
        } catch (IllegalArgumentException e) {
            throw new IOException("Not a valid encrypted file: " + e.getMessage(), e);
        }
        if (!Arrays.equals(parsed.check(), keys.check())) {
            throw new IOException("The key does not match this file");
        }
        if (parsed.chunkSizeLog2() != CHUNK_LOG2) {
            throw new IOException("Unsupported chunk size 2^" + parsed.chunkSizeLog2());
        }
        return new Decrypting(encrypted, header, new SecretKeySpec(keys.fileKey(parsed.fileSalt()), "AES"));
    }

    private static Cipher cipher(int mode, SecretKeySpec key, long index, boolean last, byte[] header)
            throws GeneralSecurityException {
        byte[] nonce = ByteBuffer.allocate(12).putLong(index).putInt(last ? 1 : 0).array();
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(mode, key, new GCMParameterSpec(TAG_SIZE * 8, nonce));
        c.updateAAD(header);
        return c;
    }

    /** Shared plumbing: a buffer that is refilled chunk by chunk. */
    private abstract static class ChunkStream extends InputStream {
        protected final InputStream in;
        private byte[] buf;
        private int pos;
        protected boolean finished;
        protected long index;

        ChunkStream(InputStream in, byte[] firstBuffer) {
            this.in = in;
            this.buf = firstBuffer;
        }

        /** Next output chunk; sets {@code finished} after the last one. */
        protected abstract byte[] nextChunk() throws IOException;

        private boolean fill() throws IOException {
            while (pos >= buf.length) {
                if (finished) {
                    return false;
                }
                buf = nextChunk();
                pos = 0;
            }
            return true;
        }

        @Override
        public int read() throws IOException {
            if (!fill()) {
                return -1;
            }
            return buf[pos++] & 0xff;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) {
                return 0;
            }
            if (!fill()) {
                return -1;
            }
            int n = Math.min(len, buf.length - pos);
            System.arraycopy(buf, pos, b, off, n);
            pos += n;
            return n;
        }

        @Override
        public void close() throws IOException {
            in.close();
        }
    }

    private static final class Encrypting extends ChunkStream {
        private final long expected;
        private final byte[] header;
        private final SecretKeySpec key;
        private byte[] pending; // the next plain chunk, read ahead to know whether the current one is last
        private long plainRead;

        Encrypting(InputStream in, long expected, byte[] header, SecretKeySpec key) {
            super(in, header);
            this.expected = expected;
            this.header = header;
            this.key = key;
        }

        @Override
        protected byte[] nextChunk() throws IOException {
            byte[] cur = pending != null ? pending : in.readNBytes(CHUNK_SIZE);
            byte[] ahead = in.readNBytes(CHUNK_SIZE);
            pending = ahead;
            boolean last = ahead.length == 0;
            plainRead += cur.length;
            if (last) {
                finished = true;
                if (plainRead != expected) {
                    throw new IOException("The file changed while it was being read (expected " + expected
                            + " bytes, found " + plainRead + ")");
                }
            }
            try {
                return cipher(Cipher.ENCRYPT_MODE, key, index++, last, header).doFinal(cur);
            } catch (GeneralSecurityException e) {
                throw new IOException("Encryption failed", e);
            }
        }
    }

    private static final class Decrypting extends ChunkStream {
        private final byte[] header;
        private final SecretKeySpec key;
        private byte[] pending;

        Decrypting(InputStream in, byte[] header, SecretKeySpec key) {
            super(in, new byte[0]);
            this.header = header;
            this.key = key;
        }

        @Override
        protected byte[] nextChunk() throws IOException {
            int encChunk = CHUNK_SIZE + TAG_SIZE;
            byte[] cur = pending != null ? pending : in.readNBytes(encChunk);
            byte[] ahead = in.readNBytes(encChunk);
            pending = ahead;
            boolean last = ahead.length == 0;
            if (last) {
                finished = true;
            }
            if (cur.length < TAG_SIZE) {
                throw new IOException("The encrypted file is truncated");
            }
            try {
                return cipher(Cipher.DECRYPT_MODE, key, index++, last, header).doFinal(cur);
            } catch (AEADBadTagException e) {
                throw new IOException("The encrypted file is corrupted, truncated or reordered", e);
            } catch (GeneralSecurityException e) {
                throw new IOException("Decryption failed", e);
            }
        }
    }
}
