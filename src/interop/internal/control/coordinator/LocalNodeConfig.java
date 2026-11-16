package internal.control.coordinator;

import box.Endpoint;
import control.protocol.*;
import internal.security.Tokens;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;

/** Private, atomically replaced local restart journal and exclusive process lock. */
public final class LocalNodeConfig implements AutoCloseable {
    private final Path directory;
    private final FileChannel lockChannel;
    private final FileLock lock;
    private final Map<String, String> settings;
    private LocalControlPlaneState state;
    private String adminToken;
    private String etcdBinary;
    private boolean closed;

    public LocalNodeConfig(String mode) {
        this(mode, System.getenv());
    }
    LocalNodeConfig(String mode, Map<String, String> settings) {
        this.settings = Map.copyOf(settings);
        if (!Set.of("init", "join", "start").contains(mode)) throw new IllegalArgumentException("CLUSTER001: expected init, join, or start");
        String nodeId = env("CP_NODE_ID", "cp-01");
        directory = Path.of(env("CP_STATE_DIR", "var/enois-cp/" + nodeId)).toAbsolutePath().normalize();
        FileChannel channel = null;
        FileLock acquired = null;
        try {
            Files.createDirectories(directory);
            Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
            channel = FileChannel.open(directory.resolve("node.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            acquired = channel.tryLock();
            if (acquired == null) throw new IllegalStateException("CLUSTER002: another process owns CP_STATE_DIR");
            var journal = directory.resolve("node.pb");
            if (Files.exists(journal)) {
                state = LocalControlPlaneState.parseFrom(Files.readAllBytes(journal));
                validateSaved(mode, state, this.settings);
                if (!state.getComplete() && !state.getBootstrap() && settings.get("CP_JOIN_TOKEN") != null) {
                    requireJoinToken(settings.get("CP_JOIN_TOKEN"));
                    state = state.toBuilder().setJoinToken(settings.get("CP_JOIN_TOKEN")).build();
                }
                if (state.getDataInitialized() && !Files.isDirectory(directory.resolve("etcd/member/wal"))) {
                    throw new IllegalStateException("CLUSTER002: initialized etcd data is missing; restore it instead of recreating the cluster");
                }
            } else {
                if (mode.equals("start")) throw new IllegalStateException("CLUSTER002: no saved node; use init or join first");
                Path data = directory.resolve("etcd");
                if (Files.exists(data)) {
                    try (var contents = Files.list(data)) {
                        if (contents.findAny().isPresent()) throw new IllegalStateException("CLUSTER002: refusing unmanaged existing etcd data");
                    }
                }
                if (!nodeId.matches("[a-zA-Z0-9._-]{1,128}")) throw new IllegalArgumentException("CLUSTER001: invalid CP_NODE_ID");
                int publicPort = integer("CP_PORT", 50051, 1, 65535);
                String cp = ClusterCodec.endpoint(env("CP_ADVERTISE_ENDPOINT", "http://127.0.0.1:" + publicPort));
                if (new Endpoint(cp).port() != publicPort) throw new IllegalArgumentException("CLUSTER001: CP_PORT must match CP_ADVERTISE_ENDPOINT");
                String client = ClusterCodec.endpoint(env("ETCD_ENDPOINT", "http://127.0.0.1:2379"));
                String peer = ClusterCodec.endpoint(env("ETCD_PEER_ENDPOINT", "http://127.0.0.1:2380"));
                String listenClient = listen(env("ETCD_LISTEN_CLIENT_ENDPOINT", client));
                String listenPeer = listen(env("ETCD_LISTEN_PEER_ENDPOINT", peer));
                if (new Endpoint(client).port() != new Endpoint(listenClient).port()
                        || new Endpoint(peer).port() != new Endpoint(listenPeer).port()) {
                    throw new IllegalArgumentException("CLUSTER001: etcd advertised and listening ports must match");
                }
                int backend = integer("CP_BACKEND_PORT", 50052, 0, 65535);
                var ports = new HashSet<Integer>();
                for (int port : new int[]{publicPort, new Endpoint(client).port(), new Endpoint(peer).port(), backend}) {
                    if (port != 0 && !ports.add(port)) throw new IllegalArgumentException("CLUSTER001: node listeners require distinct ports");
                }
                boolean bootstrap = mode.equals("init");
                String token = bootstrap ? "" : env("CP_JOIN_TOKEN", "");
                if (!bootstrap) requireJoinToken(token);
                var builder = LocalControlPlaneState.newBuilder().setVersion(1).setNodeId(nodeId).setCpEndpoint(cp)
                        .setEtcdClientEndpoint(client).setEtcdPeerEndpoint(peer).setListenClientEndpoint(listenClient)
                        .setListenPeerEndpoint(listenPeer).setBackendPort(backend).setBootstrap(bootstrap).setJoinToken(token);
                if (bootstrap) {
                    String identity = UUID.randomUUID().toString();
                    builder.setClusterId(identity).setBootstrapToken(identity)
                            .setInitialCluster(nodeId + "=" + peer);
                }
                state = builder.build();
            }
            if (!state.getComplete() && !state.getBootstrap()) {
                String configured = env("CP_SEED_ENDPOINTS", env("CP_SEED_ENDPOINT", ""));
                if (!configured.isBlank()) {
                    var builder = state.toBuilder().clearSeedEndpoints();
                    for (String seed : configured.split(",")) builder.addSeedEndpoints(ClusterCodec.endpoint(seed.trim()));
                    state = builder.build();
                }
                if (state.getSeedEndpointsCount() == 0) throw new IllegalArgumentException("CLUSTER001: CP_SEED_ENDPOINT or CP_SEED_ENDPOINTS is required");
            }
            lockChannel = channel;
            lock = acquired;
            save();
        } catch (Exception error) {
            try { if (acquired != null) acquired.release(); } catch (IOException ignored) {}
            try { if (channel != null) channel.close(); } catch (IOException ignored) {}
            throw new IllegalStateException("CLUSTER002: cannot open node state: " + error.getMessage(), error);
        }
    }
    private String env(String name, String fallback) { return settings.getOrDefault(name, fallback); }
    private int integer(String name, int fallback, int min, int max) {
        int value = Integer.parseInt(env(name, Integer.toString(fallback)));
        if (value < min || value > max) throw new IllegalArgumentException("CLUSTER001: invalid " + name);
        return value;
    }
    static void validateSaved(String mode, LocalControlPlaneState state, Map<String, String> settings) {
        if (state.getVersion() != 1 || !state.getNodeId().matches("[a-zA-Z0-9._-]{1,128}")) {
            throw new IllegalStateException("CLUSTER002: invalid node journal");
        }
        if ((mode.equals("init") && !state.getBootstrap()) || (mode.equals("join") && state.getBootstrap())) {
            throw new IllegalArgumentException("CLUSTER001: mode conflicts with saved node identity; use start");
        }
        same(settings, "CP_NODE_ID", state.getNodeId());
        same(settings, "CP_ADVERTISE_ENDPOINT", state.getCpEndpoint());
        same(settings, "ETCD_ENDPOINT", state.getEtcdClientEndpoint());
        same(settings, "ETCD_PEER_ENDPOINT", state.getEtcdPeerEndpoint());
        same(settings, "ETCD_LISTEN_CLIENT_ENDPOINT", state.getListenClientEndpoint());
        same(settings, "ETCD_LISTEN_PEER_ENDPOINT", state.getListenPeerEndpoint());
        same(settings, "CP_PORT", Integer.toString(new Endpoint(state.getCpEndpoint()).port()));
        same(settings, "CP_BACKEND_PORT", Integer.toString(state.getBackendPort()));
    }
    private static void same(Map<String, String> settings, String name, String value) {
        String provided = settings.get(name);
        if (provided == null) return;
        if (name.endsWith("ENDPOINT")) {
            new Endpoint(provided);
            if (provided.endsWith("/")) provided = provided.substring(0, provided.length() - 1);
        }
        if (name.equals("CP_PORT") || name.equals("CP_BACKEND_PORT")) provided = Integer.toString(Integer.parseInt(provided));
        if (!provided.equals(value)) {
            throw new IllegalArgumentException("CLUSTER001: " + name + " conflicts with saved node state");
        }
    }
    private static void requireJoinToken(String token) {
        if (!Tokens.validShape(token)) throw new IllegalArgumentException("CLUSTER001: provide CP_JOIN_TOKEN issued by enoisctl register-cp");
    }
    private static String listen(String value) {
        if (new Endpoint(value).tls()) throw new IllegalArgumentException("CLUSTER001: managed etcd listeners currently require http");
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }
    private synchronized void save() {
        if (closed) throw new IllegalStateException("CLUSTER002: node state is closed");
        Path temporary = null;
        try {
            temporary = Files.createTempFile(directory, ".node-", ".tmp",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            Files.write(temporary, state.toByteArray());
            try (var channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) { channel.force(true); }
            Files.move(temporary, directory.resolve("node.pb"), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException error) { throw new IllegalStateException("CLUSTER002: cannot persist local node state", error); }
        finally { if (temporary != null) try { Files.deleteIfExists(temporary); } catch (IOException ignored) {} }
    }
    public synchronized void plan(ControlPlaneJoinPlan plan) {
        if (!plan.getCpEndpoint().equals(cp()) || !plan.getEtcdClientEndpoint().equals(client()) || !plan.getEtcdPeerEndpoint().equals(peer())) {
            throw new IllegalStateException("CLUSTER002: CP approval does not match this node's advertised endpoints");
        }
        if ((!clusterId().isEmpty() && !clusterId().equals(plan.getClusterId()))
                || (!memberId().isEmpty() && !memberId().equals(plan.getMemberId()))) {
            throw new IllegalStateException("CLUSTER002: join plan conflicts with saved cluster/member identity");
        }
        var seeds = new LinkedHashSet<>(state.getSeedEndpointsList());
        seeds.addAll(plan.getSeedEndpointsList());
        state = state.toBuilder().setClusterId(plan.getClusterId()).setEtcdClusterId(plan.getEtcdClusterId())
                .setBootstrapToken(plan.getClusterId()).setMemberId(plan.getMemberId()).setInitialCluster(plan.getInitialCluster())
                .clearSeedEndpoints().addAllSeedEndpoints(seeds).build();
        save();
    }
    public synchronized void observed(String cluster, String member) {
        if (cluster.equals("0") || member.equals("0")) throw new IllegalStateException("CLUSTER002: etcd returned an empty identity");
        if ((!etcdId().isEmpty() && !etcdId().equals(cluster)) || (!memberId().isEmpty() && !memberId().equals(member))) {
            throw new IllegalStateException("CLUSTER002: local etcd identity differs from the recorded cluster/member");
        }
        state = state.toBuilder().setEtcdClusterId(cluster).setMemberId(member).setDataInitialized(true).build();
        save();
    }
    public synchronized void completed() { state = state.toBuilder().setComplete(true).clearJoinToken().build(); save(); }
    public synchronized String adminToken() {
        if (adminToken == null) adminToken = AdminCredentials.load(directory, settings.get("CP_ADMIN_TOKEN"),
                bootstrap() && etcdId().isEmpty());
        return adminToken;
    }
    public String adminTokenPath() { return directory.resolve("admin.token").toString(); }
    public synchronized void prepareEtcd() {
        if (etcdBinary == null) etcdBinary = EtcdInstaller.prepare(directory, settings.get("ETCD_BIN"));
    }
    public String etcdBinary() { return etcdBinary; }
    public Path directory() { return directory; }
    public String nodeId() { return state.getNodeId(); }
    public String cp() { return state.getCpEndpoint(); }
    public String client() { return state.getEtcdClientEndpoint(); }
    public String localClient() {
        var listen = new Endpoint(state.getListenClientEndpoint());
        if (listen.host().equals("0.0.0.0")) return "http://127.0.0.1:" + listen.port();
        if (listen.host().equals("[::]") || listen.host().equals("::")) return "http://[::1]:" + listen.port();
        return state.getListenClientEndpoint();
    }
    public String listenClient() { return state.getListenClientEndpoint(); }
    public String listenPeer() { return state.getListenPeerEndpoint(); }
    public String peer() { return state.getEtcdPeerEndpoint(); }
    public String clusterId() { return state.getClusterId(); }
    public String etcdId() { return state.getEtcdClusterId(); }
    public String memberId() { return state.getMemberId(); }
    public String token() { return state.getJoinToken(); }
    public String[] seeds() { return state.getSeedEndpointsList().toArray(String[]::new); }
    public int port() { return new Endpoint(cp()).port(); }
    public int backendPort() { return state.getBackendPort(); }
    public boolean bootstrap() { return state.getBootstrap(); }
    public boolean complete() { return state.getComplete(); }
    public boolean hasPlan() { return !state.getInitialCluster().isEmpty(); }
    public String logPath() { return directory.resolve("etcd.log").toString(); }
    public String[] etcdCommand() {
        if (etcdBinary == null) throw new IllegalStateException("CLUSTER004: provision etcd before starting the node");
        return new String[]{etcdBinary, "--name", nodeId(), "--data-dir", directory.resolve("etcd").toString(),
                "--listen-client-urls", state.getListenClientEndpoint(), "--advertise-client-urls", client(),
                "--listen-peer-urls", state.getListenPeerEndpoint(), "--initial-advertise-peer-urls", peer(),
                "--initial-cluster", state.getInitialCluster(), "--initial-cluster-state", bootstrap() ? "new" : "existing",
                "--initial-cluster-token", state.getBootstrapToken(), "--strict-reconfig-check=true"};
    }
    public synchronized void close() {
        if (closed) return;
        closed = true;
        try { lock.release(); lockChannel.close(); } catch (IOException error) { throw new IllegalStateException("CLUSTER002: cannot release node lock", error); }
    }
}
