package internal.runtime;
import application.protocol.*;
import runtime.protocol.*;
public final class PlatformEditor {
    private final PlatformState.Builder state;
    public PlatformEditor(PlatformState initial){state=initial.toBuilder().setSchemaVersion(1);}
    public void grant(NodeGrant value){var all=state.getGrantsList().stream().filter(g->!g.getNodeId().equals(value.getNodeId())).toList();state.clearGrants().addAllGrants(all).addGrants(value);}
    public void deployment(Deployment value){var all=state.getDeploymentsList().stream().filter(d->!d.getAppId().equals(value.getAppId())).toList();state.clearDeployments().addAllDeployments(all).addDeployments(value);}
    public void remove(String app){var all=state.getDeploymentsList().stream().filter(d->!d.getAppId().equals(app)).toList();state.clearDeployments().addAllDeployments(all);}
    public void service(DataService value){var all=state.getDataServicesList().stream().filter(d->!d.getNodeId().equals(value.getNodeId())).toList();state.clearDataServices().addAllDataServices(all).addDataServices(value);}
    public void owner(String id,String node,String endpoint,long epoch,long expiry){state.setControllerId(id).setControllerNode(node).setControllerEndpoint(endpoint).setControllerEpoch(epoch).setControllerExpiresUnixMs(expiry);}
    public PlatformState state(){return state.build();}
    public byte[] bytes(){return state.build().toByteArray();}
}
