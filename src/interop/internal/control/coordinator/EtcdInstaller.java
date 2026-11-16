package internal.control.coordinator;

import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Pinned, verified, node-local installation; never invokes a package manager. */
public final class EtcdInstaller {
    static final String VERSION = "3.6.5";
    private EtcdInstaller() {}
    public static String prepare(Path directory, String configured) {
        if (configured != null) {
            Path binary = find(configured);
            checkVersion(binary, false);
            return binary.toString();
        }
        String platform = platform(System.getProperty("os.name"), System.getProperty("os.arch"));
        String digest = platform.equals("linux-amd64")
                ? "66bad39ed920f6fc15fd74adcb8bfd38ba9a6412f8c7852d09eb11670e88cac3"
                : "7010161787077b07de29b15b76825ceacbbcedcb77fe2e6832f509be102cab6b";
        String name = "etcd-v" + VERSION + "-" + platform + ".tar.gz";
        return install(directory, platform, List.of(
                URI.create("https://github.com/etcd-io/etcd/releases/download/v" + VERSION + "/" + name),
                URI.create("https://storage.googleapis.com/etcd/v" + VERSION + "/" + name)), digest).toString();
    }
    static String platform(String os, String arch) {
        if (!os.equalsIgnoreCase("Linux")) throw new IllegalArgumentException("CLUSTER004: automatic etcd installation requires Linux");
        return switch (arch.toLowerCase(Locale.ROOT)) {
            case "amd64", "x86_64" -> "linux-amd64";
            case "aarch64", "arm64" -> "linux-arm64";
            default -> throw new IllegalArgumentException("CLUSTER004: unsupported etcd download architecture; supply ETCD_BIN");
        };
    }
    static Path find(String configured) {
        if (configured.isBlank()) throw new IllegalArgumentException("CLUSTER004: ETCD_BIN must name an executable");
        if (!configured.contains("/")) {
            for (String entry : System.getenv().getOrDefault("PATH", "").split(File.pathSeparator)) {
                Path candidate = Path.of(entry).resolve(configured).toAbsolutePath().normalize();
                if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) return candidate;
            }
        }
        Path binary = Path.of(configured).toAbsolutePath().normalize();
        if (!Files.isRegularFile(binary) || !Files.isExecutable(binary)) {
            throw new IllegalArgumentException("CLUSTER004: ETCD_BIN is not an executable file");
        }
        return binary;
    }
    static Path install(Path directory, String platform, List<URI> sources, String expected) {
        Path root = directory.resolve("bin");
        String distribution = "etcd-v" + VERSION + "-" + platform;
        Path destination = root.resolve(distribution);
        Path staging = null;
        try {
            Files.createDirectories(root);
            if (Files.exists(destination)) {
                verifyInstalled(destination, expected);
                return destination.resolve("etcd");
            }
            System.out.println("enois-cp: downloading and verifying etcd v" + VERSION + " (" + platform + ")");
            staging = Files.createTempDirectory(root, ".etcd-", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            Path archive = staging.resolve("release.tar.gz");
            boolean downloaded = false;
            for (URI source : sources) {
                try { download(source, archive, expected); downloaded = true; break; }
                catch (IOException error) { Files.deleteIfExists(archive); }
            }
            if (!downloaded) throw new IOException("download or SHA-256 verification failed");
            Path payload = Files.createDirectory(staging.resolve("payload"));
            var extraction = new ProcessBuilder("tar", "-xzf", archive.toString(), "-C", payload.toString(),
                    "--strip-components=1", "--no-same-owner", "--no-same-permissions", "--",
                    distribution + "/etcd", distribution + "/etcdctl", distribution + "/etcdutl")
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            if (!extraction.waitFor(30, TimeUnit.SECONDS)) { extraction.destroyForcibly(); throw new IOException("archive extraction timed out"); }
            if (extraction.exitValue() != 0) throw new IOException("cannot extract etcd release; GNU tar is required");
            var manifest = new ArrayList<String>();
            manifest.add(expected);
            for (String name : List.of("etcd", "etcdctl", "etcdutl")) {
                Path binary = payload.resolve(name);
                if (!Files.isRegularFile(binary, LinkOption.NOFOLLOW_LINKS)) throw new IOException("release executable missing");
                Files.setPosixFilePermissions(binary, PosixFilePermissions.fromString("rwx------"));
                manifest.add(sha256(binary));
            }
            checkVersion(payload.resolve("etcd"), true);
            Files.write(payload.resolve("verified.sha256"), manifest);
            // Only a complete, verified installation becomes visible to restarts.
            Files.move(payload, destination, StandardCopyOption.ATOMIC_MOVE);
            return destination.resolve("etcd");
        } catch (IOException error) {
            throw new IllegalStateException("CLUSTER004: cannot provision etcd v" + VERSION
                    + "; check network, disk space and GNU tar, or set ETCD_BIN to an installed v3.6 binary", error);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("CLUSTER004: etcd provisioning interrupted; retry the saved node", error);
        } finally { if (staging != null) remove(staging); }
    }
    private static void download(URI source, Path archive, String expected) throws IOException, InterruptedException {
        var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).followRedirects(HttpClient.Redirect.NORMAL).build();
        var request = HttpRequest.newBuilder(source).timeout(Duration.ofSeconds(90)).GET().build();
        // A whole-response deadline also bounds stalled bodies, not only headers.
        var response = client.send(request, HttpResponse.BodyHandlers.ofFile(archive));
        if (response.statusCode() != 200 || !sha256(archive).equals(expected)) throw new IOException("release download rejected");
    }
    private static void verifyInstalled(Path directory, String expected) throws IOException {
        var manifest = Files.readAllLines(directory.resolve("verified.sha256"));
        if (manifest.size() != 4 || !manifest.get(0).equals(expected)) throw new IOException("installation manifest mismatch");
        int index = 1;
        for (String name : List.of("etcd", "etcdctl", "etcdutl")) {
            Path binary = directory.resolve(name);
            if (!Files.isRegularFile(binary, LinkOption.NOFOLLOW_LINKS) || !Files.isExecutable(binary)
                    || !sha256(binary).equals(manifest.get(index++))) throw new IOException("installed executable changed");
        }
        checkVersion(directory.resolve("etcd"), true);
    }
    private static String sha256(Path file) throws IOException {
        try (var input = Files.newInputStream(file)) {
            var digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[65536];
            for (int count; (count = input.read(buffer)) != -1;) digest.update(buffer, 0, count);
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException error) { throw new IllegalStateException(error); }
    }
    private static void checkVersion(Path binary, boolean pinned) {
        Process process = null;
        try {
            process = new ProcessBuilder(binary.toString(), "--version").redirectErrorStream(true).start();
            if (!process.waitFor(10, TimeUnit.SECONDS)) throw new IOException("etcd version check timed out");
            String output = new String(process.getInputStream().readNBytes(4096), java.nio.charset.StandardCharsets.UTF_8);
            String version = pinned ? "3\\.6\\.5" : "3\\.6\\.[0-9]+";
            if (process.exitValue() != 0 || !java.util.regex.Pattern.compile("(?m)^etcd Version: " + version + "\\s*$").matcher(output).find()) {
                throw new IOException("unsupported etcd binary");
            }
        } catch (IOException error) { throw new IllegalStateException("CLUSTER004: etcd must be an executable v3.6 binary for this machine", error); }
        catch (InterruptedException error) { Thread.currentThread().interrupt(); throw new IllegalStateException("CLUSTER004: etcd version check interrupted", error); }
        finally { if (process != null && process.isAlive()) process.destroyForcibly(); }
    }
    private static void remove(Path root) {
        try (var paths = Files.walk(root)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
        } catch (IOException ignored) { /* Incomplete .etcd-* directories are never reused. */ }
    }
}
