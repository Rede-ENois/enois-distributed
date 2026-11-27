package internal.data_access;

import application.protocol.Header;
import application.protocol.HttpRequest;
import application.protocol.HttpResponse;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonSyntaxException;
import com.google.gson.Strictness;
import com.google.protobuf.ByteString;
import internal.runtime.Artifacts;
import internal.state.EnoisSessionRow;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Map;

public final class EnoisSessionCodec {
    private static final Gson JSON = new GsonBuilder().serializeNulls().disableHtmlEscaping().create();
    private static final Gson REQUEST_JSON = new GsonBuilder().setStrictness(Strictness.STRICT).create();

    private EnoisSessionCodec() {}

    public static boolean storedHash(String token) {
        return token.matches("[0-9a-f]{64}");
    }

    public static byte[] user(EnoisSessionRow row, boolean twoFactor, boolean verified) {
        return response(200, userView(row, twoFactor, verified));
    }

    public static EnoisRefreshInput refreshInput(HttpRequest request) {
        String cookie = DataCodec.header(request, "X-Enois-Refresh-Token").trim();
        if (request.getBody().isEmpty()) return new EnoisRefreshInput(true, cookie);
        if (!request.getBody().isValidUtf8()) return new EnoisRefreshInput(false, "");
        try {
            var body = REQUEST_JSON.fromJson(request.getBody().toStringUtf8(), JsonObject.class);
            if (body == null) return new EnoisRefreshInput(false, "");
            var value = body.get("refreshToken");
            if (value == null || value.isJsonNull()) return new EnoisRefreshInput(true, cookie);
            if (!value.isJsonPrimitive()) return new EnoisRefreshInput(false, "");
            String token = value.getAsString();
            return new EnoisRefreshInput(true, token.isBlank() ? cookie : token.trim());
        } catch (JsonSyntaxException error) {
            return new EnoisRefreshInput(false, "");
        }
    }

    public static EnoisSecondFactorInput secondFactorInput(HttpRequest request) {
        if (!request.getBody().isValidUtf8()) return new EnoisSecondFactorInput(false, "", "");
        try {
            var body = REQUEST_JSON.fromJson(request.getBody().toStringUtf8(), JsonObject.class);
            if (body == null) return new EnoisSecondFactorInput(false, "", "");
            return new EnoisSecondFactorInput(true, optionalText(body, "challengeId"), optionalText(body, "code"));
        } catch (JsonSyntaxException | IllegalArgumentException error) {
            return new EnoisSecondFactorInput(false, "", "");
        }
    }

    public static String verificationToken(HttpRequest request) {
        return verificationField(request, "token");
    }

    public static String verificationEmail(HttpRequest request) {
        String email = verificationField(request, "email");
        return email == null ? null : email.toLowerCase(Locale.ROOT);
    }

    private static String verificationField(HttpRequest request, String field) {
        if (!request.getBody().isValidUtf8()) return null;
        try {
            var body = REQUEST_JSON.fromJson(request.getBody().toStringUtf8(), JsonObject.class);
            return body == null ? null : optionalText(body, field);
        } catch (JsonSyntaxException | IllegalArgumentException failure) {
            return null;
        }
    }

    public static byte[] verificationSent() {
        return response(202, new VerificationStatus(null, "VERIFICATION_SENT"));
    }

    public static byte[] verificationRateLimited() {
        var message = "Muitas tentativas em sequencia. Espere e tente de novo.";
        return json(429, JSON.toJson(new ErrorView("RATE_LIMITED", message, Instant.now().toString())))
                .addHeaders(header("Retry-After", "300")).build().toByteArray();
    }

    private static String optionalText(JsonObject body, String name) {
        String text = rawText(body, name);
        return text.isBlank() ? "" : text.trim();
    }

    private static String rawText(JsonObject body, String name) {
        var field = body.get(name);
        if (field == null || field.isJsonNull()) return "";
        if (!field.isJsonPrimitive()) throw new IllegalArgumentException();
        return field.getAsString();
    }

