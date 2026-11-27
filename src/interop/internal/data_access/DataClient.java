package internal.data_access;
import application.protocol.*;
import com.google.protobuf.ByteString;
import internal.application.HttpFrames;
import java.net.http.HttpClient;
/** Bounded direct data transport. No persistence or execution policy. */
public final class DataClient implements AutoCloseable {
    private final HttpClient client=HttpFrames.client();
    public HttpResponse call(String endpoint,String app,String token,String method,String route,byte[] body){
        if(endpoint.isEmpty()||token.isEmpty())return HttpFrames.response(401,"no data grant\n");
        return HttpFrames.dataForward(client,HttpFrames.base(endpoint),HttpRequest.newBuilder().setMethod(method).setPath("/v1/apps/"+app+route)
            .setBody(ByteString.copyFrom(body)).addHeaders(Header.newBuilder().setName("authorization").setValue("Bearer "+token)).build(),System.currentTimeMillis()+2000);
    }
    public HttpResponse backend(String endpoint,String app,String token,HttpRequest request){
        var b=request.toBuilder().clearHeaders();
        for (var header : request.getHeadersList()) {
            if (header.getName().equalsIgnoreCase("authorization")) {
                b.addHeaders(Header.newBuilder().setName("X-Enois-User-Authorization").setValue(header.getValue()));
            } else if (header.getName().equalsIgnoreCase("content-type")) {
                b.addHeaders(header);
            }
        }
        b.addHeaders(Header.newBuilder().setName("authorization").setValue("Bearer "+token));
        b.setPath("/v1/apps/"+app+request.getPath());
        return HttpFrames.dataForward(client,HttpFrames.base(endpoint),b.build(),System.currentTimeMillis()+4000);
    }
    public void close(){client.close();}
}
