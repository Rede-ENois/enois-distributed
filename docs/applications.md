# Run an application through the cluster (M2)

M2 proves the path from a joined worker to an accessible backend. The backend
and database are **generic examples** for now. They do not define Énóis's eventual
application schema or choose its production database.

The release includes `enois-gateway` and `enois-example-data` alongside the CP,
worker, and CLI. The worker contains a small versioned example backend (`1.0.0`),
or it can forward to an operator-installed HTTP backend on loopback.

```mermaid
flowchart LR
    Admin[enoisctl deploy] --> CP[enois-cp]
    Worker[enois-worker] -->|register, heartbeat, assignment, readiness| CP
    Client[HTTP client] --> Gateway[enois-gateway]
    Worker -->|outbound gRPC long poll and responses| Gateway
    Gateway -. request carried by tunnel .-> Worker
    Worker --> Backend[Loopback backend]
    Backend --> API[Trusted Data Access API]
    API --> Store[Authoritative persistent store]
```

Workers initiate connections to both the CP and gateway. No inbound worker port
is required. The example backend's listener is bound to loopback and owned by
the worker process. Routing uses active, ready tunnels and signed assignments;
there is no CP lookup for an HTTP request. Application data never goes into etcd.

`enois-example-data` is the first example of the **trusted data plane**: it owns
persistent storage behind a narrow API. The [next-step design](system/data_plane.md)
keeps database access there, adds a replaceable storage adapter and trusted-service
placement, and plans identity, authorization and HA for M3–M4. The current example
is not a production data-service cluster or an isolated multi-tenant database.

For the next phase, see [backend replicas, media nodes and delegated work](system/backend_execution.md).
The frontend will use a trusted replica pool, with specialized execution behind
explicit task contracts. M2 currently proves transport to generic backends; it
does not yet distinguish replica trust roles, dispatch tasks, serve large media,
or validate the real Java application's frontend contract.

For a step-by-step request trace and the Kof/Java implementation boundary, read
[how the gateway works](gateway.md). The gateway carries requests to a worker's
local backend over its outbound tunnel; the backend itself calls Data Access APIs.

## Local walkthrough

Build once with `./scripts/build.sh`, or use an extracted release and replace
`scripts/` with `bin/`. Run each long-lived command in its own terminal from the
same directory. Default ports below must be free. Everything runs in the
foreground; only CP `init`/`join` installs a systemd service.

### 1. Prepare separate credentials

On the trusted CP/gateway/data machine:

```sh
umask 077
mkdir -p var/m2
openssl rand -hex 32 > var/m2/gateway.key
openssl rand -hex 32 > var/m2/write.token
```

`gateway.key` is shared **only between CP and gateway**, with mode `600`.
`write.token` authorizes the example's test writes; keep it on the data service
and test client. Neither file is installed on workers. Worker enrollment and
CP administration continue to use their separate existing tokens.

### 2. Start the gateway

```sh
GATEWAY_KEY_FILE="$PWD/var/m2/gateway.key" ./scripts/enois-gateway
```

HTTP listens on `8080`; worker tunnels listen on `50061`. `/healthz` means the
gateway process is running, not that an application has a ready worker.

### 3. Start the trusted example data service

```sh
EXAMPLE_WRITE_TOKEN_FILE="$PWD/var/m2/write.token" \
  EXAMPLE_DATA_DIR="$PWD/var/m2/data" EXAMPLE_APP_ID=demo \
  ./scripts/enois-example-data
```

It listens on loopback port `8090` by default. It exposes public GETs and
authorized PUT/DELETE at `/v1/apps/demo/records/KEY`. Keys contain 1–128 ASCII
letters, digits, dots, underscores, or dashes; values are opaque bytes up to
1 MiB. The store uses atomic file replacement, file/directory fsync, and one
process lock. Restarting the data service preserves committed records. Its
storage files and credentials stay on this trusted machine.

### 4. Start a CP with gateway configuration

```sh
export CP_ADMIN_TOKEN='<administrator-secret-with-at-least-32-characters>'
CP_GATEWAY_ENDPOINT=http://127.0.0.1:50061 \
  CP_GATEWAY_KEY_FILE="$PWD/var/m2/gateway.key" ./scripts/enois-cp
```

