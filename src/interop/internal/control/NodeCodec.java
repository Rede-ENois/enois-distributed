package internal.control;

import control.protocol.*;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.MessageLite;
import com.google.protobuf.Parser;

/** Generated protobuf builders stay behind a top-level Kof-compatible boundary. */
public final class NodeCodec {
    private NodeCodec() {}
    // Kof catch(String) catches RuntimeException, not protobuf's checked IOException.
    private static <T extends MessageLite> T decode(Parser<T> parser, byte[] bytes) {
        try {
            return parser.parseFrom(bytes);
        } catch (InvalidProtocolBufferException error) {
            throw new IllegalArgumentException("NODE001: malformed protobuf", error);
        }
    }
    public static RegisterNodeRequest registration(byte[] bytes) {
        return decode(RegisterNodeRequest.parser(), bytes);
    }
    public static byte[] register(String nodeId, String instanceId, String address, String token) {
        return RegisterNodeRequest.newBuilder().setNodeId(nodeId).setInstanceId(instanceId)
                .setAddress(address).setEnrollmentToken(token).setRuntimeDigest(internal.runtime.Artifacts.digest()).build().toByteArray();
    }
    public static byte[] enroll(String nodeId, String adminToken) {
        return RegisterWorkerRequest.newBuilder().setNodeId(nodeId).setAdminToken(adminToken).build().toByteArray();
    }
    public static RegisterWorkerRequest enrollment(byte[] bytes) { return decode(RegisterWorkerRequest.parser(), bytes); }
    public static WorkerToken workerToken(byte[] bytes) { return decode(WorkerToken.parser(), bytes); }
    public static byte[] registered(String sessionId, int intervalMs, int timeoutMs) {
        return RegisterNodeResponse.newBuilder().setSessionId(sessionId)
                .setHeartbeatIntervalMs(intervalMs).setOfflineTimeoutMs(timeoutMs).build().toByteArray();
    }
    public static RegisterNodeResponse session(byte[] bytes) {
        return decode(RegisterNodeResponse.parser(), bytes);
    }
    public static HeartbeatRequest heartbeatMessage(byte[] bytes) {
        return decode(HeartbeatRequest.parser(), bytes);
    }
    public static byte[] heartbeat(String nodeId, String sessionId, boolean healthy, String detail) {
        return HeartbeatRequest.newBuilder().setNodeId(nodeId).setSessionId(sessionId)
                .setAgentHealthy(healthy).setDetail(detail).build().toByteArray();
    }
    public static byte[] get(String nodeId) {
        return GetNodeRequest.newBuilder().setNodeId(nodeId).build().toByteArray();
    }
    public static String requestedNode(byte[] bytes) {
        return decode(GetNodeRequest.parser(), bytes).getNodeId();
    }
    public static void checkList(byte[] bytes) { decode(ListNodesRequest.parser(), bytes); }
    public static byte[] node(String nodeId, String instanceId, String address, boolean online,
                              long registered, long lastSeen, boolean healthy, String detail) {
        return Node.newBuilder().setNodeId(nodeId).setInstanceId(instanceId).setAddress(address)
                .setStatus(online ? NodeStatus.ONLINE : NodeStatus.OFFLINE)
                .setRegisteredUnixMs(registered).setLastSeenUnixMs(lastSeen)
                .setAgentHealthy(healthy).setDetail(detail).build().toByteArray();
    }
    public static byte[] digestNode(byte[] bytes,String digest){return nodeMessage(bytes).toBuilder().setRuntimeDigest(digest).build().toByteArray();}
    public static Node nodeMessage(byte[] bytes) { return decode(Node.parser(), bytes); }
    public static String nodeText(byte[] bytes) { return nodeMessage(bytes).toString(); }
    public static String listText(byte[] bytes) { return decode(ListNodesResponse.parser(), bytes).toString(); }
}
