package internal.state;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.Properties;

/** MariaDB I/O for the native data plane's record, job and media state. */
public final class MariaDbStateStore implements StateStore, EnoisSessionStore {
    private static final int MAX_STATE_BYTES = 48 * 1024 * 1024;
    private static final String LOCK_NAME = "SHA2(CONCAT('enois-data/', DATABASE(), '/', ?), 256)";
    private static final String OWNS_LOCK = "IS_USED_LOCK(" + LOCK_NAME + ") = CONNECTION_ID()";
    private final Connection connection;
    private final EnoisSecondFactorStore factors;
    private final EnoisLoginStore login;
    private final EnoisEmailVerificationStore emailVerification;
    private final EnoisSignupStore signup;
    private final EnoisPostStore posts;
    private final EnoisFeedStore feed;
    private final EnoisNotificationStore notifications;
    private final EnoisConversationStore conversations;
    private final String app;
    private boolean closed;

    public MariaDbStateStore(String host, int port, String database, String user,
                            String passwordFile, String caFile, String app) {
        if (!host.matches("[a-zA-Z0-9][a-zA-Z0-9.-]*") || port < 1 || port > 65535
                || !database.matches("[a-zA-Z0-9_]+") || user.isBlank() || caFile.isBlank()
                || !app.matches("[a-zA-Z0-9_.-]{1,64}")) {
            throw new IllegalArgumentException("DATA_INPUT: invalid MariaDB storage settings");
        }
        this.app = app;
        var properties = new Properties();
        properties.setProperty("user", user);
        properties.setProperty("password", readPassword(passwordFile));
        properties.setProperty("serverSslCert", Path.of(caFile).toAbsolutePath().toString());
        properties.setProperty("fallbackToSystemTrustStore", "false");
        // Session expiry and publication instants have to survive the Java owner handoff.
        properties.setProperty("connectionTimeZone", "UTC");
        properties.setProperty("forceConnectionTimeZoneToSession", "true");
        properties.setProperty("preserveInstants", "true");
        try {
            connection = DriverManager.getConnection("jdbc:mariadb://" + host + ":" + port + "/" + database
                    + "?sslMode=verify-full&connectTimeout=3000&socketTimeout=5000", properties);
        } catch (SQLException error) {
            throw new IllegalStateException("DATA_STATE: cannot connect to the MariaDB store");
        }
        this.factors = new EnoisSecondFactorStore(connection);
        this.login = new EnoisLoginStore(connection, factors);
        this.emailVerification = new EnoisEmailVerificationStore(connection, factors, login);
        this.signup = new EnoisSignupStore(connection);
        this.posts = new EnoisPostStore(connection);
        this.feed = new EnoisFeedStore(connection);
        this.notifications = new EnoisNotificationStore(connection);
        this.conversations = new EnoisConversationStore(connection);
        boolean ready = false;
        try (var statement = connection.prepareStatement("SELECT GET_LOCK(" + LOCK_NAME + ", 0)")) {
            statement.setString(1, app);
            try (var result = statement.executeQuery()) {
                if (!result.next() || result.getInt(1) != 1) {
                    throw new IllegalStateException("DATA_STATE: MariaDB state already has an owner");
                }
            }
            read();
            ready = true;
        } catch (SQLException error) {
            throw new IllegalStateException("DATA_STATE: cannot acquire the MariaDB store");
        } finally {
            if (!ready) close();
        }
    }

