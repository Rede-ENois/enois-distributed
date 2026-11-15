# enois-distributed

É Nóis Distributed System.

Milestone 1 adds the Linux **box** application: an etcd polling service and a
gRPC API behind the existing load balancer, plus a separate **box-client**.
See [the box guide](docs/box.md) for startup, configuration, API examples, and
end-to-end verification against etcd.

```sh
./scripts/build.sh
ETCD_ENDPOINT=http://127.0.0.1:2379 ./scripts/box
# In another terminal:
./scripts/box-client health
```

The first component is a Kof **JVM unary gRPC client and server** in
[`src/engine/grpc`](src/engine/grpc). Both accept serialized protobuf messages,
so they interoperate with existing services without inventing a control-plane
protocol.

The second component is a Kof **gRPC application load balancer**
([`GrpcLoadBalancer.kf`](src/engine/grpc/GrpcLoadBalancer.kf)) built on both: a
gRPC server front door that forwards each routed unary call to one backend
target over a pooled `GrpcClient`, with weighted round robin and
least-in-flight policies, passive health tracking (ejection after consecutive
failures, recovery after a cooldown), optional active health checks and a
per-target report for observability. It is the first edge piece of the
traffic-distribution plan in
[`docs/ideation/distributed_system.md`](docs/ideation/distributed_system.md).

Kof's gRPC DSL and `.proto` code generation are still planned in the local
Kof project. This implementation uses the supported JVM interop path and
gRPC Java 1.85.1, and is written to be as much Kof as the language allows:
channel and server ownership, input validation, defaults, deadlines,
credentials, service grouping, the call itself, failure mapping and the
full lifecycle live in Kof
([`GrpcClient.kf`](src/engine/grpc/GrpcClient.kf),
[`GrpcServer.kf`](src/engine/grpc/GrpcServer.kf)). The Java side is a thin
boundary only for the three constructs Kof 0.7.0 cannot express:
[`RawGrpc.java`](src/interop/engine/grpc/RawGrpc.java) names the
nested gRPC types (`MethodDescriptor.Marshaller`, `MethodType`,
`Metadata.Key`) behind two factory functions,
[`RawGrpcServer.java`](src/interop/engine/grpc/RawGrpcServer.java)
tunnels the nested `ServerCalls.UnaryMethod` SAM and the nested
`TlsServerCredentials.ClientAuth` enum, and
[`UnaryHandler.java`](src/interop/engine/grpc/UnaryHandler.java) is
the callback interface the Kof adapter classes implement. Client status
failures arrive as `NAME: description` messages and are mapped back to
numeric codes in Kof via `grpcStatusCodes()`. The boundary requires no
changes to Kof itself; this is a JVM implementation, so Kof Native cannot
host it (gRPC Java is JVM-only).

## Build and test

Requires the official Kof 0.7.0 distribution, Maven 3.9+, a JDK 21+ for
Maven, and OpenSSL for the integration tests. The test runner uses Kof's
embedded JDK to match the compiler/runtime shipped in that distribution.

```sh
./scripts/build.sh
./scripts/test.sh
```

Set `KOF` or `MVN` to use a different executable. Set `KOF_ROOT` if your Kof
installation does not have the standard `bin/kof` and `lib/kof.jar` layout.

Build output is `target/kof` (Kof classes), `target/classes` (JVM interop)
and `target/classpath.txt` (resolved runtime dependencies). Include these
and Kof's `lib/kof.jar` on the runtime classpath. Compile your application
entry point alongside the Kof sources, using `[sources] app = "src"` in
`kof.toml`; `build.sh` already does this.
Tests use Kof's named `test` blocks and an independent loopback gRPC server
whose messages use generated protobuf `StringValue` classes. They cover
Unicode and empty messages, metadata isolation, channel reuse, status
propagation, deadlines, cancellation, limits, validation, unavailability
and mutual TLS. The server has its own tests: an independent
generated-protobuf client ([`GrpcProbe`](tests/interop/engine/grpc/testing/GrpcProbe.java))
calls Kof handlers over the wire, covering the same surface plus
registration and lifecycle rules, handler failures, concurrent handlers and
a mutual-TLS server. Certificates are generated under the ignored `target/`
directory. `CompileTests.java` uses Kof's public test compiler API because
`kof test` currently has no external-classpath option.

