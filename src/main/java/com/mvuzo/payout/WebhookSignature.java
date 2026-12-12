package com.mvuzo.payout;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** HMAC-SHA256 of the raw request body, sent as hex in X-Mvuzo-Signature. */
// Proves a message really came from the bank: only the bank and we know the secret,
// so only they can produce the right signature for a message.
public final class WebhookSignature {
    // Nobody needs to create a WebhookSignature object; we only use its static methods
    private WebhookSignature() {}

    // Work out the signature for a message, using the shared secret
    public static String sign(String secret, String body) {
        try {
            // Set up the HMAC-SHA256 algorithm with the secret as its key
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            // Run the message through it and write the result as hexadecimal text
            return HexFormat.of().formatHex(mac.doFinal(body.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            // Only happens if Java itself lacks HMAC-SHA256, which never happens in practice
            throw new IllegalStateException(e);
        }
    }

    // Check that the signature sent with a message is the right one
    public static boolean verify(String secret, String body, String signature) {
        // No signature at all: reject
        if (signature == null) return false;
        // The signature we expect, and the one we were given
        byte[] expected = sign(secret, body).getBytes(StandardCharsets.UTF_8);
        byte[] given = signature.trim().toLowerCase().getBytes(StandardCharsets.UTF_8);
        // Compare them in a way that takes the same time whether they match early or late,
        // so an attacker can't guess the signature by timing our answers
        return MessageDigest.isEqual(expected, given);
    }
}
