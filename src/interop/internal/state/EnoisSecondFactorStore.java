package internal.state;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.UUID;

/** JDBC access to the existing account schema using the native data owner's connection. */
public final class EnoisSecondFactorStore {
    private final Connection connection;

    EnoisSecondFactorStore(Connection connection) {
        this.connection = connection;
    }

    public boolean blockedIp(String ip) {
        try (var lookup = connection.prepareStatement("SELECT 1 FROM blocked_ips WHERE ip = ? LIMIT 1")) {
            lookup.setString(1, ip);
            try (var result = lookup.executeQuery()) { return result.next(); }
        } catch (SQLException failure) {
            throw unavailable();
        }
    }

    public EnoisChallengeRow challenge(String id) {
        try { return findChallenge(id, false); }
        catch (SQLException failure) { throw unavailable(); }
    }

    private EnoisChallengeRow findChallenge(String id, boolean lock) throws SQLException {
        try (var lookup = connection.prepareStatement("""
                SELECT id, user_id, COALESCE(method, ''), COALESCE(code_hash, ''), attempts,
                       CAST(UNIX_TIMESTAMP(expires_at) * 1000 AS SIGNED), consumed_at IS NOT NULL
                FROM two_factor_challenges WHERE id = ? AND BINARY id = BINARY ?
                """ + (lock ? " FOR UPDATE" : ""))) {
            lookup.setString(1, id);
            lookup.setString(2, id);
            try (var result = lookup.executeQuery()) {
                if (!result.next()) return EnoisChallengeRow.missing();
                return new EnoisChallengeRow(result.getString(1), result.getString(2), result.getString(3),
                        result.getString(4), result.getInt(5), result.getLong(6), result.getBoolean(7));
            }
        }
    }

    public boolean claimAttempt(String id, long now, int limit) {
        try (var update = connection.prepareStatement("""
                UPDATE two_factor_challenges SET attempts = attempts + 1
                WHERE id = ? AND BINARY id = BINARY ? AND consumed_at IS NULL AND expires_at > ? AND attempts < ?
                """)) {
            update.setString(1, id);
            update.setString(2, id);
            update.setTimestamp(3, new Timestamp(now));
            update.setInt(4, limit);
            return update.executeUpdate() == 1;
        } catch (SQLException failure) {
            throw unavailable();
        }
    }

    public String totpSecret(String userId) {
        try (var lookup = connection.prepareStatement("""
                SELECT COALESCE(totp_secret_encrypted, '') FROM user_two_factor_secrets WHERE user_id = ?
                """)) {
            lookup.setString(1, userId);
            try (var result = lookup.executeQuery()) { return result.next() ? result.getString(1) : ""; }
        } catch (SQLException failure) {
            throw unavailable();
        }
    }

    public EnoisSessionRow profile(String userId) {
        try { return readProfile(userId); }
        catch (SQLException failure) { throw unavailable(); }
    }

    private EnoisSessionRow readProfile(String userId) throws SQLException {
        try (var lookup = connection.prepareStatement("""
                SELECT u.id, u.username, u.name, u.headline, u.email, u.email_verified_at IS NOT NULL,
                       u.totp_enabled_at IS NOT NULL, u.email_otp_enabled_at IS NOT NULL,
                       u.federated_second_factor_at IS NOT NULL, COALESCE(c.password_usable, FALSE),
                       u.onboarding_completed_at IS NOT NULL,
                       COALESCE((SELECT type FROM user_sanctions WHERE user_id = u.id AND status = 'ACTIVE'
                                 ORDER BY created_at DESC LIMIT 1), '')
                FROM users u LEFT JOIN user_credentials c ON c.user_id = u.id
                WHERE u.id = ?
                """)) {
            lookup.setString(1, userId);
            try (var result = lookup.executeQuery()) {
                if (!result.next()) return EnoisSessionRow.missing();
                return new EnoisSessionRow(true, 0, 0, false, false, result.getString(12),
                        result.getString(1), result.getString(2), result.getString(3), result.getString(4),
                        result.getString(5), result.getBoolean(6), result.getBoolean(7), result.getBoolean(8),
                        result.getBoolean(9), result.getBoolean(10), result.getBoolean(11));
            }
        }
    }

    public String finish(EnoisChallengeRow expected, EnoisSessionRow profile, EnoisSessionIssue issue,
                         boolean emailMatch, long totpStep, String encryptedSecret, String recoveryHash) {
        try {
            connection.setAutoCommit(false);
            String outcome = verifyAndIssue(expected, profile, issue, emailMatch, totpStep, encryptedSecret, recoveryHash);
            if (outcome.equals("ISSUED")) connection.commit();
            else connection.rollback();
            connection.setAutoCommit(true);
            return outcome;
        } catch (SQLException failure) {
            try { connection.rollback(); } catch (SQLException ignored) { }
            try { connection.close(); } catch (SQLException ignored) { }
            throw unavailable();
        }
    }

