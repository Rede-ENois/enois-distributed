# AGENTS.md

Kof coding notes for `enois-distributed` — the language facts, conventions
and limitations that apply when writing Kof code in this project, so they do
not have to be re-derived from context. Facts marked "verified" were
confirmed with minimal compile/run probes against the toolchain below; if a
probe falsifies one, update this file.

## Toolchain facts needed to compile Kof here

- Kof 0.7.0 distribution: `~/.local/share/kof/kof-0.7.0-linux-x86_64/`
  (`bin/kof`, `lib/kof.jar`, embedded `jdk/`). `lib/kof.jar` contains JDK 25
  class files (class version 69): any javac or source-launcher run against
  it must use the distribution's embedded `jdk/bin/java`, never the system
  JDK.
- Maven is not on PATH; the scripts expect `MVN=/tmp/apache-maven-3.9.9/bin/mvn`.
- Build produces `target/kof` (Kof classes), `target/classes` (Java interop)
  and `target/classpath.txt` (build-time dependency paths). It assembles executable
  jars, launchers and a linked Java 25 runtime under `target/enois/`. Source
  launchers only execute that tree; `scripts/build-env.sh` discovers Kof for
  building/testing. Runtime launchers never discover Kof/Maven or compile code.
- `scripts/package.sh` archives a completed build into `dist/`; it does not build.
  `VERSION` sets the minimum version; main-branch releases increment numeric
  `vMAJOR.MINOR.PATCH` tags, reusing the tag on a rerun of the same commit. Keep
  publishing after tests and asset upload, and keep the release workflow serialized.
- Kof language reference: `/home/mrfoxxo/tools/kof4j/`
  (`learn/NN-*.md`, `docs/language-reference/*.md`).

## Module and file rules

- Runtime names are `enois-cp` (control-plane node), `enois-worker` (worker node),
  and `enoisctl` (administration client). Use these names for launchers, app
  directories, and build outputs. Environment prefixes are `CP_*` (including
  the CP destination used by workers/CLI), `WORKER_*`, and `ETCD_*`. The M0
  `box` source/wire namespace is legacy bootstrap code, not another node role.

- Shared implementation packages match their paths: registry types use
  `internal.control.registry` in `src/internal/control/registry`; shared ID/text
  validation lives in `internal.control` in `src/internal/control/NodeValidation.kf`.
  The worker uses `internal.worker` in `src/internal/worker`.
  Java helpers follow their own package paths under `src/interop/internal`.
  Shared control codecs use `internal.control`; control API fixtures use
  `internal.control.testing` under `tests/interop/internal/control/testing`.
  Keep the generated protobuf package `control.protocol` and gRPC wire names
  independent from implementation package moves. `src/api`, `src/cmd`, and
  the `reconciler`, `routing`, gateway, and data-access directories remain
  reserved for later work.
- A module is the source root passed to the compiler: recursively collected
  `.kf` files share a module, and it may contain exactly one `main()` (PKG002 otherwise).
  Building a single file compiles the whole containing directory. Library
  packages (`src/engine/grpc`) therefore have no `main()`; only the app entry
  point does.
- Separate executables live in `apps/enois-cp`, `apps/enoisctl`, and `apps/enois-worker`,
  outside the shared `src` root. `scripts/CompileApps.java` compiles each with `src` as a
  dependency source root; each entry point has no package (its own module root)
  and emits `Default.Main` into its own `target/enois-cp`, `target/enoisctl`, or
  `target/enois-worker` directory.
- Top-level functions of the same package resolve across files without
  imports (shared `validateGrpcMethod` lives in `GrpcClient.kf`, used by
  `GrpcServer.kf` too). Cross-file *types* of the same package are imported
  explicitly (`import engine.grpc.GrpcResponse`), and `import pkg.Name`
  resolves to a file `pkg/Name.kf`: a type declared inside another file
  (e.g. an enum inside `GrpcLoadBalancer.kf`) cannot be imported by name —
  give every imported type its own file (PKG006). `import pkg` (directory
  import) pulls all files of the package instead.
- `var` is only allowed inside functions; there is no top-level mutable
  state and no module-level constants. Use functions returning values where
  a constant is needed (e.g. `grpcStatusCodes()`).
- `kof check` does not catch lowering bugs; the trusted verification is
  `kof build` plus actually running the artifact.
- Verified with probes, Kof 0.7.0: `Int as Long` casts work; the `kof.time`
  namespace needs `import kof.time` and gives `time.now() -> Long` (epoch
  millis) and `time.sleep(Int ms)` usable inside spawned tasks; `Set` via
  `setOf<String>()` works (`add`/`contains`/`size`); enum `==`/`!=` between
  constants works; a Java method expecting `long` does not widen an `Int`
  argument (`CountDownLatch.await(2, TimeUnit)` → SEM025; pass `2000L`).

## Language conventions used in this codebase

- Records: field access without parentheses (`response.code`), methods with
  parentheses (`response.ok()`). Do not mix.
