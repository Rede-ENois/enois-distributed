package internal.state;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;

final class EnoisCommandSql {
    private EnoisCommandSql() {}

    static EnoisCommandReceipt prior(Connection connection, String scope, String route, String key) throws SQLException {
        try (var lookup = connection.prepareStatement("""
                SELECT request_hash, status, COALESCE(response_status, 201), COALESCE(response_body, '{}')
                FROM idempotency_keys WHERE user_id = ? AND method = 'POST' AND route = ? AND idempotency_key = ?
                """)) {
            lookup.setString(1, scope);
            lookup.setString(2, route);
            lookup.setString(3, key);
            try (var row = lookup.executeQuery()) {
                return row.next() ? new EnoisCommandReceipt(row.getString(1), row.getString(2),
                        row.getInt(3), row.getString(4)) : null;
            }
        }
    }

    static void complete(Connection connection, String scope, String route, String key, String hash, String response,
                         long now) throws SQLException {
        complete(connection, scope, route, key, hash, 201, response, now);
    }

    static void complete(Connection connection, String scope, String route, String key, String hash, int status,
                         String response, long now) throws SQLException {
        try (var receipt = connection.prepareStatement("""
                INSERT INTO idempotency_keys (user_id, method, route, idempotency_key, request_hash,
                  status, response_status, response_body, created_at, expires_at, completed_at)
                VALUES (?, 'POST', ?, ?, ?, 'COMPLETED', ?, ?, ?, ?, ?)
                """)) {
            receipt.setString(1, scope);
            receipt.setString(2, route);
            receipt.setString(3, key);
            receipt.setString(4, hash);
            receipt.setInt(5, status);
            receipt.setString(6, response);
            receipt.setTimestamp(7, new Timestamp(now));
            receipt.setTimestamp(8, new Timestamp(now + 86_400_000L));
            receipt.setTimestamp(9, new Timestamp(now));
            receipt.executeUpdate();
        }
    }
}
