# É Nóis Distributed Backend System — System design

The [implementation plan](../planning/plan.md) defines delivery order. The
[original vision](../ideation/distributed_system.md) is the long-term direction.
M0 supplies working transport and etcd connectivity; M1 adds ephemeral worker
membership and operator-approved token enrollment. Later components below describe the target system.

## Boundaries

| Component | Responsibility | Delivery |
| --- | --- | --- |
| Control Plane / Node Manager | Registration, sessions, health reports, disconnection, inspection | M1, one `enois-cp` process |
| Worker agent | Outbound control calls and reconnects; later backend lifecycle | M1, `enois-worker` executable |
| Deployment Controller | Artifacts, assignments, versions, rollback, reconciliation | M2–M3 |
| Routing Controller | Publishes eligible workers using membership and application readiness | M2–M3 |
| Gateway | REST ingress and worker-initiated request tunnels; independent request path | M2 |
| Trusted data services | Narrow Data Access API and authoritative database; secrets remain here | M2 |
| Configuration Manager | Versioned configuration and policy distribution | Later |
| Cluster Coordinator | Desired state, leader election, and HA through etcd | M3–M4 |
| Security Manager | CP-issued per-node bearer tokens now; certificates, full authorization, revocation, isolation later | Basic enrollment in M1; remaining controls in M4 |

Here, the **data plane** includes the gateway, application execution on workers,
and trusted data services. Workers contact only approved APIs, never etcd or the
authoritative database directly. Logs and secrets do not imply a separate
consensus system. A three-member etcd cluster tolerates one member failure;
three application workers or data services do not themselves establish consensus.

## M0 and M1 process layout

```mermaid
flowchart LR
    Worker[enois-worker] -->|outbound unary gRPC| LB[CP public gRPC balancer]
    Admin[enoisctl] --> LB
    LB --> API[CP APIs and NodeRegistry]
    API --> Registry[In-memory worker sessions]
    API --> Credentials[CP-local token hashes and expiry]
    Poll[CP etcd polling service] --> Etcd[etcd v3]
    API --> Snapshot[Atomic etcd health snapshot]
    Poll --> Snapshot
```

The balancer and API backend are in the same `enois-cp` process. All M1 traffic uses
the existing raw-protobuf unary engine. A reused outbound gRPC channel with
periodic heartbeats is the control connection; streaming and reverse tunnels
are not required for membership. The advertised worker address is descriptive
metadata, not an inbound reachability requirement or a routing target.

M0's `Box/Health` exposes the latest etcd poll, and `Box/Configure` and
`Box/Register` remain no-op compatibility examples. M1 uses the separate
`enois.control.v1.NodeRegistry` service. Registration and health reporting work
even when etcd is unavailable. The M0 etcd heartbeat remains a diagnostic write.

## Membership and concurrency

- `node_id` is stable across worker restarts (1–128 ASCII letters, digits,
  dots, underscores, or dashes). `instance_id` identifies a running agent.
- Registration issues an opaque random session ID. A retry from the same live
  instance returns its existing session without extending its heartbeat lease.
  Every registration first requires a valid CP-issued token for that node ID.
  Another instance with the valid token can replace its current session.
- Registering makes the node Online. A matching, unexpired heartbeat records
  the agent health report and refreshes last-seen time. A superseded or expired
  session receives ABORTED (10); an unknown node receives NOT_FOUND (5), prompting
  the agent to register again. Neither failure refreshes membership.
- A node is Offline when its server-observed heartbeat age reaches the timeout.
  GetNode/ListNodes compute this from a monotonic clock at read time, without
  depending on an etcd poll or a sweeper. Offline records remain inspectable.
  Unix timestamps are for display; worker clocks never decide membership.
- Online describes contact. `agent_healthy` describes the latest self-report
  from the agent and is false before the first report. Neither proves backend
  readiness; deployment readiness becomes a separate concern in M2.
- Registry mutations and snapshots are serialized by a lock. Inspection never
  exposes session tokens. This state exists only in the single CP process.

The agent sends heartbeats at the server-advertised interval. Failures use
bounded exponential backoff; transport failures retain the session so a brief
outage can recover by heartbeat. Missing, expired, or superseded sessions trigger
registration. A CP restart forgets all records, so running agents register again.
Duplicate processes sharing a node ID can continually replace each other; assign
unique IDs. Shutdown stops retries and cancels the channel; the server observes
Offline after timeout, including when a worker is killed abruptly.

## Trust and subsequent coordination

An administrator pre-registers a worker through `Enrollment/RegisterWorker`,
authenticated with `CP_ADMIN_TOKEN`. The CP issues a random 256-bit per-node bearer
token, persists its SHA-256 hash and expiry in `CP_ENROLLMENT_FILE`, and returns the
raw token once. The worker provides it in every NodeRegistry/Register request.
Missing, unknown, expired, replaced, or wrong-node tokens fail with UNAUTHENTICATED
(16) before membership changes. Approval alone creates no Online node. Reissuing
rotates that node's token for future registrations. Tokens are reusable until
expiry; expiry/rotation does not terminate existing sessions. CP restarts reload
approval independently of volatile membership. The file has owner-only permissions
and atomic replacement, and is owned by a single CP process.

Listeners still use plaintext and inspection has no administrative authorization.
Keep credentials and listeners on a trusted development network. Session IDs
fence stale reports after admission; per-node mTLS and immediate revocation are
future controls. The current engine does not
expose caller identity/metadata to Kof handlers, and its balancer does not forward
headers or caller deadlines. M4 must address that boundary before enforcing
certificate-based identity or admitting external contributors.

In M3–M4, etcd holds durable desired state, identity metadata, assignment revisions,
and coordination leases. High-frequency heartbeats stay out of etcd. CP replicas
will need explicit session ownership/fencing and shared discovery; putting multiple
M1 control-plane processes behind a balancer is insufficient. The authoritative application database
remains separate from etcd, and workers receive only scoped Data Access API access.

The existing gRPC balancer distributes unary API calls. It does not yet provide
the REST gateway, reverse tunnel, backend scheduler, or readiness-aware application
routing needed in M2–M3.

## Implementation layout

Worker membership lives in `src/internal/control/registry` (package
`internal.control.registry`), and the agent in `src/internal/worker` (package
`internal.worker`). Shared ID/text validation lives in
`src/internal/control/NodeValidation.kf` (package `internal.control`). The
`coordinator`, `reconciler`, and `routing` directories under `internal/control`
reserve later control-plane components.

Java codecs remain in `src/interop/internal/control` for the shared control
protocols; Java API test fixtures live under
`tests/interop/internal/control/testing`. JDK token/credential persistence helpers
live under `src/interop/internal/security`.
The engine stays under `src/engine/grpc`, and M0 control-plane bootstrap under `src/box`.

`apps/enois-cp`, `apps/enoisctl`, and `apps/enois-worker` are separate executable modules;
shared `src` contains no entry point. The `api`, `cmd`, `data_access`, `gateway`,
and further `security` components reserve future source areas without adding runtime
components. Protobuf schemas remain under `proto`; their message packages and
gRPC service names do not follow internal implementation package changes.
