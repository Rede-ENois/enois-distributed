package internal.control.testing;

import engine.grpc.RawGrpc;
import io.grpc.*;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.ServerCalls;
import java.net.ServerSocket;
import java.util.concurrent.TimeUnit;

/** Partition only the agent's traffic while administration still reaches the CP. */
public final class NodeProxy implements AutoCloseable {
    private final ManagedChannel backend;
    private final Server server;
    private volatile boolean partitioned;
    public NodeProxy(int backendPort) throws Exception {
        backend = Grpc.newChannelBuilderForAddress("127.0.0.1", backendPort, InsecureChannelCredentials.create()).build();
        var service = ServerServiceDefinition.builder("enois.control.v1.NodeRegistry");
        for (String method : new String[]{"Register", "Heartbeat"}) {
            var descriptor = RawGrpc.unaryMethod("enois.control.v1.NodeRegistry/" + method);
            service.addMethod(descriptor, ServerCalls.asyncUnaryCall((byte[] request, io.grpc.stub.StreamObserver<byte[]> reply) -> {
                if (partitioned) {
                    reply.onError(Status.UNAVAILABLE.withDescription("test partition").asRuntimeException());
                    return;
                }
                try {
                    reply.onNext(ClientCalls.blockingUnaryCall(backend, descriptor,
                            CallOptions.DEFAULT.withDeadlineAfter(1, TimeUnit.SECONDS), request));
                    reply.onCompleted();
                } catch (StatusRuntimeException error) {
                    reply.onError(error);
                }
            }));
        }
        server = Grpc.newServerBuilderForPort(0, InsecureServerCredentials.create()).addService(service.build()).build().start();
    }
    public int port() { return server.getPort(); }
    public void partition(boolean value) { partitioned = value; }
    public static int freePort() throws Exception {
        try (var socket = new ServerSocket(0)) { return socket.getLocalPort(); }
    }
    public void close() throws Exception {
        server.shutdownNow();
        backend.shutdownNow();
        if (!server.awaitTermination(3, TimeUnit.SECONDS) || !backend.awaitTermination(3, TimeUnit.SECONDS)) {
            throw new IllegalStateException("node proxy did not stop");
        }
    }
}
