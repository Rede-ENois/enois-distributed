# É Nóis Distributed Backend System — System design

The [implementation plan](../planning/plan.md) defines delivery order. The
[original vision](../ideation/distributed_system.md) is the long-term direction.
M0 supplies working transport and etcd connectivity; M1 adds ephemeral worker
membership and operator-approved token enrollment. M2 adds a runnable generic
application path with assignments, a REST gateway, outbound tunnels, and trusted
persistent data. M3 adds durable role-aware recovery, delegated jobs and generic
media publication; production identity/isolation and HA remain later work.

## Boundaries

| Component | Responsibility | Delivery |
| --- | --- | --- |
| Control Plane / Node Manager | Registration, sessions, health reports, disconnection, inspection | M1 sessions per CP; enrollment shared in managed clusters |
| Worker agent | Outbound control calls, backend lifecycle, health/version probes, and request tunnels | M1–M3, `enois-worker` executable |
| Deployment Controller | Durable desired state, role grants, owner epoch, placement and rollback; local readiness | M3 implemented |
| Routing Controller | Gateway uses ready active tunnels and expiring assignment leases; generation fencing; global membership later | M3 bounded routing |
| Gateway | REST ingress and worker-initiated unary request tunnels; independent request path | M2, `enois-gateway` executable |
| Trusted data services | Authenticated record/job/media API and single-owner storage adapter; database choice open | M3, `enois-data` executable |
| Trusted backend replica | Own frontend REST requests and domain decisions; delegate approved operations | Generic M3 fixture; real Java integration after M3 and before M4 |
| Media/task execution | Distinct processing/serving capabilities, scoped jobs and candidate results | Generic trusted fixtures in M3; community protections in M4 |
| Configuration Manager | Versioned configuration and policy distribution | Later |
| Cluster Coordinator | Managed etcd bootstrap, CP admission, resumable joins, and revision-fenced membership and controller ownership | Bootstrap/join and M3 owner lease implemented; full HA in M4 |
| Security Manager | CP-issued per-node bearer tokens now; certificates, full authorization, revocation, isolation later | Basic enrollment in M1; remaining controls in M4 |

Here, the **data plane** includes the gateway, application execution and trusted
data services. M3 separates generic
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
The [trusted data-plane design](data_plane.md) reconciles the sketch with M3,
defines credential/network boundaries and separates generic delivery from the
production identity, database and HA work that remains.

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

M3 stores desired state and service discovery in etcd, with one revision-fenced
controller owner. Global worker-session ownership and gateway/data-service HA
remain future work. The application store stays outside etcd, and execution
nodes receive only scoped Data Access API grants.

## Application and execution path (M3)

The [application guide](../applications.md) specifies commands, settings, limits
and recovery procedures. Administrators grant roles, trust, capabilities, slots,
application/version compatibility and trusted-service discovery separately from
enrollment. Missing/legacy role profiles fail closed. Only trusted backend replicas
receive gateway credentials. Trusted task/media helpers receive distinct task
grants; media-origin grants authorize published reads. Community execution is gated
on M4, even if a community grant is recorded administratively.

`DeploymentController` persists one bounded CAS document at
`/enois/runtime/platform/v1`. It retains eligible placements, removes offline,
draining or persistently unready nodes, and fills the desired count from compatible
live candidates. A replacement bumps deployment revision/generation. A controller
owner lease and monotonically increasing epoch fence competing CPs. Workers remain
pinned to the owning CP; transparent session failover is not implemented. After
restart the owner waits out the previous lease, reloads desired state and permits
agents to rejoin. A short startup grace preserves prior placements during rejoin.

The example backend `1.0.0` starts on an ephemeral loopback listener. An alternative
operator-installed HTTP backend must expose `/healthz` and `/version`; its process
and artifact installation remain operator-owned. Bundled execution verifies the
CP-pinned SHA-256 identity of the packaged worker/common jars. External artifact
registries and arbitrary executable downloads are not implemented.

