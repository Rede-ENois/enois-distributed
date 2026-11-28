# Backend replicas, media nodes and delegated work

Status: M3 implements the trusted generic role, recovery, job and media fixtures
specified in [application operations](../applications.md). This document also
retains the broader Java-backend acceptance plan **after M3 and before M4**.
The existing Java backend has not yet been inspected or integrated.

The intended application is a Java REST backend for a social-network-style
frontend, with database access, text posts and media. A small operator-controlled
replica pool should own that REST contract and delegate selected work to more
numerous specialized nodes. Community capacity supplements a working trusted
baseline; application availability must not require volunteers to stay online.

## Roles and authority

A backend replica is an application instance. It is not a database replica or
another CP voter. Replica count is determined by capacity and availability, not
an odd-number quorum rule. Begin with two trusted replicas on independent hosts
when validating failure tolerance, then size the pool from measured load.

| Role | Work | Placement and authority |
| --- | --- | --- |
| Backend replica | Accept gateway requests; authenticate users; enforce post/media rules; request authoritative changes through Data Access APIs; coordinate delegated results | Trusted for private data/user context; receives scoped API authority and no DB connections or credentials |
| Data Access service | Enforce permitted data operations and own storage adapters as access is extracted from the backend | Trusted operator infrastructure; independent of community-worker enrollment |
| Media processor | Resize/transcode explicitly allowed inputs and return candidate artifacts | Trusted for private/unpublished inputs; community execution only for classified inputs and verified outputs after M4 controls |
| Media origin/serving node | Serve published objects and authorized private downloads, including range requests where required | Trusted origin first; public immutable derivatives may later use approved community caches/edges |
| General execution worker | Execute an approved task kind/version with bounded input, resources and runtime | Eligible trust class per task; no full application/DB authority |
| CP | Grant roles, reconcile desired placement, publish eligible services and execution policy | Administrative/control traffic; application requests and job payloads do not pass through CP handlers |

