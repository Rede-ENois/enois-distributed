# Gateway request flow and implementation

The gateway is the frontend's HTTP entry point. It selects a ready application
instance and carries that request over a worker-initiated gRPC tunnel. The worker
runtime forwards it to the local backend, then returns the HTTP response over
the tunnel. The gateway does not implement the backend's REST endpoints and does
not query the application database or Data Access API itself.

M3 routes only explicitly trusted `backend-replica` profiles. Specialized helpers
use separate data-plane task APIs and cannot become frontend backends through a
task grant. See [application operations](applications.md) and
[backend execution](system/backend_execution.md).

## One request, end to end

```mermaid
sequenceDiagram
    participant F as Frontend / HTTP client
    participant G as Gateway HTTP and Kof router
    participant W as Worker application runtime
    participant B as Worker-local HTTP backend
    participant D as Trusted Data Access API
    W->>G: Outbound Exchange(token, ready), wait for work
    F->>G: GET /apps/demo/records/greeting
    Note over G: Validate route, select session, reserve capacity, assign request ID
    G-->>W: TunnelTask(id, GET /records/greeting, deadline)
    W->>B: HTTP GET /records/greeting over loopback
    B->>D: Authorized application data operation
    D-->>B: Application data
    B-->>W: HTTP status, headers and body
    W->>G: Exchange(token, completed_id, response), wait again
    G-->>F: Matched HTTP response with selected-worker metadata
```

There are two separate connections at the gateway: the client keeps its HTTP
request open, while the worker opens and reuses an outbound gRPC connection.
`Exchange` is unary long polling, not a streaming gRPC service. Each poll can
wait up to 500 ms for work. The gateway never dials a worker's advertised address.
No inbound worker listener or network route to its loopback backend is needed.

The current worker adapter forwards one backend request at a time in its tunnel
loop. The gateway's eight-pending-request limit includes queued work; it is not
a claim of eight parallel backend calls. Task execution slots are separate from this REST adapter; increasing them does
not increase its per-replica request concurrency.

The CP previously admitted the worker and issued its app/session-scoped tunnel
lease. It is not called during the HTTP exchange. The worker's heartbeat and
assignment polling are separate from the application tunnel. Application-specific
Data Access calls originate in the backend or an explicitly permitted task; they
do not pass through the CP or become database calls from the gateway.

The default interfaces are:

| Endpoint | Purpose |
| --- | --- |
| CP `:50051` | Enrollment, heartbeats and application assignments |
| Gateway HTTP `:8080/apps/APP_ID/...` | Frontend/application ingress |
| Gateway gRPC `:50061` | Worker-initiated `WorkerTunnel/Exchange` calls |
| Worker's loopback backend | Actual application REST API; M2 example picks an ephemeral local port |
| Trusted example data service `:8090` | Generic persistent data API, separately deployed |

The M0 gRPC load balancer inside `enois-cp` routes control APIs. It is a different
component from this REST gateway. The M2 example backend is also a separate
component; a worker can use an operator-provided local HTTP backend instead.

## Kof owns gateway policy

| Source | Responsibility |
| --- | --- |
| `apps/enois-gateway/Main.kf` | Validate process settings, construct the gateway, install shutdown hook |
| `src/internal/gateway/Gateway.kf` | Listener lifecycle, gRPC registration/status mapping, startup rollback and shutdown |
| `src/internal/gateway/GatewayRouter.kf` | HTTP routes, admission, eligible-session selection, round robin, leases/session replacement, correlation, deadlines and cleanup |
| `src/internal/gateway/TunnelSession.kf` | Session-owned pending map, bounded queue, withdrawal and waiting-poll wakeup, under the router lock |
| `src/internal/gateway/GatewayRequest.kf` | Request ID, local monotonic deadline, wire deadline, dispatch state and completion |
| `src/internal/gateway/GatewayLimits.kf` | Explicit limits supplied to the router; production defaults, shorter limits for deterministic integration tests |

Java gateway helpers live in **`src/interop/internal/gateway`**, package
`internal.gateway`, matching their owning Kof component. They contain the JDK
HTTP listener/callback interface, protobuf builders/parsers, and two small
blocking/interruption adapters. They own no session registry, route selection,
request queues or application eligibility decisions.

