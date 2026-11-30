package com.fileshare.server.transfer;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Streaming SHA-256 rendered as lowercase hex. */
final class Sha256 {

    private final MessageDigest digest;

    Sha256() {
        try {
            this.digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    void update(byte[] data, int length) {
        digest.update(data, 0, length);
    }

    String hex() {
        return HexFormat.of().formatHex(digest.digest());
    }
}
