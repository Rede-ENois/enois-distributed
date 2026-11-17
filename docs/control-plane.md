# Run the control-plane node: enois-cp

The `enois-cp` executable runs a Linux JVM control-plane node written in Kof. It owns an etcd polling
service, a gRPC API backend, and a public gRPC load balancer targeting that
backend. The separate `enoisctl` executable uses the existing `GrpcClient`
to call the public API. The etcd service also uses `GrpcClient`, calling the
native v3 `etcdserverpb.KV/Put` and `etcdserverpb.KV/Range` methods.

These connectivity checks were completed in M0. M1 adds a separate NodeRegistry
service and worker agent; see the [worker guide](workers.md) for joining,
inspection, session semantics, and reconnects. The [plan](planning/plan.md) defines scope.

## Choose a lifecycle

For a CP that creates and supervises its own etcd member, run `enois-cp init` or
`enois-cp join` as root. They install a systemd service that runs in the background
and starts at boot; see the [service guide](services.md). The [cluster guide](clusters.md) covers
bootstrap, separate CP token approval, learner promotion, and interrupted-join
recovery. `init` generates a private shared administrator token; managed commands
download and verify a node-local etcd release unless `ETCD_BIN` is supplied.
`enoisctl register-cp` approves a CP node; `enoisctl cp-nodes` inspects
managed membership. Three etcd voters are needed to tolerate one member failure.

