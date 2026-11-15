# gRPC attention points

These constraints apply to the current source in `engine.grpc`. Account for them
when deciding which requests, authentication, and health behavior a service can
rely on.

## Payloads and limits

Payloads are serialized protobuf bytes. The module buffers a full message in
memory and supports unary calls only. It does not decode messages or validate
their schema. A mismatched protobuf schema can produce an RPC that succeeds at
the transport level while the application interprets the payload incorrectly.

The client rejects requests larger than 4 MiB (4,194,304 bytes) with `GRPC001` and
sets the same inbound response limit. The server uses gRPC's default 4 MiB inbound
request limit and has no additional application response-size cap. Oversized
received messages fail with RESOURCE_EXHAUSTED (8). Forwarded requests and replies
also pass through the backend client's limits.

## Method names and metadata

Method names have the form `package.Service/Method`, without a leading slash.
Identifiers begin with a letter or underscore and continue with letters, digits,
or underscores. Dots separate service-name components; the method identifier
cannot contain a dot. Hosts must be nonblank host names or IP addresses without
a URL scheme or path.

Client metadata is per call and does not leak into later calls. Keys allow
lowercase ASCII letters, digits, dot, dash, and underscore. Values must contain
printable ASCII characters, from space through `~`. Binary `-bin` keys,
`grpc-` prefixes, `content-type`, `te`, and `user-agent` are rejected.

The Kof server handler receives only the payload. It cannot inspect incoming
metadata, the peer identity, deadline, or cancellation context through this API,
and cannot return response headers or trailers. Client authorization metadata can
reach an external server that handles it, but this handler API does not implement
authorization based on those headers.

## Forwarding and deadlines

The balancer creates a new backend call with its own timeout and empty metadata.
It does not propagate caller authorization headers, tracing identifiers, inbound
deadlines, or cancellation context. An inbound call that times out can leave
backend work running until the backend call finishes or its separate deadline
expires. Front-door mutual TLS authenticates the caller connection; backend
mutual TLS authenticates the balancer connection using its configured identity.

Client calls are blocking, channels are reused, and automatic retry is disabled.
A timeout does not prove a mutating operation was never applied. Add an
application idempotency contract before retrying such operations.

## Status mapping

`GrpcResponse.ok()` means code 0. Error responses carry no payload; a nonzero
`handleResponse` result sends its code and description but discards its payload.
An OK result sends bytes but does not carry its description over the wire.
Thrown handler failures become UNKNOWN (2) with the thrown message, so keep
sensitive details out of exception text sent to callers.

The client maps exception-message status names through `grpcStatusCodes()`.
**FAILED_PRECONDITION (9) is currently missing from that map**, so it becomes
UNKNOWN (2), with the original failure text as the description. Unrecognized
exception messages also become UNKNOWN. The mapper depends on the Java error
message format; keep the independent interoperability tests when changing gRPC
or Kof versions.

## Health check semantics

**Every nonzero status currently contributes to ejection**, including application
errors such as PERMISSION_DENIED and UNIMPLEMENTED. `healthFailure` declares a
narrower classification in `GrpcLoadBalancer.kf`, but the observation methods do
not call it. The behavior described here follows those active methods. A service
that returns expected application errors can therefore be ejected.

Probes send an empty request without metadata and consider only code 0 a success.
They do not decode protobuf readiness fields. For example, an OK response from
the standard health service can contain NOT_SERVING and still clear ejection.
Choose a probe method whose RPC status expresses the readiness you need.

Probes visit every target sequentially, including ejected ones. The interval is a
sleep between sweeps and also the deadline for each individual probe, not a fixed
per-target sampling frequency. Probe failures increment the same `failures`
counter as traffic failures; probe successes do not increment `successes`.
Those two counters therefore cannot be used directly as a traffic error ratio.

