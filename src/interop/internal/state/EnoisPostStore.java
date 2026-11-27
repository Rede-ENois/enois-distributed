package internal.state;

import internal.data_access.EnoisPostCodec;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Storage operations for the public text publication contract. */
public final class EnoisPostStore {
    private static final String ROUTE = "/api/feed/posts";
    private final Connection connection;

    EnoisPostStore(Connection connection) { this.connection = connection; }

    public static EnoisPostStore from(StateStore store) { return ((MariaDbStateStore) store).posts(); }

    public boolean browserTablesPresent() {
        try (var lookup = connection.prepareStatement("""
                SELECT COUNT(*) FROM information_schema.tables
                WHERE table_schema = DATABASE() AND table_name IN (
                  'auth_sessions', 'users', 'user_credentials', 'user_sanctions', 'idempotency_keys',
                  'blocked_ips', 'two_factor_challenges', 'user_two_factor_secrets', 'two_factor_backup_codes',
                  'known_devices', 'pending_signups', 'password_reset_tokens', 'email_verification_tokens',
                  'signup_challenge_nonces', 'posts', 'post_tags', 'post_media', 'post_reposts', 'reactions',
                  'user_blocks', 'user_mutes', 'parental_links', 'system_flags', 'outbox_events', 'notifications',
                  'corporate_profiles', 'communities', 'groups', 'events', 'event_attendees'
                )
                """); var row = lookup.executeQuery()) {
            return row.next() && row.getInt(1) == 30;
        } catch (SQLException failure) { throw unavailable(); }
    }

    public String read(String id, String viewer, long now) {
        try { return view(id, viewer, now, true); }
        catch (SQLException failure) { throw unavailable(); }
    }

    private String view(String id, String viewer, long now, boolean read) throws SQLException {
        try (var lookup = connection.prepareStatement("""
                SELECT p.*, u.id AS profile_id, u.username, u.name, u.social_name, u.nickname, u.avatar,
                       u.badge, u.avatar_frame, u.headline,
                       EXISTS (SELECT 1 FROM user_sanctions s WHERE s.user_id = p.author_id AND s.status = 'ACTIVE'
                               AND s.type IN ('BAN', 'PERMABAN')) AS banned
                FROM posts p LEFT JOIN users u ON u.id = p.author_id
                WHERE p.id = ? AND p.status = 'ACTIVE' AND p.visibility = 'PUBLIC' AND p.type = 'INSIGHT'
                  AND p.author_identity = 'SOCIAL' AND p.deleted_at IS NULL AND p.channel_id IS NULL
                  AND p.community_id IS NULL AND p.repost_of IS NULL AND p.page_html IS NULL
                  AND (p.expires_at IS NULL OR p.expires_at > ?)
                  AND NOT EXISTS (SELECT 1 FROM post_media m WHERE m.post_id = p.id)
                """)) {
            lookup.setString(1, id);
            lookup.setTimestamp(2, new Timestamp(now));
            try (var row = lookup.executeQuery()) {
                if (!row.next() || (!viewer.isEmpty() && hidden(viewer, row.getString("author_id"), now))) return "";
                boolean hiddenIdentity = row.getBoolean("banned") || row.getString("profile_id") == null;
                String badge = hiddenIdentity ? null : row.getString("badge");
                return EnoisPostCodec.json(EnoisPostCodec.view(row.getString("id"), row.getString("author_id"),
                        hiddenIdentity ? null : row.getString("username"), hiddenIdentity ? "Usuário" : displayName(row),
                        hiddenIdentity ? null : row.getString("avatar"), badge == null ? List.of() : List.of(badge),
                        hiddenIdentity ? null : row.getString("avatar_frame"), hiddenIdentity ? null : row.getString("headline"),
                        row.getString("content"), row.getString("topic"), tags(id), time(row, "created_at"),
                        time(row, "edited_at"), time(row, "expires_at"),
                        Map.of("reactions", row.getInt("reactions"), "comments", row.getInt("comments"),
                               "saves", row.getInt("saves"), "shares", row.getInt("shares"), "reposts", row.getInt("reposts")),
                        read && !viewer.isEmpty() ? viewerReaction(id, viewer) : null,
                        read ? reactionSummary(id) : null, read && !viewer.isEmpty() && reposted(id, viewer)));
            }
        }
    }