    public static EnoisLoginInput loginInput(HttpRequest request) {
        if (!request.getBody().isValidUtf8()) return new EnoisLoginInput(false, "", "");
        try {
            var body = REQUEST_JSON.fromJson(request.getBody().toStringUtf8(), JsonObject.class);
            if (body == null) return new EnoisLoginInput(false, "", "");
            String email = optionalText(body, "email").toLowerCase(Locale.ROOT);
            String password = rawText(body, "password");
            return new EnoisLoginInput(true, email, password.isBlank() ? "" : password);
        } catch (JsonSyntaxException | IllegalArgumentException failure) {
            return new EnoisLoginInput(false, "", "");
        }
    }

    public static byte[] challengeResponse(String id, String method, long expiry) {
        return response(202, Map.of("twoFactorRequired", true, "challengeId", id,
                "method", method, "expiresAt", Instant.ofEpochMilli(expiry).toString()));
    }

    public static byte[] verificationChallenge(String id, String method, long now, long expiry) {
        var challenge = new VerificationChallenge(id, method, Instant.ofEpochMilli(expiry).toString());
        return json(200, JSON.toJson(new VerificationView(null, null, null, null, challenge)))
                .addHeaders(header("Set-Cookie", clearCookie("enois_session", "Lax")))
                .addHeaders(header("Set-Cookie", clearCookie("enois_refresh", "Strict")))
                .addHeaders(header("Set-Cookie", issueCookie("enois_2fa_challenge", id, "Lax", now, expiry)))
                .build().toByteArray();
    }

    public static byte[] passwordResetResponse(String token) {
        return response(200, Map.of("passwordExpired", true, "resetToken", token));
    }

    public static byte[] loginThrottled(int seconds) {
        if (seconds == 0) {
            return error(429, "LOGIN_THROTTLED", "Muitas tentativas de entrar nesta conta. Aguarde um minuto e tente de novo.");
        }
        var message = "Aguarde " + seconds + (seconds == 1 ? " segundo" : " segundos") + " e tente de novo.";
        return json(429, JSON.toJson(new ErrorView("LOGIN_THROTTLED", message, Instant.now().toString())))
                .addHeaders(header("Retry-After", Integer.toString(seconds))).build().toByteArray();
    }

    public static String ingressAddress(HttpRequest request) {
        String address = DataCodec.header(request, "X-Enois-Client-IP");
        if (address.length() > 45) return "";
        try {
            if (address.contains(":") && address.matches("[0-9a-fA-F:.]+")) {
                return InetAddress.getByName(address).getHostAddress();
            }
            if (!address.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) return "";
            String[] octets = address.split("\\.");
            byte[] bytes = new byte[4];
            for (int index = 0; index < bytes.length; index++) {
                int value = Integer.parseInt(octets[index]);
                if (value > 255) return "";
                bytes[index] = (byte) value;
            }
            return InetAddress.getByAddress(bytes).getHostAddress();
        } catch (UnknownHostException failure) {
            return "";
        }
    }

    public static String recoveryHash(String code) {
        return DataCodec.hash(code.toUpperCase(Locale.ROOT));
    }

    public static String deviceFingerprint(HttpRequest request) {
        String device = DataCodec.header(request, "X-Device-Fingerprint");
        return device.length() > 128 || device.isBlank() ? "" : device;
    }

    public static byte[] sessionResponse(EnoisSessionRow row, boolean twoFactor, String access, String refresh,
                                         long now, long expiresAt, long refreshExpiresAt) {
        boolean restricted = refresh.isEmpty();
        var response = new SessionView(Instant.ofEpochMilli(expiresAt).toString(),
                restricted ? null : Instant.ofEpochMilli(refreshExpiresAt).toString(),
                userView(row, twoFactor, true), restricted ? "SANCTIONS_ONLY" : "FULL");
        return json(200, JSON.toJson(response))
                .addHeaders(header("Set-Cookie", issueCookie("enois_session", access, "Lax", now, expiresAt)))
                .addHeaders(header("Set-Cookie", restricted ? clearCookie("enois_refresh", "Strict")
                        : issueCookie("enois_refresh", refresh, "Strict", now, refreshExpiresAt)))
                .addHeaders(header("Set-Cookie", clearCookie("enois_2fa_challenge", "Lax")))
                .build().toByteArray();
    }

