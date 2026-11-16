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

## M2 — Application execution

- [ ] Versioned backend artifact and trusted-worker installation, initially
  Docker Compose or equivalent; explicit health, readiness, and version.
- [ ] Narrow trusted Data Access API backed by PostgreSQL; no database credentials
  on contributor workers. Test-only authorized writes before broader exposure.
- [ ] REST gateway and worker-initiated request tunnel; keep request routing
  independent of synchronous CP lookups.
- [ ] Two-worker end-to-end reads/writes and consistent persisted data.
- [ ] Assignment, readiness, and lifecycle protocols as execution is introduced.

## M3 — Recovery and durable coordination

- [ ] Third worker; exclude disconnected or unready workers from routing, with
  request deadlines, capacity limits, and failover for subsequent requests.
- [ ] Durable desired state, identity metadata, assignment revisions, coordination
  leases in etcd; keep high-frequency heartbeats in memory.
- [ ] Reconcile desired and reported backend versions; drain, update, rollback,
  restore replicas, and reactivate workers safely.
- [ ] Test worker partitions, stale sessions, deployment failures, and data recovery.

## M4 — External contributors and operations

- [ ] Single-use bootstrap exchange, per-node mTLS identity, authorization,
  rotation, revocation, scoped data access, isolation, and restricted egress.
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

- [ ] Approved-data local cache with TTL/revision invalidation and authoritative
  fallback, when application requirements justify it.