    private static String displayName(ResultSet row) throws SQLException {
        String socialName = row.getString("social_name");
        String nickname = row.getString("nickname");
        String name = socialName == null || socialName.isBlank() ? row.getString("name") : socialName;
        return nickname == null || nickname.isBlank() ? name : name + " (" + nickname + ")";
    }

    private List<String> tags(String id) throws SQLException {
        try (var lookup = connection.prepareStatement("SELECT tag FROM post_tags WHERE post_id = ?")) {
            lookup.setString(1, id);
            try (var rows = lookup.executeQuery()) {
                var result = new ArrayList<String>();
                while (rows.next()) result.add(rows.getString(1));
                return result;
            }
        }
    }

    private boolean hidden(String viewer, String author, long now) throws SQLException {
        try (var lookup = connection.prepareStatement("""
                SELECT EXISTS (SELECT 1 FROM user_blocks
                  WHERE (blocker_id = ? AND blocked_id = ?) OR (blocker_id = ? AND blocked_id = ?))
                  OR EXISTS (SELECT 1 FROM user_mutes WHERE muter_id = ? AND muted_id = ?
                             AND (expires_at IS NULL OR expires_at > ?))
                """)) {
            lookup.setString(1, viewer);
            lookup.setString(2, author);
            lookup.setString(3, author);
            lookup.setString(4, viewer);
            lookup.setString(5, viewer);
            lookup.setString(6, author);
            lookup.setTimestamp(7, new Timestamp(now));
            try (var row = lookup.executeQuery()) { return row.next() && row.getBoolean(1); }
        }
    }

    private Map<String, Long> reactionSummary(String id) throws SQLException {
        try (var lookup = connection.prepareStatement("""
                SELECT reaction_type, COUNT(*) FROM reactions WHERE post_id = ? GROUP BY reaction_type
                """)) {
            lookup.setString(1, id);
            try (var rows = lookup.executeQuery()) {
                var result = new LinkedHashMap<String, Long>();
                while (rows.next()) result.put(rows.getString(1), rows.getLong(2));
                return result;
            }
        }
    }

    private String viewerReaction(String id, String viewer) throws SQLException {
        try (var lookup = connection.prepareStatement("""
                SELECT reaction_type FROM reactions WHERE post_id = ? AND user_id = ?
                """)) {
            lookup.setString(1, id);
            lookup.setString(2, viewer);
            try (var row = lookup.executeQuery()) { return row.next() ? row.getString(1) : null; }
        }
    }

    private boolean reposted(String id, String viewer) throws SQLException {
        try (var lookup = connection.prepareStatement("SELECT 1 FROM post_reposts WHERE post_id = ? AND user_id = ?")) {
            lookup.setString(1, id);
            lookup.setString(2, viewer);
            try (var row = lookup.executeQuery()) { return row.next(); }
        }
    }

    public boolean panic() {
        try (var lookup = connection.prepareStatement("SELECT flag_value FROM system_flags WHERE name = 'panic_mode'");
                var row = lookup.executeQuery()) {
            return row.next() && "true".equalsIgnoreCase(row.getString(1));
        } catch (SQLException failure) { throw unavailable(); }
    }

    public record Author(LocalDate birthDate, long createdAt, boolean consent, boolean restricted) {}

    public Author author(String id) {
        try (var lookup = connection.prepareStatement("""
                SELECT u.birth_date, u.created_at,
                    EXISTS (SELECT 1 FROM parental_links p WHERE p.minor_user_id = u.id AND p.status = 'ACTIVE'),
                    EXISTS (SELECT 1 FROM user_sanctions s WHERE s.user_id = u.id AND s.status = 'ACTIVE')
                FROM users u WHERE u.id = ?
                """)) {
            lookup.setString(1, id);
            try (var row = lookup.executeQuery()) {
                if (!row.next()) return null;
                return new Author(row.getObject(1, LocalDate.class), row.getTimestamp(2).getTime(),
                        row.getBoolean(3), row.getBoolean(4));
            }
        } catch (SQLException failure) { throw unavailable(); }
    }

