package internal.security;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** Interoperability with the application's existing AES-GCM secret and RFC 6238 codes. */
public final class EnoisTotp {
    private static final String BASE32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
    private final SecretKeySpec key;

    public EnoisTotp(String keyFile) {
        if (keyFile.isEmpty()) {
            key = null;
            return;
        }
        byte[] bytes;
        try {
            var path = Path.of(keyFile);
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || !Files.getPosixFilePermissions(path,
                    LinkOption.NOFOLLOW_LINKS).equals(PosixFilePermissions.fromString("rw-------"))) throw new IOException();
            try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                byte[] encoded = input.readNBytes(65);
                if (encoded.length > 64) throw new IOException();
                bytes = Base64.getDecoder().decode(new String(encoded, StandardCharsets.US_ASCII).trim());
            }
        } catch (IllegalArgumentException | IOException failure) {
            throw new IllegalArgumentException("DATA_INPUT: TOTP requires a private base64 encryption key file");
        }
        try {
            if (bytes.length != 32) throw new IllegalArgumentException("DATA_INPUT: TOTP encryption key must be 32 bytes");
            key = new SecretKeySpec(bytes, "AES");
        } finally {
            Arrays.fill(bytes, (byte) 0);
        }
    }

    public long matchingStep(String encrypted, String code, long now) {
        if (encrypted.isEmpty()) return -1;
        if (key == null) return -2;
        byte[] secret = null;
        try {
            secret = decrypt(encrypted);
            String digits = code.replaceAll("\\D", "");
            if (digits.length() != 6) return -1;
            Mac mac = Mac.getInstance("HmacSHA1");
            mac.init(new SecretKeySpec(secret, "HmacSHA1"));
            long current = now / 30000;
            byte[] presented = digits.getBytes(StandardCharsets.US_ASCII);
            for (long step = current - 1; step <= current + 1; step++) {
                byte[] digest = mac.doFinal(ByteBuffer.allocate(Long.BYTES).putLong(step).array());
                int offset = digest[digest.length - 1] & 15;
                int number = (ByteBuffer.wrap(digest, offset, 4).getInt() & Integer.MAX_VALUE) % 1_000_000;
                byte[] expected = String.format(Locale.ROOT, "%06d", number).getBytes(StandardCharsets.US_ASCII);
                if (MessageDigest.isEqual(expected, presented)) return step;
            }
            return -1;
        } catch (IllegalArgumentException | GeneralSecurityException failure) {
            return -2;
        } finally {
            if (secret != null) Arrays.fill(secret, (byte) 0);
        }
    }

    private byte[] decrypt(String encrypted) throws GeneralSecurityException {
        byte[] source = Base64.getDecoder().decode(encrypted);
        if (source.length <= 28) throw new IllegalArgumentException();
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, source, 0, 12));
        byte[] text = cipher.doFinal(source, 12, source.length - 12);
        try {
            String base32 = new String(text, StandardCharsets.US_ASCII).trim().replace("=", "").replace(" ", "")
                    .toUpperCase(Locale.ROOT);
            byte[] result = new byte[base32.length() * 5 / 8];
            int buffer = 0;
            int count = 0;
            int index = 0;
            for (char character : base32.toCharArray()) {
                int value = BASE32.indexOf(character);
                if (value < 0) throw new IllegalArgumentException();
                buffer = (buffer << 5) | value;
                count += 5;
                if (count >= 8) {
                    count -= 8;
                    result[index++] = (byte) (buffer >>> count);
                }
            }
            return result;
        } finally {
            Arrays.fill(text, (byte) 0);
        }
    }
}
