package internal.security;

import control.protocol.WorkerToken;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Properties;

/** CP-local credential hashes. Atomic replacement keeps approval across CP restarts. */
public final class EnrollmentStore implements WorkerCredentials {
    private final Path file;
    private final long ttlMs;
    private final Properties grants = new Properties();

    public EnrollmentStore(String filename, long ttlMs) {
        if (filename == null || filename.isBlank() || ttlMs < 1 || ttlMs > 604800000L) {
            throw new IllegalArgumentException("ENROLL001: provide an enrollment file and token lifetime of 1 ms to 7 days");
        }
        this.file = Path.of(filename).toAbsolutePath();
        this.ttlMs = ttlMs;
        try {
            Files.createDirectories(file.getParent());
            if (Files.exists(file)) {
                try (var input = Files.newInputStream(file)) { grants.load(input); }
            }
            for (String node : grants.stringPropertyNames()) {
                String value = grants.getProperty(node);
                if (!node.matches("[a-zA-Z0-9._-]{1,128}") || !value.matches("[0-9a-f]{64}:[0-9]{1,19}")) {
                    throw new IllegalArgumentException("ENROLL001: invalid enrollment file");
                }
                if (Long.parseLong(value.substring(65)) <= 0) {
                    throw new IllegalArgumentException("ENROLL001: invalid enrollment expiry");
                }
            }
        } catch (IOException | NumberFormatException error) {
            throw new IllegalStateException("ENROLL002: cannot load enrollment file", error);
        }
    }

    public synchronized WorkerToken issue(String nodeId) {
        if (!nodeId.matches("[a-zA-Z0-9._-]{1,128}")) throw new IllegalArgumentException("ENROLL001: invalid node ID");
        String token = Tokens.generate();
        long expiry = System.currentTimeMillis() + ttlMs;
        var updated = new Properties();
        updated.putAll(grants);
        updated.setProperty(nodeId, Tokens.hash(token) + ":" + expiry);
        Path temporary = null;
        try {
            temporary = Files.createTempFile(file.getParent(), ".enrollment-", ".tmp",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            try (var output = Files.newOutputStream(temporary)) {
                updated.store(output, "enois-cp worker token hashes and expiry");
            }
            try (var channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) { channel.force(true); }
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            grants.clear();
            grants.putAll(updated);
            return WorkerToken.newBuilder().setToken(token).setExpiresUnixMs(expiry).build();
        } catch (IOException error) {
            throw new IllegalStateException("ENROLL002: cannot save enrollment file", error);
        } finally {
            if (temporary != null) {
                try { Files.deleteIfExists(temporary); } catch (IOException ignored) {}
            }
        }
    }

    public synchronized boolean valid(String nodeId, String token) {
        if (!Tokens.validShape(token)) return false;
        String grant = grants.getProperty(nodeId);
        if (grant == null || System.currentTimeMillis() >= Long.parseLong(grant.substring(65))) return false;
        return Tokens.matchesHash(grant.substring(0, 64), token);
    }
}
