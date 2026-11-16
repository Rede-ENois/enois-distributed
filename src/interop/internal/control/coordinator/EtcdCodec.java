package internal.control.coordinator;

import box.etcd.protocol.*;
import com.google.protobuf.*;
import java.util.ArrayList;

/** Wire encoding and immutable views; cluster policy lives in the Kof coordinator. */
public final class EtcdCodec {
    private EtcdCodec() {}
    static <T extends MessageLite> T decode(Parser<T> parser, byte[] bytes) {
        try { return parser.parseFrom(bytes); }
        catch (InvalidProtocolBufferException error) { throw new IllegalArgumentException("CLUSTER002: malformed etcd response", error); }
    }
    public static byte[] range(String key) { return RangeRequest.newBuilder().setKey(ByteString.copyFromUtf8(key)).build().toByteArray(); }
    public static byte[] put(String key, byte[] value) {
        return PutRequest.newBuilder().setKey(ByteString.copyFromUtf8(key)).setValue(ByteString.copyFrom(value)).build().toByteArray();
    }
    public static byte[] value(byte[] range) {
        var result = decode(RangeResponse.parser(), range);
        return result.getKvsCount() == 0 ? new byte[0] : result.getKvs(0).getValue().toByteArray();
    }
    public static long revision(byte[] range) {
        var result = decode(RangeResponse.parser(), range);
        return result.getKvsCount() == 0 ? 0 : result.getKvs(0).getModRevision();
    }
    public static byte[] comparePut(String key, long revision, byte[] value) {
        var compare = Compare.newBuilder().setKey(ByteString.copyFromUtf8(key)).setTarget(Compare.CompareTarget.MOD)
                .setResult(Compare.CompareResult.EQUAL).setModRevision(revision);
        return TxnRequest.newBuilder().addCompare(compare).addSuccess(RequestOp.newBuilder()
                .setRequestPut(decode(PutRequest.parser(), put(key, value)))).build().toByteArray();
    }
    public static boolean succeeded(byte[] bytes) { return decode(TxnResponse.parser(), bytes).getSucceeded(); }
    public static String responseCluster(byte[] bytes) { return Long.toUnsignedString(decode(HeaderResponse.parser(), bytes).getHeader().getClusterId(), 16); }
    public static byte[] list() { return MemberListRequest.newBuilder().setLinearizable(true).build().toByteArray(); }
    public static byte[] add(String peer) { return MemberAddRequest.newBuilder().addPeerURLs(peer).setIsLearner(true).build().toByteArray(); }
    public static byte[] promote(String memberId) { return MemberPromoteRequest.newBuilder().setID(Long.parseUnsignedLong(memberId, 16)).build().toByteArray(); }
    public static Member member(byte[] bytes, String peer) {
        for (var member : decode(MemberListResponse.parser(), bytes).getMembersList()) {
            if (member.getPeerURLsList().contains(peer)) return member;
        }
        return null;
    }
    public static String memberId(Member member) { return Long.toUnsignedString(member.getID(), 16); }
    public static String clusterId(byte[] members) { return Long.toUnsignedString(decode(MemberListResponse.parser(), members).getHeader().getClusterId(), 16); }
    public static String statusCluster(byte[] status) { return Long.toUnsignedString(decode(StatusResponse.parser(), status).getHeader().getClusterId(), 16); }
    public static String statusMember(byte[] status) { return Long.toUnsignedString(decode(StatusResponse.parser(), status).getHeader().getMemberId(), 16); }
    public static boolean statusReady(byte[] status) { return decode(StatusResponse.parser(), status).getLeader() != 0; }
    public static boolean statusLearner(byte[] status) { return decode(StatusResponse.parser(), status).getIsLearner(); }
    public static String initialCluster(byte[] members, String nodeId, String peer) {
        var entries = new ArrayList<String>();
        for (var member : decode(MemberListResponse.parser(), members).getMembersList()) {
            String name = member.getPeerURLsList().contains(peer) ? nodeId : member.getName();
            if (name.isEmpty() || member.getPeerURLsCount() != 1) {
                throw new IllegalStateException("CLUSTER002: unexpected unnamed or multi-address etcd member; reconcile membership first");
            }
            entries.add(name + "=" + member.getPeerURLs(0));
        }
        return String.join(",", entries);
    }
}
