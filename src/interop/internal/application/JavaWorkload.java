package internal.application;

import application.protocol.Assignment;
import runtime.protocol.AccessLease;
import runtime.protocol.NodeRole;
import jdk.net.ExtendedSocketOptions;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.file.attribute.UserPrincipal;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicReference;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Private IPC for the operator-installed Java replica and its local ingress proof. */
final class JavaWorkload implements AutoCloseable {
    private static final int MAGIC = 0x454e4a32;
    private static final int MAX_FRAME = 16384;
    private record AssignmentIdentity(String revision, long generation, String node, String session) {}
    private record Snapshot(long expiry, byte[] frame, AssignmentIdentity identity, String ingressKey) {}

    private final Path socket;
    private final UserPrincipal owner;
    private final String version;
    private final String digest;
    private final ServerSocketChannel listener;
    private final Thread server;
    private final AtomicReference<Snapshot> current = new AtomicReference<>();
    private final SecureRandom random = new SecureRandom();

    static void validateConfiguration() {
        String version = required("WORKER_JAVA_VERSION");
        AppCodec.validate("enois-backend", version);
        if (!required("WORKER_JAVA_ARTIFACT_SHA256").matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("APP001: invalid Java artifact SHA-256");
        }
        required("WORKER_JAVA_ARTIFACT");
        required("WORKER_JAVA_CONTEXT_SOCKET");
    }

    JavaWorkload() throws IOException {
        this(Path.of(required("WORKER_JAVA_CONTEXT_SOCKET")), Path.of(required("WORKER_JAVA_ARTIFACT")),
            required("WORKER_JAVA_VERSION"), required("WORKER_JAVA_ARTIFACT_SHA256"));
    }

    JavaWorkload(Path socket, Path artifact, String version, String digest) throws IOException {
        AppCodec.validate("enois-backend", version);
        this.version = version;
        this.digest = digest;
        verifyArtifact(artifact, digest);
        this.socket = socket;
        if (!socket.isAbsolute() || !socket.equals(socket.normalize())) {
            throw new IOException("Java context socket requires an absolute normalized path");
        }
        var directory = socket.getParent();
        if (!directory.equals(directory.toRealPath()) ||
                !Files.getPosixFilePermissions(directory, LinkOption.NOFOLLOW_LINKS)
                    .equals(PosixFilePermissions.fromString("rwx------"))) {
            throw new IOException("Java context socket requires a private directory");
        }
        owner = Files.getOwner(directory, LinkOption.NOFOLLOW_LINKS);
        listener = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        try {
            listener.bind(UnixDomainSocketAddress.of(socket));
        } catch (IOException | RuntimeException failure) {
            listener.close();
            throw failure;
        }
        server = Thread.ofPlatform().daemon().name("enois-java-context").start(this::serve);
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("APP001: missing " + name);
        return value;
    }

    static void verifyArtifact(Path artifact, String expected) throws IOException {
        if (!artifact.isAbsolute() || !Files.isRegularFile(artifact, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Java artifact must be an absolute path to a regular file");
        }
        try (var input = new DigestInputStream(Files.newInputStream(artifact), MessageDigest.getInstance("SHA-256"))) {
            input.transferTo(java.io.OutputStream.nullOutputStream());
            if (!HexFormat.of().formatHex(input.getMessageDigest().digest()).equals(expected)) {
                throw new IOException("Java artifact SHA-256 mismatch");
            }
        } catch (java.security.NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    void assign(Assignment assignment) throws IOException {
        if (!assignment.getAppId().equals("enois-backend") ||
                !version.equals(assignment.getVersion()) || assignment.getGeneration() < 1) {
            throw new IOException("Java application version or generation mismatch");
        }
        var endpoint = HttpFrames.base(assignment.getDataEndpoint());
        if (!endpoint.getScheme().equals("https")) throw new IOException("Java data endpoint requires HTTPS");
        String token = assignment.getDataToken();
        if (token.length() > 8192) throw new IOException("invalid Java data lease");
        String[] pieces = token.split("\\.", -1);
        if (pieces.length != 2) throw new IOException("invalid Java data lease");
        var lease = AccessLease.parseFrom(Base64.getUrlDecoder().decode(pieces[0]));
        long expiry = lease.getExpiresUnixMs();
        if (!lease.getAppId().equals(assignment.getAppId()) || !lease.getAudience().equals("data")
                || !lease.getRolesList().contains(NodeRole.BACKEND_REPLICA) || !lease.getTrusted()
                || lease.getDraining() || lease.getNodeId().isBlank()
                || lease.getSessionId().isBlank() || expiry <= System.currentTimeMillis()) {
            throw new IOException("invalid or expired Java data lease");
        }
        var identity = new AssignmentIdentity(assignment.getRevision(), assignment.getGeneration(),
                lease.getNodeId(), lease.getSessionId());
        var previous = current.get();
        String ingressKey = previous != null && identity.equals(previous.identity())
                && previous.expiry() > System.currentTimeMillis() ? previous.ingressKey() : newIngressKey();
        var buffer = new ByteArrayOutputStream();
        try (var output = new DataOutputStream(buffer)) {
            output.writeInt(MAGIC);
            output.writeUTF(assignment.getAppId());
            output.writeUTF(version);
            output.writeUTF(digest);
            output.writeUTF(assignment.getRevision());
            output.writeLong(assignment.getGeneration());
            output.writeUTF(lease.getNodeId());
            output.writeUTF(lease.getSessionId());
            output.writeLong(expiry);
            output.writeUTF(endpoint.toString());
            output.writeUTF(token);
            output.writeUTF(ingressKey);
        }
        if (buffer.size() > MAX_FRAME) throw new IOException("Java context exceeds frame limit");
        current.set(new Snapshot(expiry, buffer.toByteArray(), identity, ingressKey));
    }

    private String newIngressKey() {
        byte[] key = new byte[32];
        random.nextBytes(key);
        return HexFormat.of().formatHex(key);
    }

    String ingressProof(String address) {
        var snapshot = current.get();
        if (snapshot == null || snapshot.expiry() <= System.currentTimeMillis()) return "";
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(snapshot.ingressKey().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(("j6-ingress\n" + address).getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException failure) {
            throw new IllegalStateException("Cannot authenticate Java ingress context", failure);
        }
    }

    void withdraw() {
        current.set(null);
    }

    boolean assigned() {
        var snapshot = current.get();
        return snapshot != null && snapshot.expiry() > System.currentTimeMillis();
    }

    private void serve() {
        while (listener.isOpen()) {
            try (SocketChannel peer = listener.accept()) {
                if (!owner.equals(peer.getOption(ExtendedSocketOptions.SO_PEERCRED).user())) continue;
                var snapshot = current.get();
                if (snapshot == null || snapshot.expiry() <= System.currentTimeMillis()) continue;
                peer.configureBlocking(false);
                var bytes = ByteBuffer.wrap(snapshot.frame());
                while (bytes.hasRemaining() && peer.write(bytes) > 0) {
                    // A partial frame is rejected by the replica. Slow peers cannot block assignment.
                }
            } catch (IOException | RuntimeException failure) {
                if (!listener.isOpen()) return;
            }
        }
    }

    @Override
    public void close() {
        withdraw();
        try { listener.close(); } catch (IOException ignored) {}
        try { Files.deleteIfExists(socket); } catch (IOException ignored) {}
    }
}
