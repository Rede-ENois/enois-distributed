# Old and new architecture guide

This is a guide for reading the legacy network documentation without confusing
it with the current deployment. The legacy design is still present in
`enois-backend` under `com/socialcoisa/rede/network` and in
`docs/rede-distribuida/`; it is not the architecture that serves the current
development API.

## Legacy architecture

The legacy design embedded a control plane inside the Spring Boot monolith. The
same process served application REST, persistence, scheduling, node approval,
node API keys, signed configuration, task dispatch, and audit. Auxiliary nodes
ran a separate Bash/curl/OpenSSL/ffmpeg runtime and pulled work from the
monolith.

```mermaid
flowchart TB
    Browser["Browser"] --> Monolith["Spring Boot monolith<br/>REST + domain + persistence"]
    Monolith --> DB[("MariaDB")]
    Monolith --> Outbox["Outbox + idempotency"]
    Monolith --> S3[("S3 / object storage")]
    Monolith --> Embedded["Embedded network authority<br/>nodes, keys, approvals, config, scheduler"]

    subgraph Participants["Legacy participant runtime"]
        Edge["NODE_EDGE<br/>cache / delivery"]
        Worker["NODE_WORKER<br/>tasks"]
        Media["NODE_MEDIA<br/>transcode"]
        Read["NODE_READ_REPLICA<br/>public projections"]
        API["NODE_API<br/>auxiliary API"]
        Local["NODE_LOCAL<br/>operator capacity"]
        Emergency["NODE_EMERGENCY<br/>reserve"]
    end

    Embedded <-->|"HTTP + per-node API key<br/>heartbeat, signed config, tasks"| Edge
    Embedded <-->|"HTTP + per-node API key"| Worker
    Embedded <-->|"HTTP + per-node API key"| Media
    Embedded <-->|"HTTP + per-node API key"| Read
    Embedded <-->|"HTTP + per-node API key"| API
    Embedded <-->|"HTTP + per-node API key"| Local
    Embedded <-->|"HTTP + per-node API key"| Emergency
```

Important limits of the legacy design, as documented in its own review:

- The control plane is not a separate process. There is no etcd or independent
  controller election.
- A node is identified by an application-issued API key. The legacy approval and
  key do not prove platform trust.
- `NODE_READ_REPLICA` serves public PROFILE/COMMUNITY projections over HTTP. It
  is not a database read replica.
- mTLS/CSR rotation and a durable binlog/CDC path were design intent, not
  delivered capabilities.
- The participant runtime is a pull loop with a bounded task executor. It is not
  a full Java backend and cannot be repointed at `enois-cp`.
- Storage replication and node lifecycle were implemented in stages on the
  legacy branch, but the branch was never the current platform deployment.

## Current architecture

The current design separates the control plane, request gateway, application
replicas, and data authority.

```mermaid
flowchart LR
    Browser["Browser"] --> Edge["Cloudflare edge + Access"]
    Edge <--> Connector["cloudflared"]
    Connector --> Gateway["Kof gateway"]
    Gateway <-->|"worker-initiated tunnel"| Worker["enois-worker"]
    Worker -->|"loopback HTTPS + Unix context"| Java["Java REST replica"]
    Java -->|"private HTTPS + scoped grant"| Data["Data Access owner"]
    Data --> DB[("MariaDB")]

    CP["enois-cp + etcd"] -.->|"grants, assignments, readiness"| Worker
```

The current development deployment uses two ready Java replicas and one spare.
The live data owner is the Java `DadosApplication`; native `enois-data` is the
J7 target and has passed isolated rehearsals.

## Side by side

| Concern | Legacy embedded network | Current platform |
| --- | --- | --- |
| Control plane | Inside the Spring monolith. | Separate `enois-cp` processes with etcd. |
| Node admission | Application approval plus per-node API key. | CP enrollment token, node session, explicit role/app/version grant. |
| Trust unit | Node profile and API key. | Signed, expiring grant scoped to role, app, version, and data/tunnel authority. |
| Request ingress | Monolith HTTP endpoints; auxiliary nodes pull tasks. | Kof gateway with worker-initiated gRPC tunnels and bounded HTTP. |
| Application runtime | One full Spring Boot monolith, optionally replicated as full instances. | Java REST replica with no SQL; separate trusted data owner. |
| Data access | Application code and replicas use JPA/JDBC directly. | Data Access API only; the data owner holds the SQL credential. |
| Database authority | Main MariaDB; auxiliary nodes never write it. | Same principle, enforced by process and network boundaries. |
| Scheduling | Embedded scheduler and outbox worker in the monolith. | Platform assignments/jobs plus data-tier durable intent; replicas do not own shared schedulers. |
| Media | `NODE_MEDIA` transcode, S3, local media paths. | Data-plane media fixture; application media transfer is still J7/J8 work. |
| Read scaling | `NODE_READ_REPLICA` public projection, not DB replication. | Java replica pool for REST; no DB replicas. |
| HA | Embedded authority; no independent CP quorum. | Three CP/etcd voters; one active controller; gateway and data remain single owners in development. |
| Deployment | Portainer/Harbor monolith deployment plus node runtime. | GitHub release bundle, Ansible, systemd, independent Java artifacts. |
| Observability | Actuator/Micrometer, outbox metrics, custom HealthWatcher. | CP/worker/gateway/data metrics and health; application metrics still limited. |
| External contributors | Legacy node runtime and profiles. | M4, not started. |

