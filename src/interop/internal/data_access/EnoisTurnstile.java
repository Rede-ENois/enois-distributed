package internal.data_access;

import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.Semaphore;

public final class EnoisTurnstile {
    private static final URI SITEVERIFY = URI.create("https://challenges.cloudflare.com/turnstile/v0/siteverify");
    private final String siteKey;
    private final String secret;
    private final String hostname;
    private final HttpClient client;
    private final Semaphore slots = new Semaphore(4);

    public EnoisTurnstile(String siteKey, String secretFile, String origin) {
        this.siteKey = siteKey.trim();
        this.secret = secretFile.isEmpty() ? "" : PrivateText.read(secretFile);
        this.hostname = origin.isEmpty() ? "" : URI.create(origin).getHost();
        this.client = configured() ? HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build() : null;
    }

    public boolean configured() {
        return !siteKey.isEmpty() && !secret.isEmpty() && !testKey(siteKey) && !testKey(secret);
    }

    public String siteKey() { return siteKey; }

    public int verify(String token, String ip) {
        if (token.isBlank() || token.length() > 2048) return 403;
        if (!slots.tryAcquire()) return 503;
        try {
            String form = "secret=" + encode(secret) + "&response=" + encode(token) + "&remoteip=" + encode(ip);
            var request = HttpRequest.newBuilder(SITEVERIFY).timeout(Duration.ofSeconds(2))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(form)).build();
            var reply = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (reply.statusCode() != 200) return 503;
            var json = JsonParser.parseString(reply.body()).getAsJsonObject();
            var success = json.get("success");
            var source = json.get("hostname");
            if (success == null || !success.isJsonPrimitive() || !success.getAsJsonPrimitive().isBoolean()) return 503;
            return success.getAsBoolean() && source != null && source.isJsonPrimitive()
                    && hostname.equalsIgnoreCase(source.getAsString()) ? 200 : 403;
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            return 503;
        } catch (IOException | RuntimeException failure) {
            return 503;
        } finally {
            slots.release();
        }
    }

    private static String encode(String value) { return URLEncoder.encode(value, StandardCharsets.UTF_8); }

    private static boolean testKey(String key) {
        return key.toLowerCase(Locale.ROOT).matches("[123]x000.*");
    }
}
