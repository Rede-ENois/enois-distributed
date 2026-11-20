package internal.gateway;

/** Primitive/byte boundary implemented by the Kof gateway policy. */
public interface GatewayHttpHandler {
    boolean acquire(String path);
    boolean frontend(String path);
    byte[] handle(byte[] request);
    void release(String path);
}