    public static byte[] rateLimited() {
        return json(429, JSON.toJson(new ErrorView("RATE_LIMITED", "Limite de requisicoes excedido.", Instant.now().toString())))
                .addHeaders(header("Retry-After", "60")).build().toByteArray();
    }

    private static UserView userView(EnoisSessionRow row, boolean twoFactor, boolean verified) {
        return new UserView(row.id(), row.username(), row.name(), row.headline(), row.email(), row.emailVerified(),
                twoFactor, verified, row.hasPassword(), row.onboardingCompleted());
    }

    public static byte[] error(int status, String code, String message) {
        return response(status, new ErrorView(code, message, Instant.now().toString()));
    }

    public static String logoutScope(String credential) {
        return "session:" + (credential.isEmpty() ? "anonymous" : hash(JSON.toJson(credential)));
    }

    public static String logoutHash(String scope) {
        return hash(JSON.toJson(Map.of("token", scope)));
    }

    private static String hash(String text) {
        return Artifacts.sha256(text.getBytes(StandardCharsets.UTF_8));
    }

    public static byte[] logoutResponse(int status, String body) {
        return logoutHeaders(json(status, body));
    }

    public static byte[] logoutError(int status, String code, String message) {
        return logoutHeaders(json(status, JSON.toJson(new ErrorView(code, message, Instant.now().toString()))));
    }

    private static byte[] logoutHeaders(HttpResponse.Builder response) {
        response.addHeaders(header("Set-Cookie", clearCookie("enois_session", "Lax")));
        response.addHeaders(header("Set-Cookie", clearCookie("enois_refresh", "Strict")));
        response.addHeaders(header("Set-Cookie", clearCookie("enois_2fa_challenge", "Lax")));
        return response.build().toByteArray();
    }

    private static String clearCookie(String name, String sameSite) {
        return name + "=; Path=/; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT; Secure; HttpOnly; SameSite="
                + sameSite;
    }

    private static String issueCookie(String name, String token, String sameSite, long now, long expiresAt) {
        String expires = DateTimeFormatter.RFC_1123_DATE_TIME.format(Instant.ofEpochMilli(expiresAt).atOffset(ZoneOffset.UTC));
        return name + "=" + token + "; Path=/; Max-Age=" + ((expiresAt - now) / 1000)
                + "; Expires=" + expires + "; Secure; HttpOnly; SameSite=" + sameSite;
    }

    static byte[] response(int status, Object body) {
        return json(status, JSON.toJson(body)).build().toByteArray();
    }

    public static byte[] commandResponse(int status, String body) {
        return json(status, body).build().toByteArray();
    }

    public static String jsonBody(Object body) { return JSON.toJson(body); }

    private static HttpResponse.Builder json(int status, String body) {
        return HttpResponse.newBuilder().setStatus(status).setBody(ByteString.copyFromUtf8(body))
                .addHeaders(header("Content-Type", "application/json"))
                .addHeaders(header("X-Enois-Data-Protocol", "1"))
                .addHeaders(header("Cache-Control", "no-store"));
    }

    private static Header header(String name, String value) {
        return Header.newBuilder().setName(name).setValue(value).build();
    }

    private record UserView(String id, String username, String name, String headline, String email,
                            boolean emailVerified, boolean twoFactorEnabled, boolean identityVerified,
                            boolean hasPassword, boolean onboardingCompleted) {}

    private record SessionView(String expiresAt, String refreshExpiresAt, UserView user, String accessScope) {}

    private record VerificationChallenge(String challengeId, String method, String expiresAt) {}

    private record VerificationStatus(String id, String status) {}

    private record VerificationView(String expiresAt, String refreshExpiresAt, UserView user, String accessScope,
                                    VerificationChallenge twoFactor) {}

    private record ErrorView(String code, String message, String timestamp) {}
}
