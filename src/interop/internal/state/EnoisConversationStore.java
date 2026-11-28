package internal.state;

import internal.data_access.EnoisConversationCodec.Input;
import internal.data_access.EnoisConversationCodec.Archive;
import internal.data_access.EnoisNotificationCodec;
import internal.data_access.EnoisSessionCodec;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Private message projections on the connection held by native Data Access. */
public final class EnoisConversationStore {
    private static final String PROFESSIONAL = "('JOB', 'FREELANCE', 'SERVICE', 'BUSINESS_DIRECT')";
    private static final int PAGE_BYTES = 900 * 1024;
    private static final String HIDE_MESSAGE = """
            AND NOT EXISTS (SELECT 1 FROM message_hidden h WHERE h.message_id = m.id AND h.user_id = ?)
            """;
    private static final String CONVERSATIONS = """
            SELECT c.id, c.kind, c.title, c.updated_at, last.text, last.sender_id,
                   last.created_at, last.e2e, last.iv, last.encrypted_keys,
                   c.kind IN %s AS professional,
                   (SELECT COUNT(*) FROM messages m WHERE m.conversation_id = c.id
                      AND m.created_at > COALESCE(cp.last_read_at, '1970-01-01 00:00:00')
                      AND NOT EXISTS (SELECT 1 FROM message_hidden h WHERE h.message_id = m.id AND h.user_id = cp.user_id)) AS unread
            FROM conversation_participants cp JOIN conversations c ON c.id = cp.conversation_id
            LEFT JOIN messages last ON last.id = (
              SELECT m.id FROM messages m WHERE m.conversation_id = c.id
                AND NOT EXISTS (SELECT 1 FROM message_hidden h WHERE h.message_id = m.id AND h.user_id = cp.user_id)
              ORDER BY m.created_at DESC, m.id DESC LIMIT 1
            )
            WHERE cp.user_id = ?
            """.formatted(PROFESSIONAL);
    private static final String MESSAGE_FIELDS = """
            SELECT m.id, m.sender_id, m.text, m.media_ids, m.media_spoiler, m.e2e,
                   m.iv, m.encrypted_keys, m.reply_to_id, m.created_at
            FROM messages m WHERE m.conversation_id = ?
            """;
    private final Connection connection;

    EnoisConversationStore(Connection connection) { this.connection = connection; }

    public static EnoisConversationStore from(StateStore store) { return ((MariaDbStateStore) store).conversations(); }

    public EnoisCommandReceipt prior(String viewer, String key, Archive command) {
        try { return EnoisCommandSql.prior(connection, viewer, command.route(), key); }
        catch (SQLException failure) { throw unavailable(failure); }
    }

    public String archive(String viewer, String key, Archive command, long now) {
        try {
            connection.setAutoCommit(false);
            int affected = 0;
            for (int start = 0; start < command.ids().size(); start += 250) {
                var ids = command.ids().subList(start, Math.min(start + 250, command.ids().size()));
                try (var update = connection.prepareStatement("UPDATE conversation_participants SET hidden_at = ?"
                        + " WHERE user_id = ? AND conversation_id IN (" + marks(ids.size()) + ")")) {
                    if (command.restore()) update.setNull(1, Types.TIMESTAMP);
                    else update.setTimestamp(1, new Timestamp(now));
                    update.setString(2, viewer);
                    for (int i = 0; i < ids.size(); i++) update.setString(i + 3, ids.get(i));
                    affected += update.executeUpdate();
                }
            }
            String response = EnoisSessionCodec.jsonBody(Map.of(command.restore() ? "restored" : "hidden", affected));
            EnoisCommandSql.complete(connection, viewer, command.route(), key, command.hash(), 200, response, now);
            connection.commit();
            connection.setAutoCommit(true);
            return response;
        } catch (SQLException failure) {
            try { connection.rollback(); } catch (SQLException rollback) { failure.addSuppressed(rollback); }
            try { connection.close(); } catch (SQLException close) { failure.addSuppressed(close); }
            throw unavailable(failure);
        }
    }

