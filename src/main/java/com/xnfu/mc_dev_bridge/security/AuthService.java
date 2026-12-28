package com.xnfu.mc_dev_bridge.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * Generates and verifies random 256-bit Bearer tokens using constant-time comparison.
 */
public final class AuthService {
    private static final String BEARER_PREFIX = "Bearer ";
    private static final SecureRandom RANDOM = new SecureRandom();

    private static final class Credential {
        final String token;
        final Object generation = new Object();

        Credential(String token) {
            this.token = token;
        }
    }

    private final AtomicReference<Credential> tokenRef;

    public AuthService() {
        this(generateToken());
    }

    public AuthService(String initialToken) {
        Objects.requireNonNull(initialToken, "initialToken");
        if (initialToken.isBlank()) {
            throw new IllegalArgumentException("initialToken must not be blank");
        }
        this.tokenRef = new AtomicReference<>(new Credential(initialToken));
    }

    public String getToken() {
        return tokenRef.get().token;
    }

    public String rotateToken() {
        String next = generateToken();
        tokenRef.set(new Credential(next));
        return next;
    }

    public boolean verifyAuthorizationHeader(String authHeader) {
        return authorize(authHeader) != null;
    }

    /** A grant tracks a particular authorization without retaining the header or a retired token. */
    public BooleanSupplier authorize(String authHeader) {
        if (authHeader == null || authHeader.length() <= BEARER_PREFIX.length()) {
            return null;
        }
        if (!authHeader.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
            return null;
        }
        Credential credential = tokenRef.get();
        byte[] expected = credential.token.getBytes(StandardCharsets.UTF_8);
        byte[] actual = authHeader.substring(BEARER_PREFIX.length()).getBytes(StandardCharsets.UTF_8);
        if (!MessageDigest.isEqual(expected, actual)) return null;
        Object generation = credential.generation;
        return () -> tokenRef.get().generation == generation;
    }

    public static String generateToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
