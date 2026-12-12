package com.diana.auditinsightbackendspringboot.Services;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GuestSigningTokensTest {

    @Test
    void newToken_isUrlSafeAndUnique() {
        String a = GuestSigningTokens.newToken();
        String b = GuestSigningTokens.newToken();
        assertTrue(GuestSigningTokens.looksValid(a));
        assertTrue(GuestSigningTokens.looksValid(b));
        assertNotEquals(a, b);
    }

    @Test
    void hash_isStableSha256Hex() {
        String token = GuestSigningTokens.newToken();
        String h = GuestSigningTokens.hash(token);
        assertEquals(64, h.length());
        assertEquals(h, GuestSigningTokens.hash(token));
        assertNotEquals(h, GuestSigningTokens.hash(token + "x"));
    }

    @Test
    void looksValid_rejectsJunk() {
        assertFalse(GuestSigningTokens.looksValid(null));
        assertFalse(GuestSigningTokens.looksValid(""));
        assertFalse(GuestSigningTokens.looksValid("short"));
        assertFalse(GuestSigningTokens.looksValid("a".repeat(42) + "/"));
    }
}
