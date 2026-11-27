package internal.application;

import application.protocol.*;
import box.Endpoint;
import engine.grpc.RawGrpc;
import io.grpc.*;
import io.grpc.stub.ClientCalls;
import java.net.URI;
import java.net.http.HttpClient;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Owns a loopback example backend (or an operator backend) and an outbound tunnel. */
public final class WorkerApplication implements AutoCloseable {
    private final String mode, configuredBackend, dataEndpoint;
    private final HttpClient http;
    private final AtomicReference<Assignment> current = new AtomicReference<>(Assignment.getDefaultInstance());
    private final AtomicBoolean ready = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final JavaWorkload javaWorkload;
    private ExampleBackend example;
    private URI backend;
    private ManagedChannel channel;
    private Thread tunnel;
    private volatile String detail = "unassigned";
    public WorkerApplication(String mode, String configuredBackend, String dataEndpoint) {
        validateConfiguration(mode, configuredBackend, dataEndpoint);
        this.mode = mode; this.configuredBackend = configuredBackend; this.dataEndpoint = dataEndpoint;
        http = mode.equals("java")
            ? HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(1))
                .followRedirects(HttpClient.Redirect.NEVER)
                .sslContext(JavaReplicaTls.create(JavaReplicaTls.configuredPin())).build()
            : HttpFrames.client();
        try {
            javaWorkload = mode.equals("java") ? new JavaWorkload() : null;
        } catch (java.io.IOException failure) {
            http.close();
            throw new IllegalArgumentException("APP001: cannot initialize private Java replica context", failure);
        }
    }
    public static void validateConfiguration(String mode, String configuredBackend, String dataEndpoint) {
        if (!mode.equals("example") && !mode.equals("http") && !mode.equals("java")) {
            throw new IllegalArgumentException("APP001: WORKER_APP_MODE must be example, http or java");
        }
        if (mode.equals("example") && !dataEndpoint.isEmpty()) HttpFrames.base(dataEndpoint);
        if (mode.equals("java")) {
            JavaWorkload.validateConfiguration();
            JavaReplicaTls.configuredPin();
            if (!HttpFrames.base(configuredBackend).getScheme().equals("https")) {
                throw new IllegalArgumentException("APP001: Java replica endpoint requires HTTPS");
            }
        }
        if (!mode.equals("example")) {
            var endpoint = new Endpoint(configuredBackend);
            if (!endpoint.host().equals("127.0.0.1") && !endpoint.host().equals("localhost") && !endpoint.host().equals("[::1]"))
                throw new IllegalArgumentException("APP001: WORKER_BACKEND_ENDPOINT must be loopback");
        }
    }
    // Single owner: the assignment loop. Tunnel reads only immutable/atomic values.
    public void assign(byte[] bytes) {
        Assignment next = AppCodec.assignment(bytes);
        Assignment old = current.get();
        if (closed.get()) return;
        if (!next.getRevision().isEmpty() && next.getRevision().equals(old.getRevision()) &&
                next.getGeneration() == old.getGeneration() && next.getAppId().equals(old.getAppId()) &&
                next.getVersion().equals(old.getVersion()) && next.getGatewayEndpoint().equals(old.getGatewayEndpoint()) &&
                next.getDataEndpoint().equals(old.getDataEndpoint()) && next.getArtifactSha256().equals(old.getArtifactSha256())) {
            try {
                if (javaWorkload != null) javaWorkload.assign(next);
                current.set(next);
                if (example != null) example.token(next.getDataToken());
            } catch (java.io.IOException | RuntimeException failure) {
                stopAssignment();
                detail = "Java workload context rejected";
            }
            return;
        }
        stopAssignment();
        if (next.getRevision().isEmpty()) return;
        try {
            AppCodec.validate(next.getAppId(), next.getVersion());
            internal.runtime.Artifacts.verify(next.getArtifactSha256());
            if(next.getDataToken().isEmpty() || next.getDataEndpoint().isEmpty())throw new IllegalArgumentException("missing trusted data assignment");
            if (mode.equals("example")) {
                if (!next.getVersion().equals(ExampleBackend.VERSION)) throw new IllegalArgumentException("unsupported example version; use 1.0.0");
                example = new ExampleBackend(next.getAppId(), next.getDataEndpoint(), next.getDataToken());
                backend = HttpFrames.base(example.endpoint());
            } else backend = HttpFrames.base(configuredBackend);
            var endpoint = new Endpoint(next.getGatewayEndpoint());
            ChannelCredentials credentials = endpoint.tls() ? TlsChannelCredentials.create() : InsecureChannelCredentials.create();
            channel = Grpc.newChannelBuilderForAddress(endpoint.host(), endpoint.port(), credentials).maxInboundMessageSize(2*HttpFrames.MAX_BODY).build();
            if (javaWorkload != null) javaWorkload.assign(next);
            current.set(next);
            tunnel = Thread.ofPlatform().name("enois-application-tunnel").start(this::tunnelLoop);
            detail = "awaiting backend health and version";
        } catch (java.io.IOException | RuntimeException e) { stopAssignment(); detail = e.getMessage() != null && e.getMessage().startsWith("unsupported") ? e.getMessage() : "backend configuration failed; check local application settings"; }
    }
    public boolean probe() {
        boolean result = backend != null && (javaWorkload == null
            ? HttpFrames.ready(http, backend, current.get().getVersion())
            : javaWorkload.assigned() && HttpFrames.javaReady(http, backend, current.get().getVersion()));
        ready.set(result);
        if (!current.get().getRevision().isEmpty()) detail = result ? "backend ready" : "backend health/version check failed";
        return result;
    }
    public String detail() { return detail; }
    private void tunnelLoop() {
        String completed = ""; HttpResponse response = null;
        while (!closed.get() && !Thread.currentThread().isInterrupted()) {
            try {
                Assignment assignment = current.get();
                var exchange = TunnelExchange.newBuilder().setToken(assignment.getTunnelToken()).setReady(ready.get());
                if (!completed.isEmpty()) exchange.setCompletedId(completed).setResponse(response);
                byte[] bytes = ClientCalls.blockingUnaryCall(channel, RawGrpc.unaryMethod("enois.application.v1.WorkerTunnel/Exchange"),
                    CallOptions.DEFAULT.withDeadlineAfter(2000, TimeUnit.MILLISECONDS), exchange.build().toByteArray());
                completed = ""; response = null;
                var task = TunnelTask.parseFrom(bytes);
                if (!task.getRequestId().isEmpty()) {
                    completed = task.getRequestId();
                    response = javaWorkload == null
                        ? HttpFrames.forward(http, backend, task.getRequest(), task.getDeadlineUnixMs())
                        : HttpFrames.forwardJava(http, backend, signIngress(task.getRequest()), task.getDeadlineUnixMs());
                } else if (!ready.get()) Thread.sleep(200);
            } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            catch (Exception e) {
                // Lost acknowledgement is safe: the gateway correlates IDs and never replays work.
                if (Thread.currentThread().isInterrupted()) break;
                try { Thread.sleep(250); } catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); break; }
            }
        }
    }

    private HttpRequest signIngress(HttpRequest request) {
        String path = request.getPath();
        int query = path.indexOf('?');
        if (query >= 0) path = path.substring(0, query);
        String method = request.getMethod();
        boolean authWrite = method.equals("POST") && path.startsWith("/auth/");
        boolean signupRead = (method.equals("GET") || method.equals("HEAD"))
            && (path.equals("/auth/config") || path.equals("/auth/signup-challenge"));
        if (!authWrite && !signupRead) return request;
        var ip = request.getHeadersList().stream()
            .filter(header -> header.getName().equalsIgnoreCase("X-Enois-Client-IP"))
            .findFirst();
        String grant = current.get().getDataToken();
        if (ip.isEmpty() || grant.isEmpty()) return request;
        try {
            var mac = javax.crypto.Mac.getInstance("HmacSHA256");
            var utf8 = java.nio.charset.StandardCharsets.UTF_8;
            mac.init(new javax.crypto.spec.SecretKeySpec(grant.getBytes(utf8), "HmacSHA256"));
            var proof = java.util.HexFormat.of().formatHex(mac.doFinal(("j6-ingress\n" + ip.get().getValue()).getBytes(utf8)));
            return request.toBuilder().addHeaders(Header.newBuilder().setName("X-Enois-Ingress-Proof").setValue(proof)).build();
        } catch (java.security.GeneralSecurityException failure) {
            throw new IllegalStateException("Cannot authenticate Java ingress context", failure);
        }
    }
    private void stopAssignment() {
        ready.set(false);
        if (javaWorkload != null) javaWorkload.withdraw();
        if (channel != null) {
            try {
                ClientCalls.blockingUnaryCall(channel, RawGrpc.unaryMethod("enois.application.v1.WorkerTunnel/Exchange"),
                    CallOptions.DEFAULT.withDeadlineAfter(300, TimeUnit.MILLISECONDS),
                    TunnelExchange.newBuilder().setToken(current.get().getTunnelToken()).setReady(false).build().toByteArray());
            } catch (RuntimeException ignored) { /* Idle expiry also withdraws disconnected tunnels. */ }
            channel.shutdownNow();
        }
        if (tunnel != null) {
            tunnel.interrupt();
            try { tunnel.join(3000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        if (example != null) example.close();
        channel = null; tunnel = null; example = null; backend = null;
        current.set(Assignment.getDefaultInstance()); detail = "unassigned";
    }
    public void close() {
        if (closed.compareAndSet(false, true)) {
            stopAssignment();
            if (javaWorkload != null) javaWorkload.close();
            http.close();
        }
    }
}
