package internal.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;

/** Standard JDK primitives for opaque bearer credentials; no token format to sign. */
public final class Tokens {
    private static final SecureRandom RANDOM = new SecureRandom();
    private Tokens() {}
    public static String generate() {
        return generate(32);
    }
    public static String generate(int length) {
        byte[] bytes = new byte[length];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
    public static boolean validShape(String token) {
        return token != null && token.matches("[A-Za-z0-9_-]{43}");
    }
    public static void requireWorkerToken(String token) {
        if (!validShape(token)) throw new IllegalArgumentException("ENROLL001: provide WORKER_TOKEN issued by the CP");
    }
    public static void requireAdminToken(String token) {
        if (token == null || token.length() < 32 || token.length() > 1024 || token.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("ENROLL001: CP_ADMIN_TOKEN must contain 32–1024 characters without controls");
        }
    }
    public static String hash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException error) {
            throw new IllegalStateException("SHA-256 unavailable", error);
        }
    }
    public static boolean matches(String expected, String actual) {
        if (actual == null || actual.length() > 1024) return false;
        return MessageDigest.isEqual(hash(expected).getBytes(StandardCharsets.US_ASCII),
                hash(actual).getBytes(StandardCharsets.US_ASCII));
    }
    public static boolean matchesHash(String expectedHash, String token) {
        return MessageDigest.isEqual(expectedHash.getBytes(StandardCharsets.US_ASCII),
                hash(token).getBytes(StandardCharsets.US_ASCII));
    }
}
