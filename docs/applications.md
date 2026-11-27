# Applications, trusted replicas and delegated jobs

M3 runs a generic backend on explicitly trusted replicas, reached through the
Kof gateway. Replicas use `enois-data` for all records and jobs. Helpers claim
versioned tasks from that data service; application traffic and job payloads do
not go through the CP. The real Java backend is the next integration stage.

```mermaid
flowchart LR
    Client --> Gateway
    Gateway -->|replica-initiated tunnel| Replica[Trusted backend replicas]
    Replica -->|authorized API| Data[enois-data]
    Helper[Trusted task/media helpers] -->|claim, renew, candidate result| Data
    Data --> Store[(Single-owner durable adapter)]
    Client -->|authenticated media HTTP / Range| Data
    CP -. grants and assignments .-> Replica
    CP -. execution grants .-> Helper
    CP --> Etcd[(Desired state and discovery)]
```

## Data service versus data-node membership

`enois-data` is the dedicated trusted data-node executable within the data plane.
M3 runs one process owning one authoritative journal. The CP's `data-service`
command registers its approved endpoint for discovery; it does not make the
running process join, heartbeat or authenticate itself to the CP.

M4 will add a dedicated CP-approved data-node admission lifecycle and multiple
registered data nodes per database group. One node will own the authoritative
write path; other members will have explicit standby/read/API-serving roles.
Promotion must fence the previous owner at storage before writes resume. These
nodes do not join the CP/etcd voting cluster. See the
[data-node design](system/data_plane.md#dedicated-data-nodes-and-database-authority-m4).
Do not run independent copies of `DATA_DIR` as if they were replicas.

## Start the trusted fixture

Build with `./scripts/build.sh`, or use the `bin/` commands from an executable
release. The examples use source-tree launchers and separate foreground terminals.
Use an existing etcd v3.6 endpoint (or create a managed cluster using
[init/join](clusters.md)). Never put application records or media in etcd.

Create three private files on the appropriate trusted hosts. Signing keys are
shared only between the CP and their corresponding verifier. Workers receive
short-lived signed grants, never the signing keys or the data operator token.

```bash
mkdir -p var/m3
chmod 700 var/m3
(umask 077; openssl rand -hex 32 > var/m3/gateway.key)
(umask 077; openssl rand -hex 32 > var/m3/data.key)
(umask 077; openssl rand -hex 32 > var/m3/operator.token)
```

Start the gateway, data service and standalone CP:

```bash
GATEWAY_KEY_FILE="$PWD/var/m3/gateway.key" ./scripts/enois-gateway
```

```bash
DATA_KEY_FILE="$PWD/var/m3/data.key" \
DATA_OPERATOR_TOKEN_FILE="$PWD/var/m3/operator.token" \
DATA_DIR="$PWD/var/m3/data" ./scripts/enois-data
```

```bash
CP_ADMIN_TOKEN='<your existing administrator token>' \
ETCD_ENDPOINT=http://127.0.0.1:2379 \
CP_GATEWAY_ENDPOINT=http://127.0.0.1:50061 \
CP_GATEWAY_KEY_FILE="$PWD/var/m3/gateway.key" \
CP_DATA_KEY_FILE="$PWD/var/m3/data.key" ./scripts/enois-cp
```

For managed CP services, supply these CP settings during setup; private key files
must be absolute paths acceptable to the root service. See [services](services.md).
All CP candidates need consistent signing keys. `CP_DATA_KEY_FILE` defaults to
`CP_GATEWAY_KEY_FILE` for development compatibility; separate keys are preferred.

In the administration terminal, set `CP_ENDPOINT` and `CP_ADMIN_TOKEN` (or
`CP_STATE_DIR` for the saved managed credential). Grant discovery authority first:

```bash
./scripts/enoisctl grant data-01 data-service trusted
./scripts/enoisctl data-service data-01 http://127.0.0.1:8090 1.0.0
./scripts/enoisctl grant replica-a backend-replica trusted
./scripts/enoisctl grant replica-b backend-replica trusted
./scripts/enoisctl grant replica-c backend-replica trusted
./scripts/enoisctl grant helper worker,media-processor trusted 2 text.uppercase.v1,media.invert.v1
```

`grant NODE ROLES TRUST [SLOTS [CAPABILITIES [APP [VERSIONS]]]]` defaults to one
slot, no task capabilities, app `demo`, version `1.0.0`. Roles are administrator
policy, separate from node-bound enrollment credentials. Community grants can be
recorded, but M3 never issues community execution grants. Backend/data/media-origin
roles require trusted placement. A self-reported health or runtime digest cannot
promote a node to any role.

Enroll each execution node, then run its agent on its host:

```bash
./scripts/enoisctl register replica-a
# Copy only the returned enrollment token to the execution host.
CP_ENDPOINT=http://127.0.0.1:50051 WORKER_NODE_ID=replica-a \
WORKER_TOKEN='<issued enrollment token>' WORKER_APPS_ENABLED=true ./scripts/enois-worker
```

Repeat for `replica-b`, `replica-c` and `helper`. The data-service endpoint and
gateway tunnel endpoint must be reachable from execution hosts; use actual host
addresses across machines. `DATA_HOST` defaults to loopback; set it to the data
host’s private address for remote replicas. No inbound agent listener is required. The data service
is separately operated; registering its discovery record does not start it.

```bash
./scripts/enoisctl deploy demo 1.0.0 replica-a,replica-b,replica-c 2 data-01
./scripts/enoisctl deployments
./scripts/enoisctl platform
```

Two candidates are placed; the third is spare capacity. Initial deployment needs
enough live compatible candidates. CP metadata in `/enois/runtime/platform/v1`
persists grants, discovery, candidates, desired count, artifact identity and
placement generations. High-frequency heartbeat/readiness reports stay local.

## Records and atomic delegation

The gateway accepts small buffered REST calls under `/apps/APP/`. Only ready,
trusted backend replicas obtain gateway credentials. Helpers cannot become REST
backends through task capability alone.

```bash
curl -H "Authorization: Bearer $(cat var/m3/operator.token)" \
  -X PUT --data-binary 'hello' http://127.0.0.1:8080/apps/demo/records/greeting
curl http://127.0.0.1:8080/apps/demo/records/greeting

curl -H "Authorization: Bearer $(cat var/m3/operator.token)" \
  -X PUT --data-binary 'hello task' http://127.0.0.1:8080/apps/demo/posts/post-1
DATA_OPERATOR_TOKEN_FILE="$PWD/var/m3/operator.token" ./scripts/enoisctl job post-1
```

`PUT /posts/ID` atomically stores the input and durable `text.uppercase.v1` job
intent. Repeating identical input with that ID returns the existing job; changed
input returns 409. Helpers pull work directly from `enois-data`, renew their
attempt leases, and submit candidates. The data plane recomputes the deterministic
fixture transformation before authoritative completion. Job results are protobuf
messages; `enoisctl job ID` and `jobs` format them for people.

The backend uses its data workload grant for every data operation. It forwards
the caller's test operator bearer as a separate user-write capability; possessing
a backend grant alone cannot write. Public REST reads are a property of this demo
backend; direct data reads require credentials. This test bearer is deliberately
not a production frontend identity system.

```bash
export DATA_ENDPOINT=http://127.0.0.1:8090
export DATA_OPERATOR_TOKEN_FILE="$PWD/var/m3/operator.token"
./scripts/enoisctl jobs
./scripts/enoisctl cancel-job post-1
curl -H "Authorization: Bearer $(cat var/m3/operator.token)" \
  http://127.0.0.1:8090/v1/apps/demo/metrics
```

Cancellation is cooperative: it prevents authoritative completion, even if remote
computation already ran. Successful jobs cannot be cancelled. A timeout can leave
an uncertain response; query/retry using the same operation ID. Delivery and
computation can repeat, while fenced, deduplicated commits prevent repeated
publication. There is no exactly-once execution guarantee.

## Media fixture and separate serving path

The deliberately small media fixture accepts binary PGM (`P5`, dimensions up to
128 × 128, max value 255). It inverts pixels; it is not a production transcoder.
Upload `/media/quarantine/KEY`, then `POST /jobs/ID?kind=media.invert.v1&input=KEY`
through the demo backend with the same test write authorization. Only an eligible
media processor receives the input. Candidates remain unpublished until the data
plane validates them and commits publication with job completion.

### Bounded PNG thumbnails

`media.thumbnail.png.v1` creates a metadata-free PNG thumbnail with its
longest edge at most 96 pixels. Inputs are static PNGs up to 64 KiB and
1024 × 1024 pixels. Grant this capability to a trusted `media-processor`.
Upload a source with `Content-Type: image/png` to `/media/quarantine/KEY`,
then submit `POST /jobs/ID?kind=media.thumbnail.png.v1&input=KEY` with the
existing write authority. The raw image stays in quarantine. Job responses
carry status and omit the image bytes.

The data node validates the returned thumbnail and publishes it under
`/media/published/ID` with `Content-Type: image/png`. Replacing the source
withdraws the previous thumbnail and invalidates an in-flight attempt.
Submit a new job ID for the replacement revision. An expired helper attempt
can be reassigned through the existing lease mechanism.

Download directly from the trusted media HTTP path:

```bash
curl -H "Authorization: Bearer $(cat var/m3/operator.token)" \
  -H 'Range: bytes=11-12' \
  http://127.0.0.1:8090/v1/apps/demo/media/published/ID
```

This endpoint supports authenticated GET/HEAD, ETag and a single explicit byte
range (`bytes=START-END` or `START-`). Invalid/unsatisfiable ranges return 416.
Quarantine/candidate objects have no download endpoint. Changing or deleting an
input invalidates its published derivative. Media-origin grants permit published
reads, not record access or task execution. M3 serves media in the trusted data
process; independent origins, large object streaming, user download grants and
CDNs remain later integrations. Do not send large media through the REST tunnel.

## Recovery, compatibility and limits

- `drain NODE` removes a replica from placement and stops new helper claims.
  Existing helper attempts may renew/finish. `resume NODE` makes it eligible again.
  A compatible live spare replaces an offline/unready replica; without a spare,
  the healthy remaining replica continues serving.
- A CP controller holds a revision-fenced owner lease in etcd. Other CPs can
  inspect or update grants/discovery, but cannot issue assignments while another
  owner is live. Pin execution nodes and deployment commands to that owner.
  Restart restores desired state; agents rejoin with new sessions. Controller
  replacement increments its epoch. Transparent worker failover across CPs is M4.
- Gateway/data grants expire no later than controller ownership (10 seconds by
  default). Routing uses no synchronous CP call, but stops after that bounded
  outage. Keep trusted hosts' clocks synchronized. Authorization changes take
  effect on refreshed grants or expiry; immediate global revocation is not claimed.
- CP pins the installed worker and common jars by SHA-256. Workers verify the
  expected digest before execution. Use matching packaged releases. M3 distributes
  the bundled artifact through the release archive; it does not download arbitrary
  application code. `http` mode gates an operator-owned loopback backend by
  `/healthz` and `/version`; its installation remains the operator's responsibility.
- Redeploy changes version/revision and re-evaluates candidates. `rollback APP`
  restores the previous version and digest with a new generation. Matching runtime
  artifacts and version grants must still be available. This is a reconciled
  replacement, not a zero-downtime rolling-update guarantee.
- Default attempt lease: 1.5 seconds (`DATA_ATTEMPT_LEASE_MS`); deadline: 60 seconds;
  maximum three attempts; 1–16 granted slots per node. Task bodies/results and
  record values are limited to 64 KiB. Job retention is bounded at 128
  (`DATA_MAX_JOBS` can lower it), records at 256, objects at 512, node fences at 128,
  and a checkpoint at 48 MiB. Capacity returns 503, never an unbounded queue.
- The single-owner adapter uses locking, checksum verification, fsync and atomic
  checkpoint replacement. Only `enois-data` opens it. Preserve the entire data
  directory and keys; back up while stopped. Corruption refuses startup rather
  than resetting acknowledged data. It has no replication or automatic retention
  cleanup; archive/rotation and a production database adapter remain future work.
- When helpers disappear, REST records remain available and jobs stay bounded in
  durable storage. Rejoined approved helpers reclaim expired attempts. No recursive
  delegation or arbitrary local fallback runs on replicas. Queue age and running
  counts are available from the operator metrics endpoint. JDBC connections are
  zero in this fixture; measure real DB pool pressure during Java integration.

## Validation

`./scripts/test.sh` builds six executables, runs the 61-test Kof suite and installed-runtime
service checks, then runs `scripts/test-application.py`. The process test uses an
isolated real etcd, two active replicas plus a spare, one two-slot helper, a gateway
and data service. It covers role/version admission, consistent records, delegated
jobs/media, interruption, CP/data restart, replica replacement/drain, cancellation,
helper loss and overload, and prints fixture REST latency percentiles.

Set `ETCD_BIN` to a local v3.6 binary. Otherwise the process test downloads pinned
v3.6.5 and verifies SHA-256 into `target/`; it never configures host services.
`./scripts/test-release.sh ARCHIVE.tar.gz` repeats acceptance from an extracted
runtime. Policy tests additionally exercise stale/duplicate/invalid results,
durable generations, media visibility, changed input, corruption and store locking.
`enois-example-data` remains the legacy M2 fixture; new deployments use `enois-data`.
