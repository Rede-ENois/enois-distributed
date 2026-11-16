# gRPC dependencies and validation

The module builds in two stages: Maven compiles the Java shims and resolves gRPC
dependencies, then Kof compiles application sources against those outputs. Run
the following commands from the `enois-distributed` project root.

## Toolchain

| Tool | Project requirement |
| --- | --- |
| Kof | Official 0.7.0 JVM distribution, including `bin/kof`, `lib/kof.jar`, and its embedded JDK |
| Maven | 3.9 or later; `mvn` on PATH or an executable supplied through `MVN` |
| JDK for Maven | 21 or later; Java shims target release 21 |
| JDK for Kof compiler API | Use the distribution's embedded JDK. Its `kof.jar` contains Java 25 class files. |
| Shell tools | Bash and `readlink`, used by the build and test scripts |
| OpenSSL | Required by the integration tests to generate temporary certificates |

The checkout's [kof.toml](../../kof.toml) selects the JVM backend and source roots
`src` and `tests`. Kof Native cannot host this module because the transport uses
gRPC Java.

## Maven dependencies

Versions and scopes below come from [pom.xml](../../pom.xml).

| Dependency | Version | Scope and purpose |
| --- | --- | --- |
| `io.grpc:grpc-netty-shaded` | 1.85.1 | Runtime transport and its shaded Netty implementation |
| `io.grpc:grpc-stub` | 1.85.1 | Unary client and server call helpers, metadata attachment |
| `io.grpc:grpc-protobuf` | 1.85.1 | Test only; generated protobuf marshallers for independent peers |
| `com.google.protobuf:protobuf-java` | 3.25.9 | Production protobuf message codecs for box/control APIs and etcd requests |
| `protobuf-maven-plugin` | 0.6.1 | Generates message classes from `proto` using protoc 3.25.9 |
| `maven-compiler-plugin` | 3.14.1 | Compile `src/interop` and `tests/interop` for Java 21 |
| `maven-dependency-plugin` | 3.8.1 | Write dependency classpaths consumed by the scripts |

Maven resolves transitive dependencies and generates application messages from
`proto` before compiling the Java codecs. The raw-byte engine itself does not
encode protobuf; box/control codecs use the production `protobuf-java` runtime.
Service stubs are not generated; RPCs use the existing engine method descriptors.

## Build

```sh
./scripts/build.sh
```

If Maven is installed outside PATH, use an executable path:

```sh
MVN=/tmp/apache-maven-3.9.9/bin/mvn ./scripts/build.sh
```

`KOF` overrides the compiler executable. `MVN` overrides Maven in both scripts.
`KOF_ROOT` lets the test script find a nonstandard installation's `lib/kof.jar`
and embedded JDK; it does not select the compiler executable.

| Output | Contents |
| --- | --- |
| `target/classes` | Java engine shims, application codecs, generated protobuf messages |
| `target/enois-cp`, `target/enoisctl`, `target/enois-worker` | Separate executable modules with shared Kof dependencies |
| `target/enois` | Runnable distribution with jars, launchers, and a bundled JVM |
| `dist` | Versioned executable archives and SHA-256 checksums |
| `target/kof` | Compiled Kof sources, including `engine/grpc` |
| `target/classpath.txt` | Resolved runtime dependency jars |
| `target/test-classes` | Java integration fixtures |
| `target/kof-tests` | Compiled Kof tests and their generated runner |
| `target/test-classpath.txt` | Resolved test dependency jars |
| `target/test-certs` | Generated test CA, identities, and private keys |

The normal build clears the Kof library and executable output directories.
After moving or deleting Java sources, run
`"${MVN:-mvn}" -B -q clean` first to remove stale Java classes too.

## Run an application

The included executables use `scripts/enois-cp`, `scripts/enoisctl`, and
`scripts/enois-worker`, each built as a separate module under `apps`. Keep shared
`src` free of entry points when building these applications.

These source launchers execute the prebuilt `target/enois/bin/` tree without
looking up Kof or Maven. For downloaded archives and automatic GitHub releases,
see the [release guide](../releases.md).

For a standalone engine example, put an application entry point at `src/Main.kf`
as shown in the [usage guide](grpc_usage.md), then compile only the shared root.
The normal build also builds the separate application modules, so do not use it
with this extra entry point:

```sh
"${MVN:-mvn}" -B -q compile dependency:build-classpath \
  -Dmdep.includeScope=runtime -Dmdep.outputFile=target/classpath.txt
"${KOF:-kof}" build --target jvm --output target/kof \
  --classpath "target/classes:$(cat target/classpath.txt)"
```

With the standard Kof installation layout, launch it with:

```sh
kof_launcher=$(readlink -f "$(command -v "${KOF:-kof}")")
kof_root=${KOF_ROOT:-$(dirname "$(dirname "$kof_launcher")")}
"$kof_root/jdk/bin/java" --enable-native-access=ALL-UNNAMED \
  -cp "target/kof:target/classes:$(cat target/classpath.txt):$kof_root/lib/kof.jar" \
  Default.Main
```

`Default.Main` is the entry class for an unqualified `main()` in these examples.
Adjust it for a packaged application. Include both Java and Kof outputs, all
dependency jars, and `kof.jar` when packaging another launcher.

## Run tests

```sh
./scripts/test.sh
# Or, for the local Maven installation:
MVN=/tmp/apache-maven-3.9.9/bin/mvn ./scripts/test.sh
```

[test.sh](../../scripts/test.sh) rebuilds the module, generates certificates,
compiles the Java fixtures, and invokes [CompileTests.java](../../scripts/CompileTests.java)
through Kof's embedded JDK. This uses the public compiler API because Kof 0.7.0's
test command has no external-classpath flag. It then executes the generated test
runner. `kof check` alone cannot validate bytecode lowering or Java interop.

| Suite | Coverage |
| --- | --- |
| [GrpcClientTest.kf](../../tests/GrpcClientTest.kf) | Protobuf round trips, metadata isolation, reuse, statuses, limits, deadlines, cancellation, validation, unavailability, and mutual TLS |
| [GrpcServerTest.kf](../../tests/GrpcServerTest.kf) | Independent protobuf client, handlers, registration, lifecycle, errors, concurrent calls, size limits, and mutual TLS |
| [GrpcLoadBalancerTest.kf](../../tests/GrpcLoadBalancerTest.kf) | Configuration, weighted distribution, least-in-flight selection, ejection, cooldown, all-target fallback, probes, and mutual TLS |

The same runner includes [BoxTest.kf](../../tests/BoxTest.kf) for the M0 etcd
service/API and [WorkerTest.kf](../../tests/WorkerTest.kf) for M1 membership,
session expiry/fencing, registration concurrency, partitions, backoff, and CP
restart. [ClusterTest.kf](../../tests/ClusterTest.kf) verifies shared credentials
and standard code 9 mapping. See the [worker guide](../workers.md) and the
[managed cluster test](../../scripts/test-cluster.sh) for real bootstrap/join recovery.

Tests need permission to bind loopback ports. Generated certificates under
`target/test-certs` are fixtures for local tests, not deployed identities.
