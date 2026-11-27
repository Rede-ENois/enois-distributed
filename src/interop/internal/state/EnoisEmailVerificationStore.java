package internal.state;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.text.Normalizer;
import java.time.LocalDate;
import java.util.Locale;
import java.util.Set;

/** Completes a legacy verification token or activates a pending signup in one transaction. */
public final class EnoisEmailVerificationStore {
    private static final Set<String> RESERVED_USERNAMES = Set.of("aminadojava", "mrfoxxo", "admin", "admins",
            "administrator", "administrador", "administracao", "root", "superuser", "sysadmin", "system", "sistema",
            "staff", "equipe", "moderator", "moderador", "moderacao", "mod", "support", "suporte", "security",
            "seguranca", "enois", "enois-admin", "enois-team", "enois-suporte", "official", "oficial");
    private final Connection connection;
    private final EnoisSecondFactorStore identity;
    private final EnoisLoginStore login;

    EnoisEmailVerificationStore(Connection connection, EnoisSecondFactorStore identity, EnoisLoginStore login) {
        this.connection = connection;
        this.identity = identity;
        this.login = login;
    }

    public EnoisEmailProof proof(String hash) {
        try { return readProof(hash, false); }
        catch (SQLException failure) { throw unavailable(); }
    }

    private EnoisEmailProof readProof(String hash, boolean lock) throws SQLException {
        String suffix = lock ? " FOR UPDATE" : "";
        try (var pending = connection.prepareStatement("""
                SELECT id, email, name, birth_date, password_hash, created_at, expires_at
                FROM pending_signups WHERE token_hash = ? AND BINARY token_hash = BINARY ?
                """ + suffix)) {
            pending.setString(1, hash);
            pending.setString(2, hash);
            try (var row = pending.executeQuery()) {
                if (row.next()) {
                    return new EnoisEmailProof(row.getString(1), row.getString(2), row.getString(3),
                            row.getObject(4, LocalDate.class), row.getString(5), row.getTimestamp(6).getTime(),
                            row.getTimestamp(7).getTime(), false);
                }
            }
        }
        try (var existing = connection.prepareStatement("""
                SELECT user_id, expires_at, used_at IS NOT NULL
                FROM email_verification_tokens WHERE token = ? AND BINARY token = BINARY ?
                """ + suffix)) {
            existing.setString(1, hash);
            existing.setString(2, hash);
            try (var row = existing.executeQuery()) {
                if (row.next()) {
                    return new EnoisEmailProof(row.getString(1), "", "", null, "", 0, row.getTimestamp(2).getTime(),
                            row.getBoolean(3));
                }
                return new EnoisEmailProof("", "", "", null, "", 0, 0, false);
            }
        }
    }

    public boolean registered(String email) {
        try { return exists("SELECT 1 FROM users WHERE email = ? UNION ALL SELECT 1 FROM user_credentials WHERE email = ?", email, email); }
        catch (SQLException failure) { throw unavailable(); }
    }

    public String availableUsername(String name) {
        String slug = Normalizer.normalize(name, Normalizer.Form.NFD).replaceAll("\\p{M}+", "")
                .toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("(^-|-$)", "");
        String base = slug.isEmpty() ? "user" : slug.substring(0, Math.min(slug.length(), 80));
        try {
            String candidate = base;
            for (int suffix = 1; RESERVED_USERNAMES.contains(candidate)
                    || exists("SELECT 1 FROM users WHERE username = ?", candidate); suffix++) {
                String number = "-" + suffix;
                candidate = base.substring(0, Math.min(base.length(), 80 - number.length())) + number;
            }
            return candidate;
        } catch (SQLException failure) { throw unavailable(); }
    }

    private boolean exists(String query, String... values) throws SQLException {
        try (var lookup = connection.prepareStatement(query)) {
            for (int index = 0; index < values.length; index++) lookup.setString(index + 1, values[index]);
            try (var row = lookup.executeQuery()) { return row.next(); }
        }
    }

    public record ResendRecipient(String id, boolean pending, int sent) {}

    public ResendRecipient resendRecipient(String email, long since) {
        try { return readResendRecipient(email, new Timestamp(since), false); }
        catch (SQLException failure) { throw unavailable(); }
    }

    private ResendRecipient readResendRecipient(String email, Timestamp since, boolean lock) throws SQLException {
        String suffix = lock ? " FOR UPDATE" : "";
        try (var existing = connection.prepareStatement("""
                SELECT id FROM users WHERE email = ? AND email_verified_at IS NULL
                """ + suffix)) {
            existing.setString(1, email);
            try (var account = existing.executeQuery()) {
                if (account.next()) {
                    String id = account.getString(1);
                    try (var count = connection.prepareStatement("""
                            SELECT COUNT(*) FROM email_verification_tokens WHERE user_id = ? AND created_at >= ?
                            """)) {
                        count.setString(1, id);
                        count.setTimestamp(2, since);
                        try (var sent = count.executeQuery()) {
                            sent.next();
                            return new ResendRecipient(id, false, sent.getInt(1));
                        }
                    }
                }
            }
        }
        try (var lookup = connection.prepareStatement("""
                SELECT id, IF(last_sent_at > ?, resend_count, 0) FROM pending_signups WHERE email = ?
                """ + suffix)) {
            lookup.setTimestamp(1, since);
            lookup.setString(2, email);
            try (var pending = lookup.executeQuery()) {
                if (pending.next()) return new ResendRecipient(pending.getString(1), true, pending.getInt(2));
                return new ResendRecipient("", false, 0);
            }
        }
    }

