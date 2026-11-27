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
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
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

    public static byte[] refreshResponse(EnoisSessionRow row, boolean twoFactor, String access, String refresh,
                                         long now, long expiresAt, long refreshExpiresAt) {
        var response = new RefreshView(Instant.ofEpochMilli(expiresAt).toString(),
                Instant.ofEpochMilli(refreshExpiresAt).toString(), userView(row, twoFactor, true), "FULL");
        return json(200, JSON.toJson(response))
                .addHeaders(header("Set-Cookie", issueCookie("enois_session", access, "Lax", now, expiresAt)))
                .addHeaders(header("Set-Cookie", issueCookie("enois_refresh", refresh, "Strict", now, refreshExpiresAt)))
                .addHeaders(header("Set-Cookie", clearCookie("enois_2fa_challenge", "Lax")))
                .build().toByteArray();
    }

    public static byte[] refreshRateLimited() {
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

    private static byte[] response(int status, Object body) {
        return json(status, JSON.toJson(body)).build().toByteArray();
    }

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

    private record RefreshView(String expiresAt, String refreshExpiresAt, UserView user, String accessScope) {}

    private record ErrorView(String code, String message, String timestamp) {}
}
