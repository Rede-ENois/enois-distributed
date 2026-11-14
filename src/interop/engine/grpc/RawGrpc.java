package engine.grpc;

import io.grpc.Metadata;
import io.grpc.Status;
import io.grpc.MethodDescriptor;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * JVM boundary for gRPC types Kof cannot name (nested classes), plus the
 * erased marshaller Kof cannot implement. Channel ownership, validation,
 * deadlines, credentials and failure mapping live in Kof.
 */
public final class RawGrpc {
    private RawGrpc() {}

    private static final MethodDescriptor.Marshaller<byte[]> BYTES = new MethodDescriptor.Marshaller<>() {
        public InputStream stream(byte[] value) { return new ByteArrayInputStream(value); }
        public byte[] parse(InputStream stream) {
            try {
                return stream.readAllBytes();
            } catch (IOException e) {
                throw Status.INTERNAL.withDescription("Cannot read gRPC response").withCause(e).asRuntimeException();
            }
        }
    };

    public static MethodDescriptor<byte[], byte[]> unaryMethod(String fullMethod) {
        return MethodDescriptor.<byte[], byte[]>newBuilder()
                .setType(MethodDescriptor.MethodType.UNARY)
                .setFullMethodName(fullMethod)
                .setRequestMarshaller(BYTES)
                .setResponseMarshaller(BYTES)
                .build();
    }

    public static Metadata.Key<String> headerKey(String name) {
        return Metadata.Key.of(name, Metadata.ASCII_STRING_MARSHALLER);
    }
}
