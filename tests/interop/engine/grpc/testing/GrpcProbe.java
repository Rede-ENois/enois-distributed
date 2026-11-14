package engine.grpc.testing;

import com.google.protobuf.StringValue;
import io.grpc.CallOptions;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.MethodDescriptor;
import io.grpc.protobuf.ProtoUtils;
import io.grpc.stub.ClientCalls;
import java.io.IOException;
import java.util.concurrent.TimeUnit;

/**
 * Independent protobuf client: proves the Kof server speaks standard gRPC with
 * generated messages, the same way GrpcFixture proves it for the Kof client.
 */
public final class GrpcProbe implements AutoCloseable {
    private final ManagedChannel channel;

    private GrpcProbe(ManagedChannel channel) {
        this.channel = channel;
    }

    public static GrpcProbe plaintext(String host, int port) {
        return new GrpcProbe(ManagedChannelBuilder.forAddress(host, port).usePlaintext().build());
    }

    public String echo(String text, long timeoutMs) {
        MethodDescriptor<StringValue, StringValue> method = MethodDescriptor.<StringValue, StringValue>newBuilder()
                .setType(MethodDescriptor.MethodType.UNARY)
                .setFullMethodName("enois.testing.Echo/Echo")
                .setRequestMarshaller(ProtoUtils.marshaller(StringValue.getDefaultInstance()))
                .setResponseMarshaller(ProtoUtils.marshaller(StringValue.getDefaultInstance()))
                .build();
        return ClientCalls.blockingUnaryCall(channel, method,
                CallOptions.DEFAULT.withDeadlineAfter(timeoutMs, TimeUnit.MILLISECONDS),
                StringValue.of(text)).getValue();
    }

    public static byte[] message(String text) {
        return StringValue.of(text).toByteArray();
    }

    public static String decode(byte[] payload) throws IOException {
        return StringValue.parseFrom(payload).getValue();
    }

    public void close() {
        channel.shutdownNow();
    }
}
