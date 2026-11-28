package internal.gateway;

import application.protocol.*;
import com.google.protobuf.ByteString;
import engine.grpc.RawGrpc;
import internal.application.*;
import io.grpc.*;
import io.grpc.stub.ClientCalls;
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Independent HTTP/gRPC clients exercise the real Kof router through listeners. */
public final class GatewayProbe implements AutoCloseable {
    private final int httpPort;
    private final ManagedChannel channel;
    private final HttpClient client = HttpFrames.client();
    private final LeaseSigner signer;
    private ExecutorService closingPool;
    private Future<java.net.http.HttpResponse<byte[]>> closingHTTP;
    private Future<Status> closingPoll;
    private final byte[] deployment = AppCodec.create(AppCodec.deploy(AppCodec.deployRequest("admin", "demo", "1.0.0", "a,b")));
    public GatewayProbe(int httpPort, int tunnelPort, String file) {
        this.httpPort = httpPort; signer = new LeaseSigner(file);
        channel = Grpc.newChannelBuilderForAddress("127.0.0.1", tunnelPort, InsecureChannelCredentials.create()).build();
    }
    private String token(String node, String session) { return signer.issue(deployment, node, session, 30000); }
    private String other(String node) {
        var d = AppCodec.create(AppCodec.deploy(AppCodec.deployRequest("admin", "other", "2.0.0", node)));
        return signer.issue(d,node,"other-session",30000);
    }
    private TunnelTask call(TunnelExchange request) {
        return call(request, 2);
    }
    private TunnelTask call(TunnelExchange request, int timeoutSeconds) {
        byte[] reply = ClientCalls.blockingUnaryCall(channel, RawGrpc.unaryMethod("enois.application.v1.WorkerTunnel/Exchange"),
            CallOptions.DEFAULT.withDeadlineAfter(timeoutSeconds, TimeUnit.SECONDS), request.toByteArray());
        try { return TunnelTask.parseFrom(reply); } catch (Exception e) { throw new AssertionError(e); }
    }
    private static TunnelExchange poll(String token) { return TunnelExchange.newBuilder().setToken(token).setReady(true).build(); }
    private static TunnelExchange complete(String token, String id, HttpResponse response) { return poll(token).toBuilder().setCompletedId(id).setResponse(response).build(); }
    private void code(int expected, TunnelExchange request) {
        try { call(request); throw new AssertionError("expected gRPC "+expected); }
        catch (StatusRuntimeException error) { check(error.getStatus().getCode().value()==expected,"wrong status: "+error.getStatus()); }
    }
    private java.net.http.HttpResponse<byte[]> http(String path, String method, byte[] body, Map<String,String> headers) throws Exception {
        var request = java.net.http.HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+httpPort+path)).timeout(Duration.ofSeconds(7))
            .method(method, java.net.http.HttpRequest.BodyPublishers.ofByteArray(body));
        headers.forEach(request::header);
        return client.send(request.build(), java.net.http.HttpResponse.BodyHandlers.ofByteArray());
    }
    private java.net.http.HttpResponse<byte[]> get(String path) throws Exception { return http(path,"GET",new byte[0],Map.of()); }
    private TunnelTask take(String token) {
        for (int i=0;i<20;i++) { var task=call(poll(token)); if (!task.getRequestId().isEmpty()) return task; }
        throw new AssertionError("queued request was not delivered");
    }
    private static void check(boolean ok,String message) { if (!ok) throw new AssertionError(message); }

    private final class Peer implements AutoCloseable {
        final String token;
        final AtomicBoolean running = new AtomicBoolean(true);
        final Thread thread;
        Peer(String token) {
            this.token=token;
            thread=Thread.ofPlatform().start(() -> {
                var next=poll(token);
                while(running.get()) {
                    try {
                        var task=call(next); next=poll(token);
                        if (!task.getRequestId().isEmpty()) {
                            // The gateway must replace forged route metadata with its own selection.
                            var response=HttpResponse.newBuilder().setStatus(200).setBody(task.getRequest().toByteString())
                                .addHeaders(Header.newBuilder().setName("content-type").setValue("application/x-protobuf"))
                                .addHeaders(Header.newBuilder().setName("Retry-After").setValue("3"))
                                .addHeaders(Header.newBuilder().setName("Vary").setValue("Accept"))
                                .addHeaders(Header.newBuilder().setName("Vary").setValue("Origin"))
                                .addHeaders(Header.newBuilder().setName("Access-Control-Allow-Origin").setValue("https://frontend.invalid"))
                                .addHeaders(Header.newBuilder().setName("Set-Cookie").setValue("one=sample; Secure; HttpOnly"))
                                .addHeaders(Header.newBuilder().setName("Set-Cookie").setValue("two=sample; Secure; HttpOnly"))
                                .addHeaders(Header.newBuilder().setName("X-Enois-Worker").setValue("forged")).build();
                            next=complete(token,task.getRequestId(),response);
                        }
                    } catch (RuntimeException e) { if (running.get()) throw e; }
                }
            });
        }
        public void close() throws Exception {
            running.set(false); thread.interrupt(); thread.join(2000);
            check(!thread.isAlive(),"peer did not stop");
            call(TunnelExchange.newBuilder().setToken(token).setReady(false).build());
        }
    }
    public boolean routing() throws Exception {
        check(get("/apps/demo/posts").statusCode()==503,"unregistered worker eligible");
        check(get("/missing").statusCode()==404,"unknown route");
        check(http("/apps/demo/posts","TRACE",new byte[0],Map.of()).statusCode()==405,"unsupported method");
        check(get("/apps/demo//bad").statusCode()==400,"double slash forwarded");
        code(16,poll("invalid"));
        try {
            ClientCalls.blockingUnaryCall(channel, RawGrpc.unaryMethod("enois.application.v1.WorkerTunnel/Exchange"),
                CallOptions.DEFAULT.withDeadlineAfter(2,TimeUnit.SECONDS), new byte[]{10,5,120});
            throw new AssertionError("malformed protobuf accepted");
        } catch (StatusRuntimeException e) { check(e.getStatus().getCode().value()==3,"malformed status lost"); }
        String cToken=other("c"); call(poll(cToken));
        try (var a=new Peer(token("a","session-a")); var b=new Peer(token("b","session-b")); var c=new Peer(cToken)) {
            Set<String> seen=new HashSet<>();
            long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
            while(seen.size()<2 && System.nanoTime()<until) {
                var response=get("/apps/demo/posts?cursor=a%2Fb");
                if(response.statusCode()==503) { Thread.sleep(10); continue; }
                check(response.statusCode()==200,"request failed");
                var frame=HttpRequest.parseFrom(response.body());
                check(frame.getPath().equals("/posts?cursor=a%2Fb"),"path/query not preserved");
                seen.add(response.headers().firstValue("x-enois-worker").orElse(""));
                // Traffic to another app must not advance demo's round-robin order.
                check(get("/apps/other/posts").statusCode()==200,"other app not routed");
                check(response.headers().firstValue("x-enois-version").orElse("").equals("1.0.0"),"wrong version");
            }
            check(seen.equals(Set.of("a","b")),"round robin failed: "+seen);
            var response = http("/apps/demo/posts", "POST", "opaque body".getBytes(), Map.of(
                "Authorization", "Bearer test",
                "Content-Type", "text/plain",
                "X-Request-ID", "request-1",
                "Idempotency-Key", "command-1",
                "If-Unmodified-Since", "Thu, 01 Jan 1970 00:00:00 GMT",
                "X-Forwarded-Host", "ignored.invalid"
            ));
            var frame=HttpRequest.parseFrom(response.body());
            check(frame.getMethod().equals("POST") && frame.getBody().toStringUtf8().equals("opaque body"),"method/body changed");
            check(frame.getHeadersList().stream().anyMatch(h->h.getName().equalsIgnoreCase("Authorization") && h.getValue().equals("Bearer test")),"authorization lost");
            check(frame.getHeadersList().stream().anyMatch(h -> h.getName().equalsIgnoreCase("Idempotency-Key")
                && h.getValue().equals("command-1")), "idempotency key lost");
            check(frame.getHeadersList().stream().anyMatch(h -> h.getName().equalsIgnoreCase("If-Unmodified-Since")
                && h.getValue().equals("Thu, 01 Jan 1970 00:00:00 GMT")), "conditional request header lost");
            check(frame.getHeadersList().stream().noneMatch(h -> h.getName().equalsIgnoreCase("X-Forwarded-Host")),
                "untrusted proxy header forwarded");
            check(response.headers().firstValue("Retry-After").orElse("").equals("3"), "Retry-After lost");
            check(new HashSet<>(response.headers().allValues("Vary")).equals(Set.of("Accept", "Origin")), "Vary values lost");
            check(get("/apps/unknown/posts").statusCode()==503,"app scope ignored");
        }
        if ("true".equals(System.getenv("GATEWAY_JAVA_FRONTEND"))) {
            var target = AppCodec.create(AppCodec.deploy(AppCodec.deployRequest("admin", "enois-backend", "0.1.0", "java")));
            String credential = signer.issue(target, "java", "session-java", 30000);
            call(poll(credential));
            try (var replica = new Peer(credential)) {
                var headers = Map.of("Cookie", "session=example", "Origin", "https://frontend.invalid");
                var frontend = http("/api/v1/feed/posts/public-id?cursor=a%2Fb", "GET", new byte[0], headers);
                check(frontend.statusCode() == 200, "frontend route did not reach the Java replica");
                var frame = HttpRequest.parseFrom(frontend.body());
                check(frame.getPath().equals("/feed/posts/public-id?cursor=a%2Fb"), "frontend rewrite changed the route");
                check(frame.getHeadersList().stream().anyMatch(h -> h.getName().equalsIgnoreCase("Cookie")), "frontend cookie lost");
                check(frontend.headers().firstValue("Access-Control-Allow-Origin").isPresent(), "frontend CORS header lost");
                check(frontend.headers().allValues("Set-Cookie").size() == 2, "frontend cookie occurrences merged or lost");
                var publication = http("/api/feed/posts", "POST", "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    Map.of("Cookie", "session=example", "X-CSRF-Protection", "1", "Idempotency-Key", "post-1"));
                check(publication.statusCode() == 200, "publication did not reach the Java replica");
                var postFrame = HttpRequest.parseFrom(publication.body());
                check(postFrame.getPath().equals("/feed/posts") && postFrame.getMethod().equals("POST"),
                    "publication rewrite changed the route");
                check(postFrame.getHeadersList().stream().anyMatch(h -> h.getName().equalsIgnoreCase("X-CSRF-Protection")
                    && h.getValue().equals("1")), "publication CSRF header lost");
                check(get("/api/feed/posts").statusCode() == 405, "unsupported publication verb accepted");
                var generic = http("/apps/enois-backend/feed/posts/public-id", "GET", new byte[0], headers);
                check(generic.statusCode() == 404, "generic route reached the Java replica");
                check(generic.headers().firstValue("Access-Control-Allow-Origin").isEmpty(), "CORS crossed generic ingress");
                check(generic.headers().allValues("Set-Cookie").isEmpty(), "Set-Cookie crossed generic ingress");
                check(get("/api/readyz").statusCode() == 404, "private readiness route exposed through frontend ingress");
            }
        }
        return true;
    }
    public boolean capacity() throws Exception {
        String a=token("a","a-session"),b=other("b");
        call(poll(a)); call(poll(b));
        try(var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            var first=pool.submit(()->get("/apps/demo/one")); var taskA=take(a);
            check(get("/apps/demo/two").statusCode()==503,"per-worker pending limit ignored");
            var second=pool.submit(()->get("/apps/other/one")); var taskB=take(b);
            check(get("/apps/demo/three").statusCode()==503,"global admission ignored");
            check(get("/healthz").statusCode()==200,"overload broke process liveness");
            code(8,poll(token("c","c-session")));
            call(complete(a,taskA.getRequestId(),HttpFrames.response(200,"one")));
            call(complete(b,taskB.getRequestId(),HttpFrames.response(200,"two")));
            check(first.get(2,TimeUnit.SECONDS).statusCode()==200 && second.get(2,TimeUnit.SECONDS).statusCode()==200,"pending responses lost");
            // Oversized input must release the admission slot before subsequent work.
            check(http("/apps/demo/large","PUT",new byte[HttpFrames.MAX_BODY+1],Map.of()).statusCode()==413,"body bound ignored");
            var next=pool.submit(()->get("/apps/demo/after")); var task=take(a);
            call(complete(a,task.getRequestId(),HttpFrames.response(200,"after")));
            check(next.get(2,TimeUnit.SECONDS).statusCode()==200,"admission capacity leaked");
        }
        return true;
    }
    public boolean fencing() throws Exception {
        String old=token("a","old"); call(poll(old));
        try(var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            var prior=pool.submit(()->get("/apps/demo/prior")); var priorTask=take(old);
            Thread.sleep(2); String current=token("a","new"); call(poll(current));
            check(prior.get(2,TimeUnit.SECONDS).statusCode()==502,"replacement did not wake old request");
            code(10,complete(old,priorTask.getRequestId(),HttpFrames.response(200,"stale")));
            var next=pool.submit(()->get("/apps/demo/current")); var task=take(current);
            call(complete(current,priorTask.getRequestId(),HttpFrames.response(200,"wrong-id")));
            check(!next.isDone(),"old completion matched another request");
            call(complete(current,task.getRequestId(),HttpFrames.response(200,"current")));
            check(new String(next.get(2,TimeUnit.SECONDS).body()).equals("current"),"current result lost");
            // A shorter replacement lease must not erase the old lease's fence.
            Thread.sleep(2); String shortToken=signer.issue(deployment,"a","short-new-session",150);
            call(poll(shortToken)); Thread.sleep(175);
            code(10,poll(current));
            check(get("/apps/demo/retired").statusCode()==503,"old session revived after newer lease expired");
        }
        return true;
    }
    public boolean deadlineAndValidation() throws Exception {
        String a=token("a","session"); call(poll(a));
        try(var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            var pending=pool.submit(()->get("/apps/demo/slow")); var task=take(a);
            code(3,complete(a,task.getRequestId(),HttpResponse.newBuilder().setStatus(0).build()));
            code(3,complete(a,task.getRequestId(),HttpResponse.newBuilder().setStatus(200).setBody(ByteString.copyFrom(new byte[HttpFrames.MAX_BODY+1])).build()));
            code(3,complete(a,task.getRequestId(),HttpResponse.newBuilder().setStatus(200).addHeaders(Header.newBuilder().setName("content-type").setValue("text/plain\r\ninjected: yes")).build()));
            check(pending.get(2,TimeUnit.SECONDS).statusCode()==504,"deadline not enforced");
            call(complete(a,task.getRequestId(),HttpFrames.response(200,"late")));
            var next=pool.submit(()->get("/apps/demo/next")); var fresh=take(a);
            check(!fresh.getRequestId().equals(task.getRequestId()),"timed-out work replayed");
            call(complete(a,fresh.getRequestId(),HttpFrames.response(200,"fresh")));
            check(new String(next.get(2,TimeUnit.SECONDS).body()).equals("fresh"),"late response corrupted new work");
        }
        return true;
    }
    public boolean withdrawal() throws Exception {
        String a=token("a","session"); call(poll(a));
        try(var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            var outstanding=pool.submit(()->call(poll(a)));
            Thread.sleep(75); code(10,poll(a));
            call(TunnelExchange.newBuilder().setToken(a).setReady(false).build());
            check(outstanding.get(1,TimeUnit.SECONDS).getRequestId().isEmpty(),"withdrawal did not wake poll");
            check(get("/apps/demo/withdrawn").statusCode()==503,"withdrawn worker routed");
        }
        return true;
    }
    public boolean idleAndExpiry() throws Exception {
        String a=token("a","session"); call(poll(a)); Thread.sleep(250);
        check(get("/apps/demo/idle").statusCode()==503,"idle worker eligible");
        String shortToken=signer.issue(deployment,"b","short-session",150);
        call(poll(shortToken)); Thread.sleep(200); code(16,poll(shortToken));
        check(get("/apps/demo/expired").statusCode()==503,"expired lease eligible");
        return true;
    }
    public static int freePort() throws Exception { try(var socket=new java.net.ServerSocket(0)) { return socket.getLocalPort(); } }
    public static boolean startupFailure(Object candidate, boolean tunnelConflict, int freedPort) throws Exception {
        // Java test sources compile before Kof; reflection crosses only that build boundary.
        try { candidate.getClass().getMethod("start").invoke(candidate); throw new AssertionError("occupied tunnel port accepted"); }
        catch (java.lang.reflect.InvocationTargetException e) {
            check(tunnelConflict ? e.getCause() instanceof java.io.IOException : e.getCause() instanceof IllegalStateException,
                "unexpected startup failure: "+e.getCause());
        }
        try(var socket=new java.net.ServerSocket()) {
            socket.setReuseAddress(true); socket.bind(new java.net.InetSocketAddress("127.0.0.1",freedPort));
        }
        try { candidate.getClass().getMethod("start").invoke(candidate); throw new AssertionError("failed gateway restarted"); }
        catch (java.lang.reflect.InvocationTargetException e) { check(e.getCause().getMessage().startsWith("GATEWAY002:"),"failed state not retained"); }
        return true;
    }
    public void beginShutdown() throws Exception {
        String worker = token("a", "session-a");
        closingPool = Executors.newVirtualThreadPerTaskExecutor();
        var firstPoll = closingPool.submit(() -> call(poll(worker), 10));
        closingHTTP = closingPool.submit(() -> {
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            do {
                var response = get("/apps/demo/inflight");
                if (response.statusCode() != 503) return response;
                Thread.sleep(10);
            } while (System.nanoTime() < until);
            throw new AssertionError("worker did not admit the HTTP request before shutdown");
        });
        check(!firstPoll.get(3, TimeUnit.SECONDS).getRequestId().isEmpty(), "first poll did not dispatch work");

        var marker = closingPool.submit(() -> get("/apps/demo/marker"));
        var task = take(worker);
        closingPoll = closingPool.submit(() -> {
            try {
                call(complete(worker, task.getRequestId(), HttpFrames.response(200, "poll accepted")), 10);
                return Status.OK;
            } catch (StatusRuntimeException failure) {
                return failure.getStatus();
            }
        });
        // Completion proves this ready poll reached the router before shutdown starts.
        check(marker.get(2, TimeUnit.SECONDS).statusCode() == 200, "shutdown poll did not reach the gateway");
    }
    public boolean shutdownFinished() throws Exception {
        var status = closingPoll.get(1, TimeUnit.SECONDS);
        check(status.getCode() == Status.Code.UNAVAILABLE
                && "gateway stopping or poll interrupted".equals(status.getDescription()),
            "shutdown did not return the gateway's poll status: " + status);
        try { check(closingHTTP.get(1,TimeUnit.SECONDS).statusCode()==503,"shutdown HTTP response"); }
        catch (ExecutionException e) { check(e.getCause() instanceof java.io.IOException,"unexpected HTTP shutdown failure"); }
        return true;
    }
    public void close() throws Exception {
        if (closingPool!=null) { closingPool.shutdownNow(); check(closingPool.awaitTermination(2,TimeUnit.SECONDS),"shutdown clients did not stop"); }
        channel.shutdownNow(); check(channel.awaitTermination(2,TimeUnit.SECONDS),"channel did not stop"); client.close();
    }
}