Cooldown expiry makes a target eligible without proving recovery. When every
target is ejected, the balancer still attempts one of them. A report's `healthy`
flag describes eligibility rather than a verified readiness state. Target weights
allocate schedule entries proportional to their sum, so keep weights modest;
least-in-flight selection does not use them.

## Concurrency and Kof interop

Register and configure on one thread before startup. Handler callbacks run
concurrently; use atomics or other synchronization for shared application state.
Use `finally` to release owned resources. Kof 0.7.0 has several constraints that
also apply to application code and module extensions:

- Keep `spawn` statements outside `try/finally`; this compiler version can crash
  lowering that shape.
- Declare handler lambdas outside `try/finally` too. Compiling a handler lambda
  inside such a block can also raise COMP002 in the current compiler. The usage
  examples register handlers before entering their cleanup blocks.
- Captured-object members accessed from lambdas or spawned tasks must be public
  to avoid `IllegalAccessError`. A public method can use private state internally.
- Avoid `Map<String, Bool>`; its generated bytecode can fail verification.
- Keep imported Kof types in matching files and explicitly import record and
  enum types. A directory contains a module and can contain only one `main()`.
- Keep nested Java types and Java SAM adaptation behind the existing top-level
  Java shims. Kof lambdas do not adapt safely to foreign SAM parameters at runtime.
- Java generic calls can require explicit `as Object` and `as Byte[]` casts;
  preserve the working casts in the module when refactoring.
- `catch (String error)` catches Java runtime exceptions, not checked exceptions.
  Codecs must wrap checked protobuf parsing failures as runtime exceptions if
  Kof handlers need to map malformed requests to an application gRPC status.

Further compiler constraints are recorded in [AGENTS.md](../../AGENTS.md).

## Shutdown semantics

Close is idempotent and cancels in-flight calls through immediate transport
shutdown. It does not drain requests gracefully. Client and server close return
whether their own termination wait completed, waiting up to two seconds each.

Balancer close signals its prober to stop, closes the server, then closes every
target client. It returns the server's termination result and ignores target
client return values; a `true` result does not prove every backend client has
terminated. There is no join on the spawned prober. With many targets, sequential
client waits can make total close time longer than two seconds. Closed instances
cannot be reopened.

## TLS setup

Use trust bundles, PEM certificate chains, and unencrypted PKCS#8 private keys.
Server certificates must match the host used by the client. Missing, malformed,
or unreadable files fail during credential construction; handshake trust failures
appear when calling the peer. Credentials are loaded at construction and require
object replacement after rotation. TLS never falls back to plaintext.

Certificate issuance, rotation orchestration, revocation policy, and application
authorization remain application responsibilities. The generated integration
certificates are temporary test fixtures.

## Troubleshooting

| Symptom | Check |
| --- | --- |
| `GRPC001` | Method and host format, port range, positive timeout, metadata rules, payload size, or duplicate configuration |
| `GRPC002` | Registration after start, repeated start, operation after close, missing routes or targets, or enabling probes at the wrong time |
| UNIMPLEMENTED (12) | Exact wire service and method name, registered handler or route, and backend API compatibility |
| UNAVAILABLE (14) | Listener and target port, reachability, TLS trust, host-name matching, and peer credentials |
| DEADLINE_EXCEEDED (4) | Connection startup, handler latency, and the distinct caller and forwarding deadlines |
| `UnsupportedClassVersionError` | Use Kof's embedded JDK when loading `kof.jar`; system Java 21 is too old for its Java 25 classes |
| Missing `engine.grpc` class | Build Java shims first and include both `target/classes` and `target/kof` on the runtime classpath |
| Removed packages still resolve | Clean Maven outputs before rebuilding after a source move |
| Type checking passes but execution fails | Build and run the artifact; see the Kof interop constraints above |

Run the [integration tests](grpc_dependencies.md#run-tests) after changing the Java
boundary, credentials, status mapping, concurrency, or lifecycle behavior.
