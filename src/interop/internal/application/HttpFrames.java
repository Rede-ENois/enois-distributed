package internal.application;

import application.protocol.*;
import com.google.protobuf.ByteString;
import com.sun.net.httpserver.HttpExchange;
import java.io.*;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Set;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.Flow;
import java.net.http.HttpResponse.BodySubscriber;
import java.net.http.HttpResponse.BodySubscribers;

/** Bounded, buffered HTTP transport for M2. Streaming/WebSockets are deferred. */
public final class HttpFrames {
    public static final int MAX_BODY = 1024 * 1024;
    private static final Set<String> REQUEST_HEADERS = Set.of("authorization", "content-type", "accept", "if-match", "if-none-match", "x-request-id");
    private static final Set<String> RESPONSE_HEADERS = Set.of("content-type", "etag", "cache-control", "x-request-id");
    private HttpFrames() {}
    public static byte[] read(InputStream stream) throws IOException {
        byte[] bytes = stream.readNBytes(MAX_BODY + 1);
        if (bytes.length > MAX_BODY) throw new IllegalArgumentException("HTTP body exceeds 1 MiB");
        return bytes;
    }
    public static HttpRequest request(HttpExchange exchange, String path) throws IOException {
        if (path.length() > 8192) throw new IllegalArgumentException("HTTP path exceeds 8192 characters");
        var result = HttpRequest.newBuilder().setMethod(exchange.getRequestMethod()).setPath(path).setBody(ByteString.copyFrom(read(exchange.getRequestBody())));
        exchange.getRequestHeaders().forEach((name, values) -> {
            if (REQUEST_HEADERS.contains(name.toLowerCase(java.util.Locale.ROOT))) for (String value : values) result.addHeaders(Header.newBuilder().setName(name).setValue(value));
        });
        return result.build();
    }
    public static HttpResponse response(int status, String message) {
        return HttpResponse.newBuilder().setStatus(status).addHeaders(Header.newBuilder().setName("content-type").setValue("text/plain; charset=utf-8"))
            .setBody(ByteString.copyFromUtf8(message)).build();
    }
    public static void send(HttpExchange exchange, HttpResponse response) throws IOException {
        if (response.getStatus() < 200 || response.getStatus() > 599 || response.getBody().size() > MAX_BODY) {
            response = response(502, "invalid backend response\n");
        }
        for (var header : response.getHeadersList()) if (RESPONSE_HEADERS.contains(header.getName().toLowerCase(java.util.Locale.ROOT))) exchange.getResponseHeaders().add(header.getName(), header.getValue());
        boolean noBody = exchange.getRequestMethod().equals("HEAD") || response.getStatus() == 204 || response.getStatus() == 304;
        exchange.sendResponseHeaders(response.getStatus(), noBody || response.getBody().isEmpty() ? -1 : response.getBody().size());
        if (!noBody) response.getBody().writeTo(exchange.getResponseBody());
    }
    // Bound response allocation before the body subscriber receives each chunk.
    private static final class LimitedBody implements BodySubscriber<byte[]> {
        private final BodySubscriber<byte[]> delegate = BodySubscribers.ofByteArray();
        private Flow.Subscription subscription;
        private int size;
        public CompletionStage<byte[]> getBody() { return delegate.getBody(); }
        public void onSubscribe(Flow.Subscription value) { subscription = value; delegate.onSubscribe(value); }
        public void onNext(List<ByteBuffer> buffers) {
            for (var buffer : buffers) {
                if (buffer.remaining() > MAX_BODY-size) {
                    subscription.cancel(); delegate.onError(new IOException("backend body exceeds limit")); return;
                }
                size += buffer.remaining();
            }
            delegate.onNext(buffers);
        }
        public void onError(Throwable error) { delegate.onError(error); }
        public void onComplete() { delegate.onComplete(); }
    }
    public static void serverLimits() {
        // Set before creating a JDK HTTP server. Request admission is also bounded
        // by a semaphore at the gateway; these cap slow header/body connections.
        System.setProperty("sun.net.httpserver.maxReqTime", "10");
        System.setProperty("sun.net.httpserver.maxRspTime", "10");
        System.setProperty("sun.net.httpserver.maxReqHeaders", "64");
        System.setProperty("sun.net.httpserver.maxReqHeaderSize", "16384");
        System.setProperty("sun.net.httpserver.maxConnections", "256");
    }
    public static HttpClient client() { return HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).followRedirects(HttpClient.Redirect.NEVER).build(); }
    public static URI base(String value) {
        var uri = URI.create(value);
        if (!("http".equals(uri.getScheme()) || "https".equals(uri.getScheme())) || uri.getHost() == null || uri.getPort() < 1 || uri.getPort() > 65535
            || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
            || !(uri.getRawPath().isEmpty() || uri.getRawPath().equals("/"))) throw new IllegalArgumentException("APP001: backend/data endpoint must be http(s)://host:port");
        return URI.create(value.endsWith("/") ? value.substring(0, value.length()-1) : value);
    }
    public static HttpResponse forward(HttpClient client, URI base, HttpRequest request, long deadline) { return forward(client,base,request,deadline,REQUEST_HEADERS); }
    public static HttpResponse dataForward(HttpClient client, URI base, HttpRequest request, long deadline) { return forward(client,base,request,deadline,Set.of("authorization","content-type","accept","if-match","x-enois-user-authorization","range")); }
    private static HttpResponse forward(HttpClient client, URI base, HttpRequest request, long deadline, Set<String> allowed) {
        try {
            String path = request.getPath();
            if (!path.startsWith("/") || path.startsWith("//") || path.contains("#") || request.getBody().size() > MAX_BODY) return response(400, "invalid forwarded request\n");
            if (!Set.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS").contains(request.getMethod())) return response(405, "method not supported\n");
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) return response(504, "request deadline exceeded\n");
            var builder = java.net.http.HttpRequest.newBuilder(URI.create(base.toString() + path))
                .timeout(Duration.ofMillis(Math.min(5000, remaining)))
                .method(request.getMethod(), java.net.http.HttpRequest.BodyPublishers.ofByteArray(request.getBody().toByteArray()));
            for (var h : request.getHeadersList()) if (allowed.contains(h.getName().toLowerCase(java.util.Locale.ROOT))) builder.header(h.getName(), h.getValue());
            var pending = client.sendAsync(builder.build(), info -> new LimitedBody());
            java.net.http.HttpResponse<byte[]> result;
            try { result = pending.get(Math.min(5000, remaining), TimeUnit.MILLISECONDS); }
            finally { if (!pending.isDone()) pending.cancel(true); }
            var reply = HttpResponse.newBuilder().setStatus(result.statusCode()).setBody(ByteString.copyFrom(result.body()));
            result.headers().map().forEach((name, values) -> {
                if (RESPONSE_HEADERS.contains(name)) for (String value : values) reply.addHeaders(Header.newBuilder().setName(name).setValue(value));
            });
            return reply.build();
        } catch (InterruptedException e) { Thread.currentThread().interrupt(); return response(502, "backend request interrupted\n"); }
        catch (Exception e) { return response(502, "backend unavailable or invalid response\n"); }
    }
    public static boolean ready(HttpClient client, URI base, String version) {
        var health = forward(client, base, HttpRequest.newBuilder().setMethod("GET").setPath("/healthz").build(), System.currentTimeMillis()+1000);
        var actual = forward(client, base, HttpRequest.newBuilder().setMethod("GET").setPath("/version").build(), System.currentTimeMillis()+1000);
        return health.getStatus() == 200 && actual.getStatus() == 200 && actual.getBody().toStringUtf8().trim().equals(version);
    }
}