This uses standalone mode. An external etcd can be configured as usual; the M0
etcd diagnostic may report failures while M2 requests continue. Managed CPs use
the same application settings. See the service configuration instructions below.

### 5. Enroll and run two workers

In an administration terminal with the same `CP_ADMIN_TOKEN`:

```sh
./scripts/enoisctl register worker-01
./scripts/enoisctl register worker-02
```

Copy each returned token into its worker's command, in separate terminals:

```sh
CP_ENDPOINT=http://127.0.0.1:50051 WORKER_NODE_ID=worker-01 \
  WORKER_TOKEN='<token-for-worker-01>' WORKER_APPS_ENABLED=true \
  EXAMPLE_DATA_ENDPOINT=http://127.0.0.1:8090 ./scripts/enois-worker
```

```sh
CP_ENDPOINT=http://127.0.0.1:50051 WORKER_NODE_ID=worker-02 \
  WORKER_TOKEN='<token-for-worker-02>' WORKER_APPS_ENABLED=true \
  EXAMPLE_DATA_ENDPOINT=http://127.0.0.1:8090 ./scripts/enois-worker
```

On separate machines, use the reachable CP, gateway, and data-service addresses.
Set `EXAMPLE_DATA_HOST=0.0.0.0` on the data host and restrict access to the trusted
network. `CP_GATEWAY_ENDPOINT` must be reachable **from workers**, not just the CP.
Keep both workers and deployment commands pinned to the same CP for M2. Existing
M1 workers keep membership-only behavior unless `WORKER_APPS_ENABLED=true`.

### 6. Assign the backend and inspect readiness

```sh
./scripts/enoisctl nodes
./scripts/enoisctl deploy demo 1.0.0 worker-01,worker-02
./scripts/enoisctl deployments
```

Deployment requires the administrator credential and workers already Online on
that CP. One application per worker and up to 32 workers per deployment are
supported. Repeating the same app/version/target set preserves its revision.
Changing it creates a new revision. An unavailable or unsupported backend is
reported unready; Online membership alone cannot make it routable.

The worker fetches its assignment, starts the example artifact, probes
`/healthz` and `/version`, and reports readiness independently of its heartbeat.
`deployments` displays the latest worker report and timestamp; gateway tunnel
liveness decides actual request eligibility. The CP never returns tunnel tokens
in administrative deployment listings.

### 7. Read and write through one gateway URL

```sh
curl -i http://127.0.0.1:8080/apps/demo/version
curl -i http://127.0.0.1:8080/apps/demo/healthz
curl -i -X PUT -H "Authorization: Bearer $(cat var/m2/write.token)" \
  --data-binary 'hello from the cluster' \
  http://127.0.0.1:8080/apps/demo/records/greeting
curl -i http://127.0.0.1:8080/apps/demo/records/greeting
curl -i http://127.0.0.1:8080/apps/demo/records/greeting
```

Requests rotate between ready workers. `X-Enois-Worker`, `X-Enois-App`, and
`X-Enois-Version` identify the route chosen by the gateway. Both workers read
and write the same authoritative store. A PUT without the test authorization
returns `401`; public GETs require no credential. The backend forwards the
client's authorization to the trusted API; it stores no database credential.
This shared write capability is for testing on trusted infrastructure, pending
M4's real caller identity and scoped authorization.

Remove the assignment with:

```sh
./scripts/enoisctl undeploy demo
```

Connected workers stop their owned backend and withdraw their tunnel. An
operator-installed backend remains the operator's process; forwarding stops.

## Bring a generic HTTP backend

Run/install your backend separately, then opt the worker into forwarding mode:

```sh
CP_ENDPOINT=http://10.0.0.11:50051 WORKER_NODE_ID=worker-03 \
  WORKER_TOKEN='<its-enrollment-token>' WORKER_APPS_ENABLED=true \
  WORKER_APP_MODE=http WORKER_BACKEND_ENDPOINT=http://127.0.0.1:9000 \
  ./scripts/enois-worker
# Administration terminal, after worker-03 joins:
./scripts/enoisctl deploy my-api 2.3.4 worker-03
```

