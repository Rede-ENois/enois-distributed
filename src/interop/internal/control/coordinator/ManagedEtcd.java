package internal.control.coordinator;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.HashSet;
import java.util.concurrent.TimeUnit;
import java.net.BindException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import box.Endpoint;

/** Owns one etcd process, adopting an exact-command orphan after CP SIGKILL. */
public final class ManagedEtcd implements AutoCloseable {
    private final LocalNodeConfig config;
    private ProcessHandle process;
    private boolean closed;
    public ManagedEtcd(LocalNodeConfig config) { this.config = config; }
    public synchronized boolean alive() { return process != null && process.isAlive(); }
    public synchronized void start() {
        if (closed) throw new IllegalStateException("CLUSTER002: etcd supervisor is closed");
        if (alive()) return;
        String[] command = config.etcdCommand();
        if (!config.hasPlan()) throw new IllegalStateException("CLUSTER002: persist an etcd join plan before starting the process");
        var expected = Arrays.asList(command).subList(1, command.length);
        try (var processes = ProcessHandle.allProcesses()) {
            var matches = processes.filter(p -> p.isAlive() && p.info().arguments()
                    .map(args -> Arrays.asList(args).equals(expected)).orElse(false)).toList();
            if (matches.size() > 1) throw new IllegalStateException("CLUSTER002: multiple etcd processes claim this data directory");
            if (matches.size() == 1) { process = matches.get(0); return; }
        }
        try {
            // Refuse occupied endpoints before a child can be confused with an
            // unrelated, already-running etcd during bootstrap readiness checks.
            checkPorts();
            Path log = Path.of(config.logPath());
            if (!Files.exists(log)) Files.createFile(log, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            var builder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()));
            builder.environment().keySet().removeIf(name -> name.startsWith("ETCD_") || name.equals("CP_ADMIN_TOKEN")
                    || name.equals("CP_JOIN_TOKEN") || name.equals("WORKER_TOKEN"));
            process = builder.start().toHandle();
        } catch (BindException error) {
            throw new IllegalStateException("CLUSTER002: etcd listener is already occupied; refusing an unrelated process", error);
        } catch (IOException error) { throw new IllegalStateException("CLUSTER002: cannot start etcd; check ETCD_BIN and the node log", error); }
    }
    public void verifyAvailable() {
        String[] command = config.etcdCommand();
        var expected = Arrays.asList(command).subList(1, command.length);
        try (var processes = ProcessHandle.allProcesses()) {
            if (processes.anyMatch(p -> p.isAlive() && p.info().arguments().map(args -> Arrays.asList(args).equals(expected)).orElse(false))) return;
        }
        try { checkPorts(); }
        catch (IOException error) { throw new IllegalStateException("CLUSTER002: etcd listeners are occupied or cannot be bound; an unrelated etcd service is never overwritten", error); }
    }
    private void checkPorts() throws IOException {
        try (var client = new ServerSocket(); var peer = new ServerSocket()) {
            var clientEndpoint = new Endpoint(config.listenClient());
            var peerEndpoint = new Endpoint(config.listenPeer());
            client.bind(new InetSocketAddress(clientEndpoint.host(), clientEndpoint.port()));
            peer.bind(new InetSocketAddress(peerEndpoint.host(), peerEndpoint.port()));
        }
    }
    // Linux /proc confirms that both listeners belong to the owned/adopted PID.
    // An endpoint health response alone is insufficient evidence of ownership.
    public synchronized boolean ownsListeners() {
        if (!alive()) return false;
        var inodes = new HashSet<String>();
        Path proc = Path.of("/proc", Long.toString(process.pid()));
        try {
            try (var descriptors = Files.list(proc.resolve("fd"))) {
                for (var descriptor : descriptors.toList()) {
                    try {
                        String target = Files.readSymbolicLink(descriptor).toString();
                        if (target.startsWith("socket:[") && target.endsWith("]")) inodes.add(target.substring(8, target.length() - 1));
                    } catch (NoSuchFileException ignored) {}
                }
            }
            var ports = new HashSet<Integer>();
            for (String table : new String[]{"tcp", "tcp6"}) {
                Path file = proc.resolve("net").resolve(table);
                if (!Files.exists(file)) continue;
                for (String line : Files.readAllLines(file)) {
                    String[] fields = line.trim().split("\\s+");
                    if (fields.length > 9 && fields[3].equals("0A") && inodes.contains(fields[9])) {
                        ports.add(Integer.parseInt(fields[1].substring(fields[1].lastIndexOf(':') + 1), 16));
                    }
                }
            }
            return ports.contains(new Endpoint(config.listenClient()).port()) && ports.contains(new Endpoint(config.listenPeer()).port());
        } catch (IOException error) {
            if (!alive()) return false;
            throw new IllegalStateException("CLUSTER002: cannot verify owned etcd listeners through /proc", error);
        }
    }
    public synchronized void close() {
        if (closed) return;
        closed = true;
        if (process == null || !process.isAlive()) return;
        process.destroy();
        try { process.onExit().get(5, TimeUnit.SECONDS); }
        catch (Exception error) {
            process.destroyForcibly();
            try { process.onExit().get(5, TimeUnit.SECONDS); } catch (Exception ignored) {}
        }
    }
}
