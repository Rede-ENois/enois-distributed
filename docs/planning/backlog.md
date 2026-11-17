# Delivery backlog

Follow the canonical [milestone plan](plan.md) and [system design](../system/system_design.md).
The implementation language is Kof on the JVM, with small Java interoperability
helpers where required. M0's transport and etcd connectivity prototype is complete.

## M1 — Worker membership (implemented)

- [x] Versioned registration, heartbeat, and inspection protobufs; stable IDs,
  session fencing, idempotent live registration retries, Online/Offline semantics.
- [x] Single-replica in-memory Node Manager behind the existing control-plane balancer.
- [x] Worker executable with outbound calls, agent health, bounded reconnects,
  session renewal, and shutdown. Membership does not require etcd availability.
- [x] Administrative pre-registration, per-node expiring worker tokens, persisted
  hashes, and token-gated joins/reconnects.
- [x] Inspect workers with enoisctl; document two-machine setup and timeout.
- [x] Verify expiry, stale reports, concurrency, reconnects, and CP restart.

## Managed CP/etcd cluster foundation (implemented)

- [x] Owned etcd database/member, root-only background systemd setup on init/join,
  automatic restart/boot enablement, and foreground diagnostics.
- [x] Generated private shared token, saved-credential CLI access, and verified
  automatic local etcd installation before requesting membership changes.
- [x] CP-specific administrative approval tokens with immutable endpoint bindings.
- [x] Shared etcd topology, durable join intent, learner promotion, revision-based
  serialization, ambiguous-response recovery, and private restart journals.
- [x] Shared worker approval hashes with local worker sessions.
- [x] Real three-node tests for interrupted joins, serialized membership changes,
  seed failure, orphan adoption, one-member outage, and safe restart.

## Build and release (implemented)

Build/release delivery is also implemented: a self-contained Linux x86_64 runtime,
executable archives with checksums, and a main-branch GitHub Actions release flow
with automatic patch versions. See the [release guide](../releases.md).

## M2 — Application execution (implemented with generic examples)

- [x] Versioned bundled backend and worker-owned lifecycle, plus an operator
  HTTP-backend adapter; explicit health, readiness, and version checks.
- [x] Trusted narrow Data Access API backed by durable generic key/value storage;
  database/schema selection stays open. Public reads and authorized test writes;
  no storage credentials on workers.
- [x] REST gateway, outbound unary gRPC request tunnels, scoped signed leases,
  bounded requests/deadlines, and routing independent of synchronous CP calls.
- [x] Kof gateway policy/session queues and lifecycle, gateway-owned interop
  package, request-flow documentation and independent HTTP/gRPC fault tests.
- [x] Two-worker consistent reads/writes, persistence/recovery, CP outage/restart,
  worker loss, undeploy, and generic backend acceptance tests.
- [x] Deploy/list/undeploy, per-worker assignments, session-gated readiness reports.

See [application operations](../applications.md). M3 supersedes the original M2
volatile-assignment limitation; gateway/data service still have single owners.

The [trusted data-plane design](../system/data_plane.md), based on
[arch.png](../assets/arch.png), records the implemented generic M3 boundary and
the production work that remains.

## M2 validation and execution design (delivered)

- [x] Preserve transport, gateway and operator HTTP adapter regression coverage.
- [x] Record backend replica/media/delegation boundaries and the integration stage
  after M3 and before M4; require API-only persistence for replicas/workers.

## M3 — Recovery and delegated execution foundations (generic fixtures delivered)

- [x] Persist desired state, administrator-granted roles/trust, capabilities,
  placement, versions, assignment generations and discovery; recover after CP restart.
  Keep high-frequency heartbeats in memory and app/task/media payloads outside etcd.
- [x] Distinguish trusted backend replicas, media processing, media serving and
  general task workers. Gateway frontend traffic targets eligible replicas only;
  task channels/grants are separate from gateway tunnels.
- [x] Reconcile roles independently; test two trusted replicas and at least one
  specialized execution node, membership/readiness, drain and stale assignments.
- [x] Versioned task/input/result schemas, app compatibility, eligible trust class,
  execution slots and worker-initiated task connections via a trusted dispatcher.
- [x] Bounded queues/concurrency/dependency budgets, deadlines, limited retry and
  trusted fallback, overload responses and hysteresis; no recursive offload loops.
- [x] Trusted durable job-store interface, job/attempt IDs, leases, cancellation,
  fencing, deduplicated completion and interrupted-write/publication semantics.
  Put durable job operations behind data-plane APIs; support atomic data mutation
  and job intent/outbox inside the data plane.
- [x] Trusted Data Access service/adapter and explicit secret-reference/placement
  boundary; preserve single-owner storage with the generic file adapter. Define
  API-only persistence bindings for Java integration; replicas/workers never get
  DB credentials or direct connectivity.
