package internal.data_access;

import application.protocol.HttpRequest;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonSyntaxException;
import com.google.gson.Strictness;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

public final class EnoisConversationCodec {
    private static final Gson REQUEST_JSON = new GsonBuilder().setStrictness(Strictness.STRICT).create();
    private static final Instant MIN_TIME = Instant.parse("1000-01-01T00:00:00Z");
    private static final Instant MAX_TIME = Instant.parse("9999-12-31T23:59:59Z");

    private EnoisConversationCodec() {}

    public record Input(String context, int limit, boolean archived, boolean search, String title,
                        Instant before, String id, String error) {}

    public static Input input(HttpRequest request, String route) {
        boolean messages = route.equals("/messages");
        boolean search = route.equals("/search");
        boolean archived = route.equals("/archived");
        String context = messages ? "" : DataCodec.query(request, "context", "").trim().toUpperCase(Locale.ROOT);
        if (!context.isEmpty() && !context.equals("SOCIAL") && !context.equals("PROFESSIONAL")) {
            return invalid("INVALID_CONTEXT");
        }
        if (route.equals("/unread-count")) return new Input(context, 0, false, false, "", null, "", "");

        int limit;
        try {
            String value = DataCodec.query(request, "limit", "");
            limit = value.isEmpty() ? (messages ? 50 : 20) : Integer.parseInt(value.trim());
            limit = Math.clamp(limit, 1, archived ? 50 : 100);
        } catch (IllegalArgumentException failure) {
            return invalid("BAD_REQUEST");
        }
        if (search) {
            return new Input(context, limit, false, true, DataCodec.query(request, "q", "").toLowerCase(Locale.ROOT),
                    null, "", "");
        }
        String cursor = DataCodec.query(request, "cursor", "");
        if (cursor.isBlank()) return new Input(context, limit, archived, false, "", null, "", "");
        try {
            if (cursor.length() > 512) return invalid("INVALID_CURSOR");
            String id = "";
            String date = cursor;
            if (cursor.matches("[A-Za-z0-9_-]+={0,2}")) {
                String decoded = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
                int separator = decoded.indexOf('|');
                if (separator < 0) return invalid("INVALID_CURSOR");
                date = decoded.substring(0, separator);
                id = decoded.substring(separator + 1);
                if (!id.matches("[A-Za-z0-9_.-]{0,255}")) return invalid("INVALID_CURSOR");
            }
            Instant before = Instant.parse(date);
            if (before.isBefore(MIN_TIME) || before.isAfter(MAX_TIME)) return invalid("INVALID_CURSOR");
            return new Input(context, limit, archived, false, "", before, id, "");
        } catch (DateTimeParseException | IllegalArgumentException failure) {
            return invalid("INVALID_CURSOR");
        }
    }

    private static Input invalid(String code) { return new Input("", 0, false, false, "", null, "", code); }

    public static byte[] queryError(String code) {
        String message = switch (code) {
            case "INVALID_CONTEXT" -> "Contexto invalido: use SOCIAL ou PROFESSIONAL.";
            case "INVALID_CURSOR" -> "Cursor invalido.";
            default -> "Parametro de consulta invalido.";
        };
        return EnoisSessionCodec.error(400, code, message);
    }

    public static Archive archive(HttpRequest request, boolean restore) {
        if (!request.getBody().isValidUtf8()) return null;
        try {
            var body = REQUEST_JSON.fromJson(request.getBody().toStringUtf8(), ArchiveBody.class);
            if (body == null) return null;
            List<String> ids = body.ids == null ? List.of() : body.ids.stream().filter(Objects::nonNull)
                    .filter(id -> !id.isBlank()).map(String::trim).distinct().toList();
            return new Archive(ids, restore, DataCodec.hash(EnoisSessionCodec.jsonBody(Map.of("ids", ids))));
        } catch (JsonSyntaxException failure) {
            return null;
        }
    }

    private record ArchiveBody(List<String> ids) {}

    public record Archive(List<String> ids, boolean restore, String hash) {
        public boolean empty() { return ids.isEmpty(); }
        public String route() { return restore ? "/api/conversations/unhide" : "/api/conversations/hide"; }
    }
}
