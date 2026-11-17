package internal.state;

import runtime.protocol.StoredDocument;
import com.google.protobuf.ByteString;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.nio.channels.*;
import java.security.MessageDigest;

/** Single-owner durable development adapter. File/dir fsync before CAS success. */
public final class JournalStateStore implements StateStore {
    private final Path root,file;
    private final FileChannel channel;
    private final FileLock lock;
    private StoreRead current;
    private boolean closed;
    public JournalStateStore(String directory) {
        try {
            root=Path.of(directory).toAbsolutePath().normalize();Files.createDirectories(root);
            if(Files.isSymbolicLink(root))throw new IllegalStateException("DATA_STATE: symlinked data directory");
            Files.setPosixFilePermissions(root,PosixFilePermissions.fromString("rwx------"));
            file=root.resolve("state.pb");
            channel=FileChannel.open(root.resolve("owner.lock"),StandardOpenOption.CREATE,StandardOpenOption.WRITE);
            FileLock candidate;
            try { candidate=channel.tryLock(); } catch(RuntimeException e) { channel.close();throw e; }
            if(candidate==null){channel.close();throw new IllegalStateException("DATA_STATE: data directory already owned");}
            lock=candidate;
            try {
                current=new StoreRead(0,new byte[0]);
                if(Files.exists(file)) {
                    if(Files.size(file)>64*1024*1024)throw new IllegalStateException("DATA_STATE: checkpoint exceeds bound");
                    var doc=StoredDocument.parseFrom(Files.readAllBytes(file));
                    if(doc.getRevision()<1 || !MessageDigest.isEqual(hash(doc.getValue().toByteArray()),doc.getSha256().toByteArray()))
                        throw new IllegalStateException("DATA_STATE: corrupt checkpoint; restore instead of resetting");
                    current=new StoreRead(doc.getRevision(),doc.getValue().toByteArray());
                }
            }catch(Exception e){lock.release();channel.close();throw e;}
        }catch(Exception e){throw new IllegalStateException("DATA_STATE: cannot open durable store",e);}
    }
    private static byte[] hash(byte[] bytes) {
        try{return MessageDigest.getInstance("SHA-256").digest(bytes);}catch(Exception e){throw new IllegalStateException(e);}
    }
    public synchronized StoreRead read(){if(closed)throw new IllegalStateException("DATA_STATE: closed");return new StoreRead(current.revision(),current.value().clone());}
    public synchronized boolean comparePut(long revision,byte[] value) {
        if(closed)throw new IllegalStateException("DATA_STATE: closed");
        if(current.revision()!=revision)return false;
        if(value.length>48*1024*1024)throw new IllegalStateException("DATA_CAPACITY: checkpoint bound");
        Path temp=null;
        try {
            byte[] bytes=StoredDocument.newBuilder().setRevision(revision+1).setValue(ByteString.copyFrom(value))
                .setSha256(ByteString.copyFrom(hash(value))).build().toByteArray();
            temp=Files.createTempFile(root,".checkpoint-",".tmp",PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            Files.write(temp,bytes);try(var output=FileChannel.open(temp,StandardOpenOption.WRITE)){output.force(true);}
            Files.move(temp,file,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
            try(var dir=FileChannel.open(root,StandardOpenOption.READ)){dir.force(true);}
            current=new StoreRead(revision+1,value.clone());return true;
        }catch(Exception e){throw new IllegalStateException("DATA_STATE: durable commit failed; outcome may be unknown",e);}
        finally{if(temp!=null)try{Files.deleteIfExists(temp);}catch(java.io.IOException ignored){}}
    }
    public synchronized void close(){if(!closed){closed=true;try{lock.release();channel.close();}catch(java.io.IOException ignored){}}}
}
