package internal.state;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.UUID;

/** Reserves a proof and saves the pending signup and its receipt on the data owner's connection. */
public final class EnoisSignupStore {
    private final Connection connection;

    EnoisSignupStore(Connection connection) { this.connection = connection; }

    public record Account(boolean registered, String recipient) {}
    public record Pending(String email, String name, String birthDate, String passwordHash, String verificationHash) {}

    public static Pending pending(String email, String name, String birthDate, String passwordHash, String verificationHash) {
        return new Pending(email, name, birthDate, passwordHash, verificationHash);
    }

    public Account account(String email, String canonical) {
        try (var lookup = connection.prepareStatement("""
                SELECT email FROM users WHERE email IN (?, ?) ORDER BY (email = ?) DESC LIMIT 1
                """)) {
            lookup.setString(1, email);
            lookup.setString(2, canonical);
            lookup.setString(3, email);
            try (var result = lookup.executeQuery()) {
                if (result.next()) return new Account(true, result.getString(1));
            }
            try (var credentials = connection.prepareStatement("SELECT 1 FROM user_credentials WHERE email = ?")) {
                credentials.setString(1, email);
                try (var result = credentials.executeQuery()) { return new Account(result.next(), ""); }
            }
        } catch (SQLException failure) {
            throw unavailable();
        }
    }

    public EnoisCommandReceipt prior(String email, String key) {
        try { return EnoisCommandSql.prior(connection, scope(email), "/api/auth/signup", key); }
        catch (SQLException failure) { throw unavailable(); }
    }

    public boolean usedProof(String nonce, long now) {
        try { return used(nonce, now); }
        catch (SQLException failure) { throw unavailable(); }
    }

    private boolean used(String nonce, long now) throws SQLException {
        try (var lookup = connection.prepareStatement("""
                SELECT 1 FROM signup_challenge_nonces WHERE nonce = ? AND expires_at > ?
                """)) {
            lookup.setString(1, nonce);
            lookup.setTimestamp(2, new Timestamp(now));
            try (var row = lookup.executeQuery()) { return row.next(); }
        }
    }

    public boolean begin(String email, String key, String hash, String response, Pending pending, boolean persistPending, String nonce,
                         long proofExpiry, long now) {
        try {
            connection.setAutoCommit(false);
            if (proofExpiry <= now || used(nonce, now)) {
                connection.rollback();
                connection.setAutoCommit(true);
                return false;
            }
            try (var delete = connection.prepareStatement("DELETE FROM signup_challenge_nonces WHERE expires_at <= ?")) {
                delete.setTimestamp(1, new Timestamp(now));
                delete.executeUpdate();
            }
            try (var proof = connection.prepareStatement("INSERT INTO signup_challenge_nonces VALUES (?, ?)")) {
                proof.setString(1, nonce);
                proof.setTimestamp(2, new Timestamp((proofExpiry + 999) / 1_000 * 1_000));
                proof.executeUpdate();
            }
            if (persistPending) writePending(pending, now);
            EnoisCommandSql.complete(connection, scope(email), "/api/auth/signup", key, hash, response, now);
            connection.commit();
            connection.setAutoCommit(true);
            return true;
        } catch (SQLException failure) {
            try { connection.rollback(); } catch (SQLException ignored) { }
            try { connection.close(); } catch (SQLException ignored) { }
            throw unavailable();
        }
    }

    private void writePending(Pending pending, long now) throws SQLException {
        try (var delete = connection.prepareStatement("DELETE FROM pending_signups WHERE expires_at <= ? OR email = ?")) {
            delete.setTimestamp(1, new Timestamp(now));
            delete.setString(2, pending.email());
            delete.executeUpdate();
        }
        try (var insert = connection.prepareStatement("""
                INSERT INTO pending_signups (id, email, name, birth_date, password_hash, token_hash,
                  expires_at, created_at, resend_count, last_sent_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1, ?)
                """)) {
            insert.setString(1, "pending_" + UUID.randomUUID().toString().replace("-", ""));
            insert.setString(2, pending.email());
            insert.setString(3, pending.name());
            insert.setObject(4, LocalDate.parse(pending.birthDate()));
            insert.setString(5, pending.passwordHash());
            insert.setString(6, pending.verificationHash());
            insert.setTimestamp(7, new Timestamp(now + 86_400_000L));
            insert.setTimestamp(8, new Timestamp(now));
            insert.setTimestamp(9, new Timestamp(now));
            insert.executeUpdate();
        }
    }

    public void delivered(String email, String key, String body) {
        try (var update = connection.prepareStatement("""
                UPDATE idempotency_keys SET response_body = ?
                WHERE user_id = ? AND method = 'POST' AND route = '/api/auth/signup' AND idempotency_key = ?
                  AND status = 'COMPLETED'
                """)) {
            update.setString(1, body);
            update.setString(2, scope(email));
            update.setString(3, key);
            update.executeUpdate();
        } catch (SQLException failure) {
            throw unavailable();
        }
    }

    private static String scope(String email) { return "auth:" + email; }

    private static IllegalStateException unavailable() {
        return new IllegalStateException("DATA_STATE: registration storage unavailable");
    }
}