    public boolean participant(String viewer, String conversation) {
        try (var query = prepare("SELECT 1 FROM conversation_participants WHERE user_id = ? AND conversation_id = ?",
                List.of(viewer, conversation)); var row = query.executeQuery()) {
            return row.next();
        } catch (SQLException failure) { throw unavailable(failure); }
    }

    public String unread(String viewer, String context) {
        String sql = """
                SELECT COUNT(*) FROM conversation_participants cp JOIN conversations c ON c.id = cp.conversation_id
                JOIN messages m ON m.conversation_id = cp.conversation_id
                WHERE cp.user_id = ? AND cp.hidden_at IS NULL AND m.created_at > COALESCE(cp.last_read_at, cp.joined_at)
                """ + HIDE_MESSAGE + contextFilter(context);
        try (var query = prepare(sql, List.of(viewer, viewer)); var row = query.executeQuery()) {
            return EnoisSessionCodec.jsonBody(Map.of("count", row.next() ? row.getLong(1) : 0));
        } catch (SQLException failure) { throw unavailable(failure); }
    }

    public String inbox(String viewer, Input input) {
        var sql = new StringBuilder(CONVERSATIONS)
                .append(input.archived() ? "AND cp.hidden_at IS NOT NULL\n" : "AND cp.hidden_at IS NULL\n")
                .append(contextFilter(input.context()));
        var args = new ArrayList<Object>();
        args.add(viewer);
        boundary(sql, args, "c.updated_at", "c.id", input);
        sql.append("ORDER BY c.updated_at DESC, c.id DESC LIMIT ?");
        args.add(input.limit());
        try {
            var rows = conversations(sql.toString(), args, viewer, false);
            if (input.search()) {
                rows.removeIf(row -> !input.title().isEmpty() && (!(row.body().get("title") instanceof String title)
                        || !title.toLowerCase(Locale.ROOT).contains(input.title())));
            }
            return page(rows, !input.search() && rows.size() == input.limit(), input.search());
        } catch (SQLException failure) { throw unavailable(failure); }
    }

    public String detail(String viewer, String conversation) {
        try {
            var rows = conversations(CONVERSATIONS + "AND c.id = ?", List.of(viewer, conversation), viewer, true);
            return rows.isEmpty() ? "" : EnoisSessionCodec.jsonBody(rows.getFirst().body());
        } catch (SQLException failure) { throw unavailable(failure); }
    }

    private ArrayList<Row> conversations(String sql, List<Object> args, String viewer, boolean detail) throws SQLException {
        var rows = new ArrayList<Row>();
        try (var query = prepare(sql, args); var result = query.executeQuery()) {
            while (result.next()) {
                var props = new LinkedHashMap<String, Object>();
                String id = result.getString("id");
                boolean professional = result.getBoolean("professional");
                props.put("id", id);
                props.put("kind", result.getString("kind"));
                props.put("context", professional ? "PROFESSIONAL" : "SOCIAL");
                props.put("title", result.getString("title"));
                if (!detail) {
                    props.put("userId", viewer);
                    props.put("time", text(result.getTimestamp("created_at")));
                }
                props.put("lastMessage", result.getString("text"));
                props.put("unread", result.getInt("unread"));
                props.put("lastMessageE2e", result.getBoolean("e2e"));
                props.put("lastMessageIv", result.getString("iv"));
                props.put("lastMessageEncryptedKeys", result.getString("encrypted_keys"));
                props.put("lastMessageFrom", result.getString("sender_id"));
                rows.add(new Row(id, result.getTimestamp("updated_at").toInstant(), props));
            }
        }
        fillParticipants(rows, viewer);
        return rows;
    }