- Collections are mutable: `Map` (`put`/`get`/`containsKey`/`keys`/`values`/
  `remove`), `List` (`add`), `Set` (`add`/`contains`/`size`), created via
  `mapOf`/`listOf`/`setOf` with alternating key/value pairs.
- `Map.get` returns `V?`; null-narrow with `if (x != null)` before use —
  after the check the compiler treats the value as non-null.
- There is no `String(byte[])` constructor in Kof (SEM015); decode bytes via
  a Java helper or keep the payload opaque.
- Two-argument `assert(condition, "message")` is available; the message must
  be a string literal (computed messages are PARSE087), so debug values go
  through `println` instead.
- Kof strings are the error channel for user-level validation: `throw "GRPC001: ..."`
  with a stable `GRPC001` (invalid input) / `GRPC002` (lifecycle) prefix.
- String building uses `+` concatenation; char comparisons are allowed
  (`c >= 'a' && c <= 'z'`), and `charAt(i)` returns `Char` (cast to `Int`
  with `as Int` for numeric comparison).
- Lambdas: `(Byte[] request) -> GrpcResponse` types; single-expression
  bodies with braces `{ ... return ... }` for multi-line logic.
- The public Kof faces are `GrpcClient`, `GrpcServer`, `GrpcResponse`,
  `GrpcLoadBalancer`, `GrpcBalance`, `GrpcTargetReport` and the `grpc*`
  credential helpers in `src/engine/grpc`; keep their signatures stable, the
  tests cover them as a contract.

## Java interop from Kof (verified, Kof 0.7.0)

- Kof `Byte[]` bridges to Java `byte[]` at the ABI level: a Kof class may
  implement a top-level Java interface whose signature uses `byte[]`, and
  calls cross correctly in both directions.
- Kof lambdas do NOT adapt to foreign Java SAM parameters: the typer accepts
  the call, the runtime throws `IncompatibleClassChangeError`. Write a Kof
  adapter class that implements the Java interface instead
  (`GrpcBytesHandler`/`GrpcResponseHandler` implement `UnaryHandler`).
- Nested Java types (`Outer.Inner`) cannot appear in any Kof type position —
  `implements`, parameter types, field types, collection value types. The
  emitted constant-pool reference drops the package (`RawGrpc/UnaryHandler`)
  and loading fails with `NoClassDefFoundError`. Nested static access is
  SEM025; importing a nested type is PKG006. Method calls on *values* of
  such types are fine. Keep nested types behind the tiny Java shims in
  `src/interop/engine/grpc/`.
- Generic Java methods infer `Object` as the type argument regardless of the
  actual descriptor types: `ClientCalls.blockingUnaryCall(...)` needs
  `payload as Object` and `reply as Byte[]`. There is no implicit upcast —
  passing/returning `Byte[]` where `Object` is expected needs an explicit
  `as Object`.