## Use from Kof

For example, an application entry point in `src/Main.kf` can call the
standard gRPC health service (if the server exposes it):

```kof
import engine.grpc

main() {
    var client = grpcMtls("control.example.org", 443,
        "certs/ca.pem", "certs/node.pem", "certs/node.key")
    try {
        // An empty protobuf HealthCheckRequest selects the whole server.
        var reply = client.unary("grpc.health.v1.Health/Check", new Byte[0],
            3000L, mapOf("x-request-id", "health-001"))
        println("RPC status: " + reply.code())
        // Decode reply.payload() with the service's protobuf schema.
        // RPC success alone does not mean HealthCheckResponse is SERVING.
    } finally {
        client.close()
    }
}
```

Connection helpers:

- `grpcTls(host, port)` verifies the server using system trust roots.
- `grpcTls(host, port, trustPem)` uses a PEM trust bundle.
- `grpcMtls(host, port, trustPem, certificatePem, keyPem)` additionally
  presents a client certificate chain and unencrypted PKCS#8 private key.
- `grpcPlaintext(host, port)` explicitly selects unencrypted local development.

TLS verifies peer certificates and host names. It never falls back to
plaintext. Credentials are loaded when the client is created; recreate the
client after certificate rotation. Missing or malformed PEM files propagate
Java configuration/I/O exceptions during setup.

`unary(method, payload)` uses a five-second deadline and no application
metadata. The four-argument overload accepts a positive deadline in
milliseconds and `Map<String, String>` metadata. Methods use
`package.Service/Method`, without a leading slash. Keys must be lowercase
ASCII; values must be printable ASCII. Binary metadata and reserved
transport headers are rejected. Supply authorization metadata explicitly
when the service requires it.

`GrpcResponse` contains the standard numeric gRPC `code`, `description`
and serialized protobuf `payload`; `ok()` means `code == 0`. Remote and
transport failures return their gRPC status, including `DEADLINE_EXCEEDED`
(4), `PERMISSION_DENIED` (7), `RESOURCE_EXHAUSTED` (8), `UNIMPLEMENTED` (12)
and `UNAVAILABLE` (14). Invalid local input throws a Kof string prefixed
`GRPC001`; calling a closed client throws `GRPC002`.

## Serve from Kof

The server mirrors the client: handlers are Kof lambdas over serialized
protobuf bytes. Handlers must be registered before `start()`; the reply the
handler produces is what the client receives as `GrpcResponse`.

```kof
import engine.grpc
import engine.grpc.GrpcResponse

main() {
    var server = grpcServerPlaintext(50051)
    server.handle("enois.testing.Echo/Echo", (request: Byte[]) -> request)
    server.handleResponse("enois.testing.Echo/Denied",
        (request: Byte[]) -> GrpcResponse(7, "access denied", new Byte[0]))
    server.start()
    println("listening on port " + server.port())
}
```

- `handle(method, handler)` answers OK with the `Byte[]` the handler
  returns.
- `handleResponse(method, handler)` returns a full `GrpcResponse` and the
  client receives its `code`, `description` and `payload` unchanged; the
  code becomes the numeric gRPC status.
- An unregistered method is `UNIMPLEMENTED` (12). A handler that throws
  fails the call as `UNKNOWN` (2) carrying the Kof exception message as the
  description.
- `handle` and `handleResponse` reject duplicate registrations and invalid
  method names (`GRPC001`); registering or starting after `start()`/`close()`
  throws `GRPC002`. `start()` binds the port (0 selects an ephemeral one;
  `port()` reports the bound port). Java bind or credential failures
  propagate as Java exceptions during startup.
