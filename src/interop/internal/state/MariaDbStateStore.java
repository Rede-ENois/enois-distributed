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
import java.util.Properties;

/** MariaDB I/O for the native data plane's record, job and media state. */
public final class MariaDbStateStore implements StateStore {
    private static final int MAX_STATE_BYTES = 48 * 1024 * 1024;
    private static final String LOCK_NAME = "SHA2(CONCAT('enois-data/', DATABASE(), '/', ?), 256)";
    private static final String OWNS_LOCK = "IS_USED_LOCK(" + LOCK_NAME + ") = CONNECTION_ID()";
    private final Connection connection;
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
        try {
            connection = DriverManager.getConnection("jdbc:mariadb://" + host + ":" + port + "/" + database
                    + "?sslMode=verify-full&connectTimeout=3000&socketTimeout=5000", properties);
        } catch (SQLException error) {
            throw new IllegalStateException("DATA_STATE: cannot connect to the MariaDB store");
        }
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
    public synchronized int jdbcConnections() { return closed ? 0 : 1; }

    private void requireOpen() {
        if (closed) throw new IllegalStateException("DATA_STATE: MariaDB store closed; restart to acquire ownership");
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        try { connection.close(); } catch (SQLException ignored) { }
    }
}
