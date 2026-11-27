package internal.state;

import internal.data_access.EnoisNotificationCodec;
import internal.data_access.EnoisNotificationCodec.Destination;
import internal.data_access.EnoisNotificationCodec.Item;
import internal.data_access.EnoisNotificationCodec.Query;
import internal.data_access.EnoisNotificationCodec.Target;
import internal.data_access.EnoisSessionCodec;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.TreeMap;

public final class EnoisNotificationStore {
    private static final String READ = "/api/notifications/{notificationId}/read";
    private static final String READ_ALL = "/api/notifications/read-all";
    private static final String HIDDEN = """
            (EXISTS (SELECT 1 FROM user_blocks b WHERE (b.blocker_id = n.user_id AND b.blocked_id = n.actor_id)
                 OR (b.blocker_id = n.actor_id AND b.blocked_id = n.user_id))
             OR EXISTS (SELECT 1 FROM user_mutes m WHERE m.muter_id = n.user_id AND m.muted_id = n.actor_id
                 AND (m.expires_at IS NULL OR m.expires_at > CURRENT_TIMESTAMP)))
            """;
    private final Connection connection;
    private final EnoisNotificationPlaces places;

    EnoisNotificationStore(Connection connection) {
        this.connection = connection;
        this.places = new EnoisNotificationPlaces(connection);
    }

    public static EnoisNotificationStore from(StateStore store) { return ((MariaDbStateStore) store).notifications(); }

    public String page(String user, Query query) {
        boolean withTie = query.before() != null && !query.beforeId().isEmpty();
        String before = query.before() == null ? "" : withTie
                ? " AND (n.created_at < ? OR (n.created_at = ? AND n.id < ?))" : " AND n.created_at < ?";
        String sql = """
                SELECT n.id, n.kind, n.actor_id, n.title, n.body, n.preview, n.created_at, n.is_read, n.href,
                       n.cta_label, n.actor_count, u.name, u.username, u.avatar, u.name_theme, u.name_font,
                       u.name_color, u.nameplate, pro.name AS pro_name, pro.username AS pro_username,
                       pro.avatar AS pro_avatar,
                """ + HIDDEN + """
                 AS hidden
                FROM notifications n
                LEFT JOIN users u ON u.id = n.actor_id
                LEFT JOIN corporate_profiles pro ON pro.user_id = n.actor_id AND pro.status = 'ACTIVE'
                    AND n.kind IN (%s)
                WHERE n.user_id = ?
                """.formatted(EnoisNotificationCodec.PROFESSIONAL);
        try (var lookup = connection.prepareStatement(sql + contextFilter(query.context()) + before
                + " ORDER BY n.created_at DESC, n.id DESC LIMIT ?")) {
            int at = 1;
            lookup.setString(at++, user);
            if (query.before() != null) {
                var time = Timestamp.from(query.before());
                lookup.setTimestamp(at++, time);
                if (withTie) {
                    lookup.setTimestamp(at++, time);
                    lookup.setString(at++, query.beforeId());
                }
            }
            lookup.setInt(at, query.limit());
            var items = new ArrayList<Item>();
            int scanned = 0;
            String id = "";
            Instant time = null;
            try (var rows = lookup.executeQuery()) {
                while (rows.next()) {
                    scanned++;
                    id = rows.getString("id");
                    time = rows.getTimestamp("created_at").toInstant();
                    if (!rows.getBoolean("hidden")) items.add(item(rows, id, time));
                }
            }
            var destinations = places.resolve(items.stream().map(item -> EnoisNotificationCodec.target(item.href())).toList());
            var enriched = items.stream().map(item -> withDestination(item, destinations.getOrDefault(
                    EnoisNotificationCodec.target(item.href()), Destination.missing()))).toList();
            var cursor = scanned == query.limit() ? EnoisNotificationCodec.cursor(time, id) : null;
            return EnoisSessionCodec.jsonBody(new EnoisNotificationCodec.Page(enriched, cursor));
        } catch (SQLException failure) { throw unavailable(); }
    }

    private static Item item(ResultSet row, String id, Instant time) throws SQLException {
        String kind = row.getString("kind");
        String pro = row.getString("pro_username");
        boolean corporate = pro != null;
        String avatar = row.getString(corporate ? "pro_avatar" : "avatar");
        return new Item(id, kind, EnoisNotificationCodec.context(kind), EnoisNotificationCodec.module(kind),
                row.getString("actor_id"), row.getString(corporate ? "pro_name" : "name"),
                corporate ? pro : row.getString("username"), corporate && avatar == null ? "" : avatar,
                corporate ? "CORPORATE" : "SOCIAL", corporate ? null : style(row),
                row.getString("title"), row.getString("body"), row.getString("preview"), time.toString(),
                row.getBoolean("is_read"), row.getString("href"), row.getString("cta_label"), row.getInt("actor_count"),
                null, null);
    }