    private String verifyAndIssue(EnoisChallengeRow expected, EnoisSessionRow profile, EnoisSessionIssue issue,
                                  boolean emailMatch, long totpStep, String encryptedSecret, String recoveryHash)
            throws SQLException {
        var current = findChallenge(expected.id(), true);
        if (!current.equals(expected) || !readProfile(expected.userId()).equals(profile)) return "STALE";
        long now = System.currentTimeMillis();
        if (current.expiresAtMillis() <= now) return "EXPIRED";
        boolean used = emailMatch || (totpStep >= 0 && consumeStep(current.userId(), totpStep, encryptedSecret))
                || consumeRecovery(current.userId(), recoveryHash, now);
        if (!used) return "INVALID";
        if (issue.accessHash().isEmpty()) return "PROVEN";
        try (var statement = connection.prepareStatement("""
                UPDATE two_factor_challenges SET consumed_at = ? WHERE id = ? AND consumed_at IS NULL
                """)) {
            statement.setTimestamp(1, new Timestamp(now));
            statement.setString(2, current.id());
            if (statement.executeUpdate() != 1) return "STALE";
        }
        insertSession(profile.id(), issue);
        if (!issue.device().isEmpty()) recordDevice(profile.id(), issue.device(), now);
        return "ISSUED";
    }

    private boolean consumeStep(String userId, long step, String encryptedSecret) throws SQLException {
        try (var update = connection.prepareStatement("""
                UPDATE user_two_factor_secrets SET totp_last_step = ?
                WHERE user_id = ? AND BINARY totp_secret_encrypted = BINARY ?
                    AND (totp_last_step IS NULL OR totp_last_step < ?)
                """)) {
            update.setLong(1, step);
            update.setString(2, userId);
            update.setString(3, encryptedSecret);
            update.setLong(4, step);
            return update.executeUpdate() == 1;
        }
    }

    private boolean consumeRecovery(String userId, String hash, long now) throws SQLException {
        try (var update = connection.prepareStatement("""
                UPDATE two_factor_backup_codes SET used_at = ?
                WHERE user_id = ? AND code_hash = ? AND used_at IS NULL
                """)) {
            update.setTimestamp(1, new Timestamp(now));
            update.setString(2, userId);
            update.setString(3, hash);
            return update.executeUpdate() == 1;
        }
    }

    private void insertSession(String userId, EnoisSessionIssue issue) throws SQLException {
        try (var insert = connection.prepareStatement("""
                INSERT INTO auth_sessions (token, user_id, created_at, expires_at, refresh_token,
                    refresh_expires_at, ip, sanctions_only, sanctions_expires_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
            var expiry = new Timestamp(issue.expiresAt());
            insert.setString(1, issue.accessHash());
            insert.setString(2, userId);
            insert.setTimestamp(3, new Timestamp(issue.createdAt()));
            insert.setTimestamp(4, issue.restricted() ? new Timestamp(946684800000L) : expiry);
            insert.setString(5, issue.restricted() ? null : issue.refreshHash());
            insert.setTimestamp(6, issue.restricted() ? expiry : new Timestamp(issue.refreshExpiresAt()));
            insert.setString(7, issue.ip());
            insert.setBoolean(8, issue.restricted());
            insert.setTimestamp(9, issue.restricted() ? expiry : null);
            insert.executeUpdate();
        }
    }

    private void recordDevice(String userId, String fingerprint, long now) throws SQLException {
        var savepoint = connection.setSavepoint();
        try (var insert = connection.prepareStatement("""
                INSERT INTO known_devices (id, user_id, fingerprint, first_seen_at)
                SELECT ?, ?, ?, ? WHERE NOT EXISTS (
                    SELECT 1 FROM known_devices WHERE user_id = ? AND fingerprint = ?)
                """)) {
            insert.setString(1, "device_" + UUID.randomUUID().toString().replace("-", ""));
            insert.setString(2, userId);
            insert.setString(3, fingerprint);
            insert.setTimestamp(4, new Timestamp(now));
            insert.setString(5, userId);
            insert.setString(6, fingerprint);
            if (insert.executeUpdate() == 1) {
                try (var notice = connection.prepareStatement("""
                        INSERT INTO notifications (id, user_id, kind, actor_id, title, body, href, cta_label, is_read, created_at)
                        VALUES (?, ?, 'SEGURANCA', ?, 'Novo dispositivo detectado',
                          'Um novo dispositivo acessou sua conta. Se nao foi voce, troque sua senha imediatamente.',
                          '/configuracoes/seguranca', 'Ver seguranca', FALSE, ?)
                        """)) {
                    notice.setString(1, "notification_" + UUID.randomUUID().toString().replace("-", ""));
                    notice.setString(2, userId);
                    notice.setString(3, userId);
                    notice.setTimestamp(4, new Timestamp(now));
                    notice.executeUpdate();
                }
            }
        } catch (SQLException failure) {
            // Device notices are best effort, independent of completing the authenticated session.
            connection.rollback(savepoint);
        }
        connection.releaseSavepoint(savepoint);
    }

    private static IllegalStateException unavailable() {
        return new IllegalStateException("DATA_STATE: second factor storage unavailable");
    }
}
