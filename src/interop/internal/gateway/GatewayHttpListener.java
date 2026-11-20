package internal.gateway;

import application.protocol.HttpResponse;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import internal.application.HttpFrames;
import java.net.InetSocketAddress;
import java.util.Set;
import java.util.concurrent.*;

/** JDK socket/body boundary. Routing, admission and tunnel state belong to Kof. */
public final class GatewayHttpListener implements AutoCloseable {
    private static final Set<String> ROUTE_HEADERS = Set.of("x-enois-worker", "x-enois-app", "x-enois-version");
    private final InetSocketAddress address;
    private final GatewayHttpHandler handler;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private HttpServer server;
    private boolean closed;
    public GatewayHttpListener(String host, int port, GatewayHttpHandler handler) {
        HttpFrames.serverLimits();
        address = new InetSocketAddress(host, port); this.handler = handler;
        // No socket is bound until start. JDK stop before start cannot be used
        // to release a constructor-bound listener on a failed sibling startup.
    }
    public synchronized void start() {
        if (closed || server != null) throw new IllegalStateException("GATEWAY002: listener already started or closed");
        try { server = HttpServer.create(address, 64); }
        catch (java.io.IOException e) { throw new IllegalStateException("GATEWAY001: cannot bind HTTP listener", e); }
        server.setExecutor(executor);
        server.createContext("/", this::serve);
        server.start();
    }
    private void serve(HttpExchange exchange) throws java.io.IOException {
        String path = exchange.getRequestURI().getRawPath();
        if (exchange.getRequestURI().getRawQuery() != null) path += "?"+exchange.getRequestURI().getRawQuery();
        boolean admitted = false;
        try (exchange) {
            admitted = handler.acquire(path);
            if (!admitted) { HttpFrames.send(exchange, HttpFrames.response(503, "gateway capacity reached or stopping\n")); return; }
            boolean frontend = handler.frontend(path);
            byte[] request;
            try { request = HttpFrames.gatewayRequest(exchange, path, frontend).toByteArray(); }
            catch (IllegalArgumentException e) { HttpFrames.send(exchange, HttpFrames.response(413, "request exceeds gateway limits\n")); return; }
            HttpResponse response;
            try { response = HttpResponse.parseFrom(handler.handle(request)); }
            catch (RuntimeException | com.google.protobuf.InvalidProtocolBufferException e) { response = HttpFrames.response(500, "gateway internal failure\n"); }
            for (var header : response.getHeadersList()) {
                if (ROUTE_HEADERS.contains(header.getName().toLowerCase(java.util.Locale.ROOT))) exchange.getResponseHeaders().set(header.getName(), header.getValue());
            }
            HttpFrames.sendGateway(exchange, response, frontend);
        } finally { if (admitted) handler.release(path); }
    }
    public synchronized int port() { return server == null ? address.getPort() : server.getAddress().getPort(); }
    public synchronized void close() {
        if (!closed) { closed = true; if (server != null) server.stop(0); executor.shutdownNow(); }
    }
}