    private void fillParticipants(List<Row> rows, String viewer) throws SQLException {
        if (rows.isEmpty()) return;
        var participants = new LinkedHashMap<String, Members>();
        for (var row : rows) participants.put(row.id(), new Members());
        String sql = """
                SELECT p.conversation_id, p.user_id, p.last_read_at, cp.username, cp.name, cp.avatar
                FROM conversation_participants p JOIN conversations c ON c.id = p.conversation_id
                LEFT JOIN corporate_profiles cp ON cp.user_id = p.user_id AND cp.status = 'ACTIVE' AND c.kind IN %s
                WHERE p.conversation_id IN (%s) ORDER BY p.id
                """.formatted(PROFESSIONAL, marks(rows.size()));
        try (var query = prepare(sql, rows.stream().map(Row::id).toList()); var result = query.executeQuery()) {
            while (result.next()) {
                String user = result.getString("user_id");
                var member = participants.get(result.getString("conversation_id"));
                member.ids.add(user);
                Timestamp at = result.getTimestamp("last_read_at");
                if (!viewer.equals(user) && at != null && (member.readAt == null || at.after(member.readAt))) member.readAt = at;
                String name = result.getString("username");
                if (name != null) {
                    String avatar = result.getString("avatar");
                    member.identities.put(user, Map.of("identity", "CORPORATE", "username", name,
                            "name", result.getString("name"), "avatar", avatar == null ? "" : avatar));
                }
            }
        }
        for (var row : rows) {
            var member = participants.get(row.id());
            row.body().put("participantIds", member.ids);
            row.body().put("identities", member.identities);
            row.body().put("otherLastReadAt", text(member.readAt));
        }
    }

    public String messages(String viewer, String conversation, Input input) {
        var sql = new StringBuilder(MESSAGE_FIELDS).append(HIDE_MESSAGE);
        var args = new ArrayList<Object>(List.of(conversation, viewer));
        boundary(sql, args, "m.created_at", "m.id", input);
        sql.append("ORDER BY m.created_at DESC, m.id DESC LIMIT ?");
        args.add(input.limit());
        try {
            var rows = readMessages(sql.toString(), args, conversation);
            fillReplies(rows, viewer, conversation);
            fillReactions(rows, viewer);
            return page(rows, rows.size() == input.limit(), false);
        } catch (SQLException failure) { throw unavailable(failure); }
    }

    private ArrayList<Row> readMessages(String sql, List<?> args, String conversation) throws SQLException {
        var rows = new ArrayList<Row>();
        try (var query = prepare(sql, args); var result = query.executeQuery()) {
            while (result.next()) {
                String id = result.getString("id");
                Timestamp at = result.getTimestamp("created_at");
                String media = result.getString("media_ids");
                var props = new LinkedHashMap<String, Object>();
                props.put("id", id);
                if (conversation != null) {
                    props.put("conversationId", conversation);
                    props.put("time", text(at));
                    props.put("replyToId", result.getString("reply_to_id"));
                    props.put("replyTo", null);
                    props.put("reactions", new LinkedHashMap<String, Integer>());
                    props.put("myReaction", null);
                }
                props.put("from", result.getString("sender_id"));
                String message = result.getString("text");
                boolean encrypted = result.getBoolean("e2e");
                if (conversation == null && !encrypted && message.length() > 100) message = message.substring(0, 97) + "...";
                props.put("text", message);
                props.put("e2e", encrypted);
                props.put("iv", result.getString("iv"));
                props.put("encryptedKeys", result.getString("encrypted_keys"));
                props.put("mediaSpoiler", result.getBoolean("media_spoiler"));
                props.put("mediaIds", media == null ? List.of() : Arrays.stream(media.split(",")).map(String::trim)
                        .filter(value -> !value.isEmpty()).toList());
                rows.add(new Row(id, at.toInstant(), props));
            }
        }
        return rows;
    }

    private void fillReplies(List<Row> rows, String viewer, String conversation) throws SQLException {
        var ids = rows.stream().map(row -> (String) row.body().get("replyToId"))
                .filter(java.util.Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) return;
        var args = new ArrayList<Object>(List.of(conversation, viewer));
        args.addAll(ids);
        var replies = new LinkedHashMap<String, Map<String, Object>>();
        for (var row : readMessages(MESSAGE_FIELDS + HIDE_MESSAGE + "AND m.id IN (" + marks(ids.size()) + ")", args, null)) {
            replies.put(row.id(), row.body());
        }
        for (var row : rows) row.body().put("replyTo", replies.get(row.body().get("replyToId")));
    }

