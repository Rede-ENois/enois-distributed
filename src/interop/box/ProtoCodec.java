package box;

import box.etcd.protocol.PutRequest;
import box.etcd.protocol.PutResponse;
import box.etcd.protocol.RangeRequest;
import box.etcd.protocol.RangeResponse;
import box.protocol.ConfigureRequest;
import box.protocol.HealthResponse;
import box.protocol.OperationResponse;
import box.protocol.RegisterRequest;
import com.google.protobuf.ByteString;
import java.io.IOException;

/** Keep generated nested builders behind a top-level boundary usable by Kof. */
public final class ProtoCodec {
    private ProtoCodec() {}

    public static byte[] put(String key, String value) {
        return PutRequest.newBuilder().setKey(ByteString.copyFromUtf8(key))
                .setValue(ByteString.copyFromUtf8(value)).build().toByteArray();
    }
    public static void checkPut(byte[] payload) throws IOException { PutResponse.parseFrom(payload); }
    public static byte[] range(String key) {
        return RangeRequest.newBuilder().setKey(ByteString.copyFromUtf8(key)).build().toByteArray();
    }
    public static boolean found(byte[] payload) throws IOException {
        return RangeResponse.parseFrom(payload).getKvsCount() > 0;
    }
    public static String value(byte[] payload) throws IOException {
        var response = RangeResponse.parseFrom(payload);
        return response.getKvsCount() == 0 ? "" : response.getKvs(0).getValue().toStringUtf8();
    }
    public static byte[] health(boolean healthy, String nodeId, String key, boolean found,
                                String value, String heartbeatKey, long lastSuccess, String error) {
        return HealthResponse.newBuilder().setHealthy(healthy).setNodeId(nodeId).setKey(key)
                .setFound(found).setValue(value).setHeartbeatKey(heartbeatKey)
                .setLastSuccessUnixMs(lastSuccess).setError(error).build().toByteArray();
    }
    public static boolean healthy(byte[] payload) throws IOException {
        return HealthResponse.parseFrom(payload).getHealthy();
    }
    public static HealthResponse healthMessage(byte[] payload) throws IOException {
        return HealthResponse.parseFrom(payload);
    }
    public static String healthText(byte[] payload) throws IOException {
        return HealthResponse.parseFrom(payload).toString();
    }
    public static byte[] ok() { return OperationResponse.newBuilder().setOk(true).build().toByteArray(); }
    public static boolean isOk(byte[] payload) throws IOException { return OperationResponse.parseFrom(payload).getOk(); }
    public static byte[] configure(String key, String value) {
        return ConfigureRequest.newBuilder().setKey(key).setValue(value).build().toByteArray();
    }
    public static byte[] register(String nodeId, String address) {
        return RegisterRequest.newBuilder().setNodeId(nodeId).setAddress(address).build().toByteArray();
    }
}