    private static String readPassword(String file) {
        try {
            var path = Path.of(file);
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                    || !Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS)
                        .equals(PosixFilePermissions.fromString("rw-------"))) {
                throw new IOException();
            }
            try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                byte[] bytes = input.readNBytes(4097);
                var password = new String(bytes, StandardCharsets.UTF_8).replaceFirst("\\r?\\n$", "");
                if (bytes.length > 4096 || password.isEmpty() || password.chars().anyMatch(Character::isISOControl)) {
                    throw new IOException();
                }
                return password;
            }
        } catch (IOException error) {
            throw new IllegalArgumentException("DATA_INPUT: MariaDB requires a private password file");
        }
    }

    @Override
    public synchronized StoreRead read() {
        requireOpen();
        try (var statement = connection.prepareStatement("""
                SELECT revision, state_bytes FROM enois_data_state
                WHERE app_id = ? AND schema_version = 1 AND
                """ + OWNS_LOCK)) {
            statement.setString(1, app);
            statement.setString(2, app);
            try (var result = statement.executeQuery()) {
                if (!result.next()) throw new SQLException("state missing or ownership lost");
                return new StoreRead(result.getLong(1), result.getBytes(2));
            }
        } catch (SQLException error) {
            close();
            throw new IllegalStateException("DATA_STATE: MariaDB state unavailable, uninitialized or incompatible");
        }
    }

    @Override
    public synchronized boolean comparePut(long revision, byte[] value) {
        requireOpen();
        if (value.length > MAX_STATE_BYTES) throw new IllegalStateException("DATA_CAPACITY: checkpoint bound");
        try (var statement = connection.prepareStatement("""
                UPDATE enois_data_state SET revision = revision + 1, state_bytes = ?
                WHERE app_id = ? AND schema_version = 1 AND revision = ? AND
                """ + OWNS_LOCK)) {
            statement.setBytes(1, value);
            statement.setString(2, app);
            statement.setLong(3, revision);
            statement.setString(4, app);
            return statement.executeUpdate() == 1;
        } catch (SQLException error) {
            close();
            throw new IllegalStateException("DATA_STATE: MariaDB commit failed; outcome may be unknown");
        }
    }

    @Override
    public synchronized EnoisSessionRow readEnoisSession(String storedToken) {
        requireOpen();
        try {
            return session(storedToken, false, false);
        } catch (SQLException error) {
            throw new IllegalStateException("DATA_STATE: account session storage unavailable");
        }
    }

    @Override
    public synchronized EnoisSessionRow readEnoisRefresh(String storedRefresh) {
        requireOpen();
        try {
            return session(storedRefresh, true, false);
        } catch (SQLException error) {
            throw new IllegalStateException("DATA_STATE: account refresh storage unavailable");
        }
    }

    private EnoisSessionRow session(String credential, boolean refresh, boolean lock) throws SQLException {
        String column = refresh ? "s.refresh_token" : "s.token";
        try (var statement = connection.prepareStatement("""
                SELECT CAST(UNIX_TIMESTAMP(s.expires_at) * 1000 AS SIGNED) AS expires_ms,
                    CAST(UNIX_TIMESTAMP(COALESCE(s.refresh_expires_at, s.expires_at)) * 1000 AS SIGNED) AS refresh_expires_ms,
                    s.revoked_at IS NOT NULL AS revoked, s.sanctions_only,
                    COALESCE((SELECT type FROM user_sanctions
                        WHERE user_id = s.user_id AND status = 'ACTIVE'
                        ORDER BY created_at DESC LIMIT 1), '') AS sanction,
                    COALESCE(u.id, '') AS profile_id, u.username, u.name, u.headline, u.email,
                    u.email_verified_at IS NOT NULL AS email_verified,
                    u.totp_enabled_at IS NOT NULL AS totp,
                    u.email_otp_enabled_at IS NOT NULL AS email_otp,
                    u.federated_second_factor_at IS NOT NULL AS federated_second_factor,
                    COALESCE(c.password_usable, FALSE) AS has_password,
                    u.onboarding_completed_at IS NOT NULL AS onboarding_completed
                FROM auth_sessions s
                LEFT JOIN users u ON u.id = s.user_id
                LEFT JOIN user_credentials c ON c.user_id = s.user_id
                WHERE %s = ? AND BINARY %s = BINARY ? AND
                """.formatted(column, column) + OWNS_LOCK + (lock ? " FOR UPDATE" : ""))) {
            statement.setString(1, credential);
            statement.setString(2, credential);
            statement.setString(3, app);
            try (var result = statement.executeQuery()) {
                if (!result.next()) return EnoisSessionRow.missing();
                return new EnoisSessionRow(true, result.getLong("expires_ms"), result.getLong("refresh_expires_ms"),
                        result.getBoolean("revoked"),
                        result.getBoolean("sanctions_only"), result.getString("sanction"), result.getString("profile_id"),
                        result.getString("username"), result.getString("name"), result.getString("headline"),
                        result.getString("email"), result.getBoolean("email_verified"), result.getBoolean("totp"),
                        result.getBoolean("email_otp"), result.getBoolean("federated_second_factor"),
                        result.getBoolean("has_password"), result.getBoolean("onboarding_completed"));
            }
        }
    }

    @Override
    public synchronized boolean revokeEnoisRefresh(String storedRefresh, EnoisSessionRow prior, long now) {
        return rotateEnoisRefresh(storedRefresh, prior, "", "", now, 0, 0);
    }

    @Override
    public synchronized boolean rotateEnoisRefresh(String storedRefresh, EnoisSessionRow prior, String accessHash,
                                                   String refreshHash, long now, long expiresAt, long refreshExpiresAt) {
        requireOpen();
        try {
            connection.setAutoCommit(false);
            var current = session(storedRefresh, true, true);
            boolean rotated = current.equals(prior) && current.refreshExpiresAtMillis() > System.currentTimeMillis()
                    && revokeRefresh(storedRefresh, now);
            if (rotated && !accessHash.isEmpty()) {
                insertSession(current.id(), accessHash, refreshHash, now, expiresAt, refreshExpiresAt);
            }
            connection.commit();
            connection.setAutoCommit(true);
            return rotated;
        } catch (SQLException error) {
            try { connection.rollback(); } catch (SQLException ignored) { }
            close();
            throw new IllegalStateException("DATA_STATE: refresh transaction failed; outcome may be unknown");
        }
    }

    private boolean revokeRefresh(String credential, long now) throws SQLException {
        try (var statement = connection.prepareStatement("""
                UPDATE auth_sessions SET revoked_at = ?
                WHERE refresh_token = ? AND BINARY refresh_token = BINARY ? AND revoked_at IS NULL
                """)) {
            statement.setTimestamp(1, new Timestamp(now));
            statement.setString(2, credential);
            statement.setString(3, credential);
            return statement.executeUpdate() == 1;
        }
    }

    private void insertSession(String user, String accessHash, String refreshHash, long now, long expiresAt,
                               long refreshExpiresAt) throws SQLException {
        try (var statement = connection.prepareStatement("""
                INSERT INTO auth_sessions (token, user_id, created_at, expires_at, refresh_token, refresh_expires_at,
                    sanctions_only)
                VALUES (?, ?, ?, ?, ?, ?, FALSE)
                """)) {
            statement.setString(1, accessHash);
            statement.setString(2, user);
            statement.setTimestamp(3, new Timestamp(now));
            statement.setTimestamp(4, new Timestamp(expiresAt));
            statement.setString(5, refreshHash);
            statement.setTimestamp(6, new Timestamp(refreshExpiresAt));
            statement.executeUpdate();
        }
    }

    @Override
    public synchronized EnoisLogoutRow logout(String scope, String key, String requestHash, String token,
                                             String refreshToken) {
        requireOpen();
        try {
            connection.setAutoCommit(false);
            var result = EnoisLogoutSql.run(connection, scope, key, requestHash, token, refreshToken);
            connection.commit();
            connection.setAutoCommit(true);
            return result;
        } catch (SQLException error) {
            try { connection.rollback(); } catch (SQLException ignored) { }
            close();
            throw new IllegalStateException("DATA_STATE: logout transaction failed; outcome may be unknown");
        }
    }

    @Override
    public synchronized int jdbcConnections() { return closed ? 0 : 1; }

    private void requireOpen() {
        if (closed) throw new IllegalStateException("DATA_STATE: MariaDB store closed; restart to acquire ownership");
    }

    @Override
    public synchronized EnoisSecondFactorStore secondFactor() {
        requireOpen();
        return factors;
    }

    @Override
    public synchronized EnoisLoginStore login() {
        requireOpen();
        return login;
    }

    @Override
    public synchronized EnoisEmailVerificationStore emailVerification() {
        requireOpen();
        return emailVerification;
    }

    @Override
    public synchronized EnoisSignupStore signup() {
        requireOpen();
        return signup;
    }

    synchronized EnoisPostStore posts() {
        requireOpen();
        return posts;
    }

    synchronized EnoisFeedStore feed() {
        requireOpen();
        return feed;
    }

    synchronized EnoisNotificationStore notifications() {
        requireOpen();
        return notifications;
    }

    synchronized EnoisConversationStore conversations() {
        requireOpen();
        return conversations;
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        try { connection.close(); } catch (SQLException ignored) { }
    }
}
