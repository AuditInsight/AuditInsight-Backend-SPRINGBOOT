package com.diana.auditinsightbackendspringboot.Services;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

/**
 * Secret tokens for guest signing links. A token is 32 random bytes (256 bits) in URL-safe Base64; only its SHA-256
 * is stored, so the link works only for whoever received the email.
 */
public final class GuestSigningTokens {

    private static final SecureRandom RANDOM = new SecureRandom();

    private GuestSigningTokens() {
    }

    /** A new random token to put in a signing link. */
    public static String newToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** The value stored in signature_requests.guest_token_hash for a token. */
    public static String hash(String token) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    /** Rejects anything that cannot be a token before touching the database. */
    public static boolean looksValid(String token) {
        return token != null && token.matches("[A-Za-z0-9_-]{43}");
    }
}
