package internal.data_access;
import application.protocol.Assignment;
import runtime.protocol.AccessLease;
import java.util.concurrent.atomic.AtomicReference;
/** Atomic assignment snapshot; token parsing here does not authorize data operations. */
public final class ExecutionContext {
    private final AtomicReference<Assignment> current=new AtomicReference<>(Assignment.getDefaultInstance());
    public void assign(byte[] bytes){current.set(internal.application.AppCodec.assignment(bytes));}
    public Assignment assignment(){return current.get();}
    public AccessLease lease(Assignment a){try{var token=a.getTaskToken();return AccessLease.parseFrom(java.util.Base64.getUrlDecoder().decode(token.split("\\.",-1)[0]));}catch(Exception e){return AccessLease.getDefaultInstance();}}
}
