# Implementation plan

This is the canonical milestone plan. The [backlog](backlog.md) breaks
down future work; the [system design](../system/system_design.md) defines boundaries
and state semantics. The [original vision](../ideation/distributed_system.md)
describes the long-term system, rather than implemented capabilities.

## Milestone 0 — Network foundation (complete)

- [x] JVM unary gRPC client, server, and application load balancer in Kof.
- [x] Linux control-plane process (`enois-cp`) orchestrating an etcd client, API backend, and balancer.
- [x] Native etcd v3 Put/Range polling with write/read verification and recovery.
- [x] Health API, no-op Configure/Register examples, and separate enoisctl.
- [x] Build scripts, interoperability tests, and [operating guide](../control-plane.md).

M0 validates transport and Kof interoperability. Its persistent etcd heartbeat
keys are a connectivity experiment, not worker membership or failure detection.

## Milestone 1 — Workers can join (implemented)

Run one `enois-cp` control-plane node and a separate `enois-worker` node on
another Linux machine in a trusted development network. The worker initiates
all communication; no inbound worker listener is needed.

- [x] Define a separate versioned NodeRegistry API for registration, heartbeat,
  and administrative GetNode/ListNodes inspection. Preserve M0's example API.
- [x] Require prior administrative enrollment with a CP-issued node-bound token;
  persist hashes/expiry locally and reject invalid registration credentials.
- [x] Track one current session per stable node ID in memory. Use a process instance
  ID to make live registration retries idempotent and a server-issued session
  ID to reject stale heartbeats after replacement, timeout, or CP restart.
- [x] Report Online after registration and Offline after the server's heartbeat
  timeout. Keep last-seen timestamps and the latest agent health report visible.
  Agent health is independent of membership and application readiness.
- [x] Reuse a client channel; heartbeat periodically, retry failures with bounded
  exponential backoff, and register again when the session is no longer valid.
- [x] Provide an agent executable, inspection commands, shutdown handling, and
  repeatable tests for disconnects, reconnects, stale sessions, and CP restart.

Success: `worker-01` appears Online in the registry, becomes Offline within the
configured timeout after its agent is stopped or partitioned, and rejoins
automatically when connectivity returns. See the [worker guide](../workers.md).

Validation: 47 integration/unit tests plus the separate-process real-etcd smoke
test cover token issuance/rejection/persistence, join, abrupt worker termination,
expiry, partitions, automatic rejoin,
and CP restart. Cross-machine operation uses the same public endpoint; the
repeatable automated checks run on loopback.

In standalone M1, membership is ephemeral and independent of etcd availability. Restarting
the CP clears the registry; approved agents with valid tokens repopulate it.
Token hashes/expiry persist in a CP-local file. Certificate identity, single-use
bootstrap exchange, full authorization/revocation and full HA remain deferred beyond M1. M2 below
adds application assignments and reverse tunnels. Worker sessions remain local to their CP.
The managed cluster lifecycle below shares enrollment but does not add global
worker-session ownership.

## Additional delivery — Managed CP/etcd clusters (implemented)

- [x] Explicit `enois-cp init`, `join`, and `start` lifecycle with an owned etcd
  database/member, private restart journal, process lock, and subprocess recovery.
- [x] Generated shared administrator token with private local persistence and
  CLI reuse; verified automatic node-local etcd installation before membership changes.
- [x] Root-only systemd setup on init/join, persistent application copy, readiness
  notification, automatic restart and boot enablement, plus explicit foreground diagnostics.
- [x] Separate administrator-approved CP tokens bound to node IDs and endpoints;
  worker credentials cannot add CP or etcd members.
- [x] Durable join intent, revision-fenced updates, learner addition, catch-up
  promotion, idempotent retries, lost-response recovery, and restart without reset.
- [x] Shared CP topology and worker enrollment hashes in etcd. Worker sessions
  stay local; this does not complete transparent worker or gateway failover.
- [x] Three-CP/three-etcd process validation, including an interrupted join,
  serialized joins, seed failure, orphan adoption, and one-member outage.

