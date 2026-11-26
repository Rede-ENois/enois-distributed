package internal.state;

import internal.runtime.Artifacts;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;

final class EnoisLogoutSql {
    private static final String RESULT = "{\"status\":\"LOGGED_OUT\"}";

    private EnoisLogoutSql() {}

    static EnoisLogoutRow run(Connection connection, String scope, String key, String hash, String session,
                             String refresh) throws SQLException {
        try (var prior = connection.prepareStatement("""
                SELECT request_hash, status, COALESCE(response_status, 200), COALESCE(response_body, '{}')
                FROM idempotency_keys WHERE user_id = ? AND method = 'POST' AND route = '/api/auth/logout'
                  AND idempotency_key = ? FOR UPDATE
                """)) {
            prior.setString(1, scope);
            prior.setString(2, key);
            try (var row = prior.executeQuery()) {
                if (row.next()) return new EnoisLogoutRow(row.getString(1), row.getString(2),
                        row.getInt(3), row.getString(4));
            }
        }
        revoke(connection, session, false);
        revoke(connection, refresh, true);
        try (var intent = connection.prepareStatement("""
                INSERT INTO idempotency_keys (user_id, method, route, idempotency_key, request_hash,
                  status, response_status, response_body, created_at, expires_at, completed_at)
                VALUES (?, 'POST', '/api/auth/logout', ?, ?, 'COMPLETED', 200, ?,
                  CURRENT_TIMESTAMP, DATE_ADD(CURRENT_TIMESTAMP, INTERVAL 24 HOUR), CURRENT_TIMESTAMP)
                """)) {
            intent.setString(1, scope);
            intent.setString(2, key);
            intent.setString(3, hash);
            intent.setString(4, RESULT);
            intent.executeUpdate();
        }
        return new EnoisLogoutRow(hash, "COMPLETED", 200, RESULT);
    }

    private static void revoke(Connection connection, String credential, boolean refresh) throws SQLException {
        if (credential.isEmpty()) return;
        String hash = Artifacts.sha256(credential.getBytes(StandardCharsets.UTF_8));
        String match = find(connection, hash, refresh);
        if (match.isEmpty() && !credential.matches("[0-9a-f]{64}")) {
            match = find(connection, credential, refresh);
        }
        if (match.isEmpty()) return;
        try (var update = connection.prepareStatement("""
                UPDATE auth_sessions SET revoked_at = CURRENT_TIMESTAMP WHERE token = ? AND BINARY token = BINARY ?
                """ + (refresh ? " AND revoked_at IS NULL" : ""))) {
            update.setString(1, match);
            update.setString(2, match);
            update.executeUpdate();
        }
    }

    private static String find(Connection connection, String credential, boolean refresh) throws SQLException {
        String field = refresh ? "refresh_token" : "token";
        try (var lookup = connection.prepareStatement(
                "SELECT token FROM auth_sessions WHERE " + field + " = ? AND BINARY "
                        + field + " = BINARY ? FOR UPDATE")) {
            lookup.setString(1, credential);
            lookup.setString(2, credential);
            try (var row = lookup.executeQuery()) {
                return row.next() ? row.getString(1) : "";
            }
        }
    }
}
