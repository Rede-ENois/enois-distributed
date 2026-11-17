import dev.kof.compiler.CompilerDriver;
import dev.kof.compiler.Target;
import java.io.File;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

// Each executable is a separate Kof module, sharing src as its dependency root.
class CompileApps {
    public static void main(String[] args) throws Exception {
        for (String app : List.of("enois-cp", "enois-worker", "enoisctl", "enois-gateway", "enois-example-data", "enois-data")) {
            var compiler = new CompilerDriver();
            compiler.setExternalClasspath(Arrays.stream(args[0].split(File.pathSeparator)).map(Path::of).toList());
            compiler.setDependencySourceRoots(List.of(Path.of("src").toAbsolutePath()));
            var root = Path.of("apps", app).toAbsolutePath();
            var result = compiler.compileSources(List.of(root.resolve("Main.kf")),
                    Path.of("target", app), Target.JVM, root);
            for (var diagnostic : result.diagnostics().getDiagnostics()) System.err.println(diagnostic.format());
            if (!result.success()) System.exit(1);
        }
    }
}
