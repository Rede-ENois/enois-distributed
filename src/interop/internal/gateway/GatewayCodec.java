package internal.gateway;

import application.protocol.*;
import com.google.protobuf.InvalidProtocolBufferException;
import internal.application.HttpFrames;

/** Message builders/parsers hidden from Kof's nested Java type limitation. */
public final class GatewayCodec {
    private GatewayCodec() {}
    public static HttpRequest request(byte[] bytes) {
        try { return HttpRequest.parseFrom(bytes); }
        catch (InvalidProtocolBufferException e) { throw new IllegalArgumentException("GATEWAY_INPUT: malformed HTTP frame", e); }
    }
    public static TunnelExchange exchange(byte[] bytes) {
        try { return TunnelExchange.parseFrom(bytes); }
        catch (InvalidProtocolBufferException e) { throw new IllegalArgumentException("GATEWAY_INPUT: malformed tunnel exchange", e); }
    }
    public static byte[] error(int status, String message) { return HttpFrames.response(status, message+"\n").toByteArray(); }
    public static byte[] routedRequest(HttpRequest request, String path) { return request.toBuilder().setPath(path).build().toByteArray(); }
    public static byte[] task(String id, byte[] request, long deadline) {
        return TunnelTask.newBuilder().setRequestId(id).setRequest(request(request)).setDeadlineUnixMs(deadline).build().toByteArray();
    }
    public static byte[] routedResponse(byte[] bytes, TunnelLease lease) {
        try {
            var response = HttpResponse.parseFrom(bytes);
            var result = response.toBuilder().clearHeaders();
            for (var header : response.getHeadersList()) {
                if (!header.getName().toLowerCase(java.util.Locale.ROOT).startsWith("x-enois-")) result.addHeaders(header);
            }
            return result.addHeaders(Header.newBuilder().setName("X-Enois-Worker").setValue(lease.getNodeId()))
                .addHeaders(Header.newBuilder().setName("X-Enois-App").setValue(lease.getAppId()))
                .addHeaders(Header.newBuilder().setName("X-Enois-Version").setValue(lease.getVersion())).build().toByteArray();
        } catch (InvalidProtocolBufferException e) { throw new IllegalStateException("GATEWAY_INTERNAL: invalid response frame", e); }
    }
    public static boolean validResponse(HttpResponse response) {
        if (response.getStatus()<200 || response.getStatus()>599 || response.getBody().size()>HttpFrames.MAX_BODY || response.getHeadersCount()>64) return false;
        int size = 0;
        for (var h : response.getHeadersList()) {
            size += h.getName().length()+h.getValue().length();
            if (size>16384 || !h.getName().matches("[!#$%&'*+.^_`|~0-9A-Za-z-]+")
                || h.getValue().chars().anyMatch(c -> c=='\r' || c=='\n' || c==0 || (c<32 && c!='\t') || c==127)) return false;
        }
        return true;
    }
}