    private static EnoisNotificationCodec.Style style(ResultSet row) throws SQLException {
        String theme = row.getString("name_theme");
        String font = row.getString("name_font");
        String color = row.getString("name_color");
        String nameplate = row.getString("nameplate");
        return theme == null && font == null && color == null && nameplate == null ? null
                : new EnoisNotificationCodec.Style(theme, font, color, nameplate);
    }

    private static Item withDestination(Item item, Destination destination) {
        return new Item(item.id(), item.kind(), item.context(), item.module(), item.actorId(), item.actorName(),
                item.actorUsername(), item.actorAvatar(), item.actorIdentity(), item.actorStyle(), item.title(),
                item.body(), item.preview(), item.createdAt(), item.read(), item.href(), item.ctaLabel(),
                item.actorCount(), destination.place(), destination.date());
    }

    private static String contextFilter(String context) {
        return switch (context) {
            case "PROFESSIONAL" -> " AND n.kind IN (" + EnoisNotificationCodec.PROFESSIONAL + "," + EnoisNotificationCodec.SHARED + ")";
            case "SOCIAL" -> " AND n.kind NOT IN (" + EnoisNotificationCodec.PROFESSIONAL + ")";
            default -> "";
        };
    }

    public String summary(String user, String context, long now) {
        var byModule = new TreeMap<String, Long>();
        var byTarget = new HashMap<Target, Long>();
        long total = 0;
        String sql = """
                SELECT n.kind, n.href, COUNT(*) FROM notifications n
                WHERE n.user_id = ? AND n.is_read = FALSE AND NOT
                """ + HIDDEN + contextFilter(context) + " GROUP BY n.kind, n.href";
        try (var lookup = connection.prepareStatement(sql)) {
            lookup.setString(1, user);
            try (var rows = lookup.executeQuery()) {
                while (rows.next()) {
                    String kind = rows.getString(1);
                    String module = EnoisNotificationCodec.module(kind);
                    if (module.equals("MESSAGES") || kind.equalsIgnoreCase("CONNECTION_REQUEST")) continue;
                    long count = rows.getLong(3);
                    total += count;
                    byModule.merge(module, count, Long::sum);
                    var target = EnoisNotificationCodec.target(rows.getString(2));
                    if (target != null && (target.type() == EnoisNotificationCodec.TargetType.COMMUNITY
                            || target.type() == EnoisNotificationCodec.TargetType.POST)) byTarget.merge(target, count, Long::sum);
                }
            }
            var communities = new TreeMap<String, Long>();
            places.resolve(byTarget.keySet()).forEach((target, destination) ->
                    communities.merge(destination.place().id(), byTarget.get(target), Long::sum));
            int events = context.equals("PROFESSIONAL") ? 0 : places.eventsToday(user, now);
            return EnoisSessionCodec.jsonBody(new EnoisNotificationCodec.Summary(total, byModule, communities, events));
        } catch (SQLException failure) { throw unavailable(); }
    }

    public EnoisCommandReceipt prior(String user, String id, String key) {
        try { return EnoisCommandSql.prior(connection, user, route(id), key); }
        catch (SQLException failure) { throw unavailable(); }
    }

    public int mark(String user, String id, String key, String hash, String response, long now) {
        try {
            connection.setAutoCommit(false);
            int ownership = id.isEmpty() ? 200 : ownership(user, id);
            if (ownership == 200) {
                String sql = "UPDATE notifications SET is_read = TRUE WHERE user_id = ? AND is_read = FALSE"
                        + (id.isEmpty() ? "" : " AND id = ?");
                try (var update = connection.prepareStatement(sql)) {
                    update.setString(1, user);
                    if (!id.isEmpty()) update.setString(2, id);
                    update.executeUpdate();
                }
                EnoisCommandSql.complete(connection, user, route(id), key, hash, 200, response, now);
            }
            connection.commit();
            connection.setAutoCommit(true);
            return ownership;
        } catch (SQLException failure) {
            try { connection.rollback(); } catch (SQLException ignored) { }
            try { connection.close(); } catch (SQLException ignored) { }
            throw unavailable();
        }
    }

    private int ownership(String user, String id) throws SQLException {
        try (var lookup = connection.prepareStatement("SELECT user_id FROM notifications WHERE id = ? FOR UPDATE")) {
            lookup.setString(1, id);
            try (var row = lookup.executeQuery()) {
                if (!row.next()) return 404;
                return user.equals(row.getString(1)) ? 200 : 403;
            }
        }
    }

    private static String route(String id) { return id.isEmpty() ? READ_ALL : READ; }
    private static IllegalStateException unavailable() {
        return new IllegalStateException("DATA_STATE: notifications unavailable");
    }
}
