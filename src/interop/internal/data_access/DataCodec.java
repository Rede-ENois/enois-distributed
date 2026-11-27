package internal.data_access;
import application.protocol.*;
import runtime.protocol.*;
import com.google.protobuf.*;
import internal.runtime.Artifacts;
import java.util.*;

/** Wire views/builders and pure hashing. Data policy is Kof. */
public final class DataCodec {
    private DataCodec(){}
    private static <T extends MessageLite>T parse(Parser<T> parser,byte[] bytes){try{return parser.parseFrom(bytes);}catch(InvalidProtocolBufferException e){throw new IllegalArgumentException("DATA_INPUT: malformed protobuf",e);}}
    public static HttpRequest request(byte[] bytes){return parse(HttpRequest.parser(),bytes);}
    public static DataState state(byte[] bytes){var s=parse(DataState.parser(),bytes);if(bytes.length>0&&s.getSchemaVersion()!=1)throw new IllegalStateException("DATA_STATE: unsupported schema");return s;}
    public static String header(HttpRequest request,String name){for(var h:request.getHeadersList())if(h.getName().equalsIgnoreCase(name))return h.getValue();return "";}
    public static String path(HttpRequest r){return java.net.URI.create(r.getPath()).getRawPath();}
    public static String query(HttpRequest r,String key,String fallback){var q=java.net.URI.create(r.getPath()).getRawQuery();if(q!=null)for(String p:q.split("&")){var kv=p.split("=",2);if(kv[0].equals(key))return java.net.URLDecoder.decode(kv.length==2?kv[1]:"",java.nio.charset.StandardCharsets.UTF_8);}return fallback;}
    public static String bodyText(application.protocol.HttpResponse response){return response.getBody().toStringUtf8();}
    public static String hash(String text){return Artifacts.sha256(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));}
    public static boolean key(String key){return key.matches("[A-Za-z0-9._-]{1,128}");}
    public static byte[] reply(int status,byte[] body,String type){return HttpResponse.newBuilder().setStatus(status).setBody(ByteString.copyFrom(body))
        .addHeaders(Header.newBuilder().setName("content-type").setValue(type)).build().toByteArray();}
    public static byte[] text(int status,String body){return reply(status,(body+"\n").getBytes(java.nio.charset.StandardCharsets.UTF_8),"text/plain; charset=utf-8");}
    public static byte[] range(MediaObject object,String value){
        byte[] bytes=object.getValue().toByteArray();int start=0,end=bytes.length-1,status=200;
        if(!value.isEmpty())try{
            if(!value.matches("bytes=[0-9]+-[0-9]*"))throw new IllegalArgumentException();var p=value.substring(6).split("-",-1);
            start=Integer.parseInt(p[0]);if(!p[1].isEmpty())end=Math.min(end,Integer.parseInt(p[1]));
            if(start<0||start>end||start>=bytes.length)throw new IllegalArgumentException();status=206;
        }catch(Exception e){return HttpResponse.newBuilder().setStatus(416).addHeaders(Header.newBuilder().setName("content-range").setValue("bytes */"+bytes.length)).build().toByteArray();}
        var result=HttpResponse.newBuilder().setStatus(status).setBody(ByteString.copyFrom(bytes,start,end-start+1))
            .addHeaders(Header.newBuilder().setName("content-type").setValue(object.getContentType()))
            .addHeaders(Header.newBuilder().setName("etag").setValue("\""+object.getSha256()+"\""))
            .addHeaders(Header.newBuilder().setName("accept-ranges").setValue("bytes"))
            .addHeaders(Header.newBuilder().setName("cache-control").setValue("private, no-store"));
        if(status==206)result.addHeaders(Header.newBuilder().setName("content-range").setValue("bytes "+start+"-"+end+"/"+bytes.length));return result.build().toByteArray();
    }
    public static AccessLease operator(String app){return AccessLease.newBuilder().setAudience("operator").setAppId(app).setNodeId("operator").setSessionId("operator")
        .setTrusted(true).setSlots(16).setExpiresUnixMs(System.currentTimeMillis()+60000).build();}
    public static boolean role(AccessLease l,String role){return l.getRolesList().contains(internal.runtime.PlatformCodec.role(role));}
    public static boolean capability(AccessLease l,String kind){return l.getCapabilitiesList().contains(kind);}
    public static WorkerFence fence(DataState s,String node){for(var f:s.getFencesList())if(f.getNodeId().equals(node))return f;return WorkerFence.getDefaultInstance();}
    public static int compare(AccessLease l,WorkerFence f){int n=Long.compare(l.getControllerEpoch(),f.getControllerEpoch());if(n!=0)return n;n=Long.compare(l.getGrantGeneration(),f.getGrantGeneration());return n!=0?n:Long.compare(l.getSessionGeneration(),f.getSessionGeneration());}
    public static WorkerFence fenced(AccessLease l){return WorkerFence.newBuilder().setNodeId(l.getNodeId()).setControllerEpoch(l.getControllerEpoch()).setGrantGeneration(l.getGrantGeneration()).setSessionGeneration(l.getSessionGeneration()).setSessionId(l.getSessionId()).build();}
    public static DataRecord record(DataState s,String key){for(var r:s.getRecordsList())if(r.getKey().equals(key))return r;return DataRecord.getDefaultInstance();}
    public static Job job(DataState s,String id){for(var j:s.getJobsList())if(j.getId().equals(id))return j;return Job.getDefaultInstance();}
    public static MediaObject object(DataState s,String key){for(var o:s.getObjectsList())if(o.getKey().equals(key))return o;return MediaObject.getDefaultInstance();}
    public static DataRecord record(String key,byte[] value,long version){return DataRecord.newBuilder().setKey(key).setValue(ByteString.copyFrom(value)).setVersion(version).build();}
    public static Job queued(String id,String kind,String key,long version,byte[] input,String app,String requestHash,long deadline){return Job.newBuilder().setId(id).setKind(kind).setInputKey(key).setInputVersion(version).setInput(ByteString.copyFrom(input)).setAppId(app)
        .setRequestHash(requestHash).setStatus(JobStatus.QUEUED).setCreatedUnixMs(System.currentTimeMillis()).setDeadlineUnixMs(deadline).build();}
    public static Job claimed(Job j,AccessLease l,long expiry){return j.toBuilder().setStatus(JobStatus.RUNNING).setAttempts(j.getAttempts()+1).setAttemptId(UUID.randomUUID().toString()).setNodeId(l.getNodeId()).setSessionId(l.getSessionId()).setLeaseExpiresUnixMs(expiry).setDetail("running").build();}
    public static Job renewed(Job j,long expiry){return j.toBuilder().setLeaseExpiresUnixMs(expiry).build();}
    public static Job status(Job j,int status,String detail){return j.toBuilder().setStatusValue(status).setDetail(detail).setLeaseExpiresUnixMs(0).build();}
    public static Job finished(Job j,byte[] result){return j.toBuilder().setStatus(JobStatus.SUCCEEDED).setResult(ByteString.copyFrom(result)).setResultHash(Artifacts.sha256(result)).setCompletedUnixMs(System.currentTimeMillis()).setDetail("validated").setLeaseExpiresUnixMs(0).build();}
    public static MediaObject object(String app,String key,byte[] bytes,String type,String job,long revision,boolean published){return MediaObject.newBuilder().setAppId(app).setKey(key).setValue(ByteString.copyFrom(bytes)).setContentType(type)
        .setJobId(job).setInputVersion(revision).setPublished(published).setSha256(Artifacts.sha256(bytes)).build();}
    public static TaskResult result(byte[] bytes){return parse(TaskResult.parser(),bytes);}
    public static TaskRenew renew(byte[] bytes){return parse(TaskRenew.parser(),bytes);}
    public static TaskClaim parseClaim(byte[] bytes){return parse(TaskClaim.parser(),bytes);}
    public static byte[] attemptBytes(Job j){return TaskAttempt.newBuilder().setJob(j).build().toByteArray();}
    public static TaskAttempt parseAttempt(byte[] bytes){return parse(TaskAttempt.parser(),bytes);}
    public static byte[] result(String job,String attempt,byte[] bytes){return TaskResult.newBuilder().setJobId(job).setAttemptId(attempt).setOutput(ByteString.copyFrom(bytes)).build().toByteArray();}
    public static byte[] renewal(String job,String attempt){return TaskRenew.newBuilder().setJobId(job).setAttemptId(attempt).build().toByteArray();}
    public static byte[] claimRequest(int slots){return TaskClaim.newBuilder().setFreeSlots(slots).build().toByteArray();}
    public static String jobText(byte[] bytes){return parse(Job.parser(),bytes).toString();}
    public static String jobsText(byte[] bytes){return parse(JobList.parser(),bytes).toString();}
    public static byte[] jobBytes(Job job) { return jobView(job).toByteArray(); }
    public static byte[] jobs(DataState state){return JobList.newBuilder().addAllJobs(state.getJobsList().stream().map(DataCodec::jobView).toList()).build().toByteArray();}
    private static Job jobView(Job job) {
        if (!job.getKind().equals("media.thumbnail.png.v1")) return job;
        return job.toBuilder().clearInput().clearResult().build();
    }
}
