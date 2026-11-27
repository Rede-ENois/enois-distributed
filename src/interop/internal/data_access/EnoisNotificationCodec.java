package internal.data_access;

import application.protocol.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

public final class EnoisNotificationCodec {
    private static final Set<String> WORK_KINDS = Set.of("JOB_APPLICATION_STATUS", "JOB_INTERVIEW", "NEW_WORK_MESSAGE",
            "MICROPROJETO", "COMPANY_NEW_OPPORTUNITY");
    private static final Set<String> SHARED_KINDS = Set.of("SEGURANCA", "MODERACAO", "SANCAO", "RECURSO", "SUPORTE", "SISTEMA");
    public static final String PROFESSIONAL = quotedKinds(WORK_KINDS);
    public static final String SHARED = quotedKinds(SHARED_KINDS);
    private static final Instant MIN_CURSOR = Instant.parse("0001-01-01T00:00:00Z");
    private static final Instant MAX_CURSOR = Instant.parse("9999-12-31T23:59:59Z");
    private static final Pattern COMMUNITY = Pattern.compile("^/comunidades/([^/?#]+)");
    private static final Pattern POST = Pattern.compile("^/api/feed/posts/([^/?#]+)");
    private static final Pattern GROUP = Pattern.compile("^/grupos/([^/?#]+)");
    private static final Pattern EVENT = Pattern.compile("^/eventos\\?(?:[^#]*&)?evento=([^&#]+)");
    private static final DateTimeFormatter BRAZIL_DATE = DateTimeFormatter.ofPattern("dd/MM/uuuu")
            .withResolverStyle(ResolverStyle.STRICT);
    private static final ZoneId BRAZIL = ZoneId.of("America/Sao_Paulo");

    private EnoisNotificationCodec() {}

    private static String quotedKinds(Set<String> kinds) {
        return "'" + String.join("','", kinds.stream().sorted().toList()) + "'";
    }

    public static Query query(HttpRequest request, boolean summary) {
        try {
            String context = DataCodec.query(request, "context", "").trim().toUpperCase(Locale.ROOT);
            if (!context.isEmpty() && !context.equals("SOCIAL") && !context.equals("PROFESSIONAL")) {
                return error("INVALID_CONTEXT");
            }
            if (summary) return new Query(context, 20, null, "", "");
            String rawLimit = DataCodec.query(request, "limit", "").trim();
            int limit = rawLimit.isEmpty() ? 20 : Math.clamp(Integer.parseInt(rawLimit), 1, 20);
            String cursor = DataCodec.query(request, "cursor", "");
            return decodeCursor(context, limit, cursor);
        } catch (IllegalArgumentException failure) {
            return error("BAD_REQUEST");
        }
    }

    private static Query decodeCursor(String context, int limit, String cursor) {
        if (cursor.isBlank()) return new Query(context, limit, null, "", "");
        if (cursor.length() > 256) return error("INVALID_CURSOR");
        try { return cursorQuery(context, limit, Instant.parse(cursor), ""); }
        catch (DateTimeParseException ignored) { }
        if (!cursor.matches("[A-Za-z0-9_-]+={0,2}")) return error("INVALID_CURSOR");
        try {
            String payload = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            int split = payload.indexOf('|');
            if (split < 0 || payload.substring(split + 1).isEmpty()) return error("INVALID_CURSOR");
            return cursorQuery(context, limit, Instant.parse(payload.substring(0, split)), payload.substring(split + 1));
        } catch (RuntimeException failure) {
            return error("INVALID_CURSOR");
        }
    }

    private static Query cursorQuery(String context, int limit, Instant instant, String id) {
        return instant.isBefore(MIN_CURSOR) || instant.isAfter(MAX_CURSOR) || id.length() > 255
                ? error("INVALID_CURSOR") : new Query(context, limit, instant, id, "");
    }

    private static Query error(String code) { return new Query("", 20, null, "", code); }

