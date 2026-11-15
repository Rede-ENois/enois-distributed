# MVP Backlog

## Phase 1: Foundation and communication
- [ ] Define the protocols and state model
  Create Protocol Buffers for node enrollment, connection, heartbeats, assignments, status reports, and lifecycle commands. Define node IDs, session generations, and state transitions.
- [ ] Build the minimal Control Plane API
  Implement a Go service exposing gRPC endpoints, tracking connected nodes, and providing a small administrative API for node inspection. Start with one replica.
- [ ] Build the Worker Agent
  Create a lightweight client that establishes an outbound gRPC connection, authenticates, registers, sends heartbeats, reconnects, and reports backend readiness.

## Phase 2: Application execution and real requests
- [ ] Package the application backend
  Run the same backend on all workers, initially with Docker Compose or an equivalent local installation. Provide health/readiness endpoints and a version identifier.
- [ ] Implement the trusted Data Access API
  Expose narrow authenticated application read/write operations backed by PostgreSQL. Keep database credentials entirely on trusted infrastructure.
- [ ] Build the API Gateway and reverse tunnel
  Accept frontend REST requests and forward them over worker-initiated connections to eligible backend instances. Keep this runtime path independent of Control Plane lookups.
- [ ] Implement basic routing and failover
  Select a ready worker, apply request deadlines and capacity limits, exclude disconnected nodes, and redirect subsequent traffic to healthy nodes.

## Phase 3: Cluster coordination and resilience
- [ ] Integrate etcd for coordination
  Store durable desired state, node identity metadata, assignment revisions, and coordination leases. Keep high-frequency heartbeats out of etcd.
- [ ] Implement reconciliation and deployment version control
  Compare desired backend version and runtime state against reported worker state. Mark outdated workers ineligible, support drain and controlled reactivation.
- [ ] Deploy Control Plane and gateway HA
  Run multiple Control Plane and gateway replicas, a three-member etcd cluster, and a protected highly available Data Plane/database.
- [ ] Test failure recovery
  Kill a worker, CP replica, gateway, and etcd member. Test reconnects, stale sessions, gateway recovery, database restoration, and data correctness.

## Phase 4: Security and operations
- [ ] Secure node enrollment and communication
  Use approved bootstrap credentials, per-node mTLS identity, revocation, scoped authorization, and restricted worker egress.
- [ ] Implement observability
  Collect node and gateway metrics, application request latency, errors, logs, and distributed traces. Add a basic operations dashboard.
- [ ] Implement basic local cache
  Add cache only for approved data, with TTLs or revision-based invalidation and a safe fallback to authoritative reads.