package engine.grpc;

import io.grpc.stub.StreamObserver;

/** Callback into a Kof handler; Kof adapter classes implement this interface. */
public interface UnaryHandler {
    void invoke(byte[] request, StreamObserver<byte[]> reply);
}
