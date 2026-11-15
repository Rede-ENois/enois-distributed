package box.testing;

import box.etcd.protocol.*;
import com.google.protobuf.ByteString;
import io.grpc.*;
import io.grpc.protobuf.ProtoUtils;
import io.grpc.stub.ServerCalls;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Controllable native v3 KV endpoint for deterministic failure/recovery tests. */
public final class EtcdFixture implements AutoCloseable {
    private final ConcurrentHashMap<ByteString, ByteString> values = new ConcurrentHashMap<>();
    private final AtomicInteger writes = new AtomicInteger();
    private final Server server;
    private volatile boolean failPut;
    private volatile boolean failRange;
    private volatile boolean corruptHeartbeat;

    private EtcdFixture() throws Exception {
        var service = ServerServiceDefinition.builder("etcdserverpb.KV")
            .addMethod(method("Put", PutRequest.getDefaultInstance(), PutResponse.getDefaultInstance()),
                ServerCalls.asyncUnaryCall((PutRequest request, io.grpc.stub.StreamObserver<PutResponse> reply) -> {
                    if (failPut) {
                        reply.onError(Status.UNAVAILABLE.withDescription("fixture write failure").asRuntimeException());
                        return;
                    }
                    values.put(request.getKey(), request.getValue());
                    writes.incrementAndGet();
                    reply.onNext(PutResponse.getDefaultInstance());
                    reply.onCompleted();
                }))
            .addMethod(method("Range", RangeRequest.getDefaultInstance(), RangeResponse.getDefaultInstance()),
                ServerCalls.asyncUnaryCall((RangeRequest request, io.grpc.stub.StreamObserver<RangeResponse> reply) -> {
                    if (failRange) {
                        reply.onError(Status.UNAVAILABLE.withDescription("fixture read failure").asRuntimeException());
                        return;
                    }
                    var response = RangeResponse.newBuilder();
                    var value = values.get(request.getKey());
                    if (value != null) {
                        if (corruptHeartbeat && request.getKey().toStringUtf8().endsWith("/heartbeat")) {
                            value = ByteString.copyFromUtf8("incorrect readback");
                        }
                        response.addKvs(KeyValue.newBuilder().setKey(request.getKey()).setValue(value));
                    }
                    reply.onNext(response.build());
                    reply.onCompleted();
                })).build();
        server = Grpc.newServerBuilderForPort(0, InsecureServerCredentials.create()).addService(service).build().start();
    }
    private static <Q extends com.google.protobuf.Message, S extends com.google.protobuf.Message>
    MethodDescriptor<Q, S> method(String name, Q request, S response) {
        return MethodDescriptor.<Q, S>newBuilder().setType(MethodDescriptor.MethodType.UNARY)
                .setFullMethodName("etcdserverpb.KV/" + name)
                .setRequestMarshaller(ProtoUtils.marshaller(request))
                .setResponseMarshaller(ProtoUtils.marshaller(response)).build();
    }
    public static EtcdFixture start() throws Exception { return new EtcdFixture(); }
    public int port() { return server.getPort(); }
    public void set(String key, String value) { values.put(ByteString.copyFromUtf8(key), ByteString.copyFromUtf8(value)); }
    public void delete(String key) { values.remove(ByteString.copyFromUtf8(key)); }
    public String get(String key) {
        var value = values.get(ByteString.copyFromUtf8(key));
        return value == null ? "" : value.toStringUtf8();
    }
    public int writes() { return writes.get(); }
    public void failPut(boolean value) { failPut = value; }
    public void failRange(boolean value) { failRange = value; }
    public void corruptHeartbeat(boolean value) { corruptHeartbeat = value; }
    public void close() throws Exception {
        server.shutdownNow();
        if (!server.awaitTermination(5, TimeUnit.SECONDS)) throw new IllegalStateException("etcd fixture did not stop");
    }
}