Kof implements `GatewayHttpHandler`; the HTTP adapter calls it before reading
a body for admission, then passes a bounded serialized HTTP frame to Kof, and
releases admission in `finally`. JDK HTTP exchanges, generated nested protobuf
builders and checked wait/interruption mechanics remain at this Java boundary,
following the same interop pattern as the gRPC engine. See the
[JDK HTTP server contract](https://docs.oracle.com/en/java/javase/25/docs/api/jdk.httpserver/com/sun/net/httpserver/HttpServer.html)
and [Kof interop notes](../AGENTS.md).

Shared HTTP byte/header framing and CP-issued HMAC credentials remain in
`src/interop/internal/application/HttpFrames.java` and `LeaseSigner.java` because
workers, the example services and CP also use them. Those helpers do not own
HTTP routing or gateway sessions. The former `GatewayTransport.java` combined
these responsibilities and has been removed.

## Admission, eligibility and concurrency

Production defaults are a five-second application deadline, 2.5 seconds of
session liveness, 500 ms poll wait, 128 admitted HTTP requests, eight pending
requests per worker and 1024 retained session/fence entries. `/healthz` is process
liveness and remains available during application saturation; it does not assert
that a backend or database is ready.

The Kof router uses one lock for registry changes, eligibility, queue reservation,
dispatch and completion matching. HTTP response waits and idle tunnel waits run
outside that lock. Request liveness/deadlines use a monotonic clock; signed lease
expiry and the worker's wire deadline use Unix time, so hosts need synchronized
clocks. Request cleanup releases its original session's reservation even if that
node has since been replaced.

A session is eligible only for the signed app/version assignment, while ready,
recently polled, unexpired and below its pending limit. Round-robin fairness is
per application; traffic to another application cannot skew its replica order. Readiness is a trusted
worker self-report after local backend health/version checks, not proof of
contributor honesty. The gateway replaces an older session/revision on observing
a newer valid signed lease and wakes pending old-session requests with an error.
Fences remain until formerly issued credentials expire. M3 compares controller
epoch, grant/deployment/session generations and issuance time; audience and trusted
backend role are mandatory. Tokens expire no later than the CP controller lease.
This bounds stale authority without a synchronous CP lookup; immediate global
revocation and gateway HA remain M4 work.

One ready poll owns each session's poll slot. An unready exchange can withdraw
while that poll waits. Completions match only a dispatched, still-pending request
of that session before its local deadline; unknown, duplicate and late IDs cannot
complete another request. Completion and replacement run under the same lock.
Withdrawal and shutdown wake waiting work. During shutdown the gateway gives
woken tunnel polls up to one second to return `UNAVAILABLE` before cancelling
any remaining calls.

Worker HTTP responses are validated for status, body size and header structure
before being accepted. The gateway supplies `X-Enois-Worker`, `X-Enois-App` and
`X-Enois-Version` from the selected session; worker-supplied route metadata is
removed. These headers describe the route, not an authenticated frontend user.

## Failure and protocol behavior

| Condition | Result |
| --- | --- |
| Unknown/invalid app path | HTTP 404 |
| Unsupported application method | HTTP 405 |
| Invalid application path | HTTP 400 |
| Body/path exceeds framing limits | HTTP 413 |
| No ready session, pending/global limit or stopping | HTTP 503 |
| Selected worker withdrawn/replaced/expired | HTTP 502; write outcome may be unknown |
| Request deadline elapsed | HTTP 504; write outcome may be unknown |
| Malformed exchange or invalid response frame | gRPC INVALID_ARGUMENT (3) |
| Bad/expired tunnel credential | gRPC UNAUTHENTICATED (16) |
| Superseded session or concurrent ready poll | gRPC ABORTED (10) |
| Session registry capacity reached | gRPC RESOURCE_EXHAUSTED (8) |
| Shutdown/interrupted poll | gRPC UNAVAILABLE (14) |
| Unexpected internal failure | gRPC INTERNAL (13), or a generic HTTP 500 |

The gateway does not replay work after a timeout or lost response. A backend may
already have committed a write even when its reply never arrives. Application
idempotency/data-plane operation IDs remain necessary for safe retries. A client
disconnect does not prove backend cancellation; buffered M2 requests are bounded
by their deadline. Default body limits remain 1 MiB, with the HTTP header/method
contract in [application operations](applications.md#bring-a-generic-http-backend).
The buffered application tunnel carries `Idempotency-Key`,
`If-Modified-Since` and `If-Unmodified-Since` to the loopback backend.
It carries `Retry-After`, `Last-Modified`, `Content-Disposition` and
individual `Vary` values back to the client. The dedicated Java frontend mode
also carries session, CORS and CSRF headers and preserves separate `Set-Cookie`
values. The allowed routes and startup settings are in the
[Java integration contract](backend-migration/03-integration-contracts.md).
Streaming, media transfer and gateway HA remain separate integration work.

## Validation

`tests/GatewayTest.kf` starts the real Kof gateway on ephemeral HTTP/gRPC ports.
Independent Java clients in `tests/interop/internal/gateway` simulate outbound
workers and frontend requests. They exercise round robin, paths/queries, methods,
headers/body forwarding, app isolation, forged route metadata, admission limits,
response validation, timeouts without replay, replacement/late completion,
concurrent polling, withdrawal, idle/expired leases, in-flight shutdown and
startup rollback when either listener port is occupied. HTTP binding is deferred
to startup; lifecycle operations are serialized to make shutdown and rollback safe.

`./scripts/test.sh` includes these checks and the separate-process
`scripts/test-application.py` flow with real worker-local backends and shared
persistent data. `scripts/test-release.sh` repeats process acceptance using the
extracted self-contained runtime. See [application setup](applications.md) to run
that same architecture manually.