For `register-cp`, `CP_ENDPOINT` selects the existing issuer. Its arguments are
`NEW_NODE_ID NEW_CP_API_URL NEW_ETCD_CLIENT_URL NEW_ETCD_PEER_URL`: all three URLs
belong to the joining node. Use `enoisctl register-cp --help` for an example, or
the [registration guide](clusters.md#2-approve-another-cp) for argument mapping and
conflict recovery.

The no-argument `enois-cp` command and the external-etcd examples below retain the
standalone M0/M1 lifecycle. Worker credential hashes use `CP_ENROLLMENT_FILE` in
standalone mode and etcd in managed clusters. Keep the same `CP_ADMIN_TOKEN` on
all managed CP nodes; init saves it in `CP_STATE_DIR/admin.token`, and restarts
and the local administration CLI reuse it. Worker sessions remain local to each CP.
Use `systemctl` for installed-node restarts. `start --foreground` runs an explicit
diagnostic process; stop the service first when using its saved state.

## Executable and configuration names

| Earlier development name | Current executable | Role |
| --- | --- | --- |
| `box` | `enois-cp` | Control-plane node |
| `worker` | `enois-worker` | Worker node |
| `box-client` | `enoisctl` | Administration client |

App directories and build outputs use the executable name. Update launcher paths
to `scripts/enois-cp`, `scripts/enois-worker`, and `scripts/enoisctl`. The earlier
`BOX_*` environment variables are now `CP_*`, with the same suffixes: for example,
`BOX_PORT` becomes `CP_PORT` and `BOX_ENDPOINT` becomes `CP_ENDPOINT`. Set
`CP_ENDPOINT` on both worker nodes and `enoisctl`. The CP's default node ID is
`cp-01`; worker IDs default to `worker-01`. Worker-specific `WORKER_*` and etcd
`ETCD_*` settings keep their role-specific prefixes.

The old launcher names and `BOX_*` variables are replaced by this convention.
The M0 diagnostic schema still names its wire service `enois.box.v1.Box`, and
its diagnostic etcd keys use `/enois/boxes/`; these are protocol/keyspace names,
not executable or node roles. Worker membership uses NodeRegistry.

## Build

Install Kof 0.7.0, Maven 3.9+, and JDK 21+ for Maven. The launchers use Kof's
bundled Java runtime after building. Prebuilt Linux x86_64 applications need no
toolchain; see the [release guide](releases.md). Build from the repository root:

```sh
./scripts/build.sh
```

If the tools are outside `PATH`, export their locations first:

```sh
export KOF="$HOME/.local/share/kof/kof-0.7.0-linux-x86_64/bin/kof"
export MVN=/tmp/apache-maven-3.9.9/bin/mvn
./scripts/build.sh
```

Maven generates protobuf messages from [`proto/`](../proto) before compiling
Java codecs. Each Kof executable has its own module and output directory:
`apps/enois-cp` → `target/enois-cp`, `apps/enoisctl` → `target/enoisctl`, and
`apps/enois-worker` → `target/enois-worker`. Shared library
sources remain under `src`, built into `target/kof`. The build assembles
the executable tree under `target/enois/`, with bundled dependency jars and Java.
The source launchers execute that tree without consulting Kof or Maven. For Linux ARM64,
set `MVN` to a wrapper passing `-Dprotoc.platform=linux-aarch_64` to Maven.

## Start etcd and the control plane

With etcd v3 installed, start a local instance in a separate terminal:

```sh
etcd --name local --data-dir /tmp/enois-etcd \
  --listen-client-urls http://127.0.0.1:2379 \
  --advertise-client-urls http://127.0.0.1:2379 \
  --listen-peer-urls http://127.0.0.1:2380 \
  --initial-advertise-peer-urls http://127.0.0.1:2380 \
  --initial-cluster local=http://127.0.0.1:2380
```

Seed a value, then start the control-plane node:

```sh
ETCDCTL_API=3 etcdctl --endpoints=http://127.0.0.1:2379 \
  put /enois/config/message 'hello from etcd'
CP_ADMIN_TOKEN='<administrator credential, at least 32 characters>' \
  ETCD_ENDPOINT=http://127.0.0.1:2379 ./scripts/enois-cp
```

The default public port is **50051** and the backend port is **50052**.
In standalone mode, the balancer forwards the three M0 Box methods, four M1 NodeRegistry
methods, administrative Enrollment/RegisterWorker, and the M2 Applications
service to the local backend. For multiple
control-plane processes on one machine, assign different public ports, backend ports, and node IDs.
Ctrl+C or SIGTERM closes the balancer, backend server, and etcd channel and
stops the polling loop.

On boot, before starting the API, the control plane attempts a poll. Every poll:

1. Writes the current Unix timestamp in milliseconds to
   `/enois/boxes/<CP_NODE_ID>/heartbeat`.
2. Reads that heartbeat back and verifies its value.
3. Reads `CP_ETCD_KEY`, then publishes one consistent health snapshot.

The loop waits `CP_POLL_INTERVAL_MS` after each attempt. Reads are exact-key
lookups, not prefix scans. Values are UTF-8 text for this example. A missing
key is healthy with `found=false`; an existing empty value has `found=true`.
The control plane does not overwrite the configuration key. Heartbeat keys persist after
shutdown; they have no lease, and their timestamps are for manual validation,
not service discovery or failure detection.

If etcd is unavailable at boot or later, the API stays available, reports
`healthy=false` with an error, and retries on the next iteration. A failed
attempt retains the last successfully read value and success timestamp, so
check `healthy` before using cached data. Each etcd RPC has its own deadline;
a successful poll makes three RPCs. Health reports the latest completed poll.

## Call the API

```sh
./scripts/enoisctl health
./scripts/enoisctl configure example-key example-value
CP_ADMIN_TOKEN='<same administrator credential configured on CP>' \
  ./scripts/enoisctl register worker-01
```

Health prints a protobuf text response, for example:

```text
healthy: true
node_id: "cp-01"
key: "/enois/config/message"
found: true
value: "hello from etcd"
heartbeat_key: "/enois/boxes/cp-01/heartbeat"
last_success_unix_ms: 1794614400000
```

Protobuf text omits default fields, so `healthy=false`, `found=false`, and
empty strings may be absent. Configure prints `ok: true`; this M0 compatibility
placeholder has no effects, including when etcd is down. `enoisctl register NODE_ID`
now calls the administrator-protected Enrollment API and prints a worker token.
Supply that token as `WORKER_TOKEN` before starting the worker. Its agent then
calls `enois.control.v1.NodeRegistry/Register`; see the [worker guide](workers.md). Health also
returns gRPC OK, with etcd poll health expressed in its `healthy` field.

The client exits 0 on healthy/OK responses or successful token issuance, 1 on unhealthy responses or RPC
failures, and 2 on invalid command arguments. Set the public endpoint for a
different control-plane node:

```sh
CP_ENDPOINT=http://127.0.0.1:51051 ./scripts/enoisctl health
```

Change the etcd value externally and call health after the next poll:

```sh
ETCDCTL_API=3 etcdctl --endpoints=http://127.0.0.1:2379 \
  put /enois/config/message 'updated value'
./scripts/enoisctl health
ETCDCTL_API=3 etcdctl --endpoints=http://127.0.0.1:2379 \
  get /enois/boxes/cp-01/heartbeat
```

The API schema is [`box.proto`](../proto/enois/box/v1/box.proto). It can also
be called with `grpcurl` without reflection:

```sh
grpcurl -plaintext -import-path proto -proto enois/box/v1/box.proto \
  -d '{}' 127.0.0.1:50051 enois.box.v1.Box/Health
grpcurl -plaintext -import-path proto -proto enois/box/v1/box.proto \
  -d '{"key":"example","value":"ignored"}' \
  127.0.0.1:50051 enois.box.v1.Box/Configure
grpcurl -plaintext -import-path proto -proto enois/box/v1/box.proto \
  -d '{"nodeId":"worker-1","address":"127.0.0.1:9000"}' \
  127.0.0.1:50051 enois.box.v1.Box/Register
```

Inspect M1 membership with `./scripts/enoisctl nodes` or
`./scripts/enoisctl node worker-01`. Inspection succeeds for both Online and
Offline records; see the [worker guide](workers.md) for status semantics.

## Environment configuration

| Variable | Default | Meaning |
| --- | --- | --- |
| `ETCD_ENDPOINT` | `http://127.0.0.1:2379` | One etcd v3 endpoint, explicit scheme and port |
| `ETCD_CA_PEM` | empty | Optional CA bundle for an HTTPS etcd endpoint; otherwise system trust |
| `ETCD_TIMEOUT_MS` | `1000` | Deadline per etcd RPC, 1–60000 ms |
| `CP_ADMIN_TOKEN` | required in standalone mode | Administrator credential, 32–1024 characters; managed init generates and saves it |
| `CP_ENROLLMENT_FILE` | `var/enois-cp/workers.properties` | Standalone token hashes/expiry; managed mode stores these in etcd |
| `CP_TOKEN_TTL_MS` | `86400000` | Newly issued token validity, 1000–604800000 ms |
| `CP_NODE_ID` | `cp-01` | Nonempty node ID without `/`; use a unique ID per CP node |
| `CP_ETCD_KEY` | `/enois/config/message` | Exact UTF-8 key to serve; must differ from this node's heartbeat key |
| `CP_PORT` | `50051` | Public balancer port; standalone allows 0, managed mode requires a fixed advertised port |
| `CP_BACKEND_PORT` | `50052` | Backend port, 0–65535; 0 chooses a free port |
| `CP_POLL_INTERVAL_MS` | `2000` | Delay between attempts, 100–3600000 ms |
| `CP_HEARTBEAT_INTERVAL_MS` | `1000` | Worker heartbeat interval, 100–60000 ms |
| `CP_OFFLINE_TIMEOUT_MS` | `5000` | Worker timeout, at least three heartbeat intervals, at most one hour |
| `CP_ENDPOINT` | `http://127.0.0.1:50051` | Client destination, explicit scheme and port |
| `CP_CA_PEM` | empty | Optional client CA bundle for an HTTPS destination |
| `CP_TIMEOUT_MS` | `3000` | Client RPC deadline, 1–60000 ms |
| `KOF`, `MVN`, `KOF_ROOT` | toolchain defaults | Build/test tool locations; not used by packaged executables |

The control-plane node starts plaintext API and balancer listeners on the transport's
default interfaces. Run on a trusted development network. The etcd connection
supports plaintext or server-authenticated TLS; etcd authentication and client
certificates, API TLS/peer-identity configuration, multiple etcd endpoints,
and streaming watches are future work. M0 Configure/Register remain no-ops;
Standalone M1 admission uses the local token file and continues during etcd
outages. In managed mode, token issuance/validation requires etcd quorum; existing
local worker heartbeat sessions do not write to etcd.
Token issuance requires the administrator credential, supplied explicitly or read
from a managed node's saved file; worker inspection remains accessible on the
trusted network. These bearer credentials travel in RPC payloads because the
current engine does not expose caller metadata to handlers.

## Verification

```sh
./scripts/test.sh
```

This runs the existing gRPC suite and control-plane integration tests with a controllable
etcd-protocol fixture: write/read verification, missing/empty/Unicode values,
failures and recovery, background updates, all API routes through the balancer,
and shutdown. The M1 tests also cover worker sessions, expiry, reconnects,
partitions, concurrent registration, CP restart, administrator credentials,
worker token rejection/expiry, and persisted enrollment. Independent generated-message
gRPC clients check both APIs.

For a full test against real etcd, install etcd v3 and Python 3, build, then run:

```sh
ETCD_BIN=/path/to/etcd ETCDCTL_BIN=/path/to/etcdctl ./scripts/test-etcd.sh
```

The test uses temporary data and free local ports, starts `enois-cp`, `enois-worker`, and
`enoisctl` as separate processes, checks live values and heartbeat writes, stops and restarts
etcd to verify failure and recovery, and checks worker membership, abrupt worker
shutdown, CP restart/rejoin, and control-plane shutdown. Logs and data remain under `target/etcd-smoke.*` for inspection. The minimal etcd protobuf
subset records its upstream schema sources in [`kv.proto`](../proto/etcd/kv.proto).

## Grant roles and reconcile applications

M3 requires etcd for durable application state. Configure `CP_GATEWAY_ENDPOINT`,
private `CP_GATEWAY_KEY_FILE` and `CP_DATA_KEY_FILE`; register a trusted data-service
endpoint. Grant node roles separately from enrollment, then deploy using
`enoisctl deploy APP VERSION CANDIDATES [COUNT [DATA_SERVICE]]`.
`deployments` shows readiness; `platform` shows grants, discovery and desired state;
`drain`, `resume`, `rollback` and `undeploy` update policy.

`CP_CONTROLLER_LEASE_MS` defaults to 10000 (3000–60000),
`CP_READINESS_GRACE_MS` to 5000 (500–60000). Controller ownership is fenced through
etcd CAS. Pin worker/deployment traffic to its recorded owner. Desired state
survives CP restart; worker sessions/readiness are rebuilt. Short-lived gateway/data
grants expire no later than controller ownership, even if `CP_TUNNEL_TTL_MS` is
longer. Gateway request routing does not call the CP synchronously.

See [application operations](applications.md) for executable setup, all grants,
artifact checks, recovery and data/job/media APIs. Settings are persisted during
managed service setup; key bytes remain in private trusted files. M1 membership
without application execution retains its external-etcd-independent semantics.
