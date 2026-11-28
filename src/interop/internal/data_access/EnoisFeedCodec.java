package internal.data_access;

import application.protocol.HttpRequest;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonSyntaxException;
import com.google.gson.Strictness;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

public final class EnoisFeedCodec {
    private static final Gson REQUEST_JSON = new GsonBuilder().setStrictness(Strictness.STRICT).create();
    private static final Pattern BASE64_URL = Pattern.compile("[A-Za-z0-9_-]+={0,2}");
    private static final Instant MIN_TIME = Instant.parse("1000-01-02T00:00:00Z");
    public static final Instant MAX_TIME = Instant.parse("9999-12-31T23:59:59Z");
    public static final Duration TRENDING_WINDOW = Duration.ofDays(1);
    private static final Set<String> TYPES = Set.of("INSIGHT", "ARTICLE", "QUESTION", "PROJECT", "OPPORTUNITY",
            "PAGE", "NEWS", "TUTORIAL", "REVIEW", "DIVERTIDO", "MOMENT", "INSTANTE", "POLL", "BLOG", "BUSINESS", "COMPLAINT");

    private EnoisFeedCodec() {}

    public enum Tab {
        FOR_YOU, ALL, UNSEEN, TRENDING, INTERACTED, FOLLOWING, DISCUSSIONS, RECENT,
        PROJECTS("PROJECT"), NEWS("NEWS"), TUTORIALS("TUTORIAL"), OPPORTUNITIES("OPPORTUNITY"),
        REVIEWS("REVIEW"), FUN("DIVERTIDO");

        private final String postType;
        Tab() { this(null); }
        Tab(String postType) { this.postType = postType; }
        public String postType() { return postType; }
    }

    public record Cursor(Instant createdAt, String id, Instant windowEnd, int reactions) {
        public String encode() {
            String value = windowEnd == null ? createdAt + "|" + id
                    : "1|" + windowEnd + "|" + reactions + "|" + createdAt + "|" + id;
            return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
        }
    }

    public record Input(Tab tab, int limit, Set<String> types, Boolean resolved, Cursor cursor, boolean hasCursor) {
        public boolean hasParameters() { return tab != null; }
    }

    public record Page(List<Map<String, Object>> items, String nextCursor, String lastSeenAt) {}

    public record PollView(List<String> options, List<Long> counts, List<Integer> myVotes, long totalVotes,
                           boolean multipleChoice, String endsAt) {}

    public static Instant seenUntil(HttpRequest request, long nowMillis) {
        if (!request.getBody().isValidUtf8()) return null;
        try {
            var body = REQUEST_JSON.fromJson(request.getBody().toStringUtf8(), JsonObject.class);
            var field = body == null ? null : body.get("seenUntil");
            if (field == null || !field.isJsonPrimitive() || !field.getAsJsonPrimitive().isString()) return null;
            Instant seen = Instant.parse(field.getAsString());
            if (seen.isBefore(Instant.parse("1000-01-01T00:00:00Z"))) return null;
            Instant now = Instant.ofEpochMilli(nowMillis);
            return seen.isAfter(now) ? now : seen;
        } catch (JsonSyntaxException | DateTimeException failure) {
            return null;
        }
    }

    public static Input input(HttpRequest request) {
        Tab tab;
        int limit;
        Set<String> types;
        Boolean resolved;
        String rawCursor;
        try {
            String rawTab = DataCodec.query(request, "tab", "");
            tab = rawTab.isBlank() ? Tab.FOR_YOU : Tab.valueOf(rawTab.trim());
            String rawLimit = DataCodec.query(request, "limit", "");
            int requested = rawLimit.isBlank() ? 10 : Integer.parseInt(rawLimit.trim());
            limit = requested < 1 ? 10 : Math.min(requested, 10);
            types = types(request);
            resolved = resolved(DataCodec.query(request, "resolved", ""));
            rawCursor = DataCodec.query(request, "cursor", "");
        } catch (IllegalArgumentException failure) {
            return new Input(null, 0, Set.of(), null, null, false);
        }
        try {
            return new Input(tab, limit, types, resolved, decode(rawCursor, tab == Tab.TRENDING), true);
        } catch (IllegalArgumentException | java.time.DateTimeException failure) {
            return new Input(tab, limit, types, resolved, null, false);
        }
    }

    private static Set<String> types(HttpRequest request) {
        var types = new LinkedHashSet<String>();
        String query = URI.create(request.getPath()).getRawQuery();
        if (query == null) return types;
        for (String param : query.split("&")) {
            if (!param.startsWith("type=")) continue;
            for (String raw : URLDecoder.decode(param.substring(5), StandardCharsets.UTF_8).split(",")) {
                String type = raw.trim();
                if (type.isEmpty()) continue;
                if (!TYPES.contains(type)) throw new IllegalArgumentException("unknown post type");
                types.add(type);
            }
        }
        return types;
    }

    private static Boolean resolved(String value) {
        return switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "" -> null;
            case "true", "on", "yes", "1" -> true;
            case "false", "off", "no", "0" -> false;
            default -> throw new IllegalArgumentException("invalid resolved filter");
        };
    }

    private static Cursor decode(String value, boolean trending) {
        if (value.isBlank()) return null;
        if (value.length() > 512) throw new IllegalArgumentException("cursor too long");
        if (!trending && value.indexOf(':') >= 0) return new Cursor(time(value), null, null, 0);
        if (!BASE64_URL.matcher(value).matches()) throw new IllegalArgumentException("invalid cursor encoding");
        String[] parts = new String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8).split("\\|", -1);
        if (!trending && parts.length == 2) return new Cursor(time(parts[0]), postId(parts[1]), null, 0);
        if (trending && parts.length == 5 && parts[0].equals("1")) {
            Instant end = time(parts[1]);
            int score = Integer.parseInt(parts[2]);
            Instant created = time(parts[3]);
            if (score >= 0 && !created.isAfter(end) && !created.isBefore(end.minus(TRENDING_WINDOW))) {
                return new Cursor(created, postId(parts[4]), end, score);
            }
        }
        throw new IllegalArgumentException("invalid cursor");
    }

    private static Instant time(String value) {
        Instant time = Instant.parse(value);
        if (time.isBefore(MIN_TIME) || time.isAfter(MAX_TIME)) throw new IllegalArgumentException("invalid date");
        return time;
    }

    private static String postId(String value) {
        if (!value.matches("[A-Za-z0-9_.-]{1,255}")) throw new IllegalArgumentException("invalid post ID");
        return value;
    }
}
