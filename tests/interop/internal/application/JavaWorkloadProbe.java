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
                if (!first.equals(snapshot(socket, digest))) return false;
                handoff.assign(assignment.setDataToken(second).build());
                if (!second.equals(snapshot(socket, digest))) return false;
                handoff.withdraw();
                if (snapshot(socket, digest) != null) return false;
                String expiring = signer.access(grant, "session", 1, 1, System.currentTimeMillis() + 250, "data");
                handoff.assign(assignment.setDataToken(expiring).build());
                Thread.sleep(275);
                if (handoff.assigned() || snapshot(socket, digest) != null) return false;
            }
            return !Files.exists(socket);
        } finally {
            Files.deleteIfExists(artifact);
            Files.deleteIfExists(directory);
        }
    }

    private static String snapshot(Path socket, String digest) throws IOException {
        try (var peer = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            peer.connect(UnixDomainSocketAddress.of(socket));
            var input = new DataInputStream(Channels.newInputStream(peer));
            int first = input.read();
            if (first < 0) return null;
            if (first != 0x45 || input.readUnsignedByte() != 0x4e || input.readUnsignedShort() != 0x4a31
                || !input.readUTF().equals("enois-backend") || !input.readUTF().equals("0.1.0")
                || !input.readUTF().equals(digest) || !input.readUTF().equals("test-revision")
                || input.readLong() != 1 || !input.readUTF().equals("java-probe") || !input.readUTF().equals("session")
                || input.readLong() <= System.currentTimeMillis() || !input.readUTF().equals("https://data.invalid:443")) {
                throw new AssertionError("invalid Java workload context identity");
            }
            return input.readUTF();
        }
    }
}
