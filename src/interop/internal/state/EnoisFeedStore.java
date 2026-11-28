package internal.state;

import internal.data_access.EnoisFeedCodec;
import internal.data_access.EnoisFeedCodec.Cursor;
import internal.data_access.EnoisFeedCodec.Input;
import internal.data_access.EnoisFeedCodec.PollView;
import internal.data_access.EnoisFeedCodec.Tab;
import internal.data_access.EnoisPostCodec;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** MariaDB reads for the native browser feed, using the data owner's connection. */
public final class EnoisFeedStore {
    private static final String VIEWER = """
            WITH reader AS (SELECT ? AS user_id, ? AS now_at),
            hidden AS (
              SELECT b.blocked_id AS user_id FROM user_blocks b, reader r WHERE b.blocker_id = r.user_id
              UNION SELECT b.blocker_id FROM user_blocks b, reader r WHERE b.blocked_id = r.user_id
              UNION SELECT m.muted_id FROM user_mutes m, reader r WHERE m.muter_id = r.user_id
                AND (m.expires_at IS NULL OR m.expires_at > r.now_at)
            )
            """;
    private static final String CONNECTIONS = """
            , friends AS (
              SELECT c.receiver_user_id AS user_id FROM user_connections c, reader r
                WHERE c.requester_user_id = r.user_id AND c.status = 'ACCEPTED'
              UNION SELECT c.requester_user_id FROM user_connections c, reader r
                WHERE c.receiver_user_id = r.user_id AND c.status = 'ACCEPTED'
            )
            """;
    private static final String POSTS = """
            SELECT p.id, p.author_id, p.type, p.content, p.topic, p.created_at, p.edited_at, p.expires_at,
                   p.reactions, p.comments, p.saves, p.shares, p.reposts, p.community_id, p.media_spoiler,
                   p.resolved_at, p.accepted_comment_id, %s AS page_html,
                   u.id AS profile_id, u.username, u.name, u.social_name, u.nickname, u.avatar,
                   u.badge, u.avatar_frame, u.headline, c.name AS community_name, cm.id IS NOT NULL AS joined,
                   COALESCE(FIND_IN_SET(p.topic, pref.liked_topics), 0) > 0 AS preferred,
                   EXISTS (SELECT 1 FROM user_sanctions s WHERE s.user_id = p.author_id AND s.status = 'ACTIVE'
                     AND s.type IN ('BAN', 'PERMABAN')) AS banned,
                   EXISTS (SELECT 1 FROM post_reposts rep WHERE rep.post_id = p.id AND rep.user_id = r.user_id) AS reposted
            FROM reader r CROSS JOIN posts p
            LEFT JOIN users u ON u.id = p.author_id
            LEFT JOIN user_preferences pref ON pref.user_id = r.user_id
            LEFT JOIN communities c ON c.id = p.community_id
            LEFT JOIN community_members cm ON cm.community_id = c.id AND cm.user_id = r.user_id
            WHERE p.status = 'ACTIVE' AND p.deleted_at IS NULL AND p.author_identity = 'SOCIAL'
              AND (p.expires_at IS NULL OR p.expires_at > r.now_at)
              AND p.channel_id IS NULL AND p.repost_of IS NULL
              AND p.type <> 'BUSINESS'
              AND (p.community_id IS NULL OR c.id IS NOT NULL)
              AND (p.visibility = 'PUBLIC' OR (p.visibility = 'CONNECTIONS' AND r.user_id <> ''
                AND (p.author_id = r.user_id OR p.author_id IN (SELECT user_id FROM friends))))
              AND NOT EXISTS (SELECT 1 FROM hidden h WHERE h.user_id = p.author_id)
              AND NOT EXISTS (SELECT 1 FROM post_media m WHERE m.post_id = p.id)
            """;
    private static final String SUBSCRIBED = """
            EXISTS (SELECT 1 FROM blog_subscriptions bs JOIN blogs b ON b.id = bs.blog_id
                    WHERE bs.user_id = r.user_id AND b.user_id = p.author_id)
            """;
    private static final String TOPICS = "AND COALESCE(FIND_IN_SET(p.topic, pref.blocked_topics), 0) = 0\n";
    private static final String CHRONOLOGICAL = "p.created_at DESC, p.id DESC";
    private final Connection connection;

    EnoisFeedStore(Connection connection) { this.connection = connection; }

    public static EnoisFeedStore from(StateStore store) { return ((MariaDbStateStore) store).feed(); }