    public record Recent(int count, boolean duplicate) {}

    public Recent recent(String user, long since, String text) {
        try (var lookup = connection.prepareStatement("""
                SELECT content FROM posts WHERE author_id = ? AND created_at > ? ORDER BY created_at DESC LIMIT 10
                """)) {
            lookup.setString(1, user);
            lookup.setTimestamp(2, new Timestamp(since));
            try (var rows = lookup.executeQuery()) {
                int count = 0;
                boolean duplicate = false;
                String normalized = EnoisPostCodec.duplicateKey(text);
                while (rows.next()) {
                    count++;
                    duplicate |= normalized.equals(EnoisPostCodec.duplicateKey(rows.getString(1)));
                }
                return new Recent(count, duplicate);
            }
        } catch (SQLException failure) { throw unavailable(); }
    }

    public EnoisCommandReceipt prior(String author, String key) {
        try { return EnoisCommandSql.prior(connection, author, ROUTE, key); }
        catch (SQLException failure) { throw unavailable(); }
    }

    public String publish(String id, String author, String category, String text, EnoisPostCodec.Input input, long now,
                          String key, String hash) {
        try {
            connection.setAutoCommit(false);
            try (var insert = connection.prepareStatement("""
                    INSERT INTO posts (id, author_id, type, content, created_at, visibility, reactions,
                      comments, saves, shares, reposts, status, author_identity, topic)
                    VALUES (?, ?, 'INSIGHT', ?, ?, 'PUBLIC', 0, 0, 0, 0, 0, 'ACTIVE', 'SOCIAL', ?)
                    """)) {
                insert.setString(1, id);
                insert.setString(2, author);
                insert.setString(3, text);
                insert.setTimestamp(4, new Timestamp(now));
                insert.setString(5, category);
                insert.executeUpdate();
            }
            writeTags(id, input.cleanTags());
            writeOutbox(id, now);
            String reply = view(id, "", now, false);
            if (reply.isEmpty()) throw new SQLException("published post does not match the text contract");
            EnoisCommandSql.complete(connection, author, ROUTE, key, hash, reply, now);
            connection.commit();
            connection.setAutoCommit(true);
            return reply;
        } catch (SQLException failure) {
            try { connection.rollback(); } catch (SQLException ignored) { }
            try { connection.close(); } catch (SQLException ignored) { }
            throw unavailable();
        }
    }

    private void writeTags(String id, List<String> tags) throws SQLException {
        try (var insert = connection.prepareStatement("INSERT INTO post_tags (post_id, tag) VALUES (?, ?)")) {
            for (String tag : tags) {
                insert.setString(1, id);
                insert.setString(2, tag);
                insert.addBatch();
            }
            insert.executeBatch();
        }
    }

    private void writeOutbox(String id, long now) throws SQLException {
        try (var insert = connection.prepareStatement("""
                INSERT INTO outbox_events (id, event_type, aggregate_id, payload, status, created_at, next_attempt_at)
                VALUES (?, 'PostPublished', ?, ?, 'PENDING', ?, ?)
                """)) {
            insert.setString(1, UUID.randomUUID().toString());
            insert.setString(2, id);
            insert.setString(3, EnoisPostCodec.json(Map.of("postId", id)));
            insert.setTimestamp(4, new Timestamp(now));
            insert.setTimestamp(5, new Timestamp(now));
            insert.executeUpdate();
        }
    }

    private static String time(ResultSet row, String column) throws SQLException {
        var timestamp = row.getTimestamp(column);
        return timestamp == null ? null : timestamp.toInstant().toString();
    }

    private static IllegalStateException unavailable() {
        return new IllegalStateException("DATA_STATE: post storage unavailable");
    }
}
