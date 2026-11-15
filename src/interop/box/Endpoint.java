package box;

import java.net.URI;

/** Parse an explicit http(s) endpoint without silently discarding URL components. */
public final class Endpoint {
    private final URI uri;
    public Endpoint(String text) {
        uri = URI.create(text);
        if (!("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))
                || uri.getHost() == null || uri.getPort() < 1 || uri.getPort() > 65535
                || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || !(uri.getRawPath().isEmpty() || "/".equals(uri.getRawPath()))) {
            throw new IllegalArgumentException("BOX001: endpoint must be http(s)://host:port");
        }
    }
    public String host() { return uri.getHost(); }
    public int port() { return uri.getPort(); }
    public boolean tls() { return "https".equals(uri.getScheme()); }
}
