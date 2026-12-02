package com.mspportal.auth.security;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class JwtTokenProviderTest {

    private static JwtTokenProvider withSecret(String secret) {
        JwtTokenProvider provider = new JwtTokenProvider();
        ReflectionTestUtils.setField(provider, "jwtSecret", secret);
        return provider;
    }

    @Test
    void missingOrShortSecretStopsStartup() {
        assertThrows(IllegalStateException.class, () -> withSecret("").checkSecret());
        assertThrows(IllegalStateException.class, () -> withSecret("too-short").checkSecret());
        assertDoesNotThrow(() -> withSecret("a-random-value-that-is-at-least-32-bytes").checkSecret());
    }
}
