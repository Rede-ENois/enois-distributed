package internal.state;
/** CAS boundary. Control policy and data-plane policy have separate stores/owners. */
public interface StateStore extends AutoCloseable {
    StoreRead read();
    boolean comparePut(long revision, byte[] value);
    default int jdbcConnections() { return 0; }
    void close();
}
