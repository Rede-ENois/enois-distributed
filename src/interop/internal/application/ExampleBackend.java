package internal.application;

import application.protocol.*;
import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.net.http.HttpClient;
import java.util.concurrent.*;

/** Replaceable M2 example artifact, embedded on a worker only after assignment. */
public final class ExampleBackend implements AutoCloseable {
    public static final String VERSION = "1.0.0";
    private final HttpServer server;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final HttpClient client = HttpFrames.client();
    private final internal.data_access.DataClient access = new internal.data_access.DataClient();
    private volatile String token;
    public ExampleBackend(String app, String dataEndpoint, String token) {
        this.token=token;
        HttpFrames.serverLimits();
        URI data = HttpFrames.base(dataEndpoint);
        AppCodec.validate(app, VERSION);
        try { server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8); }
        catch (java.io.IOException e) { client.close(); executor.close(); throw new IllegalStateException("APP002: cannot start example backend", e); }
        server.setExecutor(executor);
        server.createContext("/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getRawPath();
                HttpResponse response;
                if (path.equals("/version")) response = HttpFrames.response(200, VERSION+"\n");
                else if (path.equals("/healthz")) {
                    var dependency = access.call(dataEndpoint,app,this.token,"GET","/ready",new byte[0]);
                    response = HttpFrames.response(dependency.getStatus() == 200 ? 200 : 503, dependency.getStatus() == 200 ? "ready\n" : "data service unavailable\n");
                } else if (path.matches("/(records|posts|jobs)/[A-Za-z0-9._-]{1,128}(/cancel)?") || path.equals("/jobs") || path.matches("/media/quarantine/[A-Za-z0-9._-]{1,128}")) {
                    try { response = access.backend(dataEndpoint,app,this.token,HttpFrames.request(exchange, path+(exchange.getRequestURI().getRawQuery()==null?"":"?"+exchange.getRequestURI().getRawQuery()))); }
                    catch (IllegalArgumentException e) { response = HttpFrames.response(413, "request too large\n"); }
                } else response = HttpFrames.response(404, "example routes: /healthz, /version, /records/KEY\n");
                HttpFrames.send(exchange, response);
            }
        });
        server.start();
    }
    public void token(String token){this.token=token;}
    public String endpoint() { return "http://127.0.0.1:"+server.getAddress().getPort(); }
    public void close() { server.stop(0); executor.shutdownNow(); client.close(); access.close(); }
}
