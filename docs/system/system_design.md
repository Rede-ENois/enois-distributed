# É Nóis Distributed Backend System — System design

The [implementation plan](../planning/plan.md) defines delivery order. The
[original vision](../ideation/distributed_system.md) is the long-term direction.
M0 supplies working transport and etcd connectivity; M1 adds ephemeral worker
membership and operator-approved token enrollment. M2 adds a runnable generic
application path with assignments, a REST gateway, outbound tunnels, and trusted
persistent data. Later recovery/security components remain the target system.

## Boundaries

| Component | Responsibility | Delivery |
| --- | --- | --- |
| Control Plane / Node Manager | Registration, sessions, health reports, disconnection, inspection | M1 sessions per CP; enrollment shared in managed clusters |
| Worker agent | Outbound control calls, backend lifecycle, health/version probes, and request tunnels | M1–M2, `enois-worker` executable |
| Deployment Controller | CP-local versioned assignments and readiness reports; durable reconciliation/rollback later | M2 implemented; M3 recovery pending |
| Routing Controller | Gateway uses ready active tunnels and expiring assignment leases; global membership/reconciliation later | M2 bounded routing; M3 controller pending |
| Gateway | REST ingress and worker-initiated unary request tunnels; independent request path | M2, `enois-gateway` executable |
| Trusted data services | Narrow generic Data Access API and durable key/value example; database choice open | M2, `enois-example-data` executable |
| Trusted backend replica | Own frontend REST requests and domain decisions; delegate approved operations | Planned in M3; real Java integration after M3 and before M4 |
| Media/task execution | Distinct processing/serving capabilities, scoped jobs and candidate results | Generic trusted fixtures in M3; community protections in M4 |
| Configuration Manager | Versioned configuration and policy distribution | Later |
| Cluster Coordinator | Managed etcd bootstrap, CP admission, resumable joins, and revision-fenced membership; controller coordination later | Bootstrap/join implemented; desired-state controllers in M3–M4 |
| Security Manager | CP-issued per-node bearer tokens now; certificates, full authorization, revocation, isolation later | Basic enrollment in M1; remaining controls in M4 |

Here, the **data plane** includes the gateway, application execution and trusted
data services. M2 uses generic worker-hosted backends; the next design separates
trusted full backend replicas from media/general task workers. Community workers
contact only approved operation endpoints, never etcd or the database directly.
Logs and secrets do not imply a separate consensus system. A three-member etcd cluster tolerates one member failure;
three application workers or data services do not themselves establish consensus.

Within the data plane, the **trusted data plane** is the operator-controlled
Data Access API and storage-adapter tier shown in the
[architecture sketch](../assets/arch.png). It exclusively owns application DB
connections, credentials and transactions. Backend replicas and workers use
permitted Data Access APIs; adapt the existing Java persistence layer before
integration, with no replica-side SQL exception. The CP manages identity,
placement and versioned policy/discovery outside the normal query path.
The [trusted data-plane direction](data_plane.md) reconciles the sketch with M2,
defines credential and network boundaries, and sequences the M3–M4 improvements.
That proposal is not implemented by the M2 example.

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
`enois.control.v1.NodeRegistry` service. Standalone registration and health
reporting work even when etcd is unavailable; managed admission needs etcd quorum. The M0 etcd heartbeat remains a diagnostic write.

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
  readiness; M2 tracks deployment readiness separately.
- Registry mutations and snapshots are serialized by a lock. Inspection never
  exposes session tokens. Session state is local to the CP serving the worker.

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
token, persists its SHA-256 hash and expiry in `CP_ENROLLMENT_FILE` for standalone
mode or in etcd for managed clusters, and returns the
raw token once. The worker provides it in every NodeRegistry/Register request.
Missing, unknown, expired, replaced, or wrong-node tokens fail with UNAUTHENTICATED
(16) before membership changes. Approval alone creates no Online node. Reissuing
rotates that node's token for future registrations. Tokens are reusable until
expiry; expiry/rotation does not terminate existing sessions. CP restarts reload
approval independently of volatile membership. The standalone file has owner-only
permissions and atomic replacement. Managed token hashes are shared through etcd.

