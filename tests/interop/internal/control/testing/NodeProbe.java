package internal.control.testing;

import control.protocol.*;
import io.grpc.*;
import io.grpc.protobuf.ProtoUtils;
import io.grpc.stub.ClientCalls;
import java.util.ArrayList;
import java.util.concurrent.*;
import java.nio.file.Files;
import java.nio.file.Path;
import internal.security.EnrollmentStore;

/** Independent generated-message client tests the public API through the balancer. */
public final class NodeProbe implements AutoCloseable {
    private final ManagedChannel channel;
    public NodeProbe(int port) {
        channel = Grpc.newChannelBuilderForAddress("127.0.0.1", port, InsecureChannelCredentials.create()).build();
    }
    private <Q extends com.google.protobuf.Message, S extends com.google.protobuf.Message>
    S call(String method, Q request, S response) {
        return serviceCall("NodeRegistry", method, request, response);
    }
    private <Q extends com.google.protobuf.Message, S extends com.google.protobuf.Message>
    S serviceCall(String service, String method, Q request, S response) {
        var descriptor = MethodDescriptor.<Q, S>newBuilder().setType(MethodDescriptor.MethodType.UNARY)
                .setFullMethodName("enois.control.v1." + service + "/" + method)
                .setRequestMarshaller(ProtoUtils.marshaller(request))
                .setResponseMarshaller(ProtoUtils.marshaller(response)).build();
        return ClientCalls.blockingUnaryCall(channel, descriptor,
                CallOptions.DEFAULT.withDeadlineAfter(1, TimeUnit.SECONDS), request);
    }
    public RegisterNodeResponse register(String node, String instance, String address, String token) {
        return call("Register", RegisterNodeRequest.newBuilder().setNodeId(node).setInstanceId(instance)
                .setAddress(address).setEnrollmentToken(token).build(), RegisterNodeResponse.getDefaultInstance());
    }
    public WorkerToken enroll(String node, String adminToken) {
        return serviceCall("Enrollment", "RegisterWorker", RegisterWorkerRequest.newBuilder()
                .setNodeId(node).setAdminToken(adminToken).build(), WorkerToken.getDefaultInstance());
    }
    public static String adminToken() { return "test-admin-credential-never-for-production-0001"; }
    public static String storePath() throws Exception {
        Files.createDirectories(Path.of("target"));
        return Files.createTempDirectory(Path.of("target"), "enrollment-test-").resolve("workers.properties").toString();
    }
    public static EnrollmentStore store(long ttlMs) throws Exception { return new EnrollmentStore(storePath(), ttlMs); }
    public static boolean privateHashesOnly(String path, String token) throws Exception {
        return !Files.readString(Path.of(path)).contains(token)
                && Files.getPosixFilePermissions(Path.of(path)).equals(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
    }
    public static void corruptStore(String path) throws Exception { Files.writeString(Path.of(path), "node=corrupt\n"); }
    public void heartbeat(String node, String session, boolean healthy, String detail) {
        call("Heartbeat", HeartbeatRequest.newBuilder().setNodeId(node).setSessionId(session)
                .setAgentHealthy(healthy).setDetail(detail).build(), HeartbeatResponse.getDefaultInstance());
    }
    public Node get(String node) {
        return call("GetNode", GetNodeRequest.newBuilder().setNodeId(node).build(), Node.getDefaultInstance());
    }
    public ListNodesResponse list() {
        return call("ListNodes", ListNodesRequest.getDefaultInstance(), ListNodesResponse.getDefaultInstance());
    }
    public static byte[] malformedPayload() { return new byte[]{10, 5, 120}; }
    public static String longAddress() { return "a".repeat(257); }
    public static String controlText() { return "invalid\u0085text"; }
    public boolean awaitState(String node, boolean online, boolean requireReport) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        do {
            try {
                var result = get(node);
                if (result.getStatus() == (online ? NodeStatus.ONLINE : NodeStatus.OFFLINE)
                        && (!requireReport || result.getAgentHealthy())) return true;
            } catch (StatusRuntimeException error) {
                if (error.getStatus().getCode() != Status.Code.NOT_FOUND
                        && error.getStatus().getCode() != Status.Code.UNAVAILABLE) throw error;
            }
            Thread.sleep(25);
        } while (System.nanoTime() < deadline);
        return false;
    }
    public boolean concurrentRegistrationIsIdempotent() throws Exception {
        String token = enroll("parallel", adminToken()).getToken();
        var pool = Executors.newFixedThreadPool(8);
        try {
            var start = new CountDownLatch(1);
            var results = new ArrayList<Future<String>>();
            for (int i = 0; i < 8; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    return register("parallel", "same-process", "metadata", token).getSessionId();
                }));
            }
            start.countDown();
            String session = results.get(0).get(3, TimeUnit.SECONDS);
            for (var result : results) if (!session.equals(result.get(3, TimeUnit.SECONDS))) return false;
            return list().getNodesList().stream().filter(n -> n.getNodeId().equals("parallel")).count() == 1;
        } finally {
            pool.shutdownNow();
            if (!pool.awaitTermination(3, TimeUnit.SECONDS)) throw new IllegalStateException("probe tasks did not stop");
        }
    }
    public void close() throws Exception {
        channel.shutdownNow();
        if (!channel.awaitTermination(3, TimeUnit.SECONDS)) throw new IllegalStateException("node probe did not stop");
    }
}
