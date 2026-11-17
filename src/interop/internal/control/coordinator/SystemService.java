package internal.control.coordinator;

import control.protocol.LocalControlPlaneState;
import internal.security.Tokens;
import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Root-only systemd installation. Node admission and etcd supervision remain in Kof. */
public final class SystemService {
    private static final Map<String, String> DEFAULTS = Map.of(
            "CP_POLL_INTERVAL_MS", "2000", "ETCD_TIMEOUT_MS", "1000",
            "CP_HEARTBEAT_INTERVAL_MS", "1000", "CP_OFFLINE_TIMEOUT_MS", "5000",
            "CP_JOIN_TIMEOUT_MS", "180000", "CP_TOKEN_TTL_MS", "86400000");
    private static final Set<String> APPLICATION_SETTINGS = Set.of("CP_GATEWAY_ENDPOINT", "CP_GATEWAY_KEY_FILE", "CP_DATA_KEY_FILE", "CP_TUNNEL_TTL_MS", "CP_CONTROLLER_LEASE_MS", "CP_READINESS_GRACE_MS");
    private final Path units, configuration, applications;
    private final Manager manager;
    record Result(int code, String output) {}
    interface Manager { Result call(String... arguments) throws IOException, InterruptedException; }

    SystemService(Path units, Path configuration, Path applications, Manager manager) {
        this.units = units; this.configuration = configuration; this.applications = applications; this.manager = manager;
    }
    public static void install(String mode) {
        requireRoot();
        if (!Files.isDirectory(Path.of("/run/systemd/system")) || !Files.isExecutable(Path.of("/usr/bin/systemctl"))
                || !Files.isExecutable(Path.of("/usr/bin/systemd-notify"))) {
            throw new IllegalStateException("SERVICE001: init and join require a running systemd system manager and systemd-notify");
        }
        String home = System.getProperty("enois.home");
        if (home == null) throw new IllegalStateException("SERVICE001: use the enois-cp executable from a built release");
        var settings = new HashMap<>(System.getenv());
        String node = settings.getOrDefault("CP_NODE_ID", "cp-01");
        validNode(node);
        settings.putIfAbsent("CP_STATE_DIR", "/var/lib/enois/" + node);
        trustedPath(Path.of(settings.get("CP_STATE_DIR")));
        trustedPath(Path.of("/etc/enois"));
        trustedPath(Path.of("/etc/systemd/system"));
        trustedPath(Path.of("/opt/enois"));
        trustedTree(Path.of(settings.get("CP_STATE_DIR")), false);
        trustedTree(Path.of("/etc/enois"), false);
        trustedTree(Path.of("/opt/enois"), true);
        Path journal = Path.of(settings.get("CP_STATE_DIR")).resolve("node.pb");
        if (Files.exists(journal)) {
            try { node = LocalControlPlaneState.parseFrom(Files.readAllBytes(journal)).getNodeId(); }
            catch (IOException error) { throw new IllegalStateException("SERVICE001: cannot read existing node identity", error); }
            validNode(node);
        }
        trustedPath(Path.of("/etc/systemd/system", "enois-cp@" + node + ".service"));
        try {
            Path saved = Path.of("/etc/enois", node + ".env");
            String external = settings.get("ETCD_BIN");
            if (external == null && Files.exists(saved)) external = readEnvironment(saved).get("ETCD_BIN");
            if (external != null) {
                Path binary = EtcdInstaller.find(external).toRealPath();
                trustedPath(binary);
                // Persist the checked canonical path, never a user-controlled
                // symlink that could be retargeted after root installation.
                settings.put("ETCD_BIN", binary.toString());
            }
            for (String setting : List.of("CP_GATEWAY_KEY_FILE", "CP_DATA_KEY_FILE")) {
                String key = settings.get(setting);
                if (key == null && Files.exists(saved)) key = readEnvironment(saved).get(setting);
                if (key != null) {
                    Path path = Path.of(key).toAbsolutePath().normalize();
                    trustedPath(path);
                    new internal.application.LeaseSigner(path.toString());
                    settings.put(setting, path.toString());
                }
            }
        } catch (IOException error) { throw new IllegalStateException("SERVICE001: cannot verify service executable/key paths", error); }
        var service = new SystemService(Path.of("/etc/systemd/system"), Path.of("/etc/enois"),
                Path.of("/opt/enois"), args -> command("/usr/bin/systemctl", args));
        service.configure(mode, settings, Path.of(home));
    }
    public static void requireRoot() {
        try {
            String uid = Files.readAllLines(Path.of("/proc/self/status")).stream()
                    .filter(line -> line.startsWith("Uid:")).findFirst().orElseThrow();
            if (!uid.trim().split("\\s+")[2].equals("0")) {
                throw new IllegalStateException("SERVICE001: init and join install a system service; run enois-cp with sudo (root)");
            }
        } catch (IOException error) { throw new IllegalStateException("SERVICE001: cannot verify root execution through /proc", error); }
    }
    static void trustedPath(Path path) {
        try {
            for (Path current = path.toAbsolutePath().normalize(); current != null; current = current.getParent()) {
                if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS)) continue;
                var permissions = Files.getPosixFilePermissions(current, LinkOption.NOFOLLOW_LINKS);
                if (Files.isSymbolicLink(current) || !Files.getAttribute(current, "unix:uid", LinkOption.NOFOLLOW_LINKS).equals(0)
                        || permissions.contains(PosixFilePermission.GROUP_WRITE) || permissions.contains(PosixFilePermission.OTHERS_WRITE)) {
                    throw new IllegalStateException("SERVICE001: service paths and existing parents must be root-owned, without symlinks or group/other write access; use /var/lib/enois for state");
                }
            }
        } catch (IOException error) { throw new IllegalStateException("SERVICE001: cannot verify service path ownership", error); }
    }
    private static void trustedTree(Path state, boolean internalLinks) {
        if (!Files.exists(state)) return;
        Path base = state.toAbsolutePath().normalize();
        try (var walk = Files.walk(base)) {
            for (Path path : walk.toList()) {
                boolean link = Files.isSymbolicLink(path);
                var permissions = Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS);
                if ((link && (!internalLinks || !path.toRealPath().startsWith(base)))
                        || !Files.getAttribute(path, "unix:uid", LinkOption.NOFOLLOW_LINKS).equals(0)
                        || (!link && (permissions.contains(PosixFilePermission.GROUP_WRITE) || permissions.contains(PosixFilePermission.OTHERS_WRITE)))) {
                    throw new IllegalStateException("SERVICE001: existing service files must be protected and root-owned; migrate foreground state into a root-owned directory first");
                }
            }
        } catch (IOException error) { throw new IllegalStateException("SERVICE001: cannot verify existing service state", error); }
    }
    public static void ready() {
        if (System.getenv("NOTIFY_SOCKET") == null) return;
        try {
            var result = command("/usr/bin/systemd-notify", "--ready", "--pid=" + ProcessHandle.current().pid(),
                    "--status=CP admitted; local etcd and CP API are running");
            if (result.code() != 0) throw new IOException("readiness notification refused");
        } catch (IOException error) { throw new IllegalStateException("SERVICE002: cannot notify systemd of CP readiness", error); }
        catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new IllegalStateException("SERVICE002: readiness notification interrupted", error); }
    }

    void configure(String mode, Map<String, String> requested, Path source) {
        if (!Set.of("init", "join").contains(mode)) throw new IllegalArgumentException("SERVICE001: expected init or join");
        Path state = Path.of(requested.get("CP_STATE_DIR")).toAbsolutePath().normalize();
        String node = requested.getOrDefault("CP_NODE_ID", "cp-01");
        try {
            if (Files.exists(state.resolve("node.pb"))) node = readState(state).getNodeId();
            validNode(node);
            String unit = "enois-cp@" + node + ".service";
            String marker = "# Managed by enois-cp; state-sha256=" + Tokens.hash(state.toString()) + "\n";
            privateDirectory(configuration);
            Files.createDirectories(units);
            Path unitFile = units.resolve(unit), envFile = configuration.resolve(node + ".env");
            try (var channel = FileChannel.open(configuration.resolve(node + ".install.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 var lock = channel.tryLock()) {
                if (lock == null) throw new IllegalStateException("SERVICE002: another installer owns this CP service");
                if (Files.exists(unitFile) && !Files.readString(unitFile).startsWith(marker)) {
                    throw new IllegalStateException("SERVICE002: existing service belongs to a different state directory or owner; refusing to replace it");
                }
                var fragment = manager.call("show", "--property=FragmentPath", "--value", unit);
                if (!fragment.output().isBlank() && !Path.of(fragment.output().trim()).equals(unitFile)) {
                    throw new IllegalStateException("SERVICE002: another unit already defines this CP service");
                }
                var savedEnvironment = Files.exists(envFile) ? readEnvironment(envFile) : new TreeMap<String, String>();
                if (Files.exists(unitFile) && manager.call("is-active", "--quiet", unit).code() == 0) {
                    LocalNodeConfig.validateSaved(mode, readState(state), requested);
                    if (requested.containsKey("CP_ADMIN_TOKEN")) AdminCredentials.load(state, requested.get("CP_ADMIN_TOKEN"), false);
                    for (String key : java.util.stream.Stream.concat(DEFAULTS.keySet().stream(), APPLICATION_SETTINGS.stream()).toList()) {
                        if (requested.containsKey(key) && !requested.get(key).equals(savedEnvironment.get(key))) {
                            throw new IllegalStateException("SERVICE002: stop the service before changing its runtime configuration");
                        }
                    }
                    if (requested.containsKey("ETCD_BIN") && !EtcdInstaller.prepare(state, requested.get("ETCD_BIN")).equals(savedEnvironment.get("ETCD_BIN"))) {
                        throw new IllegalStateException("SERVICE002: stop the service before changing ETCD_BIN");
                    }
                    checked("enable", unit);
                    System.out.println("enois-cp: " + unit + " is already running and enabled at boot; existing etcd configuration retained");
                    return;
                }
                var settings = new HashMap<>(savedEnvironment);
                settings.putAll(requested);
                settings.put("CP_STATE_DIR", state.toString());
                for (var entry : DEFAULTS.entrySet()) settings.putIfAbsent(entry.getKey(), entry.getValue());
                validateTimings(settings);
                Path installed;
                // Close the local journal lock before systemd launches its owner.
                try (var config = new LocalNodeConfig(mode, settings)) {
                    config.adminToken();
                    config.prepareEtcd();
                    new ManagedEtcd(config).verifyAvailable();
                    installed = installApplication(source, node);
                    var persisted = new TreeMap<String, String>();
                    for (String key : DEFAULTS.keySet()) persisted.put(key, settings.get(key));
                    for (String key : APPLICATION_SETTINGS) if (settings.containsKey(key)) persisted.put(key, settings.get(key));
                    persisted.put("CP_STATE_DIR", state.toString());
                    persisted.put("CP_NODE_ID", config.nodeId());
                    if (settings.containsKey("ETCD_BIN")) persisted.put("ETCD_BIN", config.etcdBinary());
                    // Credentials and seed/identity bindings are already saved privately
                    // in admin.token and node.pb, never in unit arguments/environment.
                    atomicWrite(envFile, environmentText(persisted), "rw-------");
                    long startSeconds = 60 + 3 * Long.parseLong(settings.get("CP_JOIN_TIMEOUT_MS")) / 1000;
                    atomicWrite(unitFile, marker + unitText(installed.resolve("bin/enois-cp"), state, envFile, startSeconds), "rw-r--r--");
                }
                checked("daemon-reload");
                checked("enable", unit);
                // Type=notify completes only after admission; errors leave a durable,
                // enabled unit and restart journal for operator correction/retry.
                checked("start", unit);
                checked("is-active", "--quiet", unit);
                System.out.println("enois-cp: " + unit + " is running in the background and enabled at boot");
                System.out.println("enois-cp: shared administrator credential: " + state.resolve("admin.token"));
                System.out.println("enois-cp: status: systemctl status " + unit + "; logs: journalctl -u " + unit);
            }
        } catch (IOException error) { throw new IllegalStateException("SERVICE002: cannot configure CP service; saved data is retained", error); }
        catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new IllegalStateException("SERVICE002: service setup interrupted; inspect systemctl status and retry", error); }
    }
    private static LocalControlPlaneState readState(Path state) throws IOException {
        return LocalControlPlaneState.parseFrom(Files.readAllBytes(state.resolve("node.pb")));
    }
    private void checked(String... args) throws IOException, InterruptedException {
        if (manager.call(args).code() != 0) {
            throw new IllegalStateException("SERVICE002: systemctl " + String.join(" ", args)
                    + " failed; inspect systemctl status/journalctl for this node; service configuration and data are retained");
        }
    }
    private static void validNode(String node) {
        if (!node.matches("[A-Za-z0-9._-]{1,128}") || node.equals(".") || node.equals("..")) {
            throw new IllegalArgumentException("SERVICE001: invalid CP_NODE_ID for a system service");
        }
    }
    private static void validateTimings(Map<String, String> settings) {
        number(settings, "CP_POLL_INTERVAL_MS", 100, 3600000);
        number(settings, "ETCD_TIMEOUT_MS", 1, 60000);
        int heartbeat = number(settings, "CP_HEARTBEAT_INTERVAL_MS", 100, 60000);
        int offline = number(settings, "CP_OFFLINE_TIMEOUT_MS", 300, 3600000);
        number(settings, "CP_JOIN_TIMEOUT_MS", 1000, 3600000);
        number(settings, "CP_TOKEN_TTL_MS", 1000, 604800000);
        if (offline < 3 * heartbeat) throw new IllegalArgumentException("NODE001: offline timeout must be at least three heartbeat intervals");
    }
    private static int number(Map<String, String> values, String key, int minimum, int maximum) {
        int value = Integer.parseInt(values.get(key));
        if (value < minimum || value > maximum) throw new IllegalArgumentException("SERVICE001: invalid " + key);
        return value;
    }
    static String unitText(Path executable, Path state, Path environment, long startSeconds) {
        return """
                [Unit]
                Description=enois control plane and its local etcd member
                Wants=network-online.target
                After=network-online.target
                StartLimitIntervalSec=0

                [Service]
                Type=notify
                NotifyAccess=all
                User=root
                Group=root
                UMask=0077
                WorkingDirectory=%s
                EnvironmentFile=%s
                ExecStart=%s start --foreground
                Restart=always
                RestartSec=5s
                TimeoutStartSec=%ds
                TimeoutStopSec=30s
                KillMode=mixed
                NoNewPrivileges=yes
                PrivateTmp=yes
                StandardOutput=journal
                StandardError=journal

                [Install]
                WantedBy=multi-user.target
                """.formatted(scalarPath(state.toString()), scalarPath(environment.toString()), unitQuote(executable.toString()).replace("$", "$$"), startSeconds);
    }
    private static String scalarPath(String value) {
        // WorkingDirectory and EnvironmentFile take scalar paths. Systemd does
        // not unquote these directives: a quoted EnvironmentFile is ignored as
        // non-absolute, silently dropping CP_STATE_DIR and the saved settings.
        quote(value);
        if (!value.startsWith("/") || !value.equals(value.stripTrailing())) {
            throw new IllegalArgumentException("SERVICE001: service paths must be absolute and cannot end with whitespace");
        }
        return value.replace("%", "%%");
    }
    private static String unitQuote(String value) { return quote(value.replace("%", "%%")); }
    static String quote(String value) {
        if (value.chars().anyMatch(Character::isISOControl)) throw new IllegalArgumentException("SERVICE001: controls are not permitted in service configuration");
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
    static String environmentText(Map<String, String> values) {
        var result = new StringBuilder();
        for (var entry : new TreeMap<>(values).entrySet()) result.append(entry.getKey()).append('=').append(quote(entry.getValue())).append('\n');
        return result.toString();
    }
    static Map<String, String> readEnvironment(Path file) throws IOException {
        var values = new TreeMap<String, String>();
        for (String line : Files.readAllLines(file)) {
            if (line.isBlank()) continue;
            int equals = line.indexOf('=');
            if (equals < 1 || equals + 2 >= line.length() || line.charAt(equals + 1) != '"' || !line.endsWith("\"")) throw new IOException("invalid generated service environment");
            String key = line.substring(0, equals);
            if (!DEFAULTS.containsKey(key) && !APPLICATION_SETTINGS.contains(key) && !Set.of("CP_STATE_DIR", "CP_NODE_ID", "ETCD_BIN").contains(key)) throw new IOException("unexpected service environment key");
            String quoted = line.substring(equals + 2, line.length() - 1);
            var value = new StringBuilder();
            for (int index = 0; index < quoted.length(); index++) {
                char current = quoted.charAt(index);
                if (current == '\\') { if (++index == quoted.length()) throw new IOException("invalid environment escape"); current = quoted.charAt(index); }
                value.append(current);
            }
            values.put(key, value.toString());
        }
        return values;
    }
    private Path installApplication(Path source, String node) throws IOException {
        for (String name : List.of("bin/enois-cp", "lib/common.jar", "lib/enois-cp.jar", "runtime/bin/java", "VERSION", "COMMIT")) {
            if (!Files.isRegularFile(source.resolve(name))) throw new IOException("incomplete executable distribution");
        }
        var digest = sha256();
        List<Path> paths = new ArrayList<>();
        for (String name : List.of("bin", "lib", "runtime")) {
            try (var walk = Files.walk(source.resolve(name))) { paths.addAll(walk.sorted().toList()); }
        }
        paths.add(source.resolve("VERSION")); paths.add(source.resolve("COMMIT"));
        for (Path path : paths) {
            digest.update(source.relativize(path).toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            if (Files.isSymbolicLink(path)) {
                if (!path.toRealPath().startsWith(source.toRealPath())) throw new IOException("application symlink points outside the executable distribution");
                digest.update(Files.readSymbolicLink(path).toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            else if (Files.isRegularFile(path)) {
                try (var input = Files.newInputStream(path)) { byte[] buffer = new byte[65536]; for (int count; (count = input.read(buffer)) != -1;) digest.update(buffer, 0, count); }
            }
        }
        String identity = HexFormat.of().formatHex(digest.digest());
        Path root = applications.resolve(node);
        Files.createDirectories(root);
        Path installed = root.resolve(identity);
        if (Files.exists(installed)) {
            if (!Files.readString(installed.resolve("INSTALL_COMPLETE")).equals(identity)) throw new IOException("existing application installation is incomplete");
            return installed;
        }
        Path temporary = Files.createTempDirectory(root, ".install-");
        try {
            for (Path path : paths) {
                Path destination = temporary.resolve(source.relativize(path));
                if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) Files.createDirectories(destination);
                else {
                    // Create fresh installer-owned inodes; do not retain the
                    // unprivileged download owner's uid/gid or write modes.
                    Files.copy(path, destination, LinkOption.NOFOLLOW_LINKS);
                    if (!Files.isSymbolicLink(destination)) Files.setPosixFilePermissions(destination,
                            PosixFilePermissions.fromString(Files.isExecutable(path) ? "rwx------" : "rw-------"));
                }
            }
            Files.writeString(temporary.resolve("INSTALL_COMPLETE"), identity);
            Files.move(temporary, installed, StandardCopyOption.ATOMIC_MOVE);
            return installed;
        } finally { if (Files.exists(temporary)) remove(temporary); }
    }
    private static MessageDigest sha256() { try { return MessageDigest.getInstance("SHA-256"); } catch (NoSuchAlgorithmException error) { throw new IllegalStateException(error); } }
    private static void privateDirectory(Path directory) throws IOException {
        Files.createDirectories(directory);
        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
    }
    private static void atomicWrite(Path file, String value, String permissions) throws IOException {
        Path temporary = Files.createTempFile(file.getParent(), ".service-", ".tmp", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(permissions)));
        try {
            Files.writeString(temporary, value);
            try (var channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) { channel.force(true); }
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            try (var channel = FileChannel.open(file.getParent(), StandardOpenOption.READ)) { channel.force(true); }
        } finally { Files.deleteIfExists(temporary); }
    }
    private static void remove(Path root) throws IOException {
        try (var walk = Files.walk(root)) { for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path); }
    }
    private static Result command(String executable, String... args) throws IOException, InterruptedException {
        var command = new ArrayList<String>(); command.add(executable); command.addAll(List.of(args));
        Path output = Files.createTempFile("enois-systemd-", ".log");
        Process process = null;
        try {
            var builder = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile());
            builder.environment().remove("CP_ADMIN_TOKEN"); builder.environment().remove("CP_JOIN_TOKEN"); builder.environment().remove("WORKER_TOKEN");
            process = builder.start();
            // Configurable readiness can span several phases; systemd enforces the
            // generated TimeoutStartSec, and this wait allows that job to finish.
            long timeout = executable.endsWith("systemctl") && args.length > 0 && args[0].equals("start") ? 11000 : 30;
            if (!process.waitFor(timeout, TimeUnit.SECONDS)) throw new IOException("systemd command timed out");
            return new Result(process.exitValue(), Files.readString(output));
        } finally { if (process != null && process.isAlive()) process.destroyForcibly(); Files.deleteIfExists(output); }
    }
}
