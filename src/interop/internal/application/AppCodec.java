package internal.application;

import application.protocol.*;
import com.google.protobuf.InvalidProtocolBufferException;
import java.util.*;

/** Protobuf boundary; deployment policy lives in the Kof controller. */
public final class AppCodec {
    private AppCodec() {}
    public static DeployRequest deploy(byte[] bytes) { try { return DeployRequest.parseFrom(bytes); } catch (InvalidProtocolBufferException e) { throw invalid(); } }
    public static AdminRequest admin(byte[] bytes) { try { return AdminRequest.parseFrom(bytes); } catch (InvalidProtocolBufferException e) { throw invalid(); } }
    public static UndeployRequest undeploy(byte[] bytes) { try { return UndeployRequest.parseFrom(bytes); } catch (InvalidProtocolBufferException e) { throw invalid(); } }
    public static AssignmentRequest worker(byte[] bytes) { try { return AssignmentRequest.parseFrom(bytes); } catch (InvalidProtocolBufferException e) { throw invalid(); } }
    public static ReadinessReport report(byte[] bytes) { try { return ReadinessReport.parseFrom(bytes); } catch (InvalidProtocolBufferException e) { throw invalid(); } }
    public static Deployment deployment(byte[] bytes) { try { return Deployment.parseFrom(bytes); } catch (InvalidProtocolBufferException e) { throw invalid(); } }
    public static Assignment assignment(byte[] bytes) { try { return Assignment.parseFrom(bytes); } catch (InvalidProtocolBufferException e) { throw invalid(); } }
    private static IllegalArgumentException invalid() { return new IllegalArgumentException("APP001: invalid application message"); }
    public static void validate(String app, String version) {
        if (!app.matches("[a-z][a-z0-9-]{0,62}") || !version.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")) throw invalid();
    }
    public static byte[] create(DeployRequest request) {
        var result = Deployment.newBuilder().setAppId(request.getAppId()).setVersion(request.getVersion()).setRevision(UUID.randomUUID().toString());
        for (String node : request.getWorkersList()) result.addReplicas(Replica.newBuilder().setNodeId(node).setDetail("awaiting worker readiness"));
        return result.build().toByteArray();
    }
    public static boolean targets(byte[] deployment, String node) { return deployment(deployment).getReplicasList().stream().anyMatch(r -> r.getNodeId().equals(node)); }
    public static boolean same(byte[] bytes, DeployRequest request) {
        var d = deployment(bytes);
        return d.getVersion().equals(request.getVersion()) && new HashSet<>(d.getReplicasList().stream().map(Replica::getNodeId).toList()).equals(new HashSet<>(request.getWorkersList()));
    }
    public static byte[] ready(byte[] bytes, ReadinessReport report) {
        var result = deployment(bytes).toBuilder().clearReplicas();
        for (var replica : deployment(bytes).getReplicasList()) result.addReplicas(replica.getNodeId().equals(report.getNodeId())
            ? replica.toBuilder().setReady(report.getReady()).setDetail(report.getDetail()).setReportedUnixMs(System.currentTimeMillis()).build() : replica);
        return result.build().toByteArray();
    }
    public static byte[] assigned(byte[] bytes, String endpoint, String token) {
        var d = deployment(bytes);
        return Assignment.newBuilder().setAppId(d.getAppId()).setVersion(d.getVersion()).setRevision(d.getRevision()).setGatewayEndpoint(endpoint).setTunnelToken(token).build().toByteArray();
    }
    public static byte[] deployRequest(String token, String app, String version, String nodes) {
        return DeployRequest.newBuilder().setAdminToken(token).setAppId(app).setVersion(version).addAllWorkers(List.of(nodes.split(",", -1))).build().toByteArray();
    }
    public static byte[] listRequest(String token) { return AdminRequest.newBuilder().setAdminToken(token).build().toByteArray(); }
    public static byte[] undeployRequest(String token, String app) { return UndeployRequest.newBuilder().setAdminToken(token).setAppId(app).build().toByteArray(); }
    public static byte[] workerRequest(String node, String session) { return AssignmentRequest.newBuilder().setNodeId(node).setSessionId(session).build().toByteArray(); }
    public static byte[] readiness(String node, String session, String revision, boolean ready, String detail) {
        return ReadinessReport.newBuilder().setNodeId(node).setSessionId(session).setRevision(revision).setReady(ready).setDetail(detail).build().toByteArray();
    }
    public static String text(byte[] bytes) { try { return Deployments.parseFrom(bytes).toString(); } catch (InvalidProtocolBufferException e) { throw invalid(); } }
    public static String deploymentText(byte[] bytes) { return deployment(bytes).toString(); }
    private final Deployments.Builder list = Deployments.newBuilder();
    public static AppCodec listing() { return new AppCodec(); }
    public void add(byte[] bytes) { list.addDeployments(deployment(bytes)); }
    public byte[] bytes() { return list.build().toByteArray(); }
}
