# Trusted data plane — direction after M2

Status: proposed architecture and delivery sequence. M2 implements the generic
example described in [application operations](../applications.md); the production
service, identity, database adapters, cache, and HA below are future work.

The [architecture sketch](../assets/arch.png) identifies a useful boundary:
trusted services own database access, while workers contribute bounded execution.
The [backend execution design](backend_execution.md) adds trusted REST replicas,
specialized media/task nodes, and an integration stage after M3 and before M4.
The trusted Data Access API and its storage adapters are the exclusive application
DB boundary. Replicas and workers use authorized API operations from integration
onward; neither receives DB connections or credentials.

## Responsibilities and terminology

The overall **data plane** carries application requests: ingress, worker execution,
and trusted data services. Within it, the **trusted data plane** means the
operator-controlled Data Access API and its storage adapters. It is a separate
DB trust boundary from both backend replicas and contributor workers, including
nodes authorized to join. Trusted replica placement grants no direct DB access.
The database can run as an external cluster on private infrastructure; external
here means outside the CP/etcd lifecycle, not exposed to the public Internet.

| Component | Owns | Does not receive |
| --- | --- | --- |
| CP | Node admission, placement, desired state, service discovery, policy/configuration versions | Application DB credentials or normal application query traffic |
| Gateway | Public ingress, authenticated request context, worker tunnels and routing | Direct application DB access |
| Trusted backend replica | Frontend REST API, user/domain rules, task coordination and authorized Data Access API calls | DB connections/credentials, authority to grant itself new roles, or permission to reveal private context to community workers |
| Community/media task worker | Assigned bounded computation and approved input/output operations | DB connection strings, DB credentials, secret-provider credentials, or etcd access |
| Trusted Data Access API | Per-operation authorization, validation, transactions, auditing, connection pools | Authority for a worker to promote itself or change platform policy |
| Storage adapter | Driver calls using a restricted database account | Arbitrary SQL, table names, or driver configuration supplied by a worker |
| Database | Authoritative application records and transactional write outcomes | Worker/CP membership or deployment coordination |
| Trusted secret provider | DB credential material, rotation, service-scoped delivery | Permission for workers to retrieve data-service secrets |

A proposed `enois-data` executable would run the trusted Data Access service.
This name is reserved here for planning; it is not a runnable command today.
`enois-example-data` remains the M2 demonstration until the service contract and
adapter boundary are implemented. Trusted-service placement must be an explicit
administrator decision; ordinary worker enrollment cannot grant that role.

Local development can co-locate these processes. Production isolation also needs
separate service identities and network/host permissions. A root-run CP on the
same host can read other services' files; a diagram or executable split alone
does not enforce credential isolation. Place trusted data services accordingly.

## Proposed topology

```mermaid
flowchart LR
    Client[Application client] --> Gateway[Gateway]
    subgraph Control[Control plane]
        CP[CP APIs and controllers] --> Etcd[(etcd coordination)]
    end
    subgraph Trusted[Trusted application and data tier]
        Replica[Backend replica]
        Ingress[Restricted data-service endpoint] --> API[Data Access API]
        API --> Adapter[Storage adapter]
        Replica --> Ingress
        API -. optional approved reads .-> Cache[(Trusted cache)]
        Secrets[Secret provider] -->|scoped DB credentials| Adapter
        Jobs[Trusted task dispatcher]
        Replica --> Jobs
    end
    DB[(External private database)]
    Gateway -->|requests over replica-initiated tunnel| Replica
    Adapter -->|database protocol| DB
    Jobs -->|scoped operation| Worker[Eligible media or task worker]
    Worker -->|candidate result| Jobs
    CP -. role and placement policy .-> Replica
    CP -. versioned discovery and policy .-> API
    API -. service readiness .-> CP
```

Solid data-service operations execute without a synchronous CP lookup. Control
messages configure that path independently. The optional cache is not required
to introduce the trusted tier. Observability spans every component; collectors
receive redacted events and metrics, not database credentials or full records.

For contributor networks, expose only the authenticated task and scoped data/media
endpoints required by the assigned operation, possibly through a trusted proxy.
No general private-network or database access is implied. Network rules permit
DB connections only from Data Access API storage adapters and controlled
data-plane migration/maintenance jobs. Replica and worker network identities
must be denied DB access, and their runtime configuration must contain no DB
credentials, including when they run on trusted operator infrastructure.

## Adapting Java persistence before integration

The existing Java backend must replace its direct database dependencies with a
client for the Data Access API before it qualifies as an integrated backend
replica. Its repository/DAO layer can be adapted while preserving the frontend
REST contract; driver calls, connection pools and transactional storage logic
belong inside the data plane. A database driver hidden behind an in-process
replica interface does not satisfy this boundary.

