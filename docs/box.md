# Milestone 1: run the box

The box is a Linux JVM application written in Kof. It owns an etcd polling
service, a gRPC API backend, and a public gRPC load balancer targeting that
backend. The separate `box-client` executable uses the existing `GrpcClient`
to call the public API. The etcd service also uses `GrpcClient`, calling the
native v3 `etcdserverpb.KV/Put` and `etcdserverpb.KV/Range` methods.

## Build

Install Kof 0.7.0, Maven 3.9+, and JDK 21+ for Maven. The launchers use Kof's
embedded JDK when available. Build from the repository root:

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
`apps/box` → `target/box`, `apps/client` → `target/client`. Shared library
sources remain under `src`, built into `target/kof`. The launchers assemble
the runtime classpath; no global installation is required. For Linux ARM64,
set `MVN` to a wrapper passing `-Dprotoc.platform=linux-aarch_64` to Maven.

## Start etcd and the box

With etcd v3 installed, start a local instance in a separate terminal:

```sh
etcd --name local --data-dir /tmp/enois-etcd \
  --listen-client-urls http://127.0.0.1:2379 \
  --advertise-client-urls http://127.0.0.1:2379 \
  --listen-peer-urls http://127.0.0.1:2380 \
  --initial-advertise-peer-urls http://127.0.0.1:2380 \
  --initial-cluster local=http://127.0.0.1:2380
```

Seed a value, then start the box:

```sh
ETCDCTL_API=3 etcdctl --endpoints=http://127.0.0.1:2379 \
  put /enois/config/message 'hello from etcd'
ETCD_ENDPOINT=http://127.0.0.1:2379 ./scripts/box
```

The default public port is **50051** and the backend port is **50052**.
The balancer forwards all three API methods to the local backend. For multiple
boxes on one machine, assign different public ports, backend ports, and node IDs.
Ctrl+C or SIGTERM closes the balancer, backend server, and etcd channel and
stops the polling loop.

On boot, before starting the API, the box attempts a poll. Every poll:

1. Writes the current Unix timestamp in milliseconds to
   `/enois/boxes/<BOX_NODE_ID>/heartbeat`.
2. Reads that heartbeat back and verifies its value.
3. Reads `BOX_ETCD_KEY`, then publishes one consistent health snapshot.

The loop waits `BOX_POLL_INTERVAL_MS` after each attempt. Reads are exact-key
lookups, not prefix scans. Values are UTF-8 text for this example. A missing
key is healthy with `found=false`; an existing empty value has `found=true`.
The box does not overwrite the configuration key. Heartbeat keys persist after
shutdown; they have no lease, and their timestamps are for manual validation,
not service discovery or failure detection.

If etcd is unavailable at boot or later, the API stays available, reports
`healthy=false` with an error, and retries on the next iteration. A failed
attempt retains the last successfully read value and success timestamp, so
check `healthy` before using cached data. Each etcd RPC has its own deadline;
a successful poll makes three RPCs. Health reports the latest completed poll.

## Call the API

```sh
./scripts/box-client health
./scripts/box-client configure example-key example-value
./scripts/box-client register worker-1 127.0.0.1:9000
```

Health prints a protobuf text response, for example:

```text
healthy: true
node_id: "box-1"
key: "/enois/config/message"
found: true
value: "hello from etcd"
heartbeat_key: "/enois/boxes/box-1/heartbeat"
last_success_unix_ms: 1794614400000
```

Protobuf text omits default fields, so `healthy=false`, `found=false`, and
empty strings may be absent. Configure and register print `ok: true`. They
are placeholders that always return gRPC OK and `ok=true`, including when
etcd is down; their example inputs have no effect yet. Health also returns
gRPC OK, with readiness expressed in its `healthy` field.

The client exits 0 on healthy/OK responses, 1 on unhealthy responses or RPC
failures, and 2 on invalid command arguments. Set the public endpoint for a
different box:

```sh
BOX_ENDPOINT=http://127.0.0.1:51051 ./scripts/box-client health
```

Change the etcd value externally and call health after the next poll:

```sh
ETCDCTL_API=3 etcdctl --endpoints=http://127.0.0.1:2379 \
  put /enois/config/message 'updated value'
./scripts/box-client health
ETCDCTL_API=3 etcdctl --endpoints=http://127.0.0.1:2379 \
  get /enois/boxes/box-1/heartbeat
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

## Environment configuration

| Variable | Default | Meaning |
| --- | --- | --- |
| `ETCD_ENDPOINT` | `http://127.0.0.1:2379` | One etcd v3 endpoint, explicit scheme and port |
| `ETCD_CA_PEM` | empty | Optional CA bundle for an HTTPS etcd endpoint; otherwise system trust |
| `ETCD_TIMEOUT_MS` | `1000` | Deadline per etcd RPC, 1–60000 ms |
| `BOX_NODE_ID` | `box-1` | Nonempty node ID without `/`; use a unique ID per box |
| `BOX_ETCD_KEY` | `/enois/config/message` | Exact UTF-8 key to serve; must differ from this node's heartbeat key |
| `BOX_PORT` | `50051` | Public balancer port, 0–65535; 0 chooses a free port |
| `BOX_BACKEND_PORT` | `50052` | Backend port, 0–65535; 0 chooses a free port |
| `BOX_POLL_INTERVAL_MS` | `2000` | Delay between attempts, 100–3600000 ms |
| `BOX_ENDPOINT` | `http://127.0.0.1:50051` | Client destination, explicit scheme and port |
| `BOX_CA_PEM` | empty | Optional client CA bundle for an HTTPS destination |
| `BOX_TIMEOUT_MS` | `3000` | Client RPC deadline, 1–60000 ms |
| `KOF`, `MVN`, `KOF_ROOT` | toolchain defaults | Build/runtime tool locations |

This milestone starts plaintext API and balancer listeners on the transport's
default interfaces. Run on a trusted development network. The etcd connection
supports plaintext or server-authenticated TLS; etcd authentication and client
certificates, API authentication/TLS configuration, multiple etcd endpoints,
streaming watches, and real configure/register behavior are future work.

## Verification

```sh
./scripts/test.sh
```

This runs the existing gRPC suite and box integration tests with a controllable
etcd-protocol fixture: write/read verification, missing/empty/Unicode values,
failures and recovery, background updates, all API routes through the balancer,
and shutdown. An independent generated-message gRPC client checks the API.

For a full test against real etcd, install etcd v3 and Python 3, build, then run:

```sh
ETCD_BIN=/path/to/etcd ETCDCTL_BIN=/path/to/etcdctl ./scripts/test-etcd.sh
```

The test uses temporary data and free local ports, starts the box and client as
separate processes, checks live values and heartbeat writes, stops and restarts
etcd to verify failure and recovery, and checks box shutdown. Logs and data
remain under `target/etcd-smoke.*` for inspection. The minimal etcd protobuf
subset records its upstream schema sources in [`kv.proto`](../proto/etcd/kv.proto).