    public static String cursor(Instant instant, String id) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString((instant + "|" + id).getBytes(StandardCharsets.UTF_8));
    }

    public static String context(String kind) {
        if (WORK_KINDS.contains(kind)) return "PROFESSIONAL";
        return SHARED_KINDS.contains(kind) ? "SHARED" : "SOCIAL";
    }

    public static String module(String kind) {
        return switch (kind.toUpperCase(Locale.ROOT)) {
            case "MESSAGE", "NEW_MESSAGE", "NEW_WORK_MESSAGE", "CALL_INCOMING", "CALL_MISSED", "CALL_ENDED" -> "MESSAGES";
            case "CALL_GROUP_LIVE" -> "GROUPS";
            case "EVENT", "EVENT_NEXT_OCCURRENCE" -> "EVENTS";
            case "JOB", "JOB_APPLICATION_STATUS", "JOB_INTERVIEW", "COMPANY_NEW_OPPORTUNITY" -> "JOBS";
            case "MICROPROJETO" -> "COMPANIES";
            case "MENTORING" -> "MENTORING";
            case "JOGO_DIARIO" -> "DAILY_GAMES";
            case "NEW_GAME" -> "COMMUNITY_GAMES";
            case "NEW_COMMUNITY_PROJECT" -> "COMMUNITY_PROJECTS";
            case "NEW_BLOG_POST" -> "BLOGS";
            case "CONNECTION_REQUEST", "CONNECTION_ACCEPTED" -> "NETWORK";
            default -> {
                String key = kind.toUpperCase(Locale.ROOT);
                if (key.startsWith("GROUP_") || key.startsWith("NEW_GROUP_") || key.startsWith("ROLEPLAY_")) yield "GROUPS";
                yield key.startsWith("STUDY_PAIR_") ? "STUDY_PAIRS" : "OTHER";
            }
        };
    }

    public static Target target(String href) {
        if (href == null) return null;
        var match = COMMUNITY.matcher(href);
        if (match.find()) return new Target(TargetType.COMMUNITY, match.group(1));
        match = POST.matcher(href);
        if (match.find()) return new Target(TargetType.POST, match.group(1));
        match = GROUP.matcher(href);
        if (match.find()) return new Target(TargetType.GROUP, match.group(1));
        match = EVENT.matcher(href);
        return match.find() ? new Target(TargetType.EVENT, match.group(1)) : null;
    }

    public static LocalDate eventDate(String text) {
        if (text == null || text.isBlank()) return null;
        try { return LocalDate.parse(text.trim()); }
        catch (DateTimeParseException ignored) { }
        try { return LocalDate.parse(text.trim(), BRAZIL_DATE); }
        catch (DateTimeParseException ignored) { return null; }
    }

    public static LocalDate today(long now) { return Instant.ofEpochMilli(now).atZone(BRAZIL).toLocalDate(); }

    public static String commandHash(String user, String id) {
        return DataCodec.hash(EnoisSessionCodec.jsonBody(id.isEmpty() ? Map.of("userId", user) : Map.of("notificationId", id)));
    }

    public static String readResponse(String user, String id) {
        return EnoisSessionCodec.jsonBody(id.isEmpty() ? new Status(user, "ALL_READ") : new Status(id, "READ"));
    }

    public record Query(String context, int limit, Instant before, String beforeId, String error) {}
    public enum TargetType { COMMUNITY, POST, GROUP, EVENT }
    public record Target(TargetType type, String key) {}
    public record Place(String type, String id, String name, String color) {}
    public record Destination(Place place, String date) {
        public static Destination missing() { return new Destination(null, null); }
    }
    public record Style(String theme, String font, String color, String nameplate) {}
    public record Item(String id, String kind, String context, String module, String actorId, String actorName,
                       String actorUsername, String actorAvatar, String actorIdentity, Style actorStyle,
                       String title, String body, String preview, String createdAt, boolean read, String href,
                       String ctaLabel, int actorCount, Place place, String eventDate) {}
    public record Page(List<Item> items, String nextCursor) {}
    public record Summary(long total, Map<String, Long> byModule, Map<String, Long> byCommunity, int eventsToday) {}
    public record Status(String id, String status) {}
}