Listeners still use plaintext and inspection has no administrative authorization.
Keep credentials and listeners on a trusted development network. Session IDs
fence stale reports after admission; per-node mTLS and immediate revocation are
future controls. The current engine does not
expose caller identity/metadata to Kof handlers, and its balancer does not forward
headers or caller deadlines. M4 must address that boundary before enforcing
certificate-based identity or admitting external contributors.

## Managed CP/etcd cluster lifecycle

The [cluster guide](../clusters.md) defines the operator commands. `enois-cp init`
creates an owned local etcd database and one CP. Administrators issue CP-specific,
node/endpoint-bound tokens through `enoisctl register-cp`. `enois-cp join` obtains
a saved join plan, starts its own etcd as a learner, binds the CP API, requests
promotion after catch-up, and marks the CP admitted. Init/join require root and
install one systemd unit per CP node, enabled at boot. The CP supervises its etcd
child; systemd restarts the CP and cleans up its process group on stop/failure.
Service readiness is notified only after admission. The installed executable
copy is separate from persistent state. See [service operations](../services.md).
`start --foreground` resumes saved state for explicit diagnostics without resetting data.

Init generates a random shared administrator token when none is supplied and
saves it privately as `admin.token`; the local CLI and restarts reuse it. A new
CP receives that shared credential and its own approval token. Before changing
membership, managed startup downloads and verifies pinned etcd v3.6.5 binaries
into the node's `bin/`, or validates an explicit v3.6 `ETCD_BIN`. Installation
publishes atomically and remains separate from etcd data. System setup requires
root; explicit foreground development mode does not install services or require root.

The shared `/enois/cluster/state` key records the logical and etcd cluster IDs,
CP endpoint/member bindings, token hashes/expiry, and pending join ownership.
Compare-and-put transactions serialize concurrent CP changes. Join intent is
committed before MemberAdd. Retries observe and reuse the exact member for that
peer URL; an interrupted join remains pending until resumed. A lost promotion
reply is reconciled against actual local voter identity before activation.

Local journals and data locks prevent a second process owning a node directory.
Normal shutdown closes the managed etcd process; restart adopts an exact-command
orphan left by an abrupt CP kill. Missing initialized data or identity conflicts
stop startup. Member removal, abandonment rollback, and forced quorum recovery
are deliberately outside this workflow. A two-voter etcd cluster needs both
members; three voters tolerate one member outage.

CP approval is separate from worker approval. All managed CPs use the same
administrator credential; its private fingerprint prevents joining with a
conflicting configuration. Worker approval hashes/expiry live under
`/enois/workers/enrollment/`, so any admitted CP can validate them. Live worker
sessions remain local: pin workers to their CP rather than treating this as
transparent session failover. Cluster admission phases record setup progress,
not a lease-based live CP health registry.

Future M3–M4 work adds durable desired-state reconciliation, shared assignment state,
controller leadership/coordination, global worker-session ownership and fencing,
and gateway/data-service HA. The authoritative application database remains
separate from etcd; workers receive only scoped Data Access API access.

## M2 application path

The [application guide](../applications.md) specifies commands and limits. The
backend/database are replaceable examples, not the final product schema or
production database choice. An administrator assigns an app/version to already
joined workers with `Applications/Deploy`. Workers use their current session to
fetch assignments and report readiness. Desired state and reports are in memory
on that CP; deployments are explicit and must be reissued after its restart.

The example backend artifact `1.0.0` is bundled with the worker and starts on a
private ephemeral loopback listener only when assigned. Alternatively, an
operator-installed loopback HTTP backend provides `/healthz` and `/version`.
Health/version probes run on a separate assignment thread, leaving membership
heartbeats independent. Closing or removing an assignment stops the owned example
backend and tunnel; external backend process ownership stays with its operator.