Expose operations that preserve the required invariants. For example, creating
a post and recording its downstream job intent should be one authoritative
Data Access operation/transaction, rather than unrelated calls from a replica.
Durable jobs, sessions and application state also use data-plane APIs; the
replica never acquires SQL access to implement them. Migrations run through a
controlled data-plane job with a separate scoped database identity.

Inspect the backend's current persistence before selecting its API adaptation.
Integration acceptance must verify API-only execution, missing DB credentials
and denied direct DB connectivity for replicas and workers. There is no temporary
direct-DB integration mode. See the
[integration path](backend_execution.md#integrating-the-existing-java-backend).

## Refinements to the original image

The image remains an ideation artifact. These written decisions refine its labels:

1. **CP APIs manage the network.** Application reads/writes use trusted backend
   replicas and their Data Access API. Routing them
   through CP handlers would add CP availability and capacity to every data request, reversing M2's independent request path.
   A shared DNS name or front proxy can expose separate control and data routes;
   the data routes must reach independent services even when CP handlers stop.
   A stricter single-entry policy would need a data-plane proxy, not a CP database
   proxy. M2 currently uses a separate `EXAMPLE_DATA_ENDPOINT`.
2. **etcd belongs to coordination.** CPs distribute discovery/policy snapshots
   through their API. Workers and trusted data services need no direct etcd
   access. etcd stores desired state, identities/policy metadata and secret
   references; application records and database secrets remain outside it.
3. **Secret consumption belongs to trusted services.** The CP specifies an
   allowed secret reference and placement; a trusted provider delivers the value
   only to the corresponding trusted data-plane adapter or migration job.
   A CP-hosted database migration job would also cross this boundary; run
   migrations as a dedicated trusted job.
4. **Consensus stays with its owning system.** etcd supplies coordination
   consensus; the database supplies its own durability/replication. Data API
   replicas do not need another consensus algorithm. Three etcd voters can
   tolerate one failure; an odd size is useful, and more than three is not a
   prerequisite. See [etcd's quorum guidance](https://etcd.io/docs/v3.6/faq/#why-an-odd-number-of-cluster-members).
5. **Worker caching is selective.** Periodically copying the database to workers
   would defeat isolation. Only explicitly approved data may be cached there,
   with bounded size, expiry and invalidation. Trusted caching can come first.

## API and authorization boundary

Keep the external contract about allowed application operations. A generic
`readRecord(resourceId, context)` and
`writeRecord(resourceId, value, expectedVersion, operationId, context)` are useful
examples while the business schema is undecided. They are conceptual contracts,
not newly implemented RPCs. Adapters can map those operations to different stores
without exposing a database wire protocol to workers.

Every protected operation must validate both the calling workload and its
permission to perform that operation for the specified application, tenant,
resource and end user. The trusted service must enforce those decisions even
when a gateway has already checked the request. Gateway and worker-supplied
headers cannot establish user authority by themselves. This follows the
[OWASP guidance on service authorization and identity propagation](https://cheatsheetseries.owasp.org/cheatsheets/Microservices_Security_Cheat_Sheet.html#service-level-authorization).

Use different credentials for different purposes:

| Credential | Accepted by | Scope |
| --- | --- | --- |
| CP administrator credential | Administrative CP APIs | Enrollment, placement and policy administration |
| Role-bound bootstrap credential | The matching enrollment API | Provision one approved node/service role |
| Gateway tunnel lease | Gateway | Serve one app/revision through one worker session |
| Workload identity | Approved peer services | Identify a replica, eligible task worker or trusted data service independently of its permissions |
| Data-operation grant/user context | Data Access API | Allowed audience, app, principal, resource/actions and expiry |
| Database credential | Database, used only inside trusted data-plane adapters or controlled migration jobs | Restricted database operations; never delivered to a replica or worker |

An enrollment token or gateway tunnel lease must never become a general data
access credential. As the system grows, verification-only public keys can be
distributed to services, keeping signing keys with their authorized issuer.
Use authenticated encrypted transport and rotate workload identities. SPIFFE's
[workload identity model](https://spiffe.io/docs/latest/spiffe-about/spiffe-concepts/)
is a candidate to evaluate for M4, not a dependency selected by this proposal.
User authorization and workload identity remain separate even with mTLS.

M2 currently has plaintext services, public example reads and a shared test-write
bearer capability forwarded through the backend. It does not implement the
per-workload, per-user or per-resource controls above. Keep the M3 transition on
trusted infrastructure; enforce these controls before admitting external workers.
Sensitive processing must remain on trusted services whenever an operator of a
worker must not see the input or result. Hiding the database password alone
cannot prevent a worker from seeing data that its assigned backend processes.

## Storage, consistency and failure behavior

Introduce an adapter interface behind the trusted API and keep the file-backed
example as a test/development adapter. Inspect the Java backend's existing store
before selecting or replacing a production engine. Adapt its persistence calls to
the Data Access API before integration; keep any database-specific implementation
inside the data plane. A production adapter needs bounded connection pools,
transactions, schema-version checks and a controlled migration path. Its database account should permit only
the required data operations; use a separate migration identity.

The M2 file store permits one process owner. Starting more API replicas with
independent copies would create separate authorities; sharing its directory is
also unsupported. Multiple trusted API replicas require a shared authoritative
store/adapter that supports concurrent access, or a separately designed storage
service that owns the single writer. Replicating the API does not replicate data.

A successful write must acknowledge the authoritative commit. Use database-native
transactions and expected record versions to detect concurrent updates. For
retryable writes, persist a scoped operation ID, request identity/hash and result
in the same transaction as the mutation. The gateway must carry the required
context/headers end to end; M2's adapter does not yet carry an `Idempotency-Key`
header. A timeout can otherwise mean the write committed without its reply.

Caches hold derived data. Start with approved reads; define expiry, invalidation
and read-after-write behavior before adding one. Cache keys must include the
relevant app/tenant/authorization scope and reads must still be authorized.
Invalidation failure must not turn into acknowledged loss of an authoritative
write. A worker-local cache is opt-in by data classification; it cannot provide
authoritative writes or a database replica by periodic synchronization.

| Failure | Intended behavior |
| --- | --- |
| CP unavailable | Existing endpoints and locally validated grants work within their validity/freshness window; enrollment and policy changes wait |
| Required grant expired, revoked, unknown, or policy too stale | Reject protected operations; do not fall back to unrestricted access |
| One trusted API replica lost | Route subsequent requests to another ready replica of the same service/store; recover placement separately |
| Database unavailable or commit uncertain | Bound waits and report unavailability/unknown outcome; never report an uncommitted write as successful |
| Cache unavailable | Use authoritative reads if capacity/policy permit; otherwise shed load |
| Worker disconnected during a write | Reconcile via the operation ID; never blindly replay a write through another worker |

Offline verification and instant global revocation cannot both be assumed. M4
must specify a maximum revocation delay, push/refresh behavior, and rejection
when policy freshness is exceeded. Readiness must include required storage
connectivity/compatibility; liveness should not create restart loops during a
shared database outage. Audit decisions and write outcomes without logging
bearer credentials or sensitive bodies.

## Delivery sequence

| Stage | Increment | Evidence needed |
| --- | --- | --- |
| Validate M2 / pre-M3 design | Preserve the generic baseline and specify replica/media/task roles with API-only data access | Current acceptance passes; role/delegation design is recorded, without claiming runtime delivery |
| M3, foundation | Durable role-aware placement/discovery, trusted-service adapter and dependency readiness | CP restart restores desired state; gateway traffic reaches eligible replicas only |
| M3, delegation/recovery | Generic durable tasks/attempts, bounded dispatch, result fencing and media publication fixtures | Worker/replica loss and duplicate results preserve authoritative state and trust boundaries |
| Integration, after M3 and before M4 | Adapt Java persistence to Data Access APIs; run two trusted replicas with frontend/media/delegation compatibility | Real workflows pass fault/load tests; replicas/workers have no DB credentials and cannot connect directly to the DB |
| M4, protected community execution | Workload identity, scoped user/task/data grants, isolation, rotation and bounded revocation | Wrong-role, cross-app/tenant, expired/revoked requests and forged artifacts are rejected; private inputs stay trusted |
| M4, availability | Replicate gateways/data APIs against a concurrent authoritative store; validate DB/media backup/restore and telemetry | Failures preserve acknowledged records and declared authorization/consistency guarantees |
| Later optimization | Trusted cache, then approved worker/media-edge caching if justified | Measured benefit, isolation, invalidation and stale-data tests |

The [backend execution plan](backend_execution.md#sequence-and-acceptance-gates)
and [milestone plan](../planning/plan.md) define the ordered acceptance gates.
Recovery of frontend replicas, execution workers and trusted data services needs
separate placement permissions. Treat database/media backups, restore objectives
and replication as their own operational work. A cluster of CP nodes or three
Data Access replicas does not itself make the database highly available.
