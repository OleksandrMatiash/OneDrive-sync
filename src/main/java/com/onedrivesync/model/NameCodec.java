package com.onedrivesync.model;

import com.onedrivesync.crypto.NameCipher;

import java.util.Optional;

/** Converts between decoded relative paths and remote (encoded) relative paths. */
public final class NameCodec {

    private final NameCipher cipher;

    public NameCodec(NameCipher cipher) {
        this.cipher = cipher;
    }

    /** Encodes a file name (no folders) into its remote name with size, timestamp and content hash. */
    public String encodeFileName(String fileName, long size, String stamp, String hash) {
        int dot = RemoteName.extensionDot(fileName);
        String base = dot < 0 ? fileName : fileName.substring(0, dot);
        String ext = dot < 0 ? "" : fileName.substring(dot);
        return new RemoteName(cipher.encode(base) + ext, size, stamp, hash).format();
    }

    /** Encodes a '/'-separated relative file path. */
    public String encodeFilePath(String relPath, long size, String stamp, String hash) {
        int slash = relPath.lastIndexOf('/');
        String file = encodeFileName(relPath.substring(slash + 1), size, stamp, hash);
        return slash < 0 ? file : encodeFolderPath(relPath.substring(0, slash)) + "/" + file;
    }

    public String encodeFolderPath(String relPath) {
        StringBuilder sb = new StringBuilder();
        for (String seg : relPath.split("/")) {
            if (sb.length() > 0) {
                sb.append('/');
            }
            sb.append(cipher.encodeFolder(seg));
        }
        return sb.toString();
    }

    public String decodeFolderPath(String remoteRelPath) {
        StringBuilder sb = new StringBuilder();
        for (String seg : remoteRelPath.split("/")) {
            if (sb.length() > 0) {
                sb.append('/');
            }
            sb.append(cipher.decodeFolder(seg));
        }
        return sb.toString();
    }

    /** Decoded file name plus its parsed metadata. */
    public record DecodedFile(String name, long size, String stamp, String hash) {
    }

    public Optional<DecodedFile> decodeFileName(String remoteName) {
        return RemoteName.parse(remoteName).map(rn -> {
            int dot = RemoteName.extensionDot(rn.name());
            String base = dot < 0 ? rn.name() : rn.name().substring(0, dot);
            String ext = dot < 0 ? "" : rn.name().substring(dot);
            return new DecodedFile(cipher.decode(base) + ext, rn.size(), rn.stamp(), rn.hash());
        });
    }
}
