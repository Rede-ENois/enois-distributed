package internal.data_access;

import application.protocol.HttpRequest;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.Strictness;
import internal.security.EnoisPassword;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.Period;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

public final class EnoisSignupCodec {
    private static final Gson JSON = new GsonBuilder().disableHtmlEscaping().setStrictness(Strictness.STRICT).create();
    private static final Set<String> COMMON_PASSWORDS = commonPasswords();
    private final EnoisPassword passwords = new EnoisPassword();
    private final String[] refusedNames;

    public EnoisSignupCodec(String refusedNames) {
        this.refusedNames = Arrays.stream(refusedNames.split(",")).map(String::trim)
                .map(pattern -> pattern.toLowerCase(Locale.ROOT)).filter(pattern -> !pattern.isEmpty())
                .toArray(String[]::new);
    }

    public static Input input(HttpRequest request) {
        if (!request.getBody().isValidUtf8()) return null;
        try {
            var body = JSON.fromJson(request.getBody().toStringUtf8(), JsonObject.class);
            if (body == null) return null;
            var accepted = body.get("acceptedTerms");
            var answer = body.get("challengeAnswer");
            return new Input(text(body, "name").trim(), text(body, "email").trim().toLowerCase(Locale.ROOT),
                    text(body, "password"), accepted != null && accepted.isJsonPrimitive()
                    && accepted.getAsJsonPrimitive().isBoolean() && accepted.getAsBoolean(),
                    text(body, "birthDate").trim(), text(body, "website"), text(body, "challengeId").trim(),
                    answer == null || answer.isJsonNull() ? -1 : Integer.parseInt(answer.getAsString()),
                    text(body, "turnstileToken").trim());
        } catch (RuntimeException failure) {
            return null;
        }
    }

    private static String text(JsonObject body, String field) {
        var value = body.get(field);
        if (value == null || value.isJsonNull()) return "";
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) throw new IllegalArgumentException();
        return value.getAsString();
    }

    public boolean refusedName(String name) {
        String normalized = name.toLowerCase(Locale.ROOT);
        return Arrays.stream(refusedNames).anyMatch(normalized::contains);
    }

    public static boolean validEmail(String email) {
        if (email.length() > 250 || !email.contains("@")) return false;
        try {
            var address = new InternetAddress(email, true);
            address.validate();
            return address.getPersonal() == null && email.equals(address.getAddress());
        } catch (AddressException failure) {
            return false;
        }
    }

    public static String canonicalEmail(String email) {
        int at = email.lastIndexOf('@');
        String local = email.substring(0, at);
        String domain = email.substring(at);
        int plus = local.indexOf('+');
        if (plus > 0) local = local.substring(0, plus);
        if (domain.equals("@gmail.com") || domain.equals("@googlemail.com")) local = local.replace(".", "");
        return local + domain;
    }

    public static String birthDateError(String text) {
        if (text.isEmpty()) return "BIRTH_DATE_REQUIRED";
        try {
            var date = LocalDate.parse(text);
            var today = LocalDate.now(ZoneId.of("America/Sao_Paulo"));
            int age = Period.between(date, today).getYears();
            if (date.isAfter(today) || age > 120) return "INVALID_BIRTH_DATE";
            if (age < 16) return "MINIMUM_AGE";
            return "";
        } catch (DateTimeParseException failure) {
            return "INVALID_BIRTH_DATE";
        }
    }

    public static String weakPassword(String password) {
        if (password.isBlank() || password.length() < 8) return "Senha deve ter pelo menos 8 caracteres.";
        if (password.length() > 128) return "Senha deve ter no maximo 128 caracteres.";
        if (COMMON_PASSWORDS.contains(password.toLowerCase(Locale.ROOT))) return "Escolha uma senha menos previsivel.";
        return "";
    }

    public String passwordHash(String password) { return passwords.hash(password); }

    public static String requestHash(String email) { return DataCodec.hash(JSON.toJson("signup:" + email)); }

    public static String result(String email, boolean delivered) {
        return JSON.toJson(Map.of("email", email, "verificationRequired", true, "emailSent", delivered));
    }

    public static byte[] config(String mode, String siteKey) {
        return EnoisSessionCodec.response(200, new Configuration(mode, siteKey.isEmpty() ? null : siteKey, false));
    }

    private static Set<String> commonPasswords() {
        try (var reader = new BufferedReader(new InputStreamReader(
                EnoisSignupCodec.class.getResourceAsStream("/security/common-passwords.txt"), StandardCharsets.UTF_8))) {
            return reader.lines().map(String::trim).filter(line -> !line.isEmpty() && !line.startsWith("#"))
                    .map(line -> line.toLowerCase(Locale.ROOT)).collect(Collectors.toUnmodifiableSet());
        } catch (IOException failure) {
            throw new IllegalStateException("DATA_STATE: common-password list unavailable");
        }
    }

    public record Input(String name, String email, String password, boolean acceptedTerms, String birthDate,
                        String website, String challengeId, int challengeAnswer, String turnstileToken) {}

    private record Configuration(String captchaMode, String turnstileSiteKey, boolean googleLoginEnabled) {}
}