- `close()` cancels in-flight calls, waits up to two seconds for release,
  and returns whether termination completed; calling it again is safe.

Server connection helpers:

- `grpcServerPlaintext(port)` explicitly selects unencrypted local
  development.
- `grpcServerTls(port, certificatePem, keyPem)` presents the PEM
  certificate chain and unencrypted PKCS#8 private key.
- `grpcServerMtls(port, certificatePem, keyPem, trustPem)` additionally
  requires client certificates signed by the trust bundle.

TLS verifies peer certificates and host names. It never falls back to
plaintext. Credentials are loaded when the server is created; recreate the
server after certificate rotation. Missing or malformed PEM files propagate
Java configuration/I/O exceptions during setup.

Inbound requests are limited to 4 MiB by the transport default; oversized
requests fail with `RESOURCE_EXHAUSTED` (8). Responses are streamed without
a server-side size cap, and the client enforces its own 4 MiB limit.
Handler lambdas run concurrently on transport threads; a handler must not
assume ordering between calls. Requests and responses are raw protobuf, so
a standard generated client or server can replace either side of the wire.

On the client side, requests and decoded responses are limited to 4 MiB.
Channels are reused, and automatic retries are disabled. Repeated calls
need application-level idempotency when they can cause side effects.
`close()` cancels in-flight calls, waits up to two seconds for channel
termination, and returns whether termination completed; calling it again
is safe.

This increment supports unary RPCs on the JVM, both directions. Streaming,
response metadata, `.proto` generation, certificate provisioning/revocation
and control-plane authorization belong to subsequent components. One
upstream note: Kof 0.7.0 crashes (`COMP002`) when a `spawn` statement is
lowered inside `try/finally`; the tests keep `spawn` outside `try` blocks
until that is fixed.

## Balance with the load balancer

The load balancer is a gRPC server that forwards routed unary calls to one of
its backend targets. Handlers are not registered per method; routes are, and
the backend answer becomes the client's answer, including its numeric status
(a backend `PERMISSION_DENIED` reaches the caller as `PERMISSION_DENIED`).

```kof
import engine.grpc
import engine.grpc.GrpcBalance

main() {
    var balancer = grpcLoadBalancerPlaintext(8080)
    balancer.target("api-1", "10.0.0.11", 50051, 3)
    balancer.target("api-2", "10.0.0.12", 50051, 1)
    balancer.route("enois.testing.Echo/Echo")
    balancer.balance(GrpcBalance.LEAST_INFLIGHT)
    balancer.timeout(2000)
    balancer.ejectAfter(2)
    balancer.cooldown(5000)
    balancer.start()
    println("balancing on port " + balancer.port())
    // Optional active prober: calls the method with an empty payload against
    // every target each interval and records the result as health.
    balancer.healthChecks("grpc.health.v1.Health/Check", 1000)
}
```

Front door helpers mirror the server ones:

- `grpcLoadBalancerPlaintext(port)` explicitly selects unencrypted local
  development.
- `grpcLoadBalancerTls(port, certificatePem, keyPem)` presents the PEM
  certificate chain and unencrypted PKCS#8 private key.
- `grpcLoadBalancerMtls(port, certificatePem, keyPem, trustPem)` additionally
  requires client certificates signed by the trust bundle.

Backend targets use the client credential ladder:
`target(name, host, port, weight)` is plaintext, `targetTls(...)` verifies
with the system trust roots, `targetTls(..., trustPem)` with a PEM bundle and
`targetMtls(..., trustPem, certificatePem, keyPem)` presents a client
identity. Channels are created when the target is added and connect on first
use; recreate the balancer after certificate rotation. Missing or malformed
PEM files propagate Java configuration/I/O exceptions during setup.

