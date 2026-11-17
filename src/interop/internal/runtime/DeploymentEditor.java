package internal.runtime;
import application.protocol.*;
import java.util.UUID;
public final class DeploymentEditor {
    private final Deployment original;
    private final Deployment.Builder builder;
    public DeploymentEditor(Deployment d){original=d;builder=d.toBuilder().clearReplicas();}
    public void add(String node){builder.addReplicas(Replica.newBuilder().setNodeId(node).setDetail("awaiting readiness"));}
    public boolean contains(String node){return builder.getReplicasList().stream().anyMatch(r->r.getNodeId().equals(node));}
    public int size(){return builder.getReplicasCount();}
    public Deployment finish(){
        if(!original.getReplicasList().stream().map(Replica::getNodeId).toList().equals(builder.getReplicasList().stream().map(Replica::getNodeId).toList()))
            builder.setGeneration(original.getGeneration()+1).setRevision(UUID.randomUUID().toString());
        return builder.build();
    }
    public void report(String node,boolean ready,String detail,long timestamp){for(int i=0;i<builder.getReplicasCount();i++)if(builder.getReplicas(i).getNodeId().equals(node))
        builder.setReplicas(i,builder.getReplicas(i).toBuilder().setReady(ready).setDetail(detail).setReportedUnixMs(timestamp));}
}
