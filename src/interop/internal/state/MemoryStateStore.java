package internal.state;
/** Isolated test adapter; never selected by production CP startup. */
public final class MemoryStateStore implements StateStore {
    private StoreRead current = new StoreRead(0,new byte[0]);
    public synchronized StoreRead read() { return new StoreRead(current.revision(),current.value().clone()); }
    public synchronized boolean comparePut(long revision, byte[] value) {
        if(current.revision()!=revision)return false;
        current=new StoreRead(revision+1,value.clone());return true;
    }
    public void close() { }
}