The CP signs a short-lived HMAC credential for app, version, revision, worker,
and session. The signing key is a private file shared only by CP and gateway.
A worker initiates `WorkerTunnel/Exchange` unary long polls to the gateway,
acknowledging the previous result and receiving the next correlated HTTP task.
The gateway verifies credentials locally, selects recent ready tunnels by round
robin, and applies request deadlines and queue/body limits. It contains no CP
client and makes no synchronous CP lookup in HTTP request handling. It excludes
idle tunnels after 2.5 seconds and enforces credential expiry. Existing requests
can continue during a CP outage within that lease window.

HTTP flows `client -> gateway -> outbound worker tunnel -> loopback backend ->
trusted Data Access API -> authoritative store`. Two workers access the same
persistent data. The generic data service uses atomic durable per-key files,
one process lock, public reads, and a shared test-write credential supplied by
the client. Storage files and storage credentials never go to workers; the
client's test-write authorization passes through the backend to the API. Data
persists independently of CP or worker restarts. It is separate from etcd.

A newer observed signed lease fences an older session/revision at the gateway,
but disconnected credentials can live until expiry. This does not deliver
global session ownership, immediate revocation, or consensus over application
execution. The generic data service, gateway, and assignment owner each have one
replica. Artifact distribution, production database integration, durable replica
recovery, coordinated rolling updates, and HA remain M3–M4 work. The existing
gRPC load balancer remains a control API transport, separate from HTTP routing.

## Next execution model and integration sequence

The [backend execution design](backend_execution.md) specifies a smaller trusted
REST replica pool and a larger potential community execution pool. The gateway
selects frontend replicas; replicas coordinate explicit media/general tasks
through a trusted dispatcher. Media processing and media serving are distinct
capabilities. The CP grants roles and reconciles placement outside request paths.
More community workers cannot automatically execute arbitrary Java endpoints or
resolve a shared-database bottleneck.

Validate M2 first. M3 then provides durable role-aware placement, discovery,
bounded task dispatch, attempt fencing/deduplication and generic media/result
fixtures. Integrate the real Java backend and frontend on trusted replicas after
M3 and before M4, adapting its persistence to Data Access APIs and verifying
replica/worker operation without DB credentials or direct DB access. Inspect
sessions, migrations, scheduled jobs, local
files, media and the actual HTTP contract before scaling. M4 gates external
community participation and the corresponding isolation/authorization tests.
These are planned roles; the current M2 worker, tunnel and example data service
have not acquired task delegation or role-based eligibility through documentation.

## Implementation layout

Worker membership lives in `src/internal/control/registry` (package
`internal.control.registry`), and the agent in `src/internal/worker` (package
`internal.worker`). Shared ID/text validation lives in
`src/internal/control/NodeValidation.kf` (package `internal.control`). The
`coordinator` directory under `internal/control` implements the managed node and
join lifecycle. `reconciler` and `routing` remain reserved for later controllers.

Java codecs remain in `src/interop/internal/control` for the shared control
protocols; Java API test fixtures live under
`tests/interop/internal/control/testing`. JDK token/credential persistence helpers
live under `src/interop/internal/security`.
The engine stays under `src/engine/grpc`, and M0 control-plane bootstrap under `src/box`.

Application assignment policy lives in `src/internal/application`, gateway
policy and lifecycle in `src/internal/gateway`, and worker assignment orchestration in
`src/internal/worker`. Java helpers in `src/interop/internal/application` handle
shared HTTP framing, signed capabilities, and the replaceable example backend
and data store. Gateway routing, session queues, admission, deadlines and completion
policy are Kof under `src/internal/gateway`; its thin Java HTTP/protobuf/wait
adapters live under `src/interop/internal/gateway`. See [gateway flow and ownership](../gateway.md). The five executable modules are `apps/enois-cp`,
`apps/enoisctl`, `apps/enois-worker`, `apps/enois-gateway`, and
`apps/enois-example-data`; shared `src` contains no entry point. The `api`, `cmd`,
and remaining controller directories reserve later source areas. Protobuf schemas remain under `proto`; their message packages and
gRPC service names do not follow internal implementation package changes.