    private void fillReactions(List<Row> rows, String viewer) throws SQLException {
        if (rows.isEmpty()) return;
        var byId = new LinkedHashMap<String, Map<String, Object>>();
        for (var row : rows) byId.put(row.id(), row.body());
        var args = new ArrayList<Object>();
        args.add(viewer);
        args.addAll(byId.keySet());
        String sql = """
                SELECT message_id, reaction_type, COUNT(*) AS total, MAX(user_id = ?) AS mine
                FROM message_reactions WHERE message_id IN (%s) GROUP BY message_id, reaction_type
                """.formatted(marks(rows.size()));
        try (var query = prepare(sql, args); var result = query.executeQuery()) {
            while (result.next()) {
                var body = byId.get(result.getString("message_id"));
                String type = result.getString("reaction_type");
                @SuppressWarnings("unchecked") var counts = (Map<String, Integer>) body.get("reactions");
                counts.put(type, result.getInt("total"));
                if (result.getBoolean("mine")) body.put("myReaction", type);
            }
        }
    }

    private static String page(List<Row> rows, boolean more, boolean search) {
        var items = new ArrayList<Map<String, Object>>();
        var size = 160;
        for (var row : rows) {
            size += EnoisSessionCodec.jsonBody(row.body()).getBytes(StandardCharsets.UTF_8).length + 1;
            if (size > PAGE_BYTES) break;
            items.add(row.body());
        }
        if (items.isEmpty() && !rows.isEmpty()) throw new IllegalStateException("DATA_CAPACITY: conversation item exceeds the response budget");
        var view = new LinkedHashMap<String, Object>();
        view.put("items", items);
        String cursor = null;
        if (!search && !items.isEmpty() && (more || items.size() < rows.size())) {
            var last = rows.get(items.size() - 1);
            cursor = EnoisNotificationCodec.cursor(last.at(), last.id());
        }
        view.put("nextCursor", cursor);
        return EnoisSessionCodec.jsonBody(view);
    }

    private static String contextFilter(String context) {
        return switch (context) {
            case "PROFESSIONAL" -> "AND c.kind IN " + PROFESSIONAL + "\n";
            case "SOCIAL" -> "AND c.kind NOT IN " + PROFESSIONAL + "\n";
            default -> "";
        };
    }

    private static void boundary(StringBuilder sql, List<Object> args, String instantColumn, String idColumn, Input input) {
        if (input.before() == null) return;
        Timestamp before = Timestamp.from(input.before());
        sql.append("AND (").append(instantColumn).append(" < ?");
        args.add(before);
        if (!input.id().isEmpty()) {
            sql.append(" OR (").append(instantColumn).append(" = ? AND ").append(idColumn).append(" < ?)");
            args.add(before);
            args.add(input.id());
        }
        sql.append(")\n");
    }

    private PreparedStatement prepare(String sql, List<?> args) throws SQLException {
        var query = connection.prepareStatement(sql);
        try {
            for (int i = 0; i < args.size(); i++) query.setObject(i + 1, args.get(i));
            return query;
        } catch (SQLException failure) {
            try { query.close(); } catch (SQLException close) { failure.addSuppressed(close); }
            throw failure;
        }
    }

    private static String marks(int count) { return String.join(",", Collections.nCopies(count, "?")); }
    private static String text(Timestamp time) { return time == null ? null : time.toInstant().toString(); }
    private static IllegalStateException unavailable(SQLException failure) {
        return new IllegalStateException("DATA_STATE: conversations unavailable", failure);
    }

    private record Row(String id, Instant at, Map<String, Object> body) {}

    private static final class Members {
        final List<String> ids = new ArrayList<>();
        final Map<String, Object> identities = new LinkedHashMap<>();
        Timestamp readAt;
    }
}
