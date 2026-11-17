package internal.control.coordinator;

import internal.security.Tokens;
import java.net.ServerSocket;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;

/** Isolated manager fixture: no host units are created, enabled, or stopped. */
public final class ServiceProbe {
    private static void require(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
    public static void main(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("expected built runtime directory");
        try (var fixture = new Fixture()) {
            fixture.service.configure("init", fixture.settings, Path.of(args[0]).toAbsolutePath());
            Path app;
            try (var entries = Files.list(fixture.root.resolve("applications/service-test"))) { app = entries.findFirst().orElseThrow(); }
            var process = new ProcessBuilder(app.resolve("bin/enois-cp").toString(), "--help").redirectErrorStream(true).start();
            String output = new String(process.getInputStream().readAllBytes());
            require(process.waitFor() == 0 && output.contains("init/join require root"), "copied service runtime did not execute: " + output);
            require(Files.getPosixFilePermissions(app.resolve("runtime/bin/java")).equals(PosixFilePermissions.fromString("rwx------")), "copied runtime permissions are not private/executable");
            verifyUnit(fixture.unit());
        }
        System.out.println("Installed runtime copy passed: relocated JVM, application, private executable modes and offline boot enablement; host manager untouched.");
    }
    public static void installation() throws Exception {
        try (var fixture = new Fixture()) {
            Path key = fixture.root.resolve("gateway.key");
            String gatewaySecret = Tokens.generate();
            Files.writeString(key, gatewaySecret);
            Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("rw-------"));
            fixture.settings.put("CP_GATEWAY_ENDPOINT", "http://127.0.0.1:50061");
            fixture.settings.put("CP_GATEWAY_KEY_FILE", key.toString());
            fixture.settings.put("CP_TUNNEL_TTL_MS", "30000");
            fixture.service.configure("init", fixture.settings, fixture.source);
            String text = Files.readString(fixture.unit());
            require(text.contains("Type=notify") && text.contains("Restart=always") && text.contains("KillMode=mixed"), "missing lifecycle supervision");
            require(text.contains("WantedBy=multi-user.target") && text.contains("start --foreground"), "missing boot enablement or recursive installer");
            require(text.contains("EnvironmentFile=" + fixture.environment().toString().replace("%", "%%") + "\n"),
                    "systemd EnvironmentFile must be a scalar absolute path without wrapping quotes");
            require(!text.contains(fixture.source.toString()), "service depends on the downloaded build folder");
            require(Files.getPosixFilePermissions(fixture.environment()).equals(PosixFilePermissions.fromString("rw-------")), "environment is not private");
            String secret = Files.readString(fixture.state.resolve("admin.token")).trim();
            require(!text.contains(secret) && !Files.readString(fixture.environment()).contains(secret), "secret exposed in service configuration");
            var saved = SystemService.readEnvironment(fixture.environment());
            require(saved.get("CP_STATE_DIR").equals(fixture.state.toString()), "environment escaping changed state path");
            require(saved.get("CP_GATEWAY_KEY_FILE").equals(key.toString()) && saved.get("CP_GATEWAY_ENDPOINT").equals("http://127.0.0.1:50061")
                && saved.get("CP_TUNNEL_TTL_MS").equals("30000"), "application settings were not persisted");
            require(!Files.readString(fixture.environment()).contains(gatewaySecret), "gateway key contents leaked into environment");
            require(fixture.manager.enabled && fixture.manager.active && fixture.manager.starts == 1, "service not enabled and started");
            verifyUnit(fixture.unit());
            byte[] before = Files.readAllBytes(fixture.unit());
            fixture.service.configure("init", fixture.settings, fixture.source);
            require(fixture.manager.starts == 1 && Arrays.equals(before, Files.readAllBytes(fixture.unit())), "active setup restarted or rewrote a healthy service");
            var conflict = new HashMap<>(fixture.settings);
            conflict.put("ETCD_PEER_ENDPOINT", "http://127.0.0.1:1");
            expectFailure(() -> fixture.service.configure("init", conflict, fixture.source), "conflicts");
            var changedApplication = new HashMap<>(fixture.settings);
            changedApplication.put("CP_GATEWAY_ENDPOINT", "http://127.0.0.1:50062");
            expectFailure(() -> fixture.service.configure("init", changedApplication, fixture.source), "stop the service");
            fixture.manager.active = false;
            fixture.service.configure("init", Map.of("CP_STATE_DIR", fixture.state.toString()), fixture.source);
            require(SystemService.readEnvironment(fixture.environment()).get("CP_GATEWAY_KEY_FILE").equals(key.toString()), "restart lost application configuration");
            require(fixture.manager.starts == 2, "saved configuration did not resume without exported credentials or ETCD_BIN");
            require(Files.readString(fixture.state.resolve("admin.token")).trim().equals(secret), "resume rotated administrator credential");
        }
    }
    public static void joining() throws Exception {
        try (var fixture = new Fixture()) {
            String join = Tokens.generate(), admin = Tokens.generate();
            fixture.settings.put("CP_ADMIN_TOKEN", admin);
            fixture.settings.put("CP_JOIN_TOKEN", join);
            fixture.settings.put("CP_SEED_ENDPOINT", "http://127.0.0.1:50051");
            fixture.service.configure("join", fixture.settings, fixture.source);
            String publicFiles = Files.readString(fixture.unit()) + Files.readString(fixture.environment());
            require(!publicFiles.contains(admin) && !publicFiles.contains(join), "join credentials leaked into service environment");
            try (var config = new LocalNodeConfig("start", SystemService.readEnvironment(fixture.environment()))) {
                require(config.token().equals(join) && config.seeds().length == 1 && !config.bootstrap(), "boot cannot resume saved pending join");
            }
        }
    }
    public static void failures() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.manager.failStart = true;
            expectFailure(() -> fixture.service.configure("init", fixture.settings, fixture.source), "systemctl start");
            require(Files.exists(fixture.unit()) && fixture.manager.enabled, "startup failure lost recoverable service configuration");
            byte[] journal = Files.readAllBytes(fixture.state.resolve("node.pb"));
            fixture.manager.failStart = false;
            fixture.service.configure("init", Map.of("CP_STATE_DIR", fixture.state.toString()), fixture.source);
            require(Arrays.equals(journal, Files.readAllBytes(fixture.state.resolve("node.pb"))), "retry replaced the saved node identity");
        }
        try (var fixture = new Fixture()) {
            Files.createDirectories(fixture.unit().getParent());
            Files.writeString(fixture.unit(), "# operator-owned unrelated service\n");
            expectFailure(() -> fixture.service.configure("init", fixture.settings, fixture.source), "refusing to replace");
            require(!Files.exists(fixture.state.resolve("node.pb")) && !fixture.manager.enabled, "foreign-service refusal changed node state");
        }
        try (var fixture = new Fixture()) {
            int port = Integer.parseInt(fixture.settings.get("ETCD_ENDPOINT").substring("http://127.0.0.1:".length()));
            try (var socket = new ServerSocket(port)) {
                expectFailure(() -> fixture.service.configure("init", fixture.settings, fixture.source), "unrelated etcd");
                require(!Files.exists(fixture.unit()) && !fixture.manager.enabled, "occupied etcd listener configured another service");
            }
        }
    }
    public static void privilegeAndEscaping() throws Exception {
        String uid = Files.readAllLines(Path.of("/proc/self/status")).stream().filter(line -> line.startsWith("Uid:")).findFirst().orElseThrow();
        if (!uid.trim().split("\\s+")[2].equals("0")) expectFailure(SystemService::requireRoot, "sudo");
        Path root = Files.createTempDirectory("enois-env-");
        try {
            expectFailure(() -> SystemService.trustedPath(root), "root-owned");
            var expected = Map.of("CP_STATE_DIR", "/state/space $cash %i \\ \"quote\"");
            Path file = root.resolve("service.env");
            Files.writeString(file, SystemService.environmentText(expected));
            require(SystemService.readEnvironment(file).equals(expected), "service quoting does not round trip");
            expectFailure(() -> SystemService.quote("/state\nExecStart=/bad"), "controls");
        } finally { remove(root); }
    }
    private static void verifyUnit(Path file) throws Exception {
        var process = new ProcessBuilder("systemd-analyze", "verify", file.toString()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes());
        require(process.waitFor() == 0 && output.isBlank(), "systemd rejected or ignored part of generated unit: " + output);
        // Exercise real enablement symlinks in an offline root, without asking
        // the host manager to enable or launch any unit.
        Path offline = file.getParent().resolve("offline-root");
        Path units = offline.resolve("etc/systemd/system");
        Files.createDirectories(units);
        Files.copy(file, units.resolve(file.getFileName()));
        var enable = new ProcessBuilder("systemctl", "--root=" + offline, "enable", file.getFileName().toString()).redirectErrorStream(true).start();
        String enabled = new String(enable.getInputStream().readAllBytes());
        require(enable.waitFor() == 0, "offline systemd enable failed: " + enabled);
        require(Files.isSymbolicLink(units.resolve("multi-user.target.wants").resolve(file.getFileName())), "unit was not linked into boot target");
    }
    private static void expectFailure(Action action, String contains) throws Exception {
        try { action.run(); throw new AssertionError("operation should have failed: " + contains); }
        catch (IllegalArgumentException | IllegalStateException expected) { require(expected.getMessage().contains(contains), "wrong error: " + expected.getMessage()); }
    }
    private interface Action { void run() throws Exception; }
    private static final class Fixture implements AutoCloseable {
        final Path root = Files.createTempDirectory("enois-service-");
        final Path state = root.resolve("state space $cash %i");
        final Path source = root.resolve("source");
        final Map<String, String> settings = new HashMap<>();
        final FakeManager manager = new FakeManager();
        final SystemService service = new SystemService(root.resolve("units"), root.resolve("configuration space %i"), root.resolve("applications"), manager);
        Fixture() throws Exception {
            for (String name : List.of("bin/enois-cp", "runtime/bin/java")) {
                Path file = source.resolve(name); Files.createDirectories(file.getParent());
                Files.writeString(file, "#!/bin/sh\nexit 0\n"); Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwxr-xr-x"));
            }
            for (String name : List.of("lib/common.jar", "lib/enois-cp.jar", "VERSION", "COMMIT")) {
                Path file = source.resolve(name); Files.createDirectories(file.getParent()); Files.writeString(file, "fixture\n");
            }
            Path etcd = root.resolve("etcd"); Files.writeString(etcd, "#!/bin/sh\nprintf 'etcd Version: 3.6.5\\n'\n");
            Files.setPosixFilePermissions(etcd, PosixFilePermissions.fromString("rwxr-xr-x"));
            try (var api = new ServerSocket(0); var client = new ServerSocket(0); var peer = new ServerSocket(0)) {
                settings.put("CP_PORT", Integer.toString(api.getLocalPort()));
                settings.put("CP_ADVERTISE_ENDPOINT", "http://127.0.0.1:" + api.getLocalPort());
                settings.put("ETCD_ENDPOINT", "http://127.0.0.1:" + client.getLocalPort());
                settings.put("ETCD_PEER_ENDPOINT", "http://127.0.0.1:" + peer.getLocalPort());
            }
            settings.put("CP_NODE_ID", "service-test"); settings.put("CP_BACKEND_PORT", "0");
            settings.put("CP_STATE_DIR", state.toString()); settings.put("ETCD_BIN", etcd.toString());
            manager.environment = environment();
        }
        Path unit() { return root.resolve("units/enois-cp@service-test.service"); }
        Path environment() { return root.resolve("configuration space %i/service-test.env"); }
        public void close() throws Exception { remove(root); }
    }
    private static final class FakeManager implements SystemService.Manager {
        boolean active, enabled, failStart;
        int starts;
        Path environment;
        public SystemService.Result call(String... args) throws java.io.IOException {
            switch (args[0]) {
                case "show": return new SystemService.Result(0, "");
                case "enable": enabled = true; break;
                case "start":
                    starts++;
                    if (failStart) return new SystemService.Result(1, "fixture startup failed");
                    // A systemd child must acquire node.lock after installer handoff.
                    try (var config = new LocalNodeConfig("start", SystemService.readEnvironment(environment))) { require(config.nodeId().equals("service-test"), "wrong saved node"); }
                    active = true; break;
                case "is-active": return new SystemService.Result(active ? 0 : 3, active ? "active" : "inactive");
            }
            return new SystemService.Result(0, "");
        }
    }
    private static void remove(Path root) throws Exception {
        try (var walk = Files.walk(root)) { for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path); }
    }
}