    public boolean replaceToken(String email, ResendRecipient recipient, String hash, long now, long since, long expiry) {
        try {
            connection.setAutoCommit(false);
            var current = readResendRecipient(email, new Timestamp(since), true);
            if (current.equals(recipient)) {
                var created = new Timestamp(now);
                var expires = new Timestamp(expiry);
                if (recipient.pending()) {
                    try (var replace = connection.prepareStatement("""
                            UPDATE pending_signups SET token_hash = ?, expires_at = ?, resend_count = ?, last_sent_at = ?
                            WHERE id = ?
                            """)) {
                        replace.setString(1, hash);
                        replace.setTimestamp(2, expires);
                        replace.setInt(3, recipient.sent() + 1);
                        replace.setTimestamp(4, created);
                        replace.setString(5, recipient.id());
                        replace.executeUpdate();
                    }
                } else {
                    invalidateOldLinks(recipient.id(), created);
                    try (var insert = connection.prepareStatement("""
                            INSERT INTO email_verification_tokens (token, user_id, expires_at, created_at)
                            VALUES (?, ?, ?, ?)
                            """)) {
                        insert.setString(1, hash);
                        insert.setString(2, recipient.id());
                        insert.setTimestamp(3, expires);
                        insert.setTimestamp(4, created);
                        insert.executeUpdate();
                    }
                }
            }
            connection.commit();
            connection.setAutoCommit(true);
            return current.equals(recipient);
        } catch (SQLException failure) {
            try { connection.rollback(); } catch (SQLException ignored) { }
            try { connection.close(); } catch (SQLException ignored) { }
            throw unavailable();
        }
    }

    private void invalidateOldLinks(String id, Timestamp now) throws SQLException {
        try (var update = connection.prepareStatement("""
                UPDATE email_verification_tokens SET used_at = ? WHERE user_id = ? AND used_at IS NULL
                """)) {
            update.setTimestamp(1, now);
            update.setString(2, id);
            update.executeUpdate();
        }
    }

    public EnoisSessionRow complete(String hash, EnoisEmailProof expected, EnoisSessionRow profile, String userId,
                                    String username, EnoisSessionIssue issue, String challengeId, String method,
                                    String codeHash, long challengeExpiry) {
        try {
            connection.setAutoCommit(false);
            var result = consume(hash, expected, profile, userId, username, issue, challengeId, method, codeHash,
                    challengeExpiry);
            if (result.found()) connection.commit();
            else connection.rollback();
            connection.setAutoCommit(true);
            return result;
        } catch (SQLException failure) {
            try { connection.rollback(); } catch (SQLException ignored) { }
            try { connection.close(); } catch (SQLException ignored) { }
            throw unavailable();
        }
    }

    private EnoisSessionRow consume(String hash, EnoisEmailProof expected, EnoisSessionRow profile, String userId,
                                    String username, EnoisSessionIssue issue, String challengeId, String method,
                                    String codeHash, long challengeExpiry) throws SQLException {
        if (!readProof(hash, true).equals(expected) || expected.expiresAt() <= System.currentTimeMillis()) {
            return EnoisSessionRow.missing();
        }
        long now = issue.createdAt();
        if (expected.pending()) {
            createAccount(expected, userId, username, now);
        } else {
            if (!identity.readProfile(userId).equals(profile)) return EnoisSessionRow.missing();
            try (var mark = connection.prepareStatement("""
                    UPDATE users SET updated_at = ?, email_verified_at = ? WHERE id = ? AND email_verified_at IS NULL
                    """)) {
                mark.setTimestamp(1, new Timestamp(now));
                mark.setTimestamp(2, new Timestamp(now));
                mark.setString(3, userId);
                mark.executeUpdate();
            }
            try (var token = connection.prepareStatement("UPDATE email_verification_tokens SET used_at = ? WHERE token = ?")) {
                token.setTimestamp(1, new Timestamp(now));
                token.setString(2, hash);
                token.executeUpdate();
            }
        }
        if (challengeId.isEmpty()) identity.insertSession(userId, issue);
        else login.insertChallenge(userId, challengeId, method, codeHash, now, challengeExpiry);
        return identity.readProfile(userId);
    }

    private void createAccount(EnoisEmailProof pending, String id, String username, long now) throws SQLException {
        var timestamp = new Timestamp(now);
        try (var profile = connection.prepareStatement("""
                INSERT INTO users (id, username, name, email, birth_date, open_to_work, is_mentor, created_at,
                    updated_at, terms_accepted_at, email_verified_at)
                VALUES (?, ?, ?, ?, ?, FALSE, FALSE, ?, ?, ?, ?)
                """)) {
            profile.setString(1, id);
            profile.setString(2, username);
            profile.setString(3, pending.name());
            profile.setString(4, pending.email());
            profile.setObject(5, pending.birthDate());
            profile.setTimestamp(6, new Timestamp(pending.createdAt()));
            profile.setTimestamp(7, timestamp);
            profile.setTimestamp(8, timestamp);
            profile.setTimestamp(9, timestamp);
            profile.executeUpdate();
        }
        try (var credential = connection.prepareStatement("""
                INSERT INTO user_credentials (user_id, email, password_hash, created_at, updated_at, password_usable)
                VALUES (?, ?, ?, ?, ?, TRUE)
                """)) {
            credential.setString(1, id);
            credential.setString(2, pending.email());
            credential.setString(3, pending.passwordHash());
            credential.setTimestamp(4, timestamp);
            credential.setTimestamp(5, timestamp);
            credential.executeUpdate();
        }
        try (var delete = connection.prepareStatement("DELETE FROM pending_signups WHERE id = ?")) {
            delete.setString(1, pending.id());
            delete.executeUpdate();
        }
    }

    private static IllegalStateException unavailable() {
        return new IllegalStateException("DATA_STATE: email verification storage unavailable");
    }
}
