# M1: workers can join

The `enois-cp` executable runs the Control Plane. The separate `enois-worker`
executable runs the Linux JVM worker node, whose agent initiates unary gRPC
registration and heartbeat calls through the CP's public balancer. Workers need no inbound port and never access etcd. See the
[system design](system/system_design.md) for membership and trust semantics.

## Approve a worker, then start it

Build on both machines using the [toolchain setup](control-plane.md#build).
On the CP host, generate and keep an administrator credential of at least
32 characters, then start the CP with it:

```sh
export CP_ADMIN_TOKEN="$(openssl rand -hex 32)"
ETCD_ENDPOINT=http://127.0.0.1:2379 ./scripts/enois-cp
```

Keep this administrator credential on the CP/administration host. In another
terminal, configure the **same** `CP_ADMIN_TOKEN` and approve the worker ID:

```sh
CP_ADMIN_TOKEN='<same administrator credential configured on the CP>' \
  ./scripts/enoisctl register worker-01
```

This command calls `Enrollment/RegisterWorker` and prints only the CP-issued
worker token to stdout. Capture or copy it securely. Issuing a token pre-registers
that worker ID for admission; it does not start an agent or make a node Online.
Repeating the command issues a fresh token and invalidates the previous token
for future registrations. Tokens are reusable for that node until expiry, which
is 24 hours by default. They are not single-use bootstrap credentials.

On the worker machine, supply the returned token and the **same node ID**. Replace
the example CP address with its reachable IP or hostname:

```sh
CP_ENDPOINT=http://192.168.1.10:50051 \
  WORKER_NODE_ID=worker-01 WORKER_TOKEN='<token returned by the CP>' \
  WORKER_ADDRESS=worker-machine ./scripts/enois-worker
```

The agent refuses startup without a correctly formed `WORKER_TOKEN`. The CP
rejects missing, invented, expired, replaced, or wrong-node tokens with
UNAUTHENTICATED (16), before creating or changing membership. An agent rejected
for enrollment exits with `WORKER003`; obtain a fresh token and restart it.
Do not give the worker `CP_ADMIN_TOKEN`. Tokens and administrator credentials
are not printed in normal CP/agent logs or returned by node inspection.

In standalone mode, etcd may be unavailable during M1 testing. Health reports its failure, while
approval and membership work independently. Workers only need the CP public
TCP port (50051 by default), not its backend port (50052) or inbound connectivity.
The listeners currently use plaintext; keep both ports and credentials within
a trusted development network. Bearer tokens do not supply transport encryption.

Inspect from the CP/administration host:

```sh
./scripts/enoisctl nodes
./scripts/enoisctl node worker-01
```

The response includes node/instance IDs, address, `status: ONLINE`, server-side
registration/last-seen timestamps, and the latest agent health report. Approved
IDs only appear in this membership list after an agent joins. Inspection exits
0 for Online or Offline records, 1 for RPC errors (including unknown nodes),
and 2 for incorrect CLI arguments.

Each agent generates a new instance ID at process startup and preserves it across
reconnects. `WORKER_ADDRESS` is descriptive metadata; the CP never dials it.
Ctrl+C/SIGTERM cancels calls and stops retries. A killed or disconnected worker
becomes Offline after the heartbeat timeout (five seconds by default). Its last
health report and last-seen timestamp remain inspectable.

Network failures use bounded exponential backoff. The agent registers again when
its session expires or is forgotten, presenting its worker token each time.
CP restart clears volatile sessions but reloads token hashes from
`CP_ENROLLMENT_FILE` in standalone mode, so agents with valid tokens rejoin
automatically. Preserve that file across standalone CP restarts. Losing it
requires new operator approval. Managed clusters store approval hashes in etcd.
Token validity uses CP wall-clock time and is checked at registration. Expiry or
replacement does not terminate an already running session; immediate revocation
and per-node certificate identity remain later security work.

## Workers in a managed CP cluster

The [cluster lifecycle](clusters.md) starts multiple CPs with an etcd member on
each host. Worker tokens issued by any active managed CP are shared through etcd
and can be validated at another CP. This requires etcd quorum for new approvals
and registrations; an unavailable credential store returns UNAVAILABLE (14).

Worker sessions and health reports are still owned by the connected CP. Set
`CP_ENDPOINT` to that CP and inspect the worker there. Automatic failover between
CP endpoints and global session ownership are not implemented yet. CP join tokens
and worker tokens are separate credentials; `register-cp` tokens cannot register
workers, and a worker token cannot add a CP/etcd member.

## Configuration

| Variable | Default | Meaning |
| --- | --- | --- |
| `CP_ENDPOINT` | `http://127.0.0.1:50051` | Worker/client destination, explicit host and port |
| `CP_CA_PEM` | empty | Server CA bundle for HTTPS destinations; the current CP launcher serves plaintext |
| `WORKER_TOKEN` | required | CP-issued token for this worker ID; never an administrator credential |
| `CP_ADMIN_TOKEN` | required in standalone mode | Same administrator credential; managed init generates it and the local CLI reads `CP_STATE_DIR/admin.token` |
| `CP_ENROLLMENT_FILE` | `var/enois-cp/workers.properties` | Standalone approval hashes; managed clusters use etcd |
| `CP_TOKEN_TTL_MS` | `86400000` | Validity for newly issued tokens, 1000–604800000 ms (up to seven days) |
| `WORKER_NODE_ID` | `worker-01` | Stable ID, 1–128 ASCII letters, digits, dots, underscores, or dashes |
| `WORKER_ADDRESS` | empty | Optional descriptive text, at most 256 characters, no controls |
| `WORKER_TIMEOUT_MS` | `2000` | Worker deadline per RPC, 1–60000 ms |
| `WORKER_RETRY_MIN_MS` | `250` | Initial failed-call delay, 100–60000 ms |
| `WORKER_RETRY_MAX_MS` | `5000` | Exponential backoff cap, at least the minimum and at most 60000 ms |
| `CP_HEARTBEAT_INTERVAL_MS` | `1000` | CP-advertised delay after a successful heartbeat, 100–60000 ms |
| `CP_OFFLINE_TIMEOUT_MS` | `5000` | CP timeout, at least three heartbeat intervals, at most 3600000 ms |

Set heartbeat interval and offline timeout on the **CP**. Agents use the values
returned by registration. Backoff resets after a successful heartbeat. The CP
uses its monotonic clock for expiry and its wall clock for displayed timestamps;
worker clock changes do not affect membership.

## Wire API

The schema is [nodes.proto](../proto/enois/control/v1/nodes.proto). The four NodeRegistry unary
methods are routed through the public balancer:

| Method | Request → response | Behavior |
| --- | --- | --- |
| `Register` | RegisterNodeRequest → RegisterNodeResponse | Require node-bound enrollment token; issue session and timing configuration; same live instance retry returns the same session without extending last-seen |
| `Heartbeat` | HeartbeatRequest → HeartbeatResponse | Refresh an unexpired current session and record agent health/detail |
| `GetNode` | GetNodeRequest → Node | Inspect current state and most recent report |
| `ListNodes` | ListNodesRequest → ListNodesResponse | Snapshot retained nodes; order is unspecified |

The separate `enois.control.v1.Enrollment/RegisterWorker` RPC accepts
`RegisterWorkerRequest { node_id, admin_token }` and returns
`WorkerToken { token, expires_unix_ms }`. It requires the CP administrator
credential, generates a random 256-bit token, and atomically saves only its SHA-256
hash and expiry before returning it. Worker registration includes that token in
`RegisterNodeRequest.enrollment_token`.

Use the full service name `enois.control.v1.NodeRegistry`. Invalid IDs, oversized
address/detail, control characters, or malformed protobuf return INVALID_ARGUMENT
(3). Unknown nodes return NOT_FOUND (5). Stale/expired heartbeat sessions return
ABORTED (10) and cannot revive or change a node. A new instance registering an
existing node ID replaces its session. Reusing an expired instance ID issues a
new session. Registration is retry-safe while the instance owns a live session;
this is not durable request deduplication across CP restarts or other instances.

```sh
grpcurl -plaintext -import-path proto -proto enois/control/v1/nodes.proto \
  -d '{}' 127.0.0.1:50051 enois.control.v1.NodeRegistry/ListNodes
grpcurl -plaintext -import-path proto -proto enois/control/v1/nodes.proto \
  -d '{"nodeId":"worker-01"}' \
  127.0.0.1:50051 enois.control.v1.NodeRegistry/GetNode
```

`Box/Register` remains an M0 no-op example and cannot grant worker membership.
`enoisctl register NODE_ID` now performs real administrative enrollment; the agent
then calls NodeRegistry with its issued token. `Box/Health` still measures the
latest etcd poll, rather than worker health or readiness.

## Validation and boundaries

`./scripts/test.sh` runs real loopback gRPC tests with independent generated-message
clients, including concurrent idempotent registration, expired/replaced sessions,
agent-only network partitions, retry before CP startup, automatic recovery, CP
restart, shutdown, bounded backoff, administrative issuance, credential rejection,
expiry, token replacement, and persisted credential hashes. `scripts/test-etcd.sh` also checks actual
`enois-cp`/`enois-worker`/`enoisctl` processes, an abrupt worker stop, and CP restart against etcd.

Standalone M1 supports one CP; managed clusters add shared enrollment while
keeping worker sessions local to each CP. M2 adds opt-in application assignments,
readiness checks, and outbound request tunnels; see the [application guide](applications.md).
Certificate identity, fine-grained authorization, and HA remain future work.
Admission requires the worker ID and its bearer token; health remains self-reported. Repeated registrations from different
processes using one node ID can replace each other. Offline entries are retained
until CP restart; registry size and inspection payloads are intended for a small
development cluster (the engine's 4 MiB client response limit applies).

Inspection endpoints are not access-controlled yet. External contributors require
M4's transport identity, authorization, isolation, and
revocation work. Do not treat session IDs as node credentials or Online as
permission to route application traffic.

## Serve a backend after joining

Membership-only workers are unchanged. Set `WORKER_APPS_ENABLED=true` to enable
application assignment polling on an independent thread. An administrator can
then run `enoisctl deploy APP_ID VERSION WORKER_IDS` on the same CP. The worker
starts the bundled example backend, or forwards to an operator-installed loopback
HTTP backend with `WORKER_APP_MODE=http`. Health/version checks gate the request
tunnel independently of Online membership.

See [application operations](applications.md) for complete CP/gateway/data setup,
two-worker examples, generic backend requirements, and lease/failure semantics.
The example backend listens only on loopback. Workers initiate both CP and gateway
connections; no inbound worker firewall opening is needed. Keep database storage,
its credentials, the CP administrator credential, and the gateway signing key off
workers. The client supplies test-write authorization per request.

## Replica and task roles (M3)

The same `enois-worker` executable can receive administrator-granted
`backend-replica`, `worker`, `media-processor` or `media-origin` roles. Enrollment
alone grants none of these. `WORKER_APPS_ENABLED=true` opts into assignment and
execution. Trusted backend replicas get gateway/data profiles; helpers receive
separate task profiles and pull only their granted versioned capabilities from
the trusted data service. The CP supplies the discovered data endpoint; the old
`EXAMPLE_DATA_ENDPOINT` setting is not needed for M3 assignments.

Granted slots (1–16) bound helper concurrency. `drain` stops new claims while
existing attempts can finish. `WORKER_TASK_DELAY_MS` (0–60000, default 0) is a
fault-test fixture delay with lease renewal, not a scheduling policy. An interrupted
helper leaves attempts for lease-based recovery rather than replaying local work.

All execution remains trusted in M3. Community grants do not receive runnable
credentials until M4 controls exist. Replicas/helpers use scoped Data Access APIs
without DB credentials or direct DB access. The real Java backend follows M3 after
its persistence layer is adapted. See [application operations](applications.md).
