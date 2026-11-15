package box.testing;

import box.protocol.*;
import io.grpc.*;
import io.grpc.protobuf.ProtoUtils;
import io.grpc.stub.ClientCalls;
import java.util.concurrent.TimeUnit;

/** Independent generated-message client proves interoperability through the balancer. */
public final class BoxProbe implements AutoCloseable {
    private final ManagedChannel channel;
    public BoxProbe(int port) {
        channel = Grpc.newChannelBuilderForAddress("127.0.0.1", port, InsecureChannelCredentials.create()).build();
    }
    private <Q extends com.google.protobuf.Message, S extends com.google.protobuf.Message>
    S call(String method, Q request, S response) {
        var descriptor = MethodDescriptor.<Q, S>newBuilder().setType(MethodDescriptor.MethodType.UNARY)
                .setFullMethodName("enois.box.v1.Box/" + method)
                .setRequestMarshaller(ProtoUtils.marshaller(request))
                .setResponseMarshaller(ProtoUtils.marshaller(response)).build();
        return ClientCalls.blockingUnaryCall(channel, descriptor,
                CallOptions.DEFAULT.withDeadlineAfter(3, TimeUnit.SECONDS), request);
    }
    public HealthResponse health() { return call("Health", HealthRequest.getDefaultInstance(), HealthResponse.getDefaultInstance()); }
    public boolean configure() {
        return call("Configure", ConfigureRequest.newBuilder().setKey("ignored").setValue("ignored").build(),
                OperationResponse.getDefaultInstance()).getOk();
    }
    public boolean register() {
        return call("Register", RegisterRequest.newBuilder().setNodeId("worker-1").setAddress("127.0.0.1:9000").build(),
                OperationResponse.getDefaultInstance()).getOk();
    }
    public boolean awaitValue(String value, boolean found) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        do {
            var reply = health();
            if (reply.getHealthy() && reply.getFound() == found && reply.getValue().equals(value)) return true;
            Thread.sleep(25);
        } while (System.nanoTime() < deadline);
        return false;
    }
    public void close() throws Exception {
        channel.shutdownNow();
        if (!channel.awaitTermination(5, TimeUnit.SECONDS)) throw new IllegalStateException("box probe did not stop");
    }
}