HTTP follows `client -> gateway -> replica-initiated tunnel -> loopback backend ->
Data Access API -> store`. Gateway policy and queues are Kof. Signed credentials
bind audience, trusted backend role, controller epoch, node/session/grant and
deployment generations. The gateway verifies these locally and fences older
observed profiles. Credentials expire no later than controller ownership, bounding
CP-independent routing. This is bounded lease authorization, not immediate global
revocation. Readiness reports are ephemeral and independent of membership.

The trusted `enois-data` service exclusively owns a `StateStore` adapter. The generic
journal uses process locking, checksums, fsync and atomic checkpoint replacement.
Records, job intent, attempt state and verified publication share a transaction;
none passes through the CP. Replicas have a scoped data grant plus separate test
user-write authorization. Helpers can claim only compatible task kinds, renew
bounded leases and submit results. They cannot read arbitrary records or publish
objects. Node generation fences survive data-service restart.

The versioned fixtures are `text.uppercase.v1` and `media.invert.v1`. Completion
checks current attempt/session, lease/deadline, input revision and a trusted
validator. Duplicate successful completion returns the stored result; an expired,
replaced, cancelled or stale-input attempt cannot commit. Interrupted attempts
are reclaimable within the attempt/deadline bounds. Computation may repeat; no
exactly-once execution claim is made. Helpers pull directly over HTTP, separately
from the gateway tunnel. A drained helper stops claiming and can finish existing
work. With no helpers, REST remains available and jobs queue only within capacity.

The media fixture quarantines bounded PGM input, records candidates privately,
and publishes only after validation. Authenticated GET/HEAD and a single explicit
byte range use a separate data/media HTTP path. This generic service is not a
large-media streamer, replicated database or production origin/CDN. Gateway and
data service remain single owners. Legacy `enois-example-data` is retained for
M2 diagnostics; current backend assignments use `enois-data`.

## Dedicated data-node membership and authority (M4)

The data service belongs to the trusted data plane and is hosted by a dedicated
`enois-data` node. Its identity/lifecycle is separate from backend replicas,
workers and CP voters. The CP must approve and register data nodes through their
own admission scope, then track membership, liveness and storage readiness.
Joining as a data node must not add an etcd member. M3 currently registers only
an administrator-approved service endpoint; authenticated data-process join and
heartbeat are still M4 work.

M4 permits several registered data nodes in one logical database group, with a
single authoritative writer while the group is writable. Standby/read/API nodes
must not create independent authorities. Promotion requires a newer authority
epoch enforced at the storage/transaction boundary so a returning or partitioned
old primary cannot commit. When authority is uncertain, writes stop; CP metadata
or request routing alone cannot authorize a second writer. CP controller ownership
and database-native replication are separate from this data-node authority.

The [data-node design](data_plane.md#dedicated-data-nodes-and-database-authority-m4)
defines admission, discovery, role boundaries and failure acceptance. Replicas and
workers continue to use Data Access APIs; application data and DB credentials
stay outside the CP and execution nodes.

## Java integration sequence

M3 supplies trusted generic placement/recovery and execution fixtures. The
[backend execution design](backend_execution.md) defines the next stage: inspect
and integrate the actual Java backend/frontend before M4. Adapt persistence to
Data Access APIs; replicas and helpers never receive DB connections or credentials.
Inspect sessions, migrations, scheduled jobs, local files, media and the real HTTP
contract before scaling. Community isolation, node identity, production user
authorization, database adapters and service HA remain later delivery work.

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
adapters live under `src/interop/internal/gateway`. See [gateway flow and ownership](../gateway.md). Data/job policy lives in `src/internal/data_access`; the durable adapter interface
and implementations are in `src/interop/internal/state`. Runtime metadata codecs
and the etcd adapter live in `internal/runtime`. The six executable modules are `apps/enois-cp`,
`apps/enoisctl`, `apps/enois-worker`, `apps/enois-gateway`, `apps/enois-data`, and
`apps/enois-example-data`; shared `src` contains no entry point. The `api`, `cmd`,
and remaining controller directories reserve later source areas. Protobuf schemas remain under `proto`; their message packages and
gRPC service names do not follow internal implementation package changes.
