package internal.control.coordinator;

import box.Endpoint;
import control.protocol.*;
import com.google.protobuf.*;
import java.net.URI;

public final class ClusterCodec {
    private ClusterCodec() {}
    private static <T extends MessageLite> T decode(Parser<T> parser, byte[] bytes) {
        try { return parser.parseFrom(bytes); }
        catch (InvalidProtocolBufferException error) { throw new IllegalArgumentException("CLUSTER001: malformed protobuf", error); }
    }
    public static String endpoint(String value) {
        try {
            var parsed = new Endpoint(value);
            if (parsed.tls() || parsed.host().equals("0.0.0.0") || parsed.host().equals("[::]")) {
                throw new IllegalArgumentException();
            }
            var uri = URI.create(value);
            return "http://" + uri.getRawAuthority();
        } catch (IllegalArgumentException error) {
            throw new IllegalArgumentException("CLUSTER001: advertised endpoints must be http://host:port without wildcard hosts");
        }
    }
    public static RegisterControlPlaneRequest approval(byte[] bytes) { return decode(RegisterControlPlaneRequest.parser(), bytes); }
    public static byte[] approveRequest(String nodeId, String cp, String client, String peer, String admin) {
        return RegisterControlPlaneRequest.newBuilder().setNodeId(nodeId).setCpEndpoint(cp).setEtcdClientEndpoint(client)
                .setEtcdPeerEndpoint(peer).setAdminToken(admin).build().toByteArray();
    }
    public static JoinControlPlaneRequest join(byte[] bytes) { return decode(JoinControlPlaneRequest.parser(), bytes); }
    public static byte[] joinRequest(String nodeId, String token, String adminHash) {
        return JoinControlPlaneRequest.newBuilder().setNodeId(nodeId).setToken(token).setAdminTokenHash(adminHash).build().toByteArray();
    }
    public static String admin(byte[] bytes) { return decode(ControlClusterRequest.parser(), bytes).getAdminToken(); }
    public static byte[] listRequest(String admin) { return ControlClusterRequest.newBuilder().setAdminToken(admin).build().toByteArray(); }
    public static ControlClusterState state(byte[] range) { return decode(ControlClusterState.parser(), EtcdCodec.value(range)); }
    public static ControlPlaneRecord node(ControlClusterState state, String nodeId) {
        for (var node : state.getNodesList()) if (node.getNodeId().equals(nodeId)) return node;
        return null;
    }
    public static ControlPlaneRecord record(String nodeId, String cp, String client, String peer,
                                           String memberId, int phase, String hash, long expiry) {
        return ControlPlaneRecord.newBuilder().setNodeId(nodeId).setCpEndpoint(cp).setEtcdClientEndpoint(client)
                .setEtcdPeerEndpoint(peer).setMemberId(memberId).setPhaseValue(phase).setTokenHash(hash)
                .setTokenExpiresUnixMs(expiry).build();
    }
    public static ControlPlaneRecord phase(ControlPlaneRecord node, String memberId, int phase) {
        return node.toBuilder().setMemberId(memberId).setPhaseValue(phase).build();
    }
    public static ControlPlaneRecord activated(ControlPlaneRecord node) {
        return node.toBuilder().setPhaseValue(5).clearTokenHash().clearTokenExpiresUnixMs().build();
    }
    public static byte[] updated(ControlClusterState state, ControlPlaneRecord node, String activeJoin) {
        var builder = state.toBuilder().clearNodes().setActiveJoinNodeId(activeJoin);
        boolean found = false;
        for (var current : state.getNodesList()) {
            if (current.getNodeId().equals(node.getNodeId())) { builder.addNodes(node); found = true; }
            else builder.addNodes(current);
        }
        if (!found) builder.addNodes(node);
        return builder.build().toByteArray();
    }
    public static byte[] bootstrap(String clusterId, String etcdId, String adminHash, ControlPlaneRecord node) {
        return ControlClusterState.newBuilder().setClusterId(clusterId).setEtcdClusterId(etcdId).setAdminTokenHash(adminHash)
                .addNodes(node).build().toByteArray();
    }
    public static byte[] token(String token, long expiry, String clusterId) {
        return ControlPlaneToken.newBuilder().setToken(token).setExpiresUnixMs(expiry).setClusterId(clusterId).build().toByteArray();
    }
    public static String issuedToken(byte[] bytes) { return decode(ControlPlaneToken.parser(), bytes).getToken(); }
    public static byte[] publicState(ControlClusterState state) {
        var builder = state.toBuilder().clearNodes().clearAdminTokenHash();
        for (var node : state.getNodesList()) builder.addNodes(node.toBuilder().clearTokenHash());
        return builder.build().toByteArray();
    }
    public static String stateText(byte[] bytes) { return decode(ControlClusterState.parser(), bytes).toString(); }
    public static String probeNode(byte[] bytes) { return decode(box.protocol.HealthResponse.parser(), bytes).getNodeId(); }
    public static byte[] plan(ControlClusterState state, ControlPlaneRecord node, byte[] members) {
        var builder = ControlPlaneJoinPlan.newBuilder().setClusterId(state.getClusterId()).setEtcdClusterId(state.getEtcdClusterId())
                .setMemberId(node.getMemberId()).setCpEndpoint(node.getCpEndpoint()).setEtcdClientEndpoint(node.getEtcdClientEndpoint())
                .setEtcdPeerEndpoint(node.getEtcdPeerEndpoint()).setInitialCluster(EtcdCodec.initialCluster(members, node.getNodeId(), node.getEtcdPeerEndpoint()));
        for (var candidate : state.getNodesList()) {
            if (candidate.getPhaseValue() == 5) builder.addSeedEndpoints(candidate.getCpEndpoint());
        }
        return builder.build().toByteArray();
    }
    public static ControlPlaneJoinPlan planMessage(byte[] bytes) { return decode(ControlPlaneJoinPlan.parser(), bytes); }
    public static byte[] workerGrant(String hash, long expiry) { return StoredWorkerGrant.newBuilder().setTokenHash(hash).setExpiresUnixMs(expiry).build().toByteArray(); }
    public static StoredWorkerGrant grant(byte[] range) { return decode(StoredWorkerGrant.parser(), EtcdCodec.value(range)); }
    public static WorkerToken workerToken(String token, long expiry) { return WorkerToken.newBuilder().setToken(token).setExpiresUnixMs(expiry).build(); }
}