Configuration happens before `start()`, which validates that at least one
target and one route exist (`GRPC002` otherwise). Ports, host names, weights,
tunables and duplicates are rejected with `GRPC001`; calls after
`start()`/`close()` throw `GRPC002`. The defaults are a 5000 ms forwarding
deadline, ejection after 2 consecutive failures and a 5000 ms cooldown.

Balancing policies:

- `GrpcBalance.ROUND_ROBIN` walks a schedule expanded by weight (weight 3:1
  yields alpha, alpha, alpha, beta, alpha, ...).
- `GrpcBalance.LEAST_INFLIGHT` picks the target with fewer forwarded calls in
  flight; healthy targets always win over ejected ones and ties stay with the
  earliest registered target.

Health tracking is passive by default. UNKNOWN (2), DEADLINE_EXCEEDED (4),
RESOURCE_EXHAUSTED (8), INTERNAL (13), UNAVAILABLE (14) and DATA_LOSS (15)
count as failures; application rejections (validation, auth, missing method)
prove the target answers and never count. A target that reaches the failure
threshold is skipped until the cooldown ends; when every target is out of
rotation the schedule position is used anyway — trying a degraded target
beats failing closed. `healthChecks(method, intervalMs)` starts one
background prober (interval at least 100 ms; the probe deadline equals the
interval) that calls the method with an empty payload against every target
and records the result as health; probe successes never inflate the traffic
counters, and `close()` stops the prober.

`targets()` returns one `GrpcTargetReport` per target in registration order:
name, host, port, weight, `healthy`, `inFlight`, `successes` and `failures`.

Forwarding limits: the handler face carries no inbound deadline or metadata,
so the balancer replaces the client's deadline with its own `timeout` and
does not forward headers; requests and answers are the raw protobuf payload.
The client-side 4 MiB limit applies to forwarded payloads. The backend's
answer is passed through unchanged for OK and becomes the numeric gRPC status
otherwise. `close()` stops the prober, cancels in-flight calls, waits up to
two seconds for release and closes every target channel; calling it again is
safe.

Test coverage lives in [`tests/GrpcLoadBalancerTest.kf`](tests/GrpcLoadBalancerTest.kf):
configuration and lifecycle rules, weighted round robin distribution,
least-in-flight selection, ejection and cooldown recovery, panic-mode routing,
active health checks, an independent generated-protobuf client through the
balancer and an mTLS front door.

Implementation references: the same upstream note about `spawn` inside
`try/finally` applies to the prober. Verified Kof 0.7.0 facts that shaped the
code: lambda and `spawn` bodies must only touch `public` members of the
captured object (private field/method access raises `IllegalAccessError` at
runtime), `Map` values of type `Bool` crash the verifier (boxed Boolean
lowered as an int), `assert` messages must be string literals (`PARSE087`)
and Java `CountDownLatch.await(long, TimeUnit)` needs a `Long` argument.

Implementation references: local Kof `learn/21-java-interoperability.md`,
`learn/23-testing.md`, `learn/24-build-tools.md`,
`docs/language-reference/modules.md`, `CompilerDriver`, `ExternalClasspath`
and `StatementLowererTry`; the official
[gRPC Java preserialized-message example](https://github.com/grpc/grpc-java/tree/v1.85.1/examples/src/main/java/io/grpc/examples/preserialized)
shows the same raw-protobuf boundary. Kof 0.7.0 limitations that shape the
boundary, each verified with a minimal probe: nested Java types cannot be
named in any Kof type position (`implements`, parameters, fields — the
emitted class reference drops the package), so the boundary classes own
them; Kof lambdas do not adapt to foreign SAM interfaces at runtime, so the
adapters are Kof classes implementing the Java interface; generic Java
methods infer `Object` type arguments, so `blockingUnaryCall` needs explicit
`as Object`/`as Byte[]` casts at the call site; `kof translate` handles the
simple shim (`UnaryHandler.java`) but rejects the nested/anonymous-heavy
ones ("qualified type … is not resolved by the translator").