This delivers a foundation for M3–M4 without claiming the rest of those milestones.
See the [cluster operating guide](../clusters.md). Three voters are needed to
survive one member failure; removal and forced quorum recovery are operator work.

## Milestone 2 — End-to-end application works (implemented)

Deploy a versioned backend on two independent trusted workers through one REST
`enois-gateway`. The backend and database are generic examples for this milestone:
the bundled backend `1.0.0` uses a trusted Data Access API with durable local
key/value storage; an operator-provided loopback HTTP backend is also supported.
Production application/schema/database selection remains open.

- [x] Administrator deploy/list/undeploy commands, versioned assignments, current
  session authorization, and separate backend readiness reports.
- [x] Owned example backend lifecycle on workers, or an adapter for an already
  installed HTTP backend with health/version checks; membership remains opt-in compatible.
- [x] Worker-initiated unary gRPC request tunnels and a REST gateway with offline
  signed-lease validation, round-robin routing, capacity/body limits, and deadlines.
- [x] Gateway routing, session/queue ownership, deadlines, admission and lifecycle
  in Kof, with thin Java HTTP/protobuf/wait adapters; independent HTTP/gRPC tests
  cover capacity, stale completion, withdrawal, shutdown and listener rollback.
- [x] Public reads and test-only authorized writes through the same gateway URL;
  only trusted data services own persistent storage and storage credentials.
- [x] Separate-process checks for consistent data on two workers, persistence
  after data restart, CP-independent requests, explicit redeploy after CP restart,
  worker loss, undeploy, and a replaceable local backend.

Success: the same API hostname serves requests from both workers, and committed
application data remains consistent. See the [application guide](../applications.md)
for a runnable walkthrough and failure semantics.

M2 desired state is CP-local and volatile. Existing tunnels survive CP outages
only until their signed lease expires. Deployments must be reissued after CP
restart. The generic store is not a production replicated database. Artifact
registry/downloads, durable reconciliation, global membership routing/fencing,
and automatic replica recovery remain M3–M4 work.

### Before M3 — Validation and backend execution design

