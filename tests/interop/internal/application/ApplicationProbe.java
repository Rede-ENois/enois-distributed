package internal.application;

import application.protocol.*;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.concurrent.*;

public final class ApplicationProbe {
    private ApplicationProbe() {}
    public static String keyFile() throws Exception {
        Path file = Files.createTempFile(Path.of("target"), "application-key-", ".key", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.writeString(file, "test-only-"+java.util.UUID.randomUUID()); return file.toString();
    }
    public static boolean leases() throws Exception {
        String file = keyFile(); var signer = new LeaseSigner(file);
        internal.runtime.Artifacts.verify(internal.runtime.Artifacts.digest());
        try { internal.runtime.Artifacts.verify("0".repeat(64)); return false; } catch(IllegalArgumentException expected) {}
        byte[] d = AppCodec.create(AppCodec.deploy(AppCodec.deployRequest("admin", "demo", "1.0.0", "worker-a")));
        String token = signer.issue(d, "worker-a", "session-a", 30000);
        var lease = signer.verify(token);
        if (!lease.getAppId().equals("demo") || !lease.getNodeId().equals("worker-a") || !lease.getSessionId().equals("session-a")) return false;
        for (String bad : new String[]{"", token+"x", "x"+token, signer.issue(d, "worker-a", "session-a", -1), signer.issue(d,"worker-a","session-a",300001)}) {
            try { signer.verify(bad); return false; } catch (IllegalArgumentException expected) {}
        }
        Files.setPosixFilePermissions(Path.of(file), PosixFilePermissions.fromString("rw-r--r--"));
        try { new LeaseSigner(file); return false; } catch (IllegalArgumentException expected) {}
        return true;
    }
    public static boolean httpLimits() throws Exception {
        var server = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 8);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor(); var client = HttpFrames.client()) {
            server.setExecutor(executor);
            server.createContext("/", exchange -> {
                try (exchange) {
                    String path = exchange.getRequestURI().getPath();
                    if (path.equals("/slow")) {
                        // Headers arrive immediately; the body must still have a deadline.
                        exchange.sendResponseHeaders(200, 4);
                        try { Thread.sleep(2000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                        try { exchange.getResponseBody().write(new byte[4]); } catch (java.io.IOException ignored) {}
                    } else if (path.equals("/large")) {
                        byte[] body = new byte[HttpFrames.MAX_BODY+1];
                        exchange.sendResponseHeaders(200, body.length);
                        try { exchange.getResponseBody().write(body); } catch (java.io.IOException ignored) {}
                    } else if (path.equals("/rest-headers")) {
                        var headers = exchange.getRequestHeaders();
                        boolean present = "command-1".equals(headers.getFirst("Idempotency-Key"))
                            && "Thu, 01 Jan 1970 00:00:00 GMT".equals(headers.getFirst("If-Modified-Since"));
                        exchange.getResponseHeaders().add("Content-Disposition", "attachment; filename=example.txt");
                        exchange.getResponseHeaders().add("Last-Modified", "Thu, 01 Jan 1970 00:00:00 GMT");
                        exchange.getResponseHeaders().add("Retry-After", "3");
                        exchange.sendResponseHeaders(present ? 429 : 400, -1);
                    } else {
                        byte[] body = (path.equals("/version") ? "2.3.4" : "ready").getBytes(java.nio.charset.StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(200, body.length); exchange.getResponseBody().write(body);
                    }
                }
            });
            server.start();
            URI base = URI.create("http://127.0.0.1:"+server.getAddress().getPort());
            if (!HttpFrames.ready(client, base, "2.3.4") || HttpFrames.ready(client, base, "different")) return false;
            long start = System.nanoTime();
            var slow = HttpFrames.forward(client, base, application.protocol.HttpRequest.newBuilder().setMethod("GET").setPath("/slow").build(), System.currentTimeMillis()+150);
            if (slow.getStatus() != 502 || System.nanoTime()-start > TimeUnit.SECONDS.toNanos(1)) return false;
            var large = HttpFrames.forward(client, base, application.protocol.HttpRequest.newBuilder().setMethod("GET").setPath("/large").build(), System.currentTimeMillis()+3000);
            if (large.getStatus() != 502 || large.getBody().size() > 1024) return false;
            var escaped = HttpFrames.forward(client, base, application.protocol.HttpRequest.newBuilder().setMethod("GET").setPath("//other-host/path").build(), System.currentTimeMillis()+1000);
            if (escaped.getStatus() != 400) return false;
            var restRequest = application.protocol.HttpRequest.newBuilder().setMethod("GET").setPath("/rest-headers")
                .addHeaders(Header.newBuilder().setName("Idempotency-Key").setValue("command-1"))
                .addHeaders(Header.newBuilder().setName("If-Modified-Since").setValue("Thu, 01 Jan 1970 00:00:00 GMT"))
                .build();
            var restReply = HttpFrames.forward(client, base, restRequest, System.currentTimeMillis() + 1000);
            if (restReply.getStatus() != 429 || !restReply.getHeadersList().stream()
                    .map(Header::getName).collect(java.util.stream.Collectors.toSet())
                    .containsAll(java.util.Set.of("content-disposition", "last-modified", "retry-after"))) return false;
            var dataReply = HttpFrames.dataForward(client, base, restRequest, System.currentTimeMillis() + 1000);
            if (dataReply.getStatus() != 400 || dataReply.getHeadersCount() != 0) return false;
            try { WorkerApplication.validateConfiguration("http", "http://10.0.0.1:9000", ""); return false; }
            catch (IllegalArgumentException expected) {}
            return true;
        } finally { server.stop(0); }
    }
}
