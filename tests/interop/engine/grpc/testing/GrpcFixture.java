package engine.grpc.testing;

import com.google.protobuf.StringValue;
import io.grpc.*;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.netty.shaded.io.grpc.netty.GrpcSslContexts;
import io.grpc.netty.shaded.io.netty.handler.ssl.ClientAuth;
import io.grpc.protobuf.ProtoUtils;
import io.grpc.stub.ServerCalls;
import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Independent protobuf server: the client uses raw bytes, the server uses generated messages. */
public final class GrpcFixture implements AutoCloseable {
    private final Server server;
    private final AtomicInteger calls = new AtomicInteger();
    private final CountDownLatch waiting = new CountDownLatch(1);
    private volatile String requestId = "";
    private volatile String authorization = "";

    private GrpcFixture(boolean tls, String certDir) throws Exception {
        var service = ServerServiceDefinition.builder("enois.testing.Echo")
                .addMethod(method("Echo"), ServerCalls.asyncUnaryCall((StringValue request, io.grpc.stub.StreamObserver<StringValue> reply) -> {
                    calls.incrementAndGet();
                    reply.onNext(request);
                    reply.onCompleted();
                }))
                .addMethod(method("Denied"), ServerCalls.asyncUnaryCall((StringValue request, io.grpc.stub.StreamObserver<StringValue> reply) -> {
                    calls.incrementAndGet();
                    reply.onError(Status.PERMISSION_DENIED.withDescription("access denied").asRuntimeException());
                }))
                .addMethod(method("Wait"), ServerCalls.asyncUnaryCall((StringValue request, io.grpc.stub.StreamObserver<StringValue> reply) -> {
                    calls.incrementAndGet();
                    waiting.countDown(); // Deliberately no reply: deadline or client shutdown must cancel.
                }))
                .addMethod(method("Large"), ServerCalls.asyncUnaryCall((StringValue request, io.grpc.stub.StreamObserver<StringValue> reply) -> {
                    reply.onNext(StringValue.of("x".repeat(4194305)));
                    reply.onCompleted();
                })).build();
        var builder = NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0));
        if (tls) {
            builder.sslContext(GrpcSslContexts.forServer(new File(certDir, "server.pem"), new File(certDir, "server.key"))
                    .trustManager(new File(certDir, "ca.pem")).clientAuth(ClientAuth.REQUIRE).build());
        }
        server = builder.addService(ServerInterceptors.intercept(service, new ServerInterceptor() {
            public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call,
                    Metadata headers, ServerCallHandler<ReqT, RespT> next) {
                String id = headers.get(Metadata.Key.of("x-request-id", Metadata.ASCII_STRING_MARSHALLER));
                String auth = headers.get(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER));
                requestId = id == null ? "" : id;
                authorization = auth == null ? "" : auth;
                return next.startCall(call, headers);
            }
        })).build().start();
    }

    private static MethodDescriptor<StringValue, StringValue> method(String name) {
        return MethodDescriptor.<StringValue, StringValue>newBuilder()
                .setType(MethodDescriptor.MethodType.UNARY)
                .setFullMethodName("enois.testing.Echo/" + name)
                .setRequestMarshaller(ProtoUtils.marshaller(StringValue.getDefaultInstance()))
                .setResponseMarshaller(ProtoUtils.marshaller(StringValue.getDefaultInstance())).build();
    }

    public static GrpcFixture start() throws Exception { return new GrpcFixture(false, ""); }
    public static GrpcFixture startMtls(String certDir) throws Exception { return new GrpcFixture(true, certDir); }
    public int port() { return server.getPort(); }
    public int calls() { return calls.get(); }
    public String requestId() { return requestId; }
    public String authorization() { return authorization; }
    public boolean awaitWaiting() throws InterruptedException { return waiting.await(5, TimeUnit.SECONDS); }
    public static byte[] message(String text) { return StringValue.of(text).toByteArray(); }
    public static String decode(byte[] payload) throws IOException { return StringValue.parseFrom(payload).getValue(); }
    public static byte[] oversized() { return new byte[4194305]; }
    public void close() throws InterruptedException {
        server.shutdownNow();
        if (!server.awaitTermination(5, TimeUnit.SECONDS)) throw new IllegalStateException("gRPC test server did not terminate");
    }
}