## Concept mapping

This is a responsibility map, not an automatic conversion.

| Legacy concept | Current direction | Restriction |
| --- | --- | --- |
| `NODE_API` | Trusted `BACKEND_REPLICA` after full Java adaptation. | A legacy `API_REQUEST` probe is not a replica capability. |
| `NODE_WORKER` | `worker` with explicit task kind/version and slot budget. | Tasks must be translated one by one. |
| `NODE_MEDIA` | `media-processor` with scoped input/output. | No automatic private-input or public-serving grant. |
| `NODE_EDGE` | Future explicit public cache/origin capability. | No equivalent full legacy cache protocol yet. |
| `NODE_READ_REPLICA` | Optional public projection service/task. | Not a DB replica and not a full backend grant. |
| `NODE_LOCAL` | Operator-selected trusted role. | "Local" grants no database, CP, or universal authority. |
| `NODE_EMERGENCY` | Reserve placement plus operator drain/recovery. | No automatic authority promotion. |
| Legacy API key | CP node token and role grant. | Never reuse a legacy key as a CP/worker credential. |
| Provisioning token | CP enrollment/approval flow. | Old approval records are historical, not platform trust. |
| Signed node config | Assignment plus scoped grants. | Do not translate legacy config versions into platform epochs. |
| Network task | Platform job/delegated task with attempt lease. | One owner per capability; no dual schedulers. |
| Network outbox | Data-tier outbox/job intent. | Preserve receipts and idempotency across cutover. |
| Network storage catalog | Data/media storage design. | Verify object IDs, digests, versions, and retention before moving ownership. |
| Legacy node runtime | `enois-worker` plus trusted helper. | The Bash runtime cannot be repointed at `enois-cp`. |

## What stays the same

- MariaDB remains the authoritative relational store.
- The frontend REST contract and Java domain language remain the starting point.
- Explicit human approval is still required before a node participates.
- One authoritative writer per capability remains the rule.
- The outbox/idempotency/audit concepts remain, but their owner moves behind the
  data boundary.
- User content is not executed on participant nodes.
- The legacy code and records are retained; migration is additive, not a
  destructive rewrite.

## What changes

- Control-plane authority moves out of the monolith into CP/etcd.
- Trust moves from per-node API keys to scoped platform grants and signed
  leases.
- Application replicas lose database access; the data owner becomes the only
  SQL boundary.
- Request routing moves to a gateway with worker-initiated tunnels.
- Background work moves from "every monolith instance runs the scheduler" to
  explicit owners and durable job intent.
- Native `enois-data` becomes the target data owner.
- HA, data-node lifecycle, and community execution move to M4.

## Migration path

```mermaid
flowchart LR
    M3["M3 generic platform accepted"] --> J0["J0 inventory"]
    J0 --> J1["J1 runtime isolation"]
    J0 --> J2["J2 context and probes"]
    J0 --> J3["J3 data APIs"]
    J0 --> J4["J4 gateway compatibility"]
    J1 --> J5["J5 shared state and background ownership"]
    J3 --> J5
    J2 --> J6["J6 first vertical slice"]
    J3 --> J6
    J4 --> J6
    J5 --> J6
    J6 --> Native["Native data parity"]
    Native --> J7["J7 remaining routes, media, tasks"]
    J7 --> J8["J8 transition and acceptance"]
    J8 --> M4["M4 external contributors and HA"]
```

J7 is not "run the old backend behind the new gateway". It requires route
parity, authoritative data operations, special transports, and a one-owner
cutover. J8 is not a deployment command; it is the restore/rollback and
operational acceptance gate.

## Misconceptions to avoid

| Misconception | Reality |
| --- | --- |
| "Point the legacy node runtime at `enois-cp`." | Protocols, credentials, task models, and signed configuration differ. Use `enois-worker`. |
| "A replica is a database replica." | The current replica is a REST process with no SQL. `NODE_READ_REPLICA` was a public projection. |
| "An old approval or API key grants trust." | Trust is a fresh CP grant scoped to role, app, and version. |
| "The native data owner is live because the registry says `1.0.0`." | The live unit runs the Java JAR. Check the process and deployment. |
| "J6 acceptance means the backend is fully integrated." | J6 is a vertical slice. Most routes and transports remain. |
| "The gateway tunnel can carry SSE or bulk media." | The buffered tunnel is bounded. SSE, media, and multipart need explicit contracts. |
| "M3 generic acceptance is Java acceptance." | M3 is a platform prerequisite; Java/browser acceptance is J6-J8. |
| "M4 must happen before J7." | The plan places J7 before M4; M3 acceptance is the prerequisite. |

## Reading the legacy documents

Use `enois-backend/docs/rede-distribuida/00-21` and
`enois-distributed/docs/legacy/backend-migration/01-05` for:

- historical rationale and threat models;
- the old route/persistence/state inventories;
- acceptance criteria that still apply;
- known legacy edge cases and storage semantics.

Do not use them for:

- current live topology;
- current milestone status;
- current endpoint coverage;
- claims that the native data owner is deployed;
- claims that the legacy network is the current serving architecture.

The legacy migration README still says "no implementation or deployment
performed". That was true when it was written and is false now. The current
state is in [current-state.md](current-state.md).
