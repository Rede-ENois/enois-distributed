package internal.data_access;
import application.protocol.*;
import runtime.protocol.*;
import internal.application.LeaseSigner;
import com.google.protobuf.ByteString;
import java.nio.file.*;
import java.util.*;
/** Inputs/assertions for the actual Kof policy, not a parallel implementation. */
public final class DataProbe {
    public static final String SECRET="fixture-operator-secret-never-a-worker-credential";
    private static void require(boolean value,String message){if(!value)throw new AssertionError(message);}
    private static HttpResponse call(DataHttpHandler handler,String token,String method,String route,byte[] body)throws Exception{
        var request=HttpRequest.newBuilder().setMethod(method).setPath("/v1/apps/demo"+route).setBody(ByteString.copyFrom(body));
        if(!token.isEmpty())request.addHeaders(Header.newBuilder().setName("Authorization").setValue("Bearer "+token));
        return HttpResponse.parseFrom(handler.handle(request.build().toByteArray()));
    }
    private static byte[] bytes(String s){return s.getBytes(java.nio.charset.StandardCharsets.UTF_8);}
    private static String token(LeaseSigner signer,String node,String session,long generation,String roles,String caps,boolean drain){
        var grant=internal.runtime.PlatformCodec.grantRequest("admin",node,roles,"trusted",1,caps,"demo","1.0.0");
        var g=internal.runtime.PlatformCodec.grantRequest(grant).getGrant().toBuilder().setGeneration(generation).setDraining(drain).build();
        return signer.access(g,session,generation,1,System.currentTimeMillis()+30000,roles.equals("backend-replica")?"data":"tasks");
    }
    public static boolean policy(DataHttpHandler handler,String key)throws Exception{
        var signer=new LeaseSigner(key);
        var backend=token(signer,"replica","replica-session",1,"backend-replica","none",false);
        var worker=token(signer,"worker","session",1,"worker","text.uppercase.v1",false);
        var media=token(signer,"media","session",1,"media-processor","media.invert.v1",false);
        require(call(handler,"","GET","/records/post",new byte[0]).getStatus()==401,"unauthenticated read");
        require(call(handler,worker,"GET","/records/post",new byte[0]).getStatus()==403,"task read isolation");
        require(call(handler,backend,"PUT","/records/post",bytes("no user authority")).getStatus()==403,"backend/user separation");
        require(call(handler,SECRET,"PUT","/posts/post",bytes("hello")).getStatus()==201,"atomic post/job");
        require(call(handler,SECRET,"PUT","/posts/post",bytes("hello")).getStatus()==200,"submission dedup");
        require(call(handler,SECRET,"PUT","/posts/post",bytes("changed")).getStatus()==409,"dedup conflict");
        var attempt=TaskAttempt.parseFrom(call(handler,worker,"POST","/tasks/claim",DataCodec.claimRequest(1)).getBody()).getJob();
        require(attempt.getId().equals("post")&&attempt.getAttempts()==1,"eligible claim");
        require(call(handler,worker,"POST","/tasks/claim",DataCodec.claimRequest(1)).getStatus()==204,"slot bound");
        require(call(handler,media,"POST","/tasks/result",DataCodec.result("post",attempt.getAttemptId(),bytes("HELLO"))).getStatus()==409,"wrong role result");
        require(call(handler,worker,"POST","/tasks/result",DataCodec.result("post",attempt.getAttemptId(),bytes("WRONG"))).getStatus()==409,"trusted validator");
        var second=TaskAttempt.parseFrom(call(handler,worker,"POST","/tasks/claim",DataCodec.claimRequest(1)).getBody()).getJob();
        require(second.getAttempts()==2&&!second.getAttemptId().equals(attempt.getAttemptId()),"attempt fencing");
        require(call(handler,worker,"POST","/tasks/result",DataCodec.result("post",attempt.getAttemptId(),bytes("HELLO"))).getStatus()==409,"replaced attempt");
        var output=DataCodec.result("post",second.getAttemptId(),bytes("HELLO"));
        var result=call(handler,worker,"POST","/tasks/result",output);
        require(result.getStatus()==200,"completion");
        require(Arrays.equals(result.getBody().toByteArray(),call(handler,worker,"POST","/tasks/result",output).getBody().toByteArray()),"result dedup");
        // Worker generation is durable and cannot be rolled back by a still-valid old token.
        var next=token(signer,"worker","new-session",2,"worker","text.uppercase.v1",false);
        require(call(handler,next,"POST","/tasks/claim",DataCodec.claimRequest(1)).getStatus()==204,"replacement session");
        require(call(handler,worker,"POST","/tasks/claim",DataCodec.claimRequest(1)).getStatus()==409,"old generation fenced");
        byte[] image=new byte[]{'P','5','\n','2',' ','2','\n','2','5','5','\n',0,42,100,(byte)255};
        require(call(handler,SECRET,"PUT","/media/quarantine/image",image).getStatus()==201,"quarantine");
        require(call(handler,SECRET,"GET","/media/published/image-job",new byte[0]).getStatus()==404,"private quarantine");
        require(call(handler,SECRET,"POST","/jobs/image-job?kind=media.invert.v1&input=image",new byte[0]).getStatus()==201,"media intent");
        var m=TaskAttempt.parseFrom(call(handler,media,"POST","/tasks/claim",DataCodec.claimRequest(1)).getBody()).getJob();
        require(m.getId().equals("image-job"),"specialized placement");
        require(call(handler,media,"POST","/tasks/result",DataCodec.result(m.getId(),m.getAttemptId(),FixtureTransforms.run(m.getKind(),m.getInput().toByteArray()))).getStatus()==200,"media verified commit");
        var range=HttpRequest.newBuilder().setMethod("GET").setPath("/v1/apps/demo/media/published/image-job")
            .addHeaders(Header.newBuilder().setName("Authorization").setValue("Bearer "+SECRET)).addHeaders(Header.newBuilder().setName("Range").setValue("bytes=11-12")).build();
        var partial=HttpResponse.parseFrom(handler.handle(range.toByteArray()));
        require(partial.getStatus()==206&&Arrays.equals(partial.getBody().toByteArray(),new byte[]{(byte)255,(byte)213}),"media range");
        // Changed input cannot revive published media, including delete/recreate (monotonic revisions).
        require(call(handler,SECRET,"DELETE","/records/image",new byte[0]).getStatus()==204,"delete input");
        require(call(handler,SECRET,"PUT","/records/image",image).getStatus()==200,"recreate input");
        require(call(handler,SECRET,"GET","/media/published/image-job",new byte[0]).getStatus()==404,"stale media rejected");
        require(call(handler,SECRET,"PUT","/posts/cancel",bytes("queued")).getStatus()==201,"cancel setup");
        require(call(handler,SECRET,"POST","/jobs/cancel/cancel",new byte[0]).getStatus()==200,"cancel");
        require(call(handler,next,"POST","/tasks/claim",DataCodec.claimRequest(1)).getStatus()==204,"cancel excluded");
        require(call(handler,SECRET,"PUT","/posts/recover",bytes("durable")).getStatus()==201,"durable queued setup");
        return true;
    }
    public static boolean recovery(DataHttpHandler handler,String key)throws Exception{
        require(call(handler,SECRET,"GET","/records/post",new byte[0]).getBody().toStringUtf8().equals("hello"),"record recovery");
        var done=Job.parseFrom(call(handler,SECRET,"GET","/jobs/post",new byte[0]).getBody());
        require(done.getStatus()==JobStatus.SUCCEEDED&&done.getResult().toStringUtf8().equals("HELLO"),"completed result recovery");
        var signer=new LeaseSigner(key);
        var stale=token(signer,"worker","session",1,"worker","text.uppercase.v1",false);
        require(call(handler,stale,"POST","/tasks/claim",DataCodec.claimRequest(1)).getStatus()==409,"durable generation fence");
        var current=token(signer,"worker","new-session",2,"worker","text.uppercase.v1",false);
        var first=TaskAttempt.parseFrom(call(handler,current,"POST","/tasks/claim",DataCodec.claimRequest(1)).getBody()).getJob();
        Thread.sleep(650);
        var replacement=TaskAttempt.parseFrom(call(handler,current,"POST","/tasks/claim",DataCodec.claimRequest(1)).getBody()).getJob();
        require(replacement.getId().equals("recover")&&replacement.getAttempts()==2,"expired attempt requeue");
        require(call(handler,current,"POST","/tasks/result",DataCodec.result(first.getId(),first.getAttemptId(),bytes("DURABLE"))).getStatus()==409,"expired attempt fenced");
        var drained=token(signer,"worker","new-session",3,"worker","text.uppercase.v1",true);
        require(call(handler,drained,"POST","/tasks/claim",DataCodec.claimRequest(1)).getStatus()==204,"drain stops claims");
        require(call(handler,drained,"POST","/tasks/result",DataCodec.result(replacement.getId(),replacement.getAttemptId(),bytes("DURABLE"))).getStatus()==200,"drain completes in-flight");
        return true;
    }
    public static boolean bounds(DataHttpHandler handler,String key)throws Exception{
        var signer=new LeaseSigner(key);
        var worker=token(signer,"bounded","session",1,"worker","text.uppercase.v1",false);
        require(call(handler,SECRET,"PUT","/posts/a",bytes("a")).getStatus()==201,"first queued");
        require(call(handler,SECRET,"PUT","/posts/b",bytes("b")).getStatus()==201,"second queued");
        require(call(handler,SECRET,"PUT","/posts/c",bytes("c")).getStatus()==503,"bounded durable queue");
        require(call(handler,SECRET,"GET","/records/c",new byte[0]).getStatus()==404,"rejected handoff leaves no partial write");
        require(call(handler,SECRET,"POST","/jobs/b/cancel",new byte[0]).getStatus()==200,"cancel pending capacity");
        for(int i=0;i<3;i++){
            var job=TaskAttempt.parseFrom(call(handler,worker,"POST","/tasks/claim",DataCodec.claimRequest(1)).getBody()).getJob();
            require(job.getAttempts()==i+1,"bounded retries");
            require(call(handler,worker,"POST","/tasks/result",DataCodec.result(job.getId(),job.getAttemptId(),bytes("invalid"))).getStatus()==409,"invalid result rejected");
        }
        var failed=Job.parseFrom(call(handler,SECRET,"GET","/jobs/a",new byte[0]).getBody());
        require(failed.getStatus()==JobStatus.FAILED,"attempt limit terminal failure");
        require(call(handler,worker,"POST","/tasks/claim",DataCodec.claimRequest(1)).getStatus()==204,"no retry after limit");
        require(call(handler,SECRET,"PUT","/records/oversize",new byte[65537]).getStatus()==400,"record bound");
        return true;
    }
    public static String longSecret(){return "a".repeat(1024);}
    public static boolean userCapability(DataHttpHandler handler,String key)throws Exception{
        String backend=token(new LeaseSigner(key),"long-user-replica","session",1,"backend-replica","none",false);
        var request=HttpRequest.newBuilder().setMethod("PUT").setPath("/v1/apps/demo/records/long-user").setBody(ByteString.copyFromUtf8("authorized"))
            .addHeaders(Header.newBuilder().setName("Authorization").setValue("Bearer "+backend))
            .addHeaders(Header.newBuilder().setName("X-Enois-User-Authorization").setValue("Bearer "+longSecret())).build();
        require(HttpResponse.parseFrom(handler.handle(request.toByteArray())).getStatus()==200,"maximum valid user credential");
        return true;
    }
    public static String directory()throws Exception{return Files.createTempDirectory(Path.of("target"),"data-plane-").toString();}
    public static boolean corruption(String directory)throws Exception{
        Files.write(Path.of(directory,"state.pb"),new byte[]{0,1,2});
        try(var store=new internal.state.JournalStateStore(directory)){return false;}catch(IllegalStateException expected){return true;}
    }
    public static boolean ownership(String directory){try(var duplicate=new internal.state.JournalStateStore(directory)){return false;}catch(IllegalStateException expected){return true;}}
}
