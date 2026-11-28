package internal.data_access;

import application.protocol.Header;
import application.protocol.HttpResponse;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import internal.application.HttpFrames;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

public final class DataHttpListener implements AutoCloseable {
    private static final Set<String> DATA_RESPONSE_HEADERS =
            Set.of("content-range", "accept-ranges", "x-enois-data-protocol");
    private final InetSocketAddress address;
    private final DataHttpHandler handler;
    private final SSLContext tls;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore admitted = new Semaphore(64);
    private HttpServer server;
    private boolean closed;

    public DataHttpListener(String host, int port, DataHttpHandler handler, String keyStore, String passwordFile) {
        HttpFrames.serverLimits();
        address = new InetSocketAddress(host, port);
        this.handler = handler;
        tls = keyStore.isEmpty() ? null : serverTls(keyStore, passwordFile);
    }

    private static SSLContext serverTls(String keyStore, String passwordFile) {
        char[] password = PrivateText.read(passwordFile).toCharArray();
        try {
            var path = Path.of(keyStore);
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                    || !Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS)
                        .equals(PosixFilePermissions.fromString("rw-------"))) {
                throw new IOException("invalid keystore permissions");
            }
            var identity = KeyStore.getInstance("PKCS12");
            try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                identity.load(input, password);
            }
            var managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            managers.init(identity, password);
            var context = SSLContext.getInstance("TLS");
            context.init(managers.getKeyManagers(), null, null);
            return context;
        } catch (IOException | GeneralSecurityException error) {
            throw new IllegalArgumentException("DATA_INPUT: cannot load the private Data Access TLS identity", error);
        } finally {
            Arrays.fill(password, '\0');
        }
    }

    public synchronized void start() {
        if (closed || server != null) throw new IllegalStateException("DATA_STATE: listener started/closed");
        try {
            if (tls == null) {
                server = HttpServer.create(address, 32);
            } else {
                var https = HttpsServer.create(address, 32);
                https.setHttpsConfigurator(new HttpsConfigurator(tls));
                server = https;
            }
            server.setExecutor(executor);
            server.createContext("/", this::serve);
            server.start();
        } catch (IOException error) {
            throw new IllegalStateException("DATA_STATE: cannot bind listener", error);
        }
    }

    private void serve(HttpExchange exchange) throws IOException {
        boolean slot = false;
        try (exchange) {
            slot = admitted.tryAcquire();
            if (!slot) {
                HttpFrames.send(exchange, HttpFrames.response(503, "data API saturated\n"));
                return;
            }
            String path = exchange.getRequestURI().getRawPath();
            boolean logout = path.equals("/internal/data/v1/browser/logout");
            boolean refresh = path.equals("/internal/data/v1/browser/refresh");
            boolean login = path.equals("/internal/data/v1/browser/login") || path.equals("/internal/data/v1/browser/verify");
            boolean emailVerify = path.equals("/internal/data/v1/browser/email/verify");
            boolean emailResend = path.equals("/internal/data/v1/browser/email/resend");
            boolean signup = path.equals("/internal/data/v1/browser/signup");
            boolean signupChallenge = path.equals("/internal/data/v1/browser/signup-challenge");
            boolean publish = path.equals("/internal/data/v1/posts");
            boolean post = publish || path.startsWith("/internal/data/v1/posts/");
            boolean feed = path.equals("/internal/data/v1/feed") || path.equals("/internal/data/v1/feed/seen");
            boolean notifications = path.equals("/internal/data/v1/notifications")
                    || path.startsWith("/internal/data/v1/notifications/");
            boolean conversations = path.equals("/internal/data/v1/conversations")
                    || path.startsWith("/internal/data/v1/conversations/");
            boolean accountSession = logout || refresh || path.equals("/internal/data/v1/session");
            if (exchange.getRequestURI().getRawQuery() != null) path += "?" + exchange.getRequestURI().getRawQuery();
            HttpResponse response;
            try {
                var request = HttpFrames.request(exchange, path).toBuilder();
                for (String name : Set.of("Range", "X-Enois-User-Authorization")) {
                    for (String value : exchange.getRequestHeaders().getOrDefault(name, List.of())) {
                        request.addHeaders(Header.newBuilder().setName(name).setValue(value));
                    }
                }
                if (accountSession || signup || signupChallenge || post || feed || notifications || conversations) {
                    copySingleHeader(exchange, request, "X-Session-Token");
                    if (logout || refresh) copySingleHeader(exchange, request, "X-Enois-Refresh-Token");
                    if (logout || signup || publish || ((notifications || conversations) && exchange.getRequestMethod().equals("POST"))) {
                        copySingleHeader(exchange, request, "Idempotency-Key");
                    }
                }
                if (login || signup || signupChallenge) {
                    copySingleHeader(exchange, request, "X-Enois-Client-IP");
                    copySingleHeader(exchange, request, "X-Device-Fingerprint");
                }
                if (emailResend) copySingleHeader(exchange, request, "X-Enois-Client-IP");
                response = HttpResponse.parseFrom(handler.handle(request.build().toByteArray()));
            } catch (IllegalArgumentException error) {
                response = HttpFrames.response(413, "invalid or oversized data request\n");
            } catch (Exception error) {
                response = HttpFrames.response(500, "data API internal failure\n");
            }
            for (var header : response.getHeadersList()) {
                var name = header.getName().toLowerCase(Locale.ROOT);
                if (DATA_RESPONSE_HEADERS.contains(name)
                        || ((refresh || login || emailVerify || emailResend || signup || signupChallenge || publish)
                            && name.equals("retry-after"))) {
                    exchange.getResponseHeaders().set(header.getName(), header.getValue());
                } else if ((logout || refresh || login || emailVerify) && name.equals("set-cookie")) {
                    exchange.getResponseHeaders().add(header.getName(), header.getValue());
                }
            }
            HttpFrames.send(exchange, response);
        } finally {
            if (slot) admitted.release();
        }
    }

    private static void copySingleHeader(HttpExchange exchange, application.protocol.HttpRequest.Builder target,
                                         String name) {
        var values = exchange.getRequestHeaders().getOrDefault(name, List.of());
        if (values.size() == 1) target.addHeaders(Header.newBuilder().setName(name).setValue(values.getFirst()));
    }

    public synchronized int port() { return server == null ? address.getPort() : server.getAddress().getPort(); }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        if (server != null) server.stop(0);
        executor.shutdownNow();
    }
}
