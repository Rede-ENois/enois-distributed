package engine.grpc;

import io.grpc.Server;
import io.grpc.ServerCallHandler;
import io.grpc.ServerCredentials;
import io.grpc.TlsServerCredentials;
import io.grpc.stub.ServerCalls;
import io.grpc.stub.StreamObserver;
import java.io.File;
import java.io.IOException;
import java.util.concurrent.TimeUnit;

/**
 * JVM boundary for the nested gRPC handler types Kof cannot implement
 * (ServerCalls.UnaryMethod, TlsServerCredentials.ClientAuth) and checked interruption.
 * Server lifecycle policy lives in Kof.
 */
public final class RawGrpcServer {
    private RawGrpcServer() {}

    /** Tunnels a Kof handler into the nested SAM; the Kof handler owns completion and failure policy. */
    public static ServerCallHandler<byte[], byte[]> unary(UnaryHandler handler) {
        return ServerCalls.asyncUnaryCall(new ServerCalls.UnaryMethod<byte[], byte[]>() {
            public void invoke(byte[] request, StreamObserver<byte[]> reply) {
                handler.invoke(request, reply);
            }
        });
    }

    public static ServerCredentials mtls(String certificatePem, String keyPem, String trustPem) throws IOException {
        return TlsServerCredentials.newBuilder()
                .keyManager(new File(certificatePem), new File(keyPem))
                .trustManager(new File(trustPem))
                .clientAuth(TlsServerCredentials.ClientAuth.REQUIRE)
                .build();
    }

    public static boolean awaitTermination(Server server, long milliseconds) {
        try {
            return server.awaitTermination(milliseconds, TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
