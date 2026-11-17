package internal.control.coordinator;

import box.etcd.protocol.*;
import com.google.protobuf.ByteString;
import control.protocol.ControlClusterState;
import internal.security.Tokens;
import io.grpc.*;
import io.grpc.protobuf.ProtoUtils;
import io.grpc.stub.ServerCalls;
import java.util.concurrent.TimeUnit;

/** Native etcd Range/Txn/member-list fixture for CP approval, with revision checks. */
public final class ClusterApprovalFixture implements AutoCloseable {
    private static final ByteString KEY = ByteString.copyFromUtf8("/enois/cluster/state");
    private final String admin = Tokens.generate();
    private final Server server;
    private ControlClusterState state;
    private long revision = 1;
    private int writes;
    private ClusterApprovalFixture(int ownerPhase) throws Exception {
        var owner = ClusterCodec.record("cp-01", "http://172.16.3.55:50051", "http://172.16.3.55:2379",
                "http://172.16.3.55:2380", "1", ownerPhase, "", 0);
        state = ControlClusterState.parseFrom(ClusterCodec.bootstrap("approval-test", "1", Tokens.hash(admin), owner));
        var kv = ServerServiceDefinition.builder("etcdserverpb.KV")
                .addMethod(method("etcdserverpb.KV/Range", RangeRequest.getDefaultInstance(), RangeResponse.getDefaultInstance()),
                        ServerCalls.asyncUnaryCall((RangeRequest request, io.grpc.stub.StreamObserver<RangeResponse> reply) -> {
                            synchronized (this) {
                                var result = RangeResponse.newBuilder().setHeader(header());
                                if (request.getKey().equals(KEY)) result.addKvs(KeyValue.newBuilder().setKey(KEY)
                                        .setModRevision(revision).setValue(state.toByteString()));
                                reply.onNext(result.build()); reply.onCompleted();
                            }
                        }))
                .addMethod(method("etcdserverpb.KV/Txn", TxnRequest.getDefaultInstance(), TxnResponse.getDefaultInstance()),
                        ServerCalls.asyncUnaryCall((TxnRequest request, io.grpc.stub.StreamObserver<TxnResponse> reply) -> {
                            synchronized (this) {
                                try {
                                    boolean matched = request.getCompareCount() == 1 && request.getSuccessCount() == 1
                                            && request.getCompare(0).getKey().equals(KEY)
                                            && request.getCompare(0).getModRevision() == revision
                                            && request.getSuccess(0).getRequestPut().getKey().equals(KEY);
                                    if (matched) {
                                        state = ControlClusterState.parseFrom(request.getSuccess(0).getRequestPut().getValue());
                                        revision++; writes++;
                                    }
                                    reply.onNext(TxnResponse.newBuilder().setHeader(header()).setSucceeded(matched).build());
                                    reply.onCompleted();
                                } catch (Exception error) { reply.onError(Status.INVALID_ARGUMENT.asRuntimeException()); }
                            }
                        })).build();
        var members = ServerServiceDefinition.builder("etcdserverpb.Cluster")
                .addMethod(method("etcdserverpb.Cluster/MemberList", MemberListRequest.getDefaultInstance(), MemberListResponse.getDefaultInstance()),
                        ServerCalls.asyncUnaryCall((MemberListRequest request, io.grpc.stub.StreamObserver<MemberListResponse> reply) -> {
                            synchronized (this) {
                                reply.onNext(MemberListResponse.newBuilder().setHeader(header()).addMembers(Member.newBuilder()
                                        .setID(1).setName("cp-01").addPeerURLs("http://172.16.3.55:2380")
                                        .addClientURLs("http://172.16.3.55:2379")).build());
                                reply.onCompleted();
                            }
                        })).build();
        server = Grpc.newServerBuilderForPort(0, InsecureServerCredentials.create()).addService(kv).addService(members).build().start();
    }
    private ResponseHeader header() { return ResponseHeader.newBuilder().setClusterId(1).setMemberId(1).setRevision(revision).build(); }
    private static <Q extends com.google.protobuf.Message, S extends com.google.protobuf.Message>
    MethodDescriptor<Q, S> method(String name, Q request, S response) {
        return MethodDescriptor.<Q, S>newBuilder().setType(MethodDescriptor.MethodType.UNARY).setFullMethodName(name)
                .setRequestMarshaller(ProtoUtils.marshaller(request)).setResponseMarshaller(ProtoUtils.marshaller(response)).build();
    }
    public static ClusterApprovalFixture start(int ownerPhase) throws Exception { return new ClusterApprovalFixture(ownerPhase); }
    public int port() { return server.getPort(); }
    public String adminToken() { return admin; }
    public synchronized int writes() { return writes; }
    public synchronized int nodes() { return state.getNodesCount(); }
    public void close() throws Exception { server.shutdownNow(); if (!server.awaitTermination(5, TimeUnit.SECONDS)) throw new IllegalStateException("cluster approval fixture did not stop"); }
}
