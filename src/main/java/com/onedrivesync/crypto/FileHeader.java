package com.onedrivesync.crypto;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** The 50-byte header of an encrypted file (format v1, big-endian). */
public record FileHeader(int version, int chunkSizeLog2, int iterations,
                         byte[] kdfSalt, byte[] fileSalt, byte[] check) {

    public static final int LENGTH = 50;
    public static final byte[] MAGIC = "ODS1".getBytes(StandardCharsets.US_ASCII);
    public static final int SALT_LENGTH = 16;

    public byte[] toBytes() {
        ByteBuffer b = ByteBuffer.allocate(LENGTH);
        b.put(MAGIC);
        b.put((byte) version);
        b.put((byte) chunkSizeLog2);
        b.putInt(iterations);
        b.put(kdfSalt);
        b.put(fileSalt);
        b.put(check);
        return b.array();
    }

    /** @throws IllegalArgumentException if the bytes are not a valid v1 header */
    public static FileHeader parse(byte[] bytes) {
        if (bytes.length < LENGTH) {
            throw new IllegalArgumentException("Header is too short: " + bytes.length + " bytes");
        }
        ByteBuffer b = ByteBuffer.wrap(bytes, 0, LENGTH);
        byte[] magic = new byte[4];
        b.get(magic);
        if (!Arrays.equals(magic, MAGIC)) {
            throw new IllegalArgumentException("Not an OneDriveSync encrypted file (bad magic)");
        }
        int version = b.get() & 0xff;
        if (version != 1) {
            throw new IllegalArgumentException("Unsupported format version " + version);
        }
        int log2 = b.get() & 0xff;
        int iterations = b.getInt();
        if (iterations <= 0) {
            throw new IllegalArgumentException("Invalid iteration count " + iterations);
        }
        byte[] kdfSalt = new byte[SALT_LENGTH];
        byte[] fileSalt = new byte[SALT_LENGTH];
        byte[] check = new byte[KeySet.CHECK_LENGTH];
        b.get(kdfSalt);
        b.get(fileSalt);
        b.get(check);
        return new FileHeader(version, log2, iterations, kdfSalt, fileSalt, check);
    }
}
