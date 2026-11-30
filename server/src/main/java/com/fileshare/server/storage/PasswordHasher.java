package com.fileshare.server.storage;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Objects;

/**
 * Salted SHA-256 password hashing and constant-time verification using standard JDK primitives.
 */
public final class PasswordHasher {

    private static final int SALT_BYTES = 16;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final HexFormat HEX = HexFormat.of();

    private PasswordHasher() {
    }

    public static String generateSaltHex() {
        byte[] salt = new byte[SALT_BYTES];
        RANDOM.nextBytes(salt);
        return HEX.formatHex(salt);
    }

    public static String hashPasswordHex(String rawPassword, String saltHex) {
        Objects.requireNonNull(rawPassword, "rawPassword");
        Objects.requireNonNull(saltHex, "saltHex");

        byte[] salt = HEX.parseHex(saltHex);
        byte[] passwordBytes = rawPassword.getBytes(StandardCharsets.UTF_8);

        MessageDigest digest = sha256();
        digest.update(salt);
        digest.update(passwordBytes);
        return HEX.formatHex(digest.digest());
    }

    public static boolean verify(String rawPassword, String saltHex, String expectedHashHex) {
        if (rawPassword == null || saltHex == null || expectedHashHex == null) {
            return false;
        }
        try {
            byte[] actual = HEX.parseHex(hashPasswordHex(rawPassword, saltHex));
            byte[] expected = HEX.parseHex(expectedHashHex);
            return MessageDigest.isEqual(actual, expected);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable in JDK", e);
        }
    }
}
