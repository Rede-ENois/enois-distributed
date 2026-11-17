package internal.application;

import com.sun.net.httpserver.HttpServer;
import internal.security.Tokens;
import java.net.InetSocketAddress;
import java.nio.channels.*;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.*;

/** Generic authoritative key/value example, deliberately independent of the CP/etcd. */
public final class ExampleData implements AutoCloseable {
    private final HttpServer server;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final FileChannel lockChannel;
    private final FileLock lock;
    public ExampleData(String host, int port, String directory, String app, String writeTokenFile) {
        HttpFrames.serverLimits();
        AppCodec.validate(app, ExampleBackend.VERSION);
        try {
            var permissions = Files.getPosixFilePermissions(Path.of(writeTokenFile));
            if (permissions.contains(PosixFilePermission.GROUP_READ) || permissions.contains(PosixFilePermission.OTHERS_READ)
                || permissions.contains(PosixFilePermission.GROUP_WRITE) || permissions.contains(PosixFilePermission.OTHERS_WRITE))
                throw new IllegalArgumentException("APP001: example write token file must be private (chmod 600)");
            String token = Files.readString(Path.of(writeTokenFile)).trim();
            if (token.length() < 32) throw new IllegalArgumentException("APP001: example write token must be at least 32 characters");
            Path root = Path.of(directory).toAbsolutePath().resolve(app);
            Files.createDirectories(root);
            Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwx------"));
            lockChannel = FileChannel.open(root.resolve(".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            lock = lockChannel.tryLock();
            if (lock == null) { lockChannel.close(); throw new IllegalStateException("APP002: data directory is already in use"); }
            HttpServer candidate;
            try { candidate = HttpServer.create(new InetSocketAddress(host, port), 32); }
            catch (java.io.IOException e) { lock.release(); lockChannel.close(); throw e; }
            server = candidate;
            server.setExecutor(executor);
            server.createContext("/", exchange -> {
                try (exchange) {
                    String path = exchange.getRequestURI().getRawPath();
                    if (path.equals("/healthz")) { HttpFrames.send(exchange, HttpFrames.response(200, "data service running\n")); return; }
                    String prefix = "/v1/apps/"+app+"/records/";
                    if (!path.startsWith(prefix) || !path.substring(prefix.length()).matches("[A-Za-z0-9._-]{1,128}")) {
                        HttpFrames.send(exchange, HttpFrames.response(404, "record not found\n")); return;
                    }
                    String method = exchange.getRequestMethod();
                    if (!method.equals("GET") && !method.equals("PUT") && !method.equals("DELETE")) {
                        HttpFrames.send(exchange, HttpFrames.response(405, "use GET, PUT or DELETE\n")); return;
                    }
                    if (!method.equals("GET") && !Tokens.matches("Bearer "+token, exchange.getRequestHeaders().getFirst("Authorization") == null ? "" : exchange.getRequestHeaders().getFirst("Authorization"))) {
                        HttpFrames.send(exchange, HttpFrames.response(401, "test write authorization required\n")); return;
                    }
                    byte[] body = null;
                    if (method.equals("PUT")) {
                        try { body = HttpFrames.read(exchange.getRequestBody()); }
                        catch (IllegalArgumentException e) { HttpFrames.send(exchange, HttpFrames.response(413, "record exceeds 1 MiB\n")); return; }
                    }
                    var reply = HttpFrames.response(500, "cannot persist record\n");
                    // Atomic replacements plus file and directory fsync; one owner per store.
                    synchronized (this) {
                        Path file = root.resolve(hash(path.substring(prefix.length()))+".record");
                        try {
                            if (method.equals("GET")) reply = Files.exists(file)
                                ? application.protocol.HttpResponse.newBuilder().setStatus(200).addHeaders(application.protocol.Header.newBuilder().setName("content-type").setValue("application/octet-stream")).setBody(com.google.protobuf.ByteString.copyFrom(Files.readAllBytes(file))).build()
                                : HttpFrames.response(404, "record not found\n");
                            else if (method.equals("DELETE")) {
                                Files.deleteIfExists(file); sync(root); reply = HttpFrames.response(204, "");
                            } else {
                                Path temp = Files.createTempFile(root, ".record-", ".tmp", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
                                try {
                                    try (var out = FileChannel.open(temp, StandardOpenOption.WRITE)) {
                                        var buffer = ByteBuffer.wrap(body); while (buffer.hasRemaining()) out.write(buffer); out.force(true);
                                    }
                                    Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); sync(root);
                                    reply = HttpFrames.response(204, "");
                                } finally { Files.deleteIfExists(temp); }
                            }
                        } catch (java.io.IOException ignored) { /* Return a generic error without storage paths or secrets. */ }
                    }
                    HttpFrames.send(exchange, reply);
                }
            });
        } catch (java.io.IOException e) { executor.shutdownNow(); throw new IllegalStateException("APP002: cannot open example data service", e); }
    }
    private static void sync(Path root) throws java.io.IOException { try (var channel = FileChannel.open(root, StandardOpenOption.READ)) { channel.force(true); } }
    private static String hash(String key) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key.getBytes(java.nio.charset.StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
    public void start() { server.start(); }
    public int port() { return server.getAddress().getPort(); }
    public void close() {
        server.stop(0); executor.shutdownNow();
        try { lock.release(); lockChannel.close(); } catch (java.io.IOException ignored) {}
    }
}