The local backend must return HTTP `200` from `/healthz` and `/version`; the
version response body must equal `2.3.4` after trimming whitespace. Other request
paths, query strings, methods, bytes, and supported headers are forwarded after
removing `/apps/my-api`. Loopback endpoints are required; HTTP redirects are not
followed. The example database/API is optional in this mode. Provision external
artifacts on each worker yourself; M2 does not download arbitrary executable
code or images from a deployment request.

Supported request methods are GET, HEAD, POST, PUT, PATCH, DELETE, and OPTIONS.
Forwarded request headers are Authorization, Content-Type, Accept, If-Match,
If-None-Match, and X-Request-ID; response headers are Content-Type, ETag,
Cache-Control, and X-Request-ID. Bodies are buffered up to 1 MiB in each direction.
Streaming, WebSockets, cookie forwarding, arbitrary response headers, and browser
CORS policy are outside this adapter. Backend-specific APIs may need a broader
adapter contract later.

## Before integrating the Java backend

Use the generic mode above to validate M2 first. It is not a blanket compatibility
guarantee for a Java social-network backend: the header allowlist excludes
Cookie/Set-Cookie, redirects and range headers, and bodies remain buffered and
bounded. Audit the frontend's auth/session/CSRF/CORS, public path, upload/download
and streaming needs before adding individually tested proxy/media contracts.

