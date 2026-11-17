package internal.runtime;

import application.protocol.*;
import runtime.protocol.*;
import com.google.protobuf.*;
import java.util.*;

/** Immutable protocol views and builders; authorization/placement stay in Kof. */
public final class PlatformCodec {
    private PlatformCodec(){}
    private static <T extends MessageLite>T decode(Parser<T> parser,byte[] bytes){try{return parser.parseFrom(bytes);}catch(InvalidProtocolBufferException e){throw new IllegalArgumentException("PLATFORM_INPUT: malformed protobuf",e);}}
    public static PlatformState state(byte[] bytes){
        var s=decode(PlatformState.parser(),bytes);
        if(bytes.length>1024*1024 || (!s.equals(PlatformState.getDefaultInstance()) && s.getSchemaVersion()!=1))throw new IllegalStateException("PLATFORM_STATE: incompatible control state");
        return s;
    }
    public static GrantRequest grantRequest(byte[] bytes){return decode(GrantRequest.parser(),bytes);}
    public static DrainRequest drainRequest(byte[] bytes){return decode(DrainRequest.parser(),bytes);}
    public static DataServiceRequest serviceRequest(byte[] bytes){return decode(DataServiceRequest.parser(),bytes);}
    public static String admin(byte[] bytes){return decode(PlatformRequest.parser(),bytes).getAdminToken();}
    public static RollbackRequest rollbackRequest(byte[] bytes){return decode(RollbackRequest.parser(),bytes);}
    public static NodeGrant grant(PlatformState state,String id){for(var g:state.getGrantsList())if(g.getNodeId().equals(id))return g;return NodeGrant.getDefaultInstance();}
    public static Deployment deployment(PlatformState state,String app){for(var d:state.getDeploymentsList())if(d.getAppId().equals(app))return d;return Deployment.getDefaultInstance();}
    public static DataService service(PlatformState state,String id){for(var d:state.getDataServicesList())if(d.getNodeId().equals(id))return d;return DataService.getDefaultInstance();}
    public static NodeGrant assignmentGrant(Assignment a){return decode(NodeGrant.parser(),a.getGrant().toByteArray());}
    public static boolean role(NodeGrant grant,String role){return grant.getRolesList().contains(role(role));}
    public static boolean version(NodeGrant grant,String version){return grant.getVersionsList().contains(version);}
    public static boolean capability(NodeGrant grant,String kind){return grant.getCapabilitiesList().contains(kind);}
    public static NodeRole role(String role){return switch(role){case "backend-replica"->NodeRole.BACKEND_REPLICA;case "worker"->NodeRole.GENERAL_WORKER;case "media-processor"->NodeRole.MEDIA_PROCESSOR;case "media-origin"->NodeRole.MEDIA_ORIGIN;case "data-service"->NodeRole.DATA_SERVICE;default->throw new IllegalArgumentException("PLATFORM_INPUT: unknown role");};}
    public static NodeGrant granted(NodeGrant request,long generation){return request.toBuilder().setGeneration(generation).setDraining(false).build();}
    public static NodeGrant drained(NodeGrant grant,boolean drain){return grant.toBuilder().setDraining(drain).setGeneration(grant.getGeneration()+1).build();}
    public static DataService registered(DataService request,long generation){return request.toBuilder().setGeneration(generation).setCredentialRef("data-access-signing-key").build();}
    public static String[] candidates(Deployment d){return d.getCandidatesList().toArray(String[]::new);}
    public static String[] requestedWorkers(DeployRequest d){return d.getWorkersList().toArray(String[]::new);}
    public static Deployment desired(DeployRequest request,Deployment prior,String digest){
        var b=Deployment.newBuilder().setAppId(request.getAppId()).setVersion(request.getVersion()).setRevision(UUID.randomUUID().toString())
            .setGeneration(prior.getGeneration()+1).addAllCandidates(request.getWorkersList())
            .setDesiredReplicas(request.getReplicas()==0?request.getWorkersCount():request.getReplicas()).setDataService(request.getDataService()).setArtifactSha256(digest);
        if(!prior.getAppId().isEmpty())b.setPreviousVersion(prior.getVersion()).setPreviousArtifactSha256(prior.getArtifactSha256());
        return b.build();
    }
    public static String dataService(DeployRequest request){return request.getDataService().isEmpty()?"data-01":request.getDataService();}
    public static boolean same(Deployment d,DeployRequest r,String digest){return d.getVersion().equals(r.getVersion()) && d.getArtifactSha256().equals(digest)
        &&d.getDesiredReplicas()==(r.getReplicas()==0?r.getWorkersCount():r.getReplicas())&&d.getDataService().equals(r.getDataService())
        &&d.getCandidatesList().equals(r.getWorkersList());}
    public static Deployment rollback(Deployment d){return d.toBuilder().setVersion(d.getPreviousVersion()).setArtifactSha256(d.getPreviousArtifactSha256())
        .setPreviousVersion(d.getVersion()).setPreviousArtifactSha256(d.getArtifactSha256()).setGeneration(d.getGeneration()+1)
        .setRevision(UUID.randomUUID().toString()).clearReplicas().build();}
    public static byte[] assignment(Deployment d,NodeGrant grant,String gateway,String tunnel,String data,String access,String tasks){
        var b=Assignment.newBuilder().setGrant(grant.toByteString()).setDataEndpoint(data).setDataToken(access).setTaskToken(tasks).setArtifactSha256(Artifacts.digest());
        if(!d.getAppId().isEmpty())b.setAppId(d.getAppId()).setVersion(d.getVersion()).setRevision(d.getRevision()).setGatewayEndpoint(gateway)
            .setTunnelToken(tunnel).setGeneration(d.getGeneration()).setArtifactSha256(d.getArtifactSha256());
        return b.build().toByteArray();
    }
    public static byte[] grantRequest(String admin,String node,String roles,String trust,int slots,String caps,String app,String versions){
        if(!trust.equals("trusted")&&!trust.equals("community"))throw new IllegalArgumentException("PLATFORM_INPUT: trust must be trusted or community");
        var g=NodeGrant.newBuilder().setNodeId(node).setTrusted(trust.equals("trusted")).setSlots(slots).setAppId(app);
        for(String role:roles.split(",",-1))g.addRoles(role(role));
        if(!caps.equals("none"))g.addAllCapabilities(List.of(caps.split(",",-1)));
        g.addAllVersions(List.of(versions.split(",",-1)));
        return GrantRequest.newBuilder().setAdminToken(admin).setGrant(g).build().toByteArray();
    }
    public static byte[] drainRequest(String admin,String node,boolean draining){return DrainRequest.newBuilder().setAdminToken(admin).setNodeId(node).setDraining(draining).build().toByteArray();}
    public static byte[] serviceRequest(String admin,String node,String endpoint,String version){return DataServiceRequest.newBuilder().setAdminToken(admin)
        .setService(DataService.newBuilder().setNodeId(node).setEndpoint(endpoint).setVersion(version)).build().toByteArray();}
    public static byte[] inspect(String admin){return PlatformRequest.newBuilder().setAdminToken(admin).build().toByteArray();}
    public static byte[] rollbackRequest(String admin,String app){return RollbackRequest.newBuilder().setAdminToken(admin).setAppId(app).build().toByteArray();}
    public static byte[] deployRequest(String admin,String app,String version,String nodes,int replicas,String data){return DeployRequest.newBuilder()
        .setAdminToken(admin).setAppId(app).setVersion(version).addAllWorkers(List.of(nodes.split(",",-1))).setReplicas(replicas).setDataService(data).build().toByteArray();}
    public static String text(byte[] bytes){return state(bytes).toString();}
}
