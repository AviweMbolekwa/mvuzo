package com.mvuzo.auth;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

/** Random bearer secrets. Only their SHA-256 hash is stored. */
// A token works like a password inside a link. We keep only its hash (a fingerprint),
// so someone who steals the database still can't sign in with it.
public final class Tokens {
    // A random number generator that is safe for secrets
    private static final SecureRandom RANDOM = new SecureRandom();

    // Nobody needs to create a Tokens object; we only use its static methods
    private Tokens() {}

    // Make a new secret such as "wrk_x8Fj..." (prefix tells you what kind of token it is)
    public static String newToken(String prefix) {
        // 32 random bytes: far too many possibilities to guess
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        // Turn the bytes into letters and digits that are safe to put in a link
        return prefix + "_" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    // The fingerprint of a token, which is what the database stores
    public static String hash(String token) {
        return sha256Hex(token.getBytes(StandardCharsets.UTF_8));
    }

    // SHA-256 fingerprint of some bytes, written as hexadecimal text
    public static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            // Only happens if Java itself lacks SHA-256, which never happens in practice
            throw new IllegalStateException(e);
        }
    }
}