- `catch (String e)` catches Java `RuntimeException` and binds the exception
  message; a message-less exception binds the string `"null"`. Checked Java
  exceptions (including protobuf's `InvalidProtocolBufferException`) escape it;
  normalize decoding failures to `IllegalArgumentException` in Java codecs
  before returning to Kof (see `internal.control.NodeCodec`). This is the
  intended failure path for foreign exceptions (gRPC statuses arrive as
  `"NAME: description"` / `"NAME"` messages, mapped back to numeric codes by
  `grpcFailure()`/`grpcStatusCodes()` in Kof).
- Static fields on imported Java classes work (`CallOptions.DEFAULT`,
  `Status.UNKNOWN`, `Status.fromCodeValue(...)`).
- Java constructor arguments using a Kof implementation need an explicit cast
  to the interface (`new Thread(BoxShutdown(box) as Runnable)`); without it,
  Kof emits a nonexistent constructor taking the concrete Kof class and raises
  `NoSuchMethodError` at runtime.
- Wildcard-typed Java builders (e.g. `ServerBuilder<?>`): assigning the
  builder to a `var` and calling further setters as statements is the safe,
  proven form; method chains are fine only where a concrete return type is
  inferred (`Grpc.newServerBuilderForPort(...).build().start()`).
- Qualified instantiation `new java.io.File(path)` is allowed per the
  language reference; this codebase imports the class and writes
  `new File(path)`.
- Enum constants and nested access happen only inside the Java shims;
  Kof reaches them exclusively through their static factory functions
  (`RawGrpc.unaryMethod`, `RawGrpc.headerKey`, `RawGrpcServer.unary`,
  `RawGrpcServer.mtls`).

## Managed CP clusters

- `enois-cp init|join|start` owns a local etcd process and private journal under
  `CP_STATE_DIR`. No-argument mode retains the standalone external-etcd lifecycle.
- Default init/join require root and install `enois-cp@<node>.service`: root-run
  CP supervises its etcd child, systemd restarts CP and enables boot startup.
  Readiness notification comes after admission. State defaults to `/var/lib/enois`,
  installed code to `/opt/enois`, private environment to `/etc/enois`. Never put
  admission secrets in unit arguments/environment files. Reuse matching services,
  refuse foreign units/etcd listeners, and close node.lock before systemd starts.
- `--foreground` explicitly bypasses service installation for tests/diagnostics.
  System service tests use an isolated manager and offline systemd enable/verify;
  never enable test services in the host manager or reboot it.
- Systemd WorkingDirectory/EnvironmentFile are scalar paths: do not wrap them in
  quotes. ExecStart uses argument quoting. Reject systemd-analyze diagnostics
  even when verify exits 0: ignored EnvironmentFile directives lose CP_STATE_DIR
  and make start search a fallback directory without the saved node journal.
- Managed init generates a shared 256-bit administrator credential when omitted;
  `admin.token` is private and reused by restarts and the local CLI. First join
  needs the same secret, separately from its scoped CP join token.
- `EtcdInstaller` downloads pinned v3.6.5 AMD64/ARM64 artifacts, verifies upstream
  SHA-256 before extraction, and atomically installs under the node's `bin/`.
  `ETCD_BIN` bypasses download with executable/v3.6 validation. Provision before
  requesting membership changes; never install globally or overwrite etcd data.
- Cluster policy is Kof in `src/internal/control/coordinator`; Java helpers in
  `src/interop/internal/control/coordinator` handle protobufs, process ownership,
  atomic local journals, and filesystem locks. Keep etcd's membership/Txn field
  numbers compatible with its upstream v3.6 schema.
- Persist join intent before MemberAdd, add only learners, and promote only after
  etcd catch-up and CP listener checks. etcd revision comparisons serialize state
  changes across CPs. Never reset initialized data or use force-new-cluster.
- Managed mode uses the `WorkerCredentials` interface with `EtcdEnrollmentStore`;
  standalone mode uses the local `EnrollmentStore`. High-frequency worker sessions
  remain local; do not claim transparent worker failover between CPs.
- `scripts/test-cluster.sh` verifies real three-node bootstrap/join/recovery;
  `tests/ClusterTest.kf` covers shared credentials and gRPC code 9 preservation.

## Runtime behaviors discovered with Kof + gRPC (verified)

- Worker admission requires CP-issued per-node enrollment tokens. `CP_ADMIN_TOKEN`
  gates issuance through `enoisctl register NODE_ID`; `WORKER_TOKEN` gates every
  NodeRegistry registration. Token hashes/expiry live in `CP_ENROLLMENT_FILE`
  for standalone mode and in etcd for managed clusters;
  keep tokens out of logs and node inspection. Java helpers in
  `src/interop/internal/security` own JDK crypto and atomic file I/O; registration
  and authorization policy stay in Kof. Tests use isolated stores under `target`.

- Registering a second gRPC service definition with the same service name
  silently replaces the first (`UNIMPLEMENTED` for the lost methods);
  methods must be grouped per service before `addService`. The Kof server
  does this grouping itself (`byService` map in `GrpcServer.kf`).
- `Status.toString()` renders `"NAME: description"` or `"NAME"`; that
  message is what `catch (String e)` sees on the client.
- Handler lambdas run concurrently on transport threads; never assume
  ordering between calls. Selection state shared by handler threads and
  spawned tasks goes through `java.util.concurrent.atomic` (importable from
  Kof); collections are mutated only during the configuration phase, before
  the server starts.

## Known upstream bugs and workarounds (Kof 0.7.0)

- Two consecutive `close()` statements on one variable in the same block trigger
  the ownership checker (MEM001), even for idempotent APIs. Test the repeated
  close outside the cleanup block, as in `WorkerTest.kf` and `BoxTest.kf`.
- `spawn` inside a `try/finally` crashes the compiler (COMP002,
  `StatementLowererTry` `NoSuchElementException`). Keep `spawn` statements
  outside `try` blocks; the tests carry a comment pointing here.
- A lambda or `spawn` body may only touch `public` members of the captured
  object. The typer accepts `this.privateField` / `this.privateMethod()`
  inside the lambda, the runtime raises `IllegalAccessError` (the lambda
  class is outside the nest). Shape the code so lambda entry points are
  public methods that use privates in their own bodies
  (`GrpcLoadBalancer.forward`/`probeLoop` are public for this reason).
- `Map` with `Bool` values crashes the verifier: `Map<String, Bool>` stores
  a boxed `Boolean` but comparisons/asserts lower it as an int
  (`VerifyError: Boolean is not assignable to integer`). Never use `Bool`
  as a `Map` value; `Int` values are fine.
- `kof translate` translates simple Java (verified on the trivial
  `UnaryHandler` shim) but rejects qualified/nested types with
  "qualified type (`new pkg.Class(...)`) is not resolved by the translator".
  Its output still needs manual fixes for the generic `Object` inference
  rule above; treat translation as a starting point, not a source of truth.
