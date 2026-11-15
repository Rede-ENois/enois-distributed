# gRPC module architecture

The module separates application policy in Kof from a small Java boundary needed
by Kof 0.7.0. Both sides use package `engine.grpc`; their source roots and build
outputs differ. The Java code does not own channels, balancing, or application
validation.

## Source responsibilities

| Source | Responsibility |
| --- | --- |
| [GrpcClient.kf](../../src/engine/grpc/GrpcClient.kf) | Reusable channel, blocking unary calls, per-call metadata, deadlines, credentials, input validation, and failure mapping |
| [GrpcServer.kf](../../src/engine/grpc/GrpcServer.kf) | Handler adapters, grouping methods by service, listening server, credentials, and lifecycle |
| [GrpcResponse.kf](../../src/engine/grpc/GrpcResponse.kf) | `code`, `description`, `payload`, and `ok()` |
| [GrpcLoadBalancer.kf](../../src/engine/grpc/GrpcLoadBalancer.kf) | Routes, target channels, selection, ejection, probes, and counters |
| [GrpcBalance.kf](../../src/engine/grpc/GrpcBalance.kf) | `ROUND_ROBIN` and `LEAST_INFLIGHT` policies |
| [GrpcTargetReport.kf](../../src/engine/grpc/GrpcTargetReport.kf) | A snapshot of one target's configuration and counters |
| [RawGrpc.java](../../src/interop/engine/grpc/RawGrpc.java) | Unary method descriptors, byte marshalling, and ASCII metadata keys |
| [RawGrpcServer.java](../../src/interop/engine/grpc/RawGrpcServer.java) | gRPC server callback adapter and mandatory client-certificate authentication |
| [UnaryHandler.java](../../src/interop/engine/grpc/UnaryHandler.java) | Top-level Java callback interface implemented by Kof adapters |

## Request flow

```mermaid
sequenceDiagram
    participant App as Calling application
    participant Client as GrpcClient
    participant Server as GrpcServer
    participant Handler as Kof handler
    App->>Client: unary(method, protobuf bytes, timeout, headers)
    Client->>Client: Validate and attach per-call metadata
    Client->>Server: Unary gRPC over HTTP/2
    Server->>Handler: Byte[] request
    Handler-->>Server: Byte[] or GrpcResponse
    Server-->>Client: Protobuf bytes or gRPC error status
    Client-->>App: GrpcResponse
```

`RawGrpc` passes the byte array through as the protobuf message body; applications
must encode and decode using the service's schema. It does not wrap the message
in another protobuf envelope. A generated protobuf client or server can therefore
replace either peer. The integration tests use generated `StringValue` messages
to exercise that compatibility.

`GrpcClient` creates one managed channel and disables automatic retry. Each call
builds its own metadata and deadline, then uses `blockingUnaryCall`. An OK reply
becomes `GrpcResponse(0, "", payload)`. Exceptions from the transport call are
converted from status-name messages to a response with an empty payload. Local
validation errors occur before that conversion and are thrown to the caller.

`GrpcServer` registers handlers before startup. `handle` returns the handler's
bytes with OK status. `handleResponse` sends payload only for code 0; for other
codes it sends a gRPC error with the supplied description. Thrown Kof strings and Java runtime exceptions
become UNKNOWN (2); checked Java exceptions require normalization in the codec. Methods are grouped into one service definition per service
name so adding another method does not replace earlier registrations.

## Load balancing

The balancer owns a `GrpcServer` as its front door and one `GrpcClient` per backend
target. Registering a route installs a response handler that selects one target,
increments its in-flight count, calls it with the configured forwarding deadline,
records the result, and decrements the count in `finally`. Each incoming call
makes one backend attempt. Backend credentials are configured independently from
front-door credentials.

| Policy | Selection behavior |
| --- | --- |
| `ROUND_ROBIN` | Expands targets into a schedule by weight. Healthy targets with weights 3:1 receive the repeating order alpha, alpha, alpha, beta under sequential calls. Ejected targets are skipped. If all targets are ejected, the original schedule position is used anyway. |
| `LEAST_INFLIGHT` | Prefers eligible targets, then the smallest current in-flight count. Ties keep registration order. Target weights do not affect this policy. If all targets are ejected, it still chooses among them. |

The schedule contains as many entries as the sum of target weights. Selection and
incrementing the in-flight counter are separate operations, so simultaneous calls
can choose the same target. Least-in-flight selection is a heuristic rather than
an atomic capacity reservation.

## Health tracking and reports

Defaults are round robin, a 5000 ms forwarding timeout, ejection after 2 consecutive
failures, and a 5000 ms cooldown. In the current code, every nonzero backend status
increments failures and the consecutive-failure count. An OK traffic response
increments successes and clears both the streak and ejection timestamp. Reaching
the threshold sets an ejection timestamp and resets the streak. Cooldown expiry
makes the target eligible again without a successful probe.

`healthChecks(method, intervalMs)` starts one background loop after `start()`.
It sleeps first, then probes each target sequentially with an empty payload and a
deadline equal to `intervalMs`. The next sleep occurs after that sweep, so the
period grows with probe latency and target count. Probe success clears ejection
without incrementing traffic successes; probe failure contributes to failures
and ejection. See the [health caveats](grpc_attention_points.md#health-check-semantics)
before choosing a method.

`targets()` returns reports in registration order with `name`, `host`, `port`,
`weight`, `healthy`, `inFlight`, `successes`, and `failures`. `healthy` means the
ejection timestamp has expired; it does not prove current readiness. The counters
use atomics, but reading the report is not a single transaction across all fields.

## Lifecycle and concurrency

Configure handlers, targets, routes, and tunables on one owner thread before
startup. A server or balancer can be started once and cannot be restarted after
close. A balancer requires at least one route and target. Health checks are the
configuration operation enabled after startup and can be enabled only once.

Transport threads execute handlers concurrently. Balancer collections are fixed
before startup; counters, cursor, and probe flags use atomics. Applications must
protect their own shared handler state.

Client and server `close()` use immediate shutdown and wait up to two seconds per
resource. Balancer close signals the prober, closes the server, then closes target
clients sequentially. See [shutdown semantics](grpc_attention_points.md#shutdown-semantics)
for what its return value guarantees.