The Data Access service runs on dedicated trusted data nodes within the data
plane. M4 adds their authenticated CP admission and membership, with multiple
nodes per database group and one storage-fenced authoritative writer. Backend
replicas and task workers do not become data nodes through enrollment. M3's
service endpoint record is discovery, not a running data-node join; see the
[data-node model](data_plane.md#dedicated-data-nodes-and-database-authority-m4).

Processing media and serving media are separate capabilities, even if a trusted
development node initially runs both. Enrollment grants the allowed roles and
capabilities; a node's self-reported CPU or health cannot grant trust or promote
it to a backend replica. One machine may host several roles only with explicit
placement and isolation; role names do not create operating-system isolation.

M2 calls the agent `enois-worker` and a protobuf deployment entry `Replica`.
Those are current transport/runtime names, not the trust classification above.
M3 adds explicit role/capability/placement policy: only trusted backend-replica
profiles reach the gateway; helper profiles use separate task APIs. The executable
remains `enois-worker` for both agent roles. `enois-data` owns the generic trusted
data/media path; an independent media-origin process remains future work.

For M3 deployment, explicitly grant the generic demonstration nodes their
trusted-replica role in test/deployment fixtures. Preserve M2's functional path,
without inferring trust from `WORKER_APP_MODE=http`, an old assignment, or a
missing role field. Specify legacy protocol compatibility and reject unsupported
role/version combinations instead of silently widening permissions.

## Request and delegation topology

```mermaid
flowchart LR
    Frontend[Frontend] --> Gateway[REST gateway]
    subgraph Trusted[Trusted application and data tier]
        Replicas[Backend replica pool]
        Data[Data Access API and adapter]
        DB[(Authoritative database)]
        Jobs[Durable job store and dispatcher]
        Media[Media origin and access service]
        Objects[(Originals and published derivatives)]
        Replicas --> Data
        Data --> DB
        Replicas -->|authorized job| Jobs
        Replicas -->|media metadata and grants| Media
        Media --> Objects
    end
    Gateway -->|application requests over replica tunnels| Replicas
    Jobs -->|scoped task over outbound worker connection| Workers[Eligible media or general workers]
    Workers -->|candidate result| Jobs
    Replicas -->|validate and publish result| Media
    Frontend -->|authorized upload or download| Media
    CP[Control plane] -. roles, placement and discovery .-> Replicas
    CP -. capabilities and assignment policy .-> Jobs
```

This is a logical flow; specialized nodes initiate their network connections.
A trusted dispatcher/relay can carry tasks so replicas need not open arbitrary
connections to community machines. The gateway routes frontend REST requests to
eligible backend replicas. Task workers receive operation-specific work through
a separate channel/credential scope. The CP stays outside both request paths.

## Delegation is an application contract

Extra workers cannot automatically execute arbitrary endpoints from an existing
Java monolith. The backend needs explicit execution seams: a task client/adapter,
a versioned payload/result schema, eligibility rules and a result-validation path.
Until a seam exists, the request executes on a trusted replica.

| Example operation | Initial owner | Possible delegated portion |
| --- | --- | --- |
| Login, private messages, user permissions | Trusted replica | Keep credentials, session authority and sensitive reads in the trusted tier |
| Create/edit/delete a text post | Trusted replica and authoritative data layer | Approved derived work after commit; authorization and final mutations stay trusted |
| Render a public preview or expensive public-content transformation | Replica coordinates | A bounded pure task, only where input classification and output validation permit |
| Upload a private/unpublished photo | Trusted media intake | Trusted processing; posting a file does not automatically authorize community processing |
| Resize a published image | Replica/media service coordinates | Approved media processor with access to that input and a temporary output location |
| Serve a published video | Media origin/cache | Approved serving node with the HTTP/range/cache contract; keep large bodies out of the M2 task tunnel |

For a short synchronous task, the replica owns the HTTP deadline and can consume
a validated result within a sub-budget. A local fallback is allowed only if
capacity and operation semantics permit it; an execution timeout does not prove
the earlier attempt stopped. Longer work should be a durable asynchronous job,
with the API exposing a status/result contract agreed with the frontend. Do not
change an existing synchronous response into `202` without that API agreement.

Job ownership must survive the initiating replica's failure. Persist IDs,
state, assignment attempts, deadline, input/version references, authorization
scope and completion outcome through a trusted data-plane job API/store. Choose its adapter
from backend requirements; M3 does not require picking a new broker now. Keep
large payloads, media bytes and job history outside etcd, which holds platform
coordination metadata and bounded assignment/lease references.

## Capacity and overload behavior

The first scaling action for REST load is routing across ready trusted replicas
and protecting their shared dependencies. Use bounded concurrency and queues,
separate budgets for replica HTTP/data-API calls, data-plane DB pools and task
dispatch, and per-task capacity reports. CPU alone cannot establish spare capacity; observe queue age,
latency, available execution slots and dependency saturation.

Delegate only workloads with a declared compatible implementation, trust class
and useful latency/cost profile. Moving work to another machine will not solve a
shared-database bottleneck; increasing replica count increases demand on Data
Access APIs. The data plane owns bounded DB pools independently of replica count,
and API admission must respect that shared connection/transaction budget. Preserve a bounded
trusted execution reserve for critical operations when community capacity vanishes.

Use explicit overload responses and deadlines when no appropriate capacity is
available. Limit retries across layers and prevent replica -> worker -> worker
forwarding loops. Add recovery hysteresis so overloaded replicas do not repeatedly
enter/leave service. Measure delegated success, rejected work, fallback use and
p95/p99 latency against a replica-only baseline. These choices follow the bounded
work principles in [load-shedding guidance](https://aws.amazon.com/builders-library/using-load-shedding-to-avoid-overload/);
the thresholds must come from this application's tests.

## Task correctness and publication

Execution delivery may be duplicated after disconnects. Define a durable job ID,
an attempt ID and expiring ownership lease; accept completion only for the
current valid attempt and expected app/input revision. Duplicate completion must
not repeat an authoritative effect. Cancellation/deletion/privacy changes must
invalidate acceptance or publication of stale work. Reconcile uncertain outcomes
before reassigning writes or publishing worker artifacts.

For a committed post that requires a downstream job, choose a durable handoff
that cannot silently lose the job between commit and dispatch. The replica calls
a Data Access operation that atomically records the post mutation and job intent.
A data-plane outbox written in that database transaction is one candidate; the
dispatcher consumes the job API and the consumer still needs deduplication. See the [transactional outbox pattern](https://docs.aws.amazon.com/prescriptive-guidance/latest/cloud-design-patterns/transactional-outbox.html).
An outbox is not a promise of exactly-once execution, and no broker is selected here.

A task grant should identify its app, allowed task kind/version, input references,
output destination, worker/attempt, expiry and resource limits. It must not expose
raw DB access, full object-store credentials, arbitrary shell execution, or
unrestricted URL fetches. The replica constructs a task-specific grant and strips
raw frontend session cookies, broad user bearer tokens and unrelated private
request context. Fetch approved object references through restricted endpoints
to prevent task inputs becoming arbitrary network access.

Worker results are candidates. Trusted code must check format, size, provenance,
current ownership/revision and semantic validity before using or publishing them.
A checksum identifies bytes; it does not prove correct transcoding, a truthful
computation or safe content. Tasks whose results cannot be validated at acceptable
cost should stay trusted. Authentication of a community host alone does not make
its returned data trustworthy.

## Media access and serving

Keep originals, private content and publication state authoritative on trusted
storage/services. Intake assigns object IDs and applies upload authorization,
size/type limits, validation/quarantine and a processing policy. Processors write
to an attempt-specific temporary location; trusted publication promotes a
validated derivative and updates authoritative metadata. Validate again against
the post's current privacy/deletion revision before publication.

Frontend uploads/downloads can use short-lived grants scoped to an object,
method and limits. These are independent from DB credentials and worker task
identity. Serving private media requires authorization; public caches should
contain only content explicitly eligible for public delivery. Configure media
origin, cache scope and expiry accordingly. Follow the
[OWASP file-upload guidance](https://cheatsheetseries.owasp.org/cheatsheets/File_Upload_Cheat_Sheet.html)
on isolated storage/processing, type/size checks and safe retrieval.

Large transfers and video range requests need a dedicated media HTTP path with
explicit streaming, cancellation, range, caching and authorization semantics.
A trusted media origin or storage service can provide that path independently
of the REST worker tunnel. Do not remove M2's body limits to make media work.
Community serving/processing and private content need separate eligibility tests.

## Integrating the existing Java backend

Inspect the repository before selecting its framework-specific adapters. Audit
REST/OpenAPI paths, authentication (including sessions/cookies), database and
migration ownership, filesystem/media assumptions, background jobs, external
services, scheduled tasks and deployment/runtime requirements. Preserve the
frontend's public API and domain rules while introducing execution seams.

Integration requires adapting the persistence boundary:

1. Inventory the backend's direct DB calls, transaction boundaries, session/job
   storage and schema/migration assumptions. Replace its repository/DAO bindings
   with a Data Access API client while preserving the frontend REST contract.
   Reuse existing storage logic only inside the trusted data-plane service.
2. Provide sufficiently complete data operations to preserve invariants, including
   atomic mutation/job intent, version checks and idempotency. Replicas request
   those operations; the data plane owns transactions, driver calls, connection
   pools, stored records and database credentials. It also exposes durable job
   operations to the dispatcher without giving that client direct SQL access.
3. Run the adapted backend on explicitly trusted replicas. Verify operation with
   no DB credentials or driver configuration in their runtime environment and
   direct DB networking denied. Replica placement alone cannot grant DB access;
   the same API-only boundary applies to workers. There is no direct-DB bypass
   or temporary integration exception.
4. Validate shared sessions/state, uploads and background-job ownership before
   adding a second replica. Replica-local files or duplicate scheduled jobs must
   not become a second source of truth. Run migrations as a controlled data-plane
   job using its own database identity, not on replica startup.
5. Introduce a task/delegation adapter one useful operation at a time. Begin with
   trusted test executors and non-sensitive deterministic fixtures. Keep request
   authorization and result validation on trusted replicas/services; authoritative
   persistence and atomic publication records go through the data plane.

This preserves the strict boundary: replicas coordinate application behavior,
workers execute approved tasks, and trusted Data Access services exclusively
mediate application DB access. All three communicate through purpose-scoped APIs;
the CP remains outside the application data path.

## HTTP compatibility gate

The M2 `WORKER_APP_MODE=http` adapter proves small HTTP request forwarding to an
operator backend. It does not implement role-separated replicas or task dispatch.
Its current contract buffers up to 1 MiB, waits up to five seconds, strips
`/apps/APP_ID`, forwards a small header allowlist, and does not support cookies,
streaming or WebSockets. A functioning `/version` probe is not a social-backend
integration test.

Before the real frontend uses the gateway, test its actual needs: Authorization
and/or Cookie/Set-Cookie, CSRF rules, CORS and credentialed preflight, redirects,
external base URLs/context paths, multipart uploads, errors, caching, download
headers and any range/SSE/WebSocket requirements. Forward trusted proxy context
only after validating its source; never accept arbitrary client-supplied identity
headers. Add the required behaviors as bounded contracts with tests. Preserve
hop-by-hop/framing header handling and keep bulk media separate where appropriate.

## Sequence and acceptance gates

| Stage | Required proof | What it does not imply |
| --- | --- | --- |
| Validate M2 now | Generic two-worker reads/writes, persistence, versions, deadlines, CP outage/lease expiry, restart/redeploy and packaged execution pass | The real Java API, media path or delegation works |
| Pre-M3 readiness | Roles, trust/DB migration boundary, task/result contract and overload/media acceptance cases are agreed; retain M2 as a regression baseline | New replica/media/task commands already exist |
| M3 foundation | Durable role-aware placement/discovery and gateway eligibility; restart/recovery tests using generic trusted fixtures | Real application integration or safe external contributors |
| M3 delegation | Durable task attempts, bounded dispatch, result fencing/deduplication and dependency-aware capacity; a media fixture demonstrates validated artifact publication | Every Java endpoint is automatically distributable |
| Integration stage, after M3 and before M4 | Java persistence uses Data Access APIs; two trusted replicas pass frontend/post/media/delegation and fault tests with DB credentials absent and direct DB access denied | Replicas gain DB authority or community hosts may process private data |
| M4 | Scoped identities/grants, isolation, rotation/revocation, malicious-result tests, external networking and operational/HA tests authorize specific public community tasks | Enrollment makes all workloads safe on every node |

At integration exit, record evidence for: replica loss without losing committed
posts; interrupted jobs without duplicate effects; media quarantine/publication
and privacy checks; loss of all helper workers with bounded degradation; and
stable latency/DB connections under load. Exercise the frontend authentication
path and the chosen database/media restore procedures in staging. Verify the
replica/worker-to-DB denial and API-only persistence contract as part of these checks. Do not label
this stage production-ready merely because M2 or generic M3 fixtures pass.

The authoritative [milestone plan](../planning/plan.md) and
[backlog](../planning/backlog.md) carry the delivery work. M3 and integration
remain on trusted infrastructure; external community participation follows the
M4 acceptance gate. No framework, database, broker or object-store vendor is
chosen by this architecture.
