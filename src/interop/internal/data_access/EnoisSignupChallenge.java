package internal.data_access;

import application.protocol.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** The built-in proof format used by the existing signup client. */
public final class EnoisSignupChallenge {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final long TTL = 300_000;
    private final byte[] signingKey;

    public EnoisSignupChallenge(String path) {
        signingKey = path.isEmpty() ? new byte[0] : Base64.getDecoder().decode(PrivateText.read(path));
        if (!path.isEmpty() && signingKey.length != 32) {
            throw new IllegalArgumentException("DATA_INPUT: signup challenge requires a 32-byte base64 key");
        }
    }

    public boolean configured() { return signingKey.length != 0; }

    public byte[] issue(HttpRequest request, long now) {
        int left = 2 + RANDOM.nextInt(8);
        int right = 2 + RANDOM.nextInt(8);
        long expires = now + TTL;
        String nonce = UUID.randomUUID().toString().replace("-", "");
        String payload = now + "|" + expires + "|" + nonce;
        var base64 = Base64.getUrlEncoder().withoutPadding();
        String token = base64.encodeToString(payload.getBytes(StandardCharsets.UTF_8)) + "."
                + base64.encodeToString(sign(payload, request, left + right));
        return EnoisSessionCodec.response(200, new Challenge(token, "Quanto é " + left + " + " + right + "?",
                Instant.ofEpochMilli(expires).toString()));
    }

    public Proof verify(String token, int answer, HttpRequest request, long now) {
        if (token.isBlank() || answer == -1) return invalid("SIGNUP_CAPTCHA_REQUIRED");
        if (token.length() > 512 || !token.matches("[A-Za-z0-9_-]+={0,2}\\.[A-Za-z0-9_-]+={0,2}")) {
            return invalid("SIGNUP_CAPTCHA_INVALID");
        }
        var parts = token.split("\\.");
        try {
            var decoder = Base64.getUrlDecoder();
            var payload = new String(decoder.decode(parts[0]), StandardCharsets.UTF_8);
            if (!MessageDigest.isEqual(decoder.decode(parts[1]), sign(payload, request, answer))) {
                return invalid("SIGNUP_CAPTCHA_INVALID");
            }
            var fields = payload.split("\\|", -1);
            if (fields.length != 3 || !fields[2].matches("[a-f0-9]{32}")) return invalid("SIGNUP_CAPTCHA_INVALID");
            long issued = Long.parseLong(fields[0]);
            long expires = Long.parseLong(fields[1]);
            if (expires <= now) return invalid("SIGNUP_CAPTCHA_EXPIRED");
            if (now - issued < 3_000L) return invalid("SIGNUP_CAPTCHA_TOO_FAST");
            return new Proof(fields[2], expires, "");
        } catch (IllegalArgumentException failure) {
            return invalid("SIGNUP_CAPTCHA_INVALID");
        }
    }

    private static Proof invalid(String error) { return new Proof("", 0, error); }

    private byte[] sign(String payload, HttpRequest request, int answer) {
        String session = binding(DataCodec.header(request, "X-Session-Token"));
        String device = binding(EnoisSessionCodec.deviceFingerprint(request));
        String signed = payload + "|" + session + ":" + device + "|" + answer;
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(signingKey, "HmacSHA256"));
            return mac.doFinal(signed.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("DATA_STATE: signup proof unavailable");
        }
    }

    private static String binding(String value) {
        return value.isBlank() ? "anon" : DataCodec.hash(value.trim()).substring(0, 16);
    }

    private record Challenge(String challengeId, String question, String expiresAt) {}

    public record Proof(String nonce, long expiresAt, String error) {}
}
