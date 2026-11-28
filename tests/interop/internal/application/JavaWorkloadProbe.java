package internal.application;

import application.protocol.Assignment;
import runtime.protocol.NodeGrant;
import runtime.protocol.NodeRole;

import java.io.DataInputStream;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.HexFormat;

public final class JavaWorkloadProbe {
    private JavaWorkloadProbe() {}

    public static boolean lifecycle() throws Exception {
        Path directory = Files.createTempDirectory(Path.of("/tmp").toRealPath(), "ej-",
            PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        Path artifact = directory.resolve("app.jar");
        Path socket = directory.resolve("app.sock");
        try {
            byte[] fixture = "Java test artifact".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            Files.write(artifact, fixture);
            String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(fixture));
            try {
                JavaWorkload.verifyArtifact(artifact, "0".repeat(64));
                return false;
            } catch (IOException expected) {
                if (Files.exists(socket)) return false;
            }
            var signer = new LeaseSigner(ApplicationProbe.keyFile());
            var grant = NodeGrant.newBuilder().setAppId("enois-backend").setNodeId("java-probe")
                .setSlots(1).addRoles(NodeRole.BACKEND_REPLICA).setTrusted(true).setGeneration(1).build();
            try (var handoff = new JavaWorkload(socket, artifact, "0.1.0", digest)) {
                if (snapshot(socket, digest) != null) return false;
                long now = System.currentTimeMillis();
                String first = signer.access(grant, "session", 1, 1, now + 5000, "data");
                String second = signer.access(grant, "session", 1, 1, now + 6000, "data");
                var assignment = Assignment.newBuilder().setAppId("enois-backend").setVersion("0.1.0")
                    .setRevision("test-revision").setGeneration(1).setDataEndpoint("https://data.invalid:443");
                handoff.assign(assignment.setDataToken(first).build());
                var initial = snapshot(socket, digest);
                if (!first.equals(initial.lease())) return false;
                String proof = handoff.ingressProof("192.0.2.1");
                handoff.assign(assignment.setDataToken(second).build());
                var renewed = snapshot(socket, digest);
                if (!second.equals(renewed.lease()) || !initial.key().equals(renewed.key())
                        || proof.isEmpty() || !proof.equals(handoff.ingressProof("192.0.2.1"))) return false;
                handoff.withdraw();
                if (snapshot(socket, digest) != null || !handoff.ingressProof("192.0.2.1").isEmpty()) return false;
                String expiring = signer.access(grant, "session", 1, 1, System.currentTimeMillis() + 250, "data");
                handoff.assign(assignment.setDataToken(expiring).build());
                if (initial.key().equals(snapshot(socket, digest).key())) return false;
                Thread.sleep(275);
                if (handoff.assigned() || snapshot(socket, digest) != null) return false;
            }
            return !Files.exists(socket);
        } finally {
            Files.deleteIfExists(artifact);
            Files.deleteIfExists(directory);
        }
    }

    private record Snapshot(String lease, String key) {}

    private static Snapshot snapshot(Path socket, String digest) throws IOException {
        try (var peer = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            peer.connect(UnixDomainSocketAddress.of(socket));
            var input = new DataInputStream(Channels.newInputStream(peer));
            int first = input.read();
            if (first < 0) return null;
            if (first != 0x45 || input.readUnsignedByte() != 0x4e || input.readUnsignedShort() != 0x4a32
                || !input.readUTF().equals("enois-backend") || !input.readUTF().equals("0.1.0")
                || !input.readUTF().equals(digest) || !input.readUTF().equals("test-revision")
                || input.readLong() != 1 || !input.readUTF().equals("java-probe") || !input.readUTF().equals("session")
                || input.readLong() <= System.currentTimeMillis() || !input.readUTF().equals("https://data.invalid:443")) {
                throw new AssertionError("invalid Java workload context identity");
            }
            String lease = input.readUTF();
            String key = input.readUTF();
            if (!key.matches("[0-9a-f]{64}") || input.read() != -1) throw new AssertionError("invalid ingress key frame");
            return new Snapshot(lease, key);
        }
    }
}