    public void advanceSeen(String viewer, Instant seen, long now) {
        try (var query = connection.prepareStatement("""
                INSERT INTO feed_seen_markers (user_id, last_seen_at, updated_at) VALUES (?, ?, ?)
                ON DUPLICATE KEY UPDATE last_seen_at = GREATEST(last_seen_at, VALUES(last_seen_at)),
                    updated_at = VALUES(updated_at)
                """)) {
            query.setString(1, viewer);
            query.setTimestamp(2, Timestamp.from(seen.truncatedTo(ChronoUnit.MICROS)));
            query.setTimestamp(3, new Timestamp(now));
            query.executeUpdate();
        } catch (SQLException failure) {
            throw unavailable(failure);
        }
    }

    public String read(String id, String viewer, long now) {
        try {
            var rows = select(VIEWER + CONNECTIONS + POSTS.formatted("p.page_html") + "AND p.id = ?",
                    List.of(viewer, new Timestamp(now), id));
            if (rows.isEmpty()) return "";
            enrich(rows, viewer, now);
            var view = rows.getFirst().view();
            if ("ARTICLE".equals(view.get("type"))) view.put("articleBody", articleBody(id));
            return EnoisPostCodec.json(view);
        } catch (SQLException failure) {
            throw unavailable(failure);
        }
    }

    public String page(String viewer, Input input, long now) {
        boolean trending = input.tab() == Tab.TRENDING;
        boolean forYou = input.tab() == Tab.FOR_YOU;
        boolean showMarker = forYou && input.cursor() == null;
        Instant windowEnd = trending ? (input.cursor() == null ? Instant.ofEpochMilli(now) : input.cursor().windowEnd()) : null;
        try {
            var page = select(viewer, input, now, windowEnd);
            String cursor = null;
            if (page.size() > input.limit()) {
                page.removeLast();
                var last = page.getLast();
                cursor = new Cursor(last.createdAt(), last.id(), windowEnd, last.reactions()).encode();
            }
            String seenAt = showMarker ? lastSeenAt(viewer) : null;
            if (forYou) page.sort(Comparator.comparing(Row::preferred).reversed());
            if (!page.isEmpty()) enrich(page, viewer, now);
            return EnoisPostCodec.json(new EnoisFeedCodec.Page(page.stream().map(Row::view).toList(), cursor, seenAt));
        } catch (SQLException failure) {
            throw unavailable(failure);
        }
    }

    private ArrayList<Row> select(String viewer, Input input, long now, Instant windowEnd) throws SQLException {
        var statement = new StringBuilder(VIEWER).append(CONNECTIONS).append(POSTS.formatted("NULL"));
        var parameters = new ArrayList<Object>();
        parameters.add(viewer);
        parameters.add(new Timestamp(now));
        filters(input, statement, parameters);
        if (windowEnd != null) {
            statement.append("AND p.created_at BETWEEN ? AND ?\n");
            parameters.add(Timestamp.from(windowEnd.minus(EnoisFeedCodec.TRENDING_WINDOW)));
            parameters.add(Timestamp.from(windowEnd));
        }
        boundary(input.cursor(), windowEnd != null, statement, parameters);
        statement.append("ORDER BY ");
        if (windowEnd != null) statement.append("p.reactions DESC, ");
        statement.append(CHRONOLOGICAL).append(" LIMIT ?");
        parameters.add(input.limit() + 1);

        return select(statement.toString(), parameters);
    }

