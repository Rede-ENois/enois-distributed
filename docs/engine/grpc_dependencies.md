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
| `maven-compiler-plugin` | 3.14.1 | Compile `src/interop` and `tests/interop` for Java 21 |
| `maven-dependency-plugin` | 3.8.1 | Write dependency classpaths consumed by the scripts |

Maven resolves transitive dependencies. The production module accepts bytes and
does not include a `.proto` generation step. Applications that encode generated
messages must add their generated classes and protobuf runtime to their own
compile and runtime classpaths; the test-only `grpc-protobuf` dependency does not
provide a production codec API for this module.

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
| `target/classes` | Java shims in `engine.grpc` |
| `target/kof` | Compiled Kof sources, including `engine/grpc` |
| `target/classpath.txt` | Resolved runtime dependency jars |
| `target/test-classes` | Java integration fixtures |
| `target/kof-tests` | Compiled Kof tests and their generated runner |
| `target/test-classpath.txt` | Resolved test dependency jars |
| `target/test-certs` | Generated test CA, identities, and private keys |

The normal build clears `target/kof`. After moving or deleting Java sources, run
`"${MVN:-mvn}" -B -q clean` first to remove stale Java classes too.

## Run an application

Put an application entry point at `src/Main.kf` as shown in the
[usage guide](grpc_usage.md), then build. With the standard Kof installation
layout, launch it with:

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

Tests need permission to bind loopback ports. Generated certificates under
`target/test-certs` are fixtures for local tests, not deployed identities.