- [x] Generic media fixture for quarantine, scoped processing input/output,
  candidate validation and publication; define dedicated transfer/range semantics
  separately from the buffered REST/task tunnel.
- [x] Artifact/version compatibility and verified delivery; drain/update/rollback
  and restore role-specific replicas without exposing secrets to task workers.
- [x] Fault/load acceptance: replica/worker/CP loss, stale or duplicate results,
  all-helper loss, acknowledged-write preservation, bounded queues and latency.

Delivery limits are explicit in [application operations](../applications.md):
verified bundled artifact delivery, a single-owner journal adapter, worker-initiated
trusted claims, separate bounded media HTTP ranges, and ordinary REST availability
when helpers disappear. Arbitrary artifact registries, production DB adapters,
large-media streaming, independent media origins and community execution are not
part of this generic milestone. Recovery is bounded by owner/credential leases;
transparent worker failover and service HA remain M4.

## Integration stage — Java backend, after M3 and before M4

- [ ] Inspect the real backend: runtime/framework, REST contract, authentication,
  cookies/CSRF/CORS, DB/migrations, sessions/local files, scheduled work and media.
- [ ] Verify required gateway headers, public paths, redirects, uploads/downloads
  and any streaming/range/WebSocket needs with the real frontend.
- [ ] Adapt the Java repository/DAO and session/job persistence paths to Data
  Access APIs. Keep SQL drivers, atomic transactions and DB credentials inside
  data-plane services; migrations use a controlled data-plane job identity.
- [ ] Run two trusted backend replicas with shared authoritative state through
  APIs; verify operation with DB credentials absent and direct DB connectivity
  denied for both replicas and workers. No temporary direct-DB integration mode.
- [ ] Integrate one useful task through a backend delegation adapter; trusted
  workers first, verified outputs and durable write-to-job handoff/deduplication.
- [ ] Integrate trusted media intake/origin, private/public access and validated
  artifact publication. Do not copy originals or broad storage grants to workers.
- [ ] Test post/media/auth flows, replica and worker failure, repeated completion,
  privacy/deletion changes, load behavior and store/media backup/restore in staging.

## M4 — External contributors and operations

- [ ] Make `enois-data` a first-class CP-registered trusted node: data-specific
  bootstrap approval/token, authenticated join, identity/session, heartbeat and
  storage readiness, restart/rejoin, drain and revocation. M3 endpoint discovery
  does not implement these steps. Data-node joins never add CP/etcd voters.
- [ ] Model multiple data nodes per logical database group with explicit primary,
  standby and read/API-serving roles; membership does not grant write authority.
- [ ] Enforce one authoritative writer per writable database group through a
  monotonic authority epoch checked at the storage/transaction boundary. Fence
  stale owners before promotion; reject unsafe writes when no authority exists.
- [ ] Test primary crash/partition, competing promotions, returning stale primaries,
  standby recovery and acknowledged record/job/publication preservation. Keep
  automatic promotion disabled for adapters without fencing/recovery support.

- [ ] Enable external community execution per task kind/version and data
  classification after trust/sandbox/egress/result-validation tests; a joined
  worker cannot become a full replica. Neither replicas nor workers receive DB
  credentials; protected data operations require scoped API authority.
- [ ] Separate media processing from serving grants; validate private/unpublished
  input exclusion, scoped temporary outputs, forged artifacts and public cache eligibility.

- [ ] Single-use bootstrap exchange, per-node mTLS identity, authorization,
  rotation, revocation, scoped data access, isolation, and restricted egress.
- [ ] Enforce workload identity plus independently validated user/data-operation
  grants at the trusted API; reject wrong-role, cross-app/tenant and unauthorized operations.
- [ ] Restrict database networking/accounts to data-plane adapters and controlled
  data-plane migration jobs; deliver their credentials
  through a trusted secret provider, and enforce policy-freshness/revocation bounds.
- [ ] Add storage/replication support for the data-node authority model before
  enabling managed multi-node data groups or automatic promotion. Read/API nodes route writes
  to the sole authority; validate read freshness, migrations, backup and restore.
- [ ] Extend the engine handler/forwarding boundary to carry authenticated caller
  identity and required request context before enforcing node policy.
- [ ] Complete CP/gateway HA with shared worker-session ownership/fencing and
  protected highly available data services/database. Three-member etcd bootstrap
  and CP admission are already implemented.
- [ ] Fail CP/gateway replicas and etcd members; verify reconnects, routing,
  restoration, and application correctness.
- [ ] Node/gateway metrics, application latency/errors, logs, traces, and operations
  dashboard. Explicitly test unauthorized and revoked nodes.

## Deferred optimizations

- [ ] Trusted read cache with explicit scope, invalidation and read-after-write
  semantics; measure benefit before adding another stateful component.
- [ ] Approved-data worker cache with bounded size, TTL/revision invalidation and
  authoritative fallback; no sensitive database mirrors or authoritative local writes.