    private ArrayList<Row> select(String statement, List<Object> parameters) throws SQLException {
        var result = new ArrayList<Row>();
        try (var query = connection.prepareStatement(statement)) {
            for (int i = 0; i < parameters.size(); i++) query.setObject(i + 1, parameters.get(i));
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    var view = EnoisPostStore.projection(rows, List.of(), null, Map.of(), rows.getBoolean("reposted"));
                    String community = rows.getString("community_id");
                    if (community != null) {
                        view.put("communityId", community);
                        view.put("community", Map.of("id", community, "name", rows.getString("community_name"),
                                "joined", rows.getBoolean("joined")));
                    }
                    view.put("mediaSpoiler", rows.getBoolean("media_spoiler"));
                    view.put("pageHtml", rows.getString("page_html"));
                    view.put("resolved", rows.getTimestamp("resolved_at") != null);
                    view.put("acceptedCommentId", rows.getString("accepted_comment_id"));
                    result.add(new Row(rows.getString("id"), rows.getTimestamp("created_at").toInstant(),
                            rows.getInt("reactions"), rows.getBoolean("preferred"), view));
                }
            }
        }
        return result;
    }

    private static void filters(Input input, StringBuilder sql, List<Object> parameters) {
        var tab = input.tab();
        if (tab == Tab.FOR_YOU) {
            sql.append("AND (p.author_id = r.user_id OR p.author_id IN (SELECT user_id FROM friends) OR ")
                    .append(SUBSCRIBED).append(")\nAND (p.community_id IS NULL OR cm.id IS NOT NULL)\n")
                    .append("AND (p.type <> 'BLOG' OR p.author_id = r.user_id OR ").append(SUBSCRIBED).append(")\n");
        } else {
            sql.append("AND p.type <> 'BLOG'\n");
        }
        if (tab == Tab.FOLLOWING || tab == Tab.DISCUSSIONS || tab == Tab.RECENT) {
            sql.append("AND (p.author_id = r.user_id OR p.author_id IN (SELECT user_id FROM friends))\n");
        }
        boolean typed = tab == Tab.ALL && !input.types().isEmpty();
        if (tab == Tab.FOR_YOU || tab == Tab.UNSEEN || (tab == Tab.ALL && !typed)) sql.append(TOPICS);
        if (typed) {
            sql.append("AND p.type IN (").append(placeholders(input.types().size())).append(")\n");
            parameters.addAll(input.types());
            if (input.resolved() != null) sql.append(input.resolved() ? "AND p.resolved_at IS NOT NULL\n" : "AND p.resolved_at IS NULL\n");
        }
        if (tab.postType() != null) {
            sql.append("AND p.type = ?\n");
            parameters.add(tab.postType());
        }
        if (tab == Tab.UNSEEN) {
            sql.append("""
                    AND p.author_id <> r.user_id
                    AND NOT EXISTS (SELECT 1 FROM reactions re WHERE re.post_id = p.id AND re.user_id = r.user_id)
                    AND NOT EXISTS (SELECT 1 FROM comments co WHERE co.post_id = p.id AND co.author_id = r.user_id)
                    """);
        }
        if (tab == Tab.INTERACTED) {
            sql.append("""
                    AND (EXISTS (SELECT 1 FROM reactions re WHERE re.post_id = p.id AND re.user_id = r.user_id)
                      OR EXISTS (SELECT 1 FROM comments co WHERE co.post_id = p.id AND co.author_id = r.user_id)
                      OR EXISTS (SELECT 1 FROM saved_posts sv WHERE sv.post_id = p.id AND sv.user_id = r.user_id))
                    """);
        }
    }

    private static void boundary(Cursor cursor, boolean trending, StringBuilder sql, List<Object> parameters) {
        if (cursor == null) return;
        sql.append("AND (");
        if (trending) {
            sql.append("p.reactions < ? OR (p.reactions = ? AND (");
            parameters.add(cursor.reactions());
            parameters.add(cursor.reactions());
        }
        var created = Timestamp.from(cursor.createdAt());
        sql.append("p.created_at < ?");
        parameters.add(created);
        if (cursor.id() != null) {
            sql.append(" OR (p.created_at = ? AND p.id < ?)");
            parameters.add(created);
            parameters.add(cursor.id());
        }
        sql.append(trending ? ")))\n" : ")\n");
    }

    private String lastSeenAt(String viewer) throws SQLException {
        try (var query = connection.prepareStatement("SELECT last_seen_at FROM feed_seen_markers WHERE user_id = ?")) {
            query.setString(1, viewer);
            try (var row = query.executeQuery()) { return row.next() ? row.getTimestamp(1).toInstant().toString() : null; }
        }
    }

    private String articleBody(String id) throws SQLException {
        try (var query = connection.prepareStatement("SELECT body FROM articles WHERE post_id = ?")) {
            query.setString(1, id);
            try (var row = query.executeQuery()) { return row.next() ? row.getString(1) : null; }
        }
    }

    private void enrich(List<Row> page, String viewer, long now) throws SQLException {
        var tags = new LinkedHashMap<String, List<String>>();
        var reactions = new LinkedHashMap<String, Map<String, Long>>();
        for (var row : page) {
            tags.put(row.id(), new ArrayList<>());
            reactions.put(row.id(), new LinkedHashMap<>());
            row.view().put("tags", tags.get(row.id()));
            row.view().put("reactionSummary", reactions.get(row.id()));
        }
        try (var query = connection.prepareStatement("SELECT post_id, tag FROM post_tags WHERE post_id IN ("
                + placeholders(page.size()) + ")")) {
            bindIds(query, page, 1);
            try (var rows = query.executeQuery()) {
                while (rows.next()) tags.get(rows.getString(1)).add(rows.getString(2));
            }
        }
        var myReactions = new LinkedHashMap<String, String>();
        try (var query = connection.prepareStatement(VIEWER + """
                SELECT re.post_id, re.reaction_type, COUNT(*), MAX(re.user_id = r.user_id)
                FROM reactions re CROSS JOIN reader r
                WHERE NOT EXISTS (SELECT 1 FROM hidden h WHERE h.user_id = re.user_id) AND re.post_id IN (
                """ + placeholders(page.size()) + ") GROUP BY re.post_id, re.reaction_type")) {
            query.setString(1, viewer);
            query.setTimestamp(2, new Timestamp(now));
            bindIds(query, page, 3);
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    String id = rows.getString(1);
                    String reaction = rows.getString(2);
                    reactions.get(id).put(reaction, rows.getLong(3));
                    if (rows.getBoolean(4)) myReactions.put(id, reaction);
                }
            }
        }
        for (var row : page) row.view().put("currentUserReaction", myReactions.get(row.id()));
        enrichPolls(page.stream().filter(row -> "POLL".equals(row.view().get("type"))).toList(), viewer);
    }

    private void enrichPolls(List<Row> posts, String viewer) throws SQLException {
        if (posts.isEmpty()) return;
        String ids = placeholders(posts.size());
        var options = new LinkedHashMap<String, PollOptions>();
        try (var query = connection.prepareStatement("""
                SELECT o.post_id, o.position, o.text, c.multiple_choice, c.ends_at,
                       COUNT(v.id) AS votes, MAX(v.user_id = ?) AS my_vote
                FROM poll_options o
                LEFT JOIN poll_configs c ON c.post_id = o.post_id
                LEFT JOIN poll_votes v ON v.post_id = o.post_id AND v.option_position = o.position
                WHERE o.post_id IN (%s)
                GROUP BY o.post_id, o.position, o.text, c.multiple_choice, c.ends_at
                ORDER BY o.post_id, o.position
                """.formatted(ids))) {
            query.setString(1, viewer.isEmpty() ? null : viewer);
            bindIds(query, posts, 2);
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    String post = rows.getString("post_id");
                    var poll = options.get(post);
                    if (poll == null) {
                        Timestamp end = rows.getTimestamp("ends_at");
                        poll = new PollOptions(rows.getBoolean("multiple_choice"), end == null ? null : end.toInstant().toString());
                        options.put(post, poll);
                    }
                    poll.options().add(rows.getString("text"));
                    poll.counts().add(rows.getLong("votes"));
                    if (rows.getBoolean("my_vote")) poll.myVotes().add(rows.getInt("position"));
                }
            }
        }
        var voters = new LinkedHashMap<String, Long>();
        try (var query = connection.prepareStatement("""
                SELECT post_id, COUNT(DISTINCT user_id) FROM poll_votes WHERE post_id IN (%s) GROUP BY post_id
                """.formatted(ids))) {
            bindIds(query, posts, 1);
            try (var rows = query.executeQuery()) {
                while (rows.next()) voters.put(rows.getString(1), rows.getLong(2));
            }
        }
        for (var row : posts) {
            var poll = options.get(row.id());
            if (poll != null) {
                row.view().put("poll", new PollView(poll.options(), poll.counts(), poll.myVotes(),
                        voters.getOrDefault(row.id(), 0L), poll.multipleChoice(), poll.endsAt()));
            }
        }
    }

    private static String placeholders(int count) { return String.join(", ", Collections.nCopies(count, "?")); }

    private static void bindIds(PreparedStatement query, List<Row> page, int start) throws SQLException {
        for (var row : page) query.setString(start++, row.id());
    }

    private static IllegalStateException unavailable(SQLException failure) {
        return new IllegalStateException("DATA_STATE: feed storage unavailable", failure);
    }

    private record Row(String id, Instant createdAt, int reactions, boolean preferred, Map<String, Object> view) {}

    private record PollOptions(boolean multipleChoice, String endsAt, List<String> options, List<Long> counts,
                               List<Integer> myVotes) {
        private PollOptions(boolean multipleChoice, String endsAt) {
            this(multipleChoice, endsAt, new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
        }
    }
}
