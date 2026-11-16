package internal.control.coordinator;

import com.sun.net.httpserver.HttpServer;
import internal.security.Tokens;
import java.net.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Fault fixtures for credential persistence and the actual download/extract path. */
public final class ProvisioningProbe {
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    public static void credentials() throws Exception {
        Path root = Files.createTempDirectory("enois-credentials-");
        try {
            String token = AdminCredentials.load(root, null, true);
            require(Tokens.validShape(token), "init did not generate a random 256-bit credential");
            require(AdminCredentials.load(root, null, false).equals(token), "restart changed credential");
            require(AdminCredentials.load(root, token, false).equals(token), "explicit matching credential rejected");
            require(Files.getPosixFilePermissions(root.resolve("admin.token")).equals(PosixFilePermissions.fromString("rw-------")), "credential is not private");
            try { AdminCredentials.load(root, Tokens.generate(), false); throw new AssertionError("accepted credential conflict"); }
            catch (IllegalStateException expected) { require(expected.getMessage().contains("conflicts"), "wrong conflict error"); }
            Path other = Files.createDirectory(root.resolve("other"));
            try { AdminCredentials.load(other, null, false); throw new AssertionError("join generated an unrelated credential"); }
            catch (IllegalArgumentException expected) { require(!Files.exists(other.resolve("admin.token")), "failed join left a credential"); }
            require(!AdminCredentials.load(other, null, true).equals(token), "independent init reused a credential");
            Path explicit = Files.createDirectory(root.resolve("explicit"));
            String spaced = Tokens.generate() + " ";
            AdminCredentials.load(explicit, spaced, false);
            require(AdminCredentials.load(explicit, null, false).equals(spaced), "persistence changed valid credential bytes");
            Files.writeString(root.resolve("admin.token"), "corrupt");
            try { AdminCredentials.load(root, null, true); throw new AssertionError("init replaced corrupt credential"); }
            catch (IllegalArgumentException expected) { /* Existing credentials are never silently regenerated. */ }
        } finally { remove(root); }
    }
    public static void installation() throws Exception {
        Path root = Files.createTempDirectory("enois-installer-");
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            String distribution = "etcd-v3.6.5-linux-amd64";
            Path release = Files.createDirectory(root.resolve(distribution));
            for (String name : List.of("etcd", "etcdctl", "etcdutl")) {
                Files.writeString(release.resolve(name), "#!/bin/sh\nprintf 'etcd Version: 3.6.5\\n'\n");
            }
            Path archive = root.resolve("fixture.tar.gz");
            var tar = new ProcessBuilder("tar", "-czf", archive.toString(), "-C", root.toString(), distribution).start();
            require(tar.waitFor() == 0, "fixture tar failed");
            byte[] bytes = Files.readAllBytes(archive);
            String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            var requests = new AtomicInteger();
            server.createContext("/release", exchange -> {
                requests.incrementAndGet();
                exchange.sendResponseHeaders(200, bytes.length);
                try (var body = exchange.getResponseBody()) { body.write(bytes); }
            });
            server.createContext("/broken", exchange -> {
                exchange.sendResponseHeaders(200, 3);
                try (var body = exchange.getResponseBody()) { body.write(new byte[]{1, 2, 3}); }
            });
            server.start();
            String origin = "http://127.0.0.1:" + server.getAddress().getPort();
            URI good = URI.create(origin + "/release"), broken = URI.create(origin + "/broken");
            Path failed = Files.createDirectory(root.resolve("failed"));
            try { EtcdInstaller.install(failed, "linux-amd64", List.of(broken), digest); throw new AssertionError("accepted incorrect checksum"); }
            catch (IllegalStateException expected) {
                try (var entries = Files.list(failed.resolve("bin"))) { require(entries.findAny().isEmpty(), "partial installation was published"); }
            }
            Path node = Files.createDirectory(root.resolve("node"));
            Path binary = EtcdInstaller.install(node, "linux-amd64", List.of(broken, good), digest);
            require(Files.isExecutable(binary), "binary is not executable");
            require(requests.get() == 1, "download fallback failed");
            require(EtcdInstaller.install(node, "linux-amd64", List.of(good), digest).equals(binary), "restart changed binary path");
            require(requests.get() == 1, "cached restart performed a network request");
            Files.writeString(binary, "corrupt");
            try { EtcdInstaller.install(node, "linux-amd64", List.of(good), digest); throw new AssertionError("accepted tampered executable"); }
            catch (IllegalStateException expected) { require(requests.get() == 1, "overwrote tampered installation automatically"); }
            require(EtcdInstaller.platform("Linux", "aarch64").equals("linux-arm64"), "ARM platform mismatch");
            try { EtcdInstaller.platform("Linux", "mips"); throw new AssertionError("unsupported platform accepted"); }
            catch (IllegalArgumentException expected) {}
        } finally { server.stop(0); remove(root); }
    }
    private static void remove(Path root) throws Exception {
        try (var paths = Files.walk(root)) { for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path); }
    }
}
