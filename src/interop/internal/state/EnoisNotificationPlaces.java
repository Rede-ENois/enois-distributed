package internal.state;

import internal.data_access.EnoisNotificationCodec;
import internal.data_access.EnoisNotificationCodec.Destination;
import internal.data_access.EnoisNotificationCodec.Place;
import internal.data_access.EnoisNotificationCodec.Target;
import internal.data_access.EnoisNotificationCodec.TargetType;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

final class EnoisNotificationPlaces {
    private final Connection connection;

    EnoisNotificationPlaces(Connection connection) { this.connection = connection; }

    Map<Target, Destination> resolve(Collection<Target> targets) throws SQLException {
        var result = new HashMap<Target, Destination>();
        for (var type : TargetType.values()) {
            var keys = targets.stream().filter(Objects::nonNull).filter(target -> target.type() == type)
                    .map(Target::key).distinct().toList();
            String query = switch (type) {
                case COMMUNITY -> "SELECT id, id, name FROM communities WHERE id IN ";
                case POST -> "SELECT p.id, c.id, c.name FROM posts p JOIN communities c ON c.id = p.community_id WHERE p.id IN ";
                case GROUP -> "SELECT slug, id, name FROM groups WHERE status <> 'CLOSED' AND slug IN ";
                case EVENT -> "SELECT id, date FROM events WHERE id IN ";
            };
            for (int start = 0; start < keys.size(); start += 256) {
                var batch = keys.subList(start, Math.min(start + 256, keys.size()));
                String parameters = "(?" + ",?".repeat(batch.size() - 1) + ")";
                try (var lookup = connection.prepareStatement(query + parameters)) {
                    for (int index = 0; index < batch.size(); index++) lookup.setString(index + 1, batch.get(index));
                    try (var rows = lookup.executeQuery()) {
                        while (rows.next()) {
                            var target = new Target(type, rows.getString(1));
                            if (type == TargetType.EVENT) {
                                var date = EnoisNotificationCodec.eventDate(rows.getString(2));
                                result.put(target, new Destination(null, date == null ? null : date.toString()));
                            } else {
                                var place = new Place(type == TargetType.GROUP ? "GROUP" : "COMMUNITY",
                                        rows.getString(2), rows.getString(3), null);
                                result.put(target, new Destination(place, null));
                            }
                        }
                    }
                }
            }
        }
        return result;
    }

    int eventsToday(String user, long now) throws SQLException {
        var today = EnoisNotificationCodec.today(now);
        try (var lookup = connection.prepareStatement("""
                SELECT e.date FROM events e JOIN event_attendees a ON a.event_id = e.id
                WHERE a.user_id = ? AND e.sanitized_at IS NULL
                """)) {
            lookup.setString(1, user);
            try (var rows = lookup.executeQuery()) {
                int count = 0;
                while (rows.next()) {
                    if (today.equals(EnoisNotificationCodec.eventDate(rows.getString(1)))) count++;
                }
                return count;
            }
        }
    }
}
