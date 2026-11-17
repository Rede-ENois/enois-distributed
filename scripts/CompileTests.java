import dev.kof.compiler.CompilerDriver;
import dev.kof.compiler.Target;
import java.io.File;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

// kof test currently has no external-classpath flag. Use its public compiler API
// to synthesize the same named-test runner with the gRPC test dependencies.
class CompileTests {
    public static void main(String[] args) throws Exception {
        var compiler = new CompilerDriver();
        compiler.setExternalClasspath(Arrays.stream(args[0].split(File.pathSeparator)).map(Path::of).toList());
        compiler.setDependencySourceRoots(List.of(Path.of("src").toAbsolutePath()));
        var result = compiler.compileForTestsSources(
                List.of(Path.of("tests/GrpcClientTest.kf"), Path.of("tests/GrpcServerTest.kf"),
                        Path.of("tests/GrpcLoadBalancerTest.kf"), Path.of("tests/BoxTest.kf"),
                        Path.of("tests/WorkerTest.kf"), Path.of("tests/ClusterTest.kf"), Path.of("tests/ApplicationTest.kf"), Path.of("tests/GatewayTest.kf"), Path.of("tests/DataPlaneTest.kf")),
                Path.of("target/kof-tests"), Target.JVM, Path.of("tests").toAbsolutePath());
        for (var diagnostic : result.diagnostics().getDiagnostics()) System.err.println(diagnostic.format());
        if (!result.success()) System.exit(1);
    }
}
