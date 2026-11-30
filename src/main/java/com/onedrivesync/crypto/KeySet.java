package com.onedrivesync.crypto;

import javax.crypto.Mac;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;

/**
 * Keys derived from the passphrase (format v1, see ARCHITECTURE.md section 6).
 * <pre>
 * masterKey = PBKDF2-HMAC-SHA256(passphrase UTF-8, kdfSalt, iterations, 32 bytes)
 * fileKey   = HMAC-SHA256(masterKey, "file" || fileSalt)
 * nameKey   = HMAC-SHA256(masterKey, "names")
 * check     = first 8 bytes of HMAC-SHA256(masterKey, "check")
 * </pre>
 */
public final class KeySet {

    public static final int CHECK_LENGTH = 8;

    private final byte[] masterKey;

    private KeySet(byte[] masterKey) {
        this.masterKey = masterKey;
    }

    public static KeySet derive(String passphrase, byte[] kdfSalt, int iterations) {
        char[] chars = passphrase.toCharArray();
        try {
            PBEKeySpec spec = new PBEKeySpec(chars, kdfSalt, iterations, 256);
            // The JDK encodes the password characters as UTF-8 for PBKDF2.
            byte[] key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
            spec.clearPassword();
            return new KeySet(key);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("PBKDF2 is not available", e);
        } finally {
            Arrays.fill(chars, '\0');
        }
    }

    public byte[] nameKey() {
        return hmac("names".getBytes(StandardCharsets.UTF_8));
    }

    /** Key for the content hashes that go into file names. */
    public byte[] hashKey() {
        return hmac("hash".getBytes(StandardCharsets.UTF_8));
    }

    public byte[] check() {
        return Arrays.copyOf(hmac("check".getBytes(StandardCharsets.UTF_8)), CHECK_LENGTH);
    }

    public byte[] fileKey(byte[] fileSalt) {
        byte[] label = "file".getBytes(StandardCharsets.UTF_8);
        byte[] msg = Arrays.copyOf(label, label.length + fileSalt.length);
        System.arraycopy(fileSalt, 0, msg, label.length, fileSalt.length);
        return hmac(msg);
    }

    private byte[] hmac(byte[] message) {
        return hmacSha256(masterKey, message);
    }

    static byte[] hmacSha256(byte[] key, byte[] message) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(message);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is not available", e);
        }
    }
}
