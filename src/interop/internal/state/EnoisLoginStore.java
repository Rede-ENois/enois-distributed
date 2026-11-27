package internal.state;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;

/** Reads and writes the existing login schema on the native owner's connection. */
public final class EnoisLoginStore {
    private final Connection connection;
    private final EnoisSecondFactorStore identity;

    EnoisLoginStore(Connection connection, EnoisSecondFactorStore identity) {
        this.connection = connection;
        this.identity = identity;
    }

    public EnoisPasswordRow credential(String email, long now) {
        try {
            var account = existing(email);
            if (!account.userId().isEmpty()) return account;
            try (var lookup = connection.prepareStatement("""
                    SELECT password_hash FROM pending_signups WHERE email = ? AND expires_at > ?
                    """)) {
                lookup.setString(1, email);
                lookup.setTimestamp(2, new Timestamp(now));
                try (var result = lookup.executeQuery()) {
                    if (result.next()) return new EnoisPasswordRow("", result.getString(1), false, true);
                }
            }
            return account;
        } catch (SQLException failure) {
            throw unavailable();
        }
    }

    private EnoisPasswordRow existing(String email) throws SQLException {
        try (var lookup = connection.prepareStatement("""
                SELECT user_id, password_hash, reset_needed FROM user_credentials WHERE email = ?
                """)) {
            lookup.setString(1, email);
            try (var result = lookup.executeQuery()) {
                if (result.next()) return new EnoisPasswordRow(result.getString(1), result.getString(2), result.getBoolean(3), false);
                return new EnoisPasswordRow("", "", false, false);
            }
        }
    }

    public boolean reset(String email, EnoisPasswordRow credential, String hash, long now, long expiry) {
        return ifCurrent(email, credential, null, () -> {
            try (var remove = connection.prepareStatement("DELETE FROM password_reset_tokens WHERE user_id = ?")) {
                remove.setString(1, credential.userId());
                remove.executeUpdate();
            }
            try (var insert = connection.prepareStatement("""
                    INSERT INTO password_reset_tokens (token, user_id, expires_at, created_at) VALUES (?, ?, ?, ?)
                    """)) {
                insert.setString(1, hash);
                insert.setString(2, credential.userId());
                insert.setTimestamp(3, new Timestamp(expiry));
                insert.setTimestamp(4, new Timestamp(now));
                insert.executeUpdate();
            }
        });
    }

    public boolean createChallenge(String email, EnoisPasswordRow credential, EnoisSessionRow profile,
                                   String id, String method, String codeHash, long now, long expiry) {
        return ifCurrent(email, credential, profile,
                () -> insertChallenge(credential.userId(), id, method, codeHash, now, expiry));
    }

    void insertChallenge(String userId, String id, String method, String codeHash, long now, long expiry) throws SQLException {
        try (var remove = connection.prepareStatement("DELETE FROM two_factor_challenges WHERE expires_at < ?")) {
            remove.setTimestamp(1, new Timestamp(now));
            remove.executeUpdate();
        }
        try (var insert = connection.prepareStatement("""
                INSERT INTO two_factor_challenges (id, user_id, method, code_hash, attempts, expires_at, created_at)
                VALUES (?, ?, ?, ?, 0, ?, ?)
                """)) {
            insert.setString(1, id);
            insert.setString(2, userId);
            insert.setString(3, method);
            insert.setString(4, codeHash.isEmpty() ? null : codeHash);
            insert.setTimestamp(5, new Timestamp(expiry));
            insert.setTimestamp(6, new Timestamp(now));
            insert.executeUpdate();
        }
    }

    public void discardChallenge(String id) {
        try (var remove = connection.prepareStatement("DELETE FROM two_factor_challenges WHERE id = ? AND consumed_at IS NULL")) {
            remove.setString(1, id);
            remove.executeUpdate();
        } catch (SQLException failure) {
            throw unavailable();
        }
    }

    public boolean startSession(String email, EnoisPasswordRow credential, EnoisSessionRow profile, EnoisSessionIssue issue) {
        return ifCurrent(email, credential, profile, () -> {
            identity.insertSession(profile.id(), issue);
            if (!issue.device().isEmpty()) identity.recordDevice(profile.id(), issue.device(), issue.createdAt());
        });
    }

    private boolean ifCurrent(String email, EnoisPasswordRow expected, EnoisSessionRow profile, Write write) {
        try {
            connection.setAutoCommit(false);
            boolean current = existing(email).equals(expected)
                    && (profile == null || identity.readProfile(expected.userId()).equals(profile));
            if (current) write.run();
            connection.commit();
            connection.setAutoCommit(true);
            return current;
        } catch (SQLException failure) {
            try { connection.rollback(); } catch (SQLException ignored) { }
            try { connection.close(); } catch (SQLException ignored) { }
            throw unavailable();
        }
    }

    @FunctionalInterface
    private interface Write {
        void run() throws SQLException;
    }

    private static IllegalStateException unavailable() {
        return new IllegalStateException("DATA_STATE: login storage unavailable");
    }
}