Validate M2 as the regression baseline using the generic backend/store and the
existing test and packaged-runtime acceptance commands in the
[application guide](../applications.md#validation). These checks prove the current
transport path; they do not validate the future Java backend or media behavior.
Keep runtime changes before M3 limited to failures found by these checks or an
explicitly tested compatibility requirement. The M3 and integration stages below
remain planned until their implementation and acceptance gates are delivered.

The [backend execution design](../system/backend_execution.md) now refines the
[data-plane direction](../system/data_plane.md) around a Java social-network-style
backend. A small **trusted backend replica** pool answers gateway requests and
coordinates work delegated to specialized media/general execution nodes. Every
full replica handling private data or user authority must be trusted. More
community workers add eligible task capacity; they do not automatically become
full REST replicas. Roles, task grants and trusted placement remain future work.

The trusted data plane exclusively owns application DB access and credentials.
Replicas and workers use authorized Data Access APIs, including for durable jobs
and shared application state. Adapt the Java backend's persistence bindings before
integration; direct SQL from a replica is not an allowed migration mode. The CP
and gateway also remain outside the database boundary.

## Milestone 3 — Recovery and delegated execution foundations

Implement this on trusted infrastructure with generic fixtures, preserving M2's
working path. Add at least a third execution node for specialized/delegation tests;
use two explicitly trusted backend replicas when testing gateway failover.

1. Persist desired state, role grants, app/version compatibility, placement,
   assignment generations and service discovery in etcd; keep high-frequency
   heartbeats in memory. Recover that state after CP restart. Nodes cannot grant
   themselves trust or roles. Task/media payloads and application records stay
   outside etcd.
2. Reconcile backend replicas separately from media processors, media serving and
   general task workers. Route frontend REST requests only to eligible backend
   replicas; preserve CP-independent routing, dependency readiness, drain behavior
   and fencing of replaced assignments. Keep gateway and task credentials distinct.
3. Add versioned delegation contracts, bounded dispatch/queues, execution slots,
   deadlines, durable job IDs/attempt leases, cancellation and deduplication.
   Generic task state lives behind a trusted data-plane job API/store. Validate task
   eligibility and results before trusted commit/publication. Define uncertain
   outcomes and handoff from committed application changes without claiming
   exactly-once execution or selecting a broker prematurely.
4. Introduce trusted Data Access service/adapter and secret-reference boundaries,
   preserving single-owner semantics for the file example. Demonstrate media
   quarantine -> bounded processing -> validated derivative publication with
   generic objects. Keep large upload/download/range traffic on an explicit media
   path; the buffered M2 tunnel remains bounded.
5. Exercise capacity-aware dispatch, per-dependency budgets, overload rejection,
   bounded trusted fallback and recovery after replica/worker/CP failure. Preserve
   a working trusted baseline when all helpers disappear. Measure latency, queue
   age and DB connections instead of assuming that more workers solve DB load.

Success: a lost replica or helper is excluded and recovered without manual
reconfiguration; CP restart restores desired state. Interrupted/duplicate work
cannot repeat authoritative effects or publish stale artifacts. Trusted-data
recovery preserves acknowledged writes and role boundaries. These generic tests
prepare integration; they do not assert that the existing Java app already
supports delegation or frontend/media compatibility.

## Integration stage — Java backend (after M3, before M4)

Integrate the real Java backend after the M3 foundations pass and before expanding
to external community nodes. Inspect its code and dependencies at that stage.
Preserve the frontend REST contract and initially run on two trusted replicas.

- [ ] Audit framework/runtime, REST/auth/session/CSRF/CORS behavior, DB schema and
  migrations, local state, scheduled jobs, media paths and required HTTP features.
- [ ] Validate a bounded gateway contract for required headers/cookies/redirects
  and external paths; establish a separate media transfer/serving path where needed.
- [ ] Adapt all integrated Java persistence paths to Data Access APIs. Keep driver
  calls, transactions, DB credentials and controlled migrations inside the data
  plane; expose atomic data/job operations instead of replica-side SQL.
- [ ] Verify replica/worker operation with DB credentials absent and direct DB
  networking denied. Share state through APIs; prevent duplicate scheduled work
  and replica-local uploads becoming separate authorities.
- [ ] Adapt one useful backend operation to the versioned delegation API. Start
  with trusted test workers, validate results, and persist safe write-to-job handoff.
- [ ] Validate post/media workflows, privacy/publication, replica loss, duplicated
  tasks, worker loss, restore procedures and overload with the real frontend.

Success: the existing frontend can use the backend through the gateway, committed
posts and media remain consistent across trusted replicas, and one explicit task
can be delegated and recovered without duplicate effects. Replicas/workers have
no DB credentials or direct DB connectivity, and all integrated persistence paths
use Data Access APIs. This is a trusted integration gate; M4 remains required
before untrusted community participation.

## Milestone 4 — Controlled external contributors

Deploy HA control planes and gateways, a three-member etcd cluster, and protected
data services. Enforce enrollment, per-node identity, authorization, revocation,
isolation, and essential metrics; test failure and recovery scenarios.

Admit community workers per approved task/media capability only after the
[execution-design gates](../system/backend_execution.md#sequence-and-acceptance-gates).
Full replicas with private application/user authority stay trusted and use
scoped Data Access APIs without direct DB access. Validate
sandboxing, scoped input/output access, forged/stale results, private media
exclusion and withdrawal of community capacity. Media processing and serving
permissions remain separate.

Separate workload identity from user/data-operation authority. Enforce app,
tenant, resource and action scope at the trusted data API; joining as a worker
cannot confer trusted-data placement or database access. Define bounded revocation
and policy-freshness behavior. Add API replicas only against an authoritative
store that supports their concurrency, and validate database failover, backups,
restore and redacted cross-plane telemetry independently of CP quorum.

Success: an approved contributor can join from outside trusted infrastructure,
while a revoked or unauthorized node cannot access protected data-service
operations within the declared revocation bound. Public example reads remain a
separate, intentional policy rather than evidence of authenticated access.
