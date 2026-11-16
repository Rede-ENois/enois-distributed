package internal.control.testing;

import control.protocol.ControlPlaneJoinPlan;
import control.protocol.JoinControlPlaneRequest;
import internal.control.coordinator.ClusterCodec;
import internal.control.coordinator.EtcdCodec;
import engine.grpc.RawGrpc;
import io.grpc.*;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.ServerCalls;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Network fixture: the only reachable seed disappears after promotion commits. */
public final class ClusterJoinProxy {
    public static void main(String[] args) throws Exception {
        int backendPort = Integer.parseInt(args[0]);
        int port = Integer.parseInt(args[1]);
        int etcdPort = Integer.parseInt(args[2]);
        var backend = Grpc.newChannelBuilderForAddress("127.0.0.1", backendPort, InsecureChannelCredentials.create()).build();
        var etcd = Grpc.newChannelBuilderForAddress("127.0.0.1", etcdPort, InsecureChannelCredentials.create()).build();
        var broken = new AtomicBoolean(false);
        var service = ServerServiceDefinition.builder("enois.control.v1.ControlCluster");
        for (String method : new String[]{"PrepareJoin", "Promote"}) {
            var descriptor = RawGrpc.unaryMethod("enois.control.v1.ControlCluster/" + method);
            service.addMethod(descriptor, ServerCalls.asyncUnaryCall((byte[] request, io.grpc.stub.StreamObserver<byte[]> reply) -> {
                if (broken.get()) {
                    reply.onError(Status.UNAVAILABLE.withDescription("test seed is gone").asRuntimeException());
                    return;
                }
                try {
                    if (method.equals("Promote")) {
                        // Model death between the native membership commit and CP's
                        // ETCD_READY checkpoint, not just loss of a completed RPC.
                        var join = JoinControlPlaneRequest.parseFrom(request);
                        byte[] stored = ClientCalls.blockingUnaryCall(etcd, RawGrpc.unaryMethod("etcdserverpb.KV/Range"),
                                CallOptions.DEFAULT.withDeadlineAfter(3, TimeUnit.SECONDS), EtcdCodec.range("/enois/cluster/state"));
                        var node = ClusterCodec.node(ClusterCodec.state(stored), join.getNodeId());
                        if (node == null || node.getPhaseValue() != 3) throw new IllegalStateException("expected LEARNER checkpoint");
                        ClientCalls.blockingUnaryCall(etcd, RawGrpc.unaryMethod("etcdserverpb.Cluster/MemberPromote"),
                                CallOptions.DEFAULT.withDeadlineAfter(3, TimeUnit.SECONDS), EtcdCodec.promote(node.getMemberId()));
                        broken.set(true);
                        System.out.println("Promotion committed; response withheld, checkpoint remains LEARNER, seed disconnected");
                        reply.onError(Status.UNAVAILABLE.withDescription("test lost promotion response").asRuntimeException());
                        return;
                    }
                    byte[] response = ClientCalls.blockingUnaryCall(backend, descriptor,
                            CallOptions.DEFAULT.withDeadlineAfter(3, TimeUnit.SECONDS), request);
                    // Model a host whose only reachable CP is this seed/proxy.
                    reply.onNext(ControlPlaneJoinPlan.parseFrom(response).toBuilder().clearSeedEndpoints().build().toByteArray());
                    reply.onCompleted();
                } catch (StatusRuntimeException error) {
                    reply.onError(error.getStatus().getCode() == Status.Code.FAILED_PRECONDITION
                            ? Status.UNAVAILABLE.withDescription("test learner still catching up").asRuntimeException() : error);
                }
                catch (Exception error) { reply.onError(Status.INTERNAL.withDescription("test proxy response failure").asRuntimeException()); }
            }));
        }
        var server = Grpc.newServerBuilderForPort(port, InsecureServerCredentials.create()).addService(service.build()).build().start();
        Runtime.getRuntime().addShutdownHook(new Thread(() -> { server.shutdownNow(); backend.shutdownNow(); etcd.shutdownNow(); }));
        System.out.println("Cluster join proxy ready");
        server.awaitTermination();
    }
}
