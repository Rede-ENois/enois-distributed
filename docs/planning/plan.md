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

Validation: 35 integration/unit tests plus the separate-process real-etcd smoke
test cover token issuance/rejection/persistence, join, abrupt worker termination,
expiry, partitions, automatic rejoin,
and CP restart. Cross-machine operation uses the same public endpoint; the
repeatable automated checks run on loopback.

Membership is ephemeral and independent of etcd availability in M1. Restarting
the CP clears the registry; approved agents with valid tokens repopulate it.
Token hashes/expiry persist in a CP-local file. Certificate identity, single-use
bootstrap exchange, full authorization/revocation, deployment assignments, reverse
tunnels, and HA are deferred. Use a single CP replica; separate replicas cannot share sessions.

## Milestone 2 — End-to-end application works

Deploy one versioned backend on two independent trusted workers. Add a trusted
Data Access API backed by an authoritative database and one REST gateway with
worker-initiated request tunnels. Keep request routing independent of synchronous
CP lookups. Start with public reads and a test-only authorized write path.

Success: the same API hostname serves requests from both workers, and persisted
application data remains consistent. Database credentials stay on trusted services.

## Milestone 3 — The platform self-recovers

Add the third worker, routing based on application readiness and membership,
durable desired state, reconciliation, and replica recovery. Build on M1's
disconnection detection. Use etcd for coordination and desired state, keeping
high-frequency worker heartbeats in memory.

Success: disconnect any worker and subsequent requests continue through a
healthy one without manual reconfiguration.

## Milestone 4 — Controlled external contributors

Deploy HA control planes and gateways, a three-member etcd cluster, and protected
data services. Enforce enrollment, per-node identity, authorization, revocation,
isolation, and essential metrics; test failure and recovery scenarios.

Success: an approved contributor can join from outside trusted infrastructure,
while a revoked or unauthorized node cannot access trusted services.