The [integration sequence](system/backend_execution.md#integrating-the-existing-java-backend)
places the real backend after M3 and before M4. Initially use trusted replicas,
with the Java persistence layer adapted to Data Access APIs. Database connections
and credentials stay exclusively in the data plane; verify replica/worker
operation with DB access denied. Specialized workers receive approved bounded
tasks and scoped API grants. M3's generic role/task fixtures and the real
backend's integration acceptance are separate gates.

## Configuration

| Variable | Default | Purpose |
| --- | --- | --- |
| `CP_GATEWAY_ENDPOINT` | empty | Worker-reachable tunnel URL; deployments return code 9 until configured |
| `CP_GATEWAY_KEY_FILE` | required when configured | Private HMAC key file shared only with gateway |
| `CP_TUNNEL_TTL_MS` | `300000` | Assignment credential lifetime, 10000–300000 ms |
| `GATEWAY_KEY_FILE` | required | Same key bytes as the CP; 32–4096 bytes, private file |
| `GATEWAY_HTTP_HOST` | `0.0.0.0` | Public HTTP listener bind address |
| `GATEWAY_HTTP_PORT` | `8080` | Public HTTP port |
| `GATEWAY_TUNNEL_PORT` | `50061` | Outbound worker gRPC destination port |
| `WORKER_APPS_ENABLED` | `false` | Set exactly `true` to fetch assignments and run tunnels |
| `WORKER_APP_MODE` | `example` | Embedded versioned example or `http` forwarding |
| `WORKER_BACKEND_ENDPOINT` | empty | Required loopback HTTP(S) endpoint in `http` mode |
| `EXAMPLE_DATA_ENDPOINT` | required in example mode | Trusted example Data Access API reachable from worker |
| `EXAMPLE_DATA_HOST` | `127.0.0.1` | Data service bind address |
| `EXAMPLE_DATA_PORT` | `8090` | Data service port |
| `EXAMPLE_APP_ID` | `demo` | Sole application namespace exposed by this data service |
| `EXAMPLE_DATA_DIR` | `var/example-data` | Persistent data root, separate from release |
| `EXAMPLE_WRITE_TOKEN_FILE` | required | Private test-write token, at least 32 characters |

To configure an existing managed CP, stop its unit and repeat its original
`init` or `join` command from the new release with the same `CP_STATE_DIR`,
`CP_GATEWAY_ENDPOINT`, and an **absolute**, protected `CP_GATEWAY_KEY_FILE` path.
The installer saves these non-secret settings and optional TTL across restarts;
the key bytes remain in their private file. Repeating setup while the unit is
active refuses changed settings. Use a root-owned location such as
`/etc/enois/gateway.key`, without untrusted parent directories. The gateway/data
executables run in the foreground; service installation for them is operator work.

## Failure semantics and limits

- Assignment and readiness RPCs require the current, unexpired NodeRegistry
  session. Signed gateway credentials bind app, version, revision, node, session,
  issue time, and expiry. Workers receive a scoped credential, never the signing key.
- The gateway verifies credentials locally and routes only ready tunnels polled
  within 2.5 seconds with an unexpired lease. Selection is round robin. It can
  retain at most 1024 worker mailboxes, eight pending requests per worker, and
  128 admitted application requests globally. No eligible/capable worker returns
  `503`; a request waiting five seconds returns `504`.
- Work is correlated by request ID and never automatically replayed. A timeout
  or lost worker response can leave a write's outcome unknown. Read back the
  result before retrying; generic write idempotency is an application concern.
- During a CP outage, existing ready tunnels keep serving until their signed
  credentials expire (five minutes by default). Heartbeats and assignment RPCs
  retry independently. Clock synchronization between CP, gateway, and workers is required.
- M2 desired state is **in memory on one CP**. CP restart clears deployments;
  rejoined workers withdraw absent assignments. Redeploy explicitly. Enrollment
  and application data persist independently. Managed etcd membership does not
  make deployments or worker sessions shared across CPs.
- Undeploy/session replacement reaches connected workers on polling; disconnected
  old credentials can remain valid until expiry. The gateway fences an older
  session/revision after observing a newer signed lease. This is bounded lease
  authorization, not immediate global revocation or full M3/M4 fencing.
- The example data service is a single authoritative process with durable local
  storage, without replication, multi-record transactions, or production database
  integration. Preserve its directory. Public reads and shared test writes are
  intentional; isolate all listeners and credentials on trusted networks.
- CP/gateway tunnel listeners and the example HTTP services are plaintext.
  Public Internet deployment, per-node mTLS, strong caller authorization,
  sandboxing, durable scheduling/reconciliation, rolling updates, and HA remain
  later milestones. Readiness checks do not prove contributor honesty.

## Wire API

[applications.proto](../proto/enois/control/v1/applications.proto) defines the
`enois.application.v1.Applications` unary service: administrator-authenticated
`Deploy`, `List`, and `Undeploy`, plus session-authenticated `GetAssignment` and
`Report`. Invalid requests return code 3, missing administrator credentials 16,
unjoined/offline deployment targets 9, unknown worker sessions 5, and stale
sessions or assignment reports 10. Empty assignments tell workers to stop.

`enois.application.v1.WorkerTunnel/Exchange` acknowledges a correlated response
and long-polls up to 500 ms for the next request. Invalid/expired credentials
return 16; an older replaced lease or concurrent ready poll returns 10.
Invalid response frames return 3, retained-session capacity returns 8, shutdown
returns 14 and unexpected internal failures return 13. An unready
exchange can withdraw a tunnel while a poll is outstanding. Workers reuse the
channel and apply a two-second poll deadline. Work is buffered unary traffic,
not a streaming gRPC service.

## Validation

Use the commands below as the **pre-M3 M2 gate**. They validate the existing generic
backend/store and HTTP adapter, not future replica/media/task roles. Preserve
that baseline during M3, then apply the
[real backend integration checks](system/backend_execution.md#sequence-and-acceptance-gates).

`./scripts/test.sh` includes application admission/session checks, lease tampering
and expiry, tunnel readiness/correlation/replacement, and the process acceptance
script. After building, run that script alone with:

```sh
python3 scripts/test-application.py
# Validate the same path using an extracted release:
python3 scripts/test-application.py /absolute/path/to/extracted/enois-distributed-vVERSION-linux-x86_64
```

It starts isolated CP, gateway, data service, and worker processes; verifies both
workers serve the same data; checks version mismatch, unauthorized writes,
concurrent reads, body limits, data-service persistence/recovery, CP-independent
requests, explicit redeployment after CP restart, one worker's abrupt loss,
undeploy, and a generic operator backend. It uses free loopback ports and private
temporary state, never host units or the running system CP.
