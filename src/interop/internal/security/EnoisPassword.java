package internal.security;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/** Interoperability with the existing PBKDF2 password records. */
public final class EnoisPassword {
    private static final int ITERATIONS = 120_000;
    private static final SecureRandom RANDOM = new SecureRandom();
    private final byte[] dummySalt = RANDOM.generateSeed(16);

    public String hash(String password) {
        byte[] salt = RANDOM.generateSeed(16);
        byte[] derived = derive(password, salt, ITERATIONS);
        try {
            var encoder = Base64.getEncoder();
            return ITERATIONS + ":" + encoder.encodeToString(salt) + ":" + encoder.encodeToString(derived);
        } finally {
            Arrays.fill(derived, (byte) 0);
        }
    }

    public boolean matches(String password, String stored) {
        var parts = stored.split(":", -1);
        if (parts.length == 3) {
            try {
                int rounds = Integer.parseInt(parts[0]);
                byte[] salt = Base64.getDecoder().decode(parts[1]);
                byte[] expected = Base64.getDecoder().decode(parts[2]);
                if (rounds >= 1 && rounds <= 1_000_000 && salt.length == 16 && expected.length == 32) {
                    byte[] actual = derive(password, salt, rounds);
                    try { return MessageDigest.isEqual(actual, expected); }
                    finally { Arrays.fill(actual, (byte) 0); }
                }
            } catch (IllegalArgumentException ignored) {
                // Corrupt records and unknown accounts follow the same rejection path.
            }
        }
        Arrays.fill(derive(password, dummySalt, ITERATIONS), (byte) 0);
        return false;
    }

    private static byte[] derive(String password, byte[] salt, int rounds) {
        char[] chars = password.toCharArray();
        var spec = new PBEKeySpec(chars, salt, rounds, 256);
        Arrays.fill(chars, '\0');
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("DATA_STATE: password verification unavailable");
        } finally {
            spec.clearPassword();
        }
    }
}
