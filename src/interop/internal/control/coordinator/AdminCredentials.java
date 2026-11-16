package internal.control.coordinator;

import internal.security.Tokens;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;

/** Private shared CP credential, separate from the public cluster fingerprint. */
public final class AdminCredentials {
    private AdminCredentials() {}
    public static String load(Path directory, String supplied, boolean generate) {
        Path file = directory.resolve("admin.token");
        try {
            if (Files.exists(file)) {
                String saved = read(file);
                Tokens.requireAdminToken(saved);
                if (supplied != null && !Tokens.matches(saved, supplied)) {
                    throw new IllegalStateException("CLUSTER002: CP_ADMIN_TOKEN conflicts with saved admin.token");
                }
                Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
                return saved;
            }
            String token = supplied;
            if (token == null && generate) token = Tokens.generate();
            Tokens.requireAdminToken(token);
            Path temporary = Files.createTempFile(directory, ".admin-", ".tmp",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            try {
                Files.writeString(temporary, token + "\n");
                try (var channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) { channel.force(true); }
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE);
                try (var channel = FileChannel.open(directory, StandardOpenOption.READ)) { channel.force(true); }
            } finally { Files.deleteIfExists(temporary); }
            return token;
        } catch (IOException error) { throw new IllegalStateException("CLUSTER002: cannot read or save private admin.token", error); }
    }
    public static String forClient() {
        String token = System.getenv("CP_ADMIN_TOKEN");
        if (token == null) {
            String node = System.getenv().getOrDefault("CP_NODE_ID", "cp-01");
            String directory = System.getenv("CP_STATE_DIR");
            if (directory == null) {
                Path system = Path.of("/var/lib/enois", node, "admin.token");
                directory = Files.exists(system) ? system.getParent().toString() : "var/enois-cp/" + node;
            }
            Path file = Path.of(directory).resolve("admin.token");
            try { if (Files.exists(file)) token = read(file); }
            catch (IOException error) { throw new IllegalStateException("CLUSTER002: cannot read local admin.token", error); }
        }
        Tokens.requireAdminToken(token);
        return token;
    }
    private static String read(Path file) throws IOException {
        String value = Files.readString(file);
        // Remove only the newline we write; spaces are valid credential bytes.
        return value.endsWith("\n") ? value.substring(0, value.length() - 1) : value;
    }
}
