# 01 — Existing implementation and migration implications

Status: source findings at the revisions recorded in the [index](README.md).
“Observed” below means present in source, not independently validated in a
running environment during this task.

## What currently runs

The Java application is a Spring Boot monolith containing application REST APIs,
persistence, background execution, and its own distributed-network authority.
The checked-in [Maven build](../../../enois-backend/pom.xml) specifies Java 25
and Spring Boot 4.1.2. [RedeApplication](../../../enois-backend/src/main/java/com/socialcoisa/rede/RedeApplication.java)
enables scheduling and requires an explicit Spring profile. There is no existing
platform replica profile that isolates REST execution from all DB and legacy
network authority beans.

The legacy participant image is different: its [Dockerfile](../../../enois-backend/deploy/node-runtime/Dockerfile)
explicitly excludes the Java jar. Its [Compose definition](../../../enois-backend/deploy/node-runtime/docker-compose.yml)
runs a Bash loop with curl, OpenSSL, and ffmpeg, no inbound ports, restricted
container privileges, and persistent node state. It does not run a complete Java
backend or serve frontend requests. Full backend instances are the legacy
control/application tier; helper nodes are a separate runtime.

A source scan of this backend checkout found:

| Measurement | Count | Definition |
| --- | --- | --- |
| Production Java files | 2,056 | `src/main/java/**/*.java` |
| Network-module Java files | 164 | Under `com/socialcoisa/rede/network` |
| REST controller files | 149 | Files matching `@RestController` |
| HTTP mapping annotations | 1,049 | Get/Post/Put/Patch/Delete/**Request**Mapping occurrences; includes class-level mappings, not a unique endpoint count |
| Scheduled annotations | 66 | `@Scheduled` occurrences |
| Transactional files | 207 | Files matching `@Transactional` |
| JDBC/persistence-infrastructure references | 60 files | Files mentioning `JdbcTemplate`, `NamedParameterJdbcTemplate`, `EntityManager`, or `DataSource`; does not count all JPA consumers |
| Versioned SQL migration files | 313 | `src/main/resources/db/migration/V*.sql` |

These are scope indicators, not estimates of implementation effort. The
[original diagnostic](../../../enois-backend/docs/rede-distribuida/00-diagnostico.md)
records an earlier branch snapshot and smaller counts; it must not be treated as
an up-to-date implementation inventory.

## Four meanings of replica

| Meaning in the existing system | Evidence and behavior | Meaning in the target |
| --- | --- | --- |
| Full Java application instance | REST, JPA/JDBC, scheduled jobs, legacy control services in one application; DB-backed inter-instance signals | Trusted `backend-replica` application behind a platform agent, with API-only persistence |
| `NODE_READ_REPLICA` | [ReplicaCatalogService](../../../enois-backend/src/main/java/com/socialcoisa/rede/network/application/ReplicaCatalogService.java) and [NetworkReplicaController](../../../enois-backend/src/main/java/com/socialcoisa/rede/network/adapters/in/web/NetworkReplicaController.java) enumerate only public PROFILE/COMMUNITY projections with keyset cursors | Optional public projection/cache capability; neither a full REST replica nor a DB replica |
| Storage object replica | [StorageCatalogService](../../../enois-backend/src/main/java/com/socialcoisa/rede/network/application/StorageCatalogService.java), placements, digest/size confirmation, and node-local files | Trusted storage/media concern with explicit durability and access contracts |
| Database replica / CDC consumer | [Global Cooperative diagnosis](../../../enois-backend/docs/rede-distribuida/11-global-coop-fase-0.md) and [capture readiness](../../../enois-backend/docs/rede-distribuida/14-coop-captura-de-alteracoes.md) document the missing binlog reader and durable CDC checkpoints | Future storage-adapter capability; not supplied by enrolling an application replica |

The old architecture diagram mentions read-only DB replication and certificate
provisioning as design intent. The implemented read-replica path uses HTTP public
projections. The [identity documentation](../../../enois-backend/docs/rede-distribuida/04-identidade-e-autorizacao.md)
explicitly says per-node mTLS/CSR and certificate rotation are not implemented. Do not import diagram labels as
working migration capabilities.

## Legacy network authority embedded in the application

| Concern | Observed source | Migration implication |
| --- | --- | --- |
| Approval, enrollment, key hashes, heartbeat | [NetworkNodeService](../../../enois-backend/src/main/java/com/socialcoisa/rede/network/application/NetworkNodeService.java), [NodeKeyService](../../../enois-backend/src/main/java/com/socialcoisa/rede/network/application/NodeKeyService.java), [NetworkNodeController](../../../enois-backend/src/main/java/com/socialcoisa/rede/network/adapters/in/web/NetworkNodeController.java) | Replace platform membership with CP-issued enrollment and NodeRegistry sessions; legacy `X-Node-Key` is not a CP credential |
| Participant application/approval workflow | [NetworkJoinService](../../../enois-backend/src/main/java/com/socialcoisa/rede/network/application/NetworkJoinService.java), [join documentation](../../../enois-backend/docs/rede-distribuida/15-inscricao-de-no.md) | Preserve business/audit records separately from platform admission; an old approval cannot silently grant trusted replica authority |
| Signed configuration and authority term | [NetworkConfigService](../../../enois-backend/src/main/java/com/socialcoisa/rede/network/application/NetworkConfigService.java), [NetworkAuthorityService](../../../enois-backend/src/main/java/com/socialcoisa/rede/network/application/NetworkAuthorityService.java) | CP role grants, assignment generations, and expiring credentials replace execution authority; old terms are not platform epochs |
| Scheduling, attempts, recovery, result application | [NetworkTaskService](../../../enois-backend/src/main/java/com/socialcoisa/rede/network/application/NetworkTaskService.java), [NetworkSchedulerWorker](../../../enois-backend/src/main/java/com/socialcoisa/rede/network/application/NetworkSchedulerWorker.java) | Separate platform placement from data-plane durable application work; never let both schedulers own the same task |
| Network modes, health, regions, capacity | [Contingency](../../../enois-backend/docs/rede-distribuida/06-contingencia.md), [NetworkModeService](../../../enois-backend/src/main/java/com/socialcoisa/rede/network/application/NetworkModeService.java), [NetworkRegionService](../../../enois-backend/src/main/java/com/socialcoisa/rede/network/application/NetworkRegionService.java) | Preserve useful drain/overload policies as requirements; legacy mode/quarantine semantics do not automatically exist in CP policy |
| Content versions, changes, reconciliation | [ContentSyncService](../../../enois-backend/src/main/java/com/socialcoisa/rede/network/application/ContentSyncService.java), [synchronization documentation](../../../enois-backend/docs/rede-distribuida/05-sincronizacao.md) | Keep authoritative content metadata and visibility checks behind data APIs; change feed is application-written, not general CDC |
| Storage catalog, placement, scrubbing, healing | [Storage replication](../../../enois-backend/docs/rede-distribuida/13-storage-fase-3-replicacao.md), [domains and balance](../../../enois-backend/docs/rede-distribuida/17-storage-fase-4-dominios-e-equilibrio.md) | Preserve real object state/bytes; generic M3 media fixtures do not replace these production semantics |

The [Bash runtime](../../../enois-backend/deploy/node-runtime/node-runtime.sh)
pulls configuration and tasks from the Java application. It implements bounded
handlers for media transcode, public catalog traversal, edge caching/delivery
verification, allowlisted API requests, and object copies. `API_REQUEST` returns
status/size/digest evidence for a configured route; it does not relay a frontend
request and response. Repointing `CONTROL_PLANE_URL` to `enois-cp` cannot work:
protocols, credentials, task models, and configuration signatures differ.

Storage details also matter: `PENDING_REMOTE` is not durable; only verified `OK`
placements count. Later sections of the storage documentation and
[StorageRebalanceService](../../../enois-backend/src/main/java/com/socialcoisa/rede/network/application/StorageRebalanceService.java)
implement operator-controlled moves that preserve the source until destination
confirmation. They supersede earlier “not delivered” paragraphs in the same
living document. Existing region diversity, participant capacity/bandwidth,
version retention/restoration, and HTTP range/cache behavior must be inventoried
before replacing any storage surface.

## Application dependencies that prevent a registration-only migration

| Dependency | Observed evidence | Required change |
| --- | --- | --- |
| Direct DB access and local transactions | JPA adapters; [AuthService](../../../enois-backend/src/main/java/com/socialcoisa/rede/identity/application/AuthService.java) also injects JDBC | Extract complete authoritative operations; removing only repository implementations misses JDBC and transaction coupling |
| Compound publication transaction | [PublishPostService](../../../enois-backend/src/main/java/com/socialcoisa/rede/feed/application/PublishPostService.java) persists post/article/poll state, feed distribution, outbox, and related effects | Preserve one authoritative commit and current authorization checks across all affected records |
| Idempotency | [IdempotencyApplicationService](../../../enois-backend/src/main/java/com/socialcoisa/rede/idempotency/application/IdempotencyApplicationService.java) stores request hash/status/response around an action | Put replay/conflict state and the authoritative mutation in the data boundary; remote calls cannot share a replica-local SQL transaction |
| Durable background effects | [OutboxWorker](../../../enois-backend/src/main/java/com/socialcoisa/rede/shared/outbox/OutboxWorker.java) claims events and commits each handler receipt with its DB effects | Reuse transactional guarantees inside the data tier; external effects remain at least once |
| Browser/user authority | [SessionCookieFilter](../../../enois-backend/src/main/java/com/socialcoisa/rede/shared/web/SessionCookieFilter.java), [AuthCookieAdvice](../../../enois-backend/src/main/java/com/socialcoisa/rede/identity/adapters/in/web/AuthCookieAdvice.java), [CurrentUserResolver](../../../enois-backend/src/main/java/com/socialcoisa/rede/shared/web/CurrentUserResolver.java) | Preserve cookies, CSRF, explicit session headers, shared session storage, and verification checks |
| Cross-instance SSE/cache signals | [InstanceSignalStore](../../../enois-backend/src/main/java/com/socialcoisa/rede/shared/broadcast/InstanceSignalStore.java) uses JDBC; [ADR-007](../../../enois-backend/docs/adr/ADR-007-broadcast-entre-instancias-por-tabela.md) defines fan-out | Preserve per-instance fan-out through a data API; retain local emitters/caches without DB access |
| Media and local resources | [MediaStorageProxyController](../../../enois-backend/src/main/java/com/socialcoisa/rede/media/adapters/in/web/MediaStorageProxyController.java), [application properties](../../../enois-backend/src/main/resources/application.properties) | Separate bulk transfer from bounded REST; properties allow 520 MB files/540 MB multipart requests |
| Startup schema/migration assumptions | JPA validation, profile-specific DB configuration, Flyway resources and version diagnostics | Replica startup must work without DB connectivity or migrations; schema ownership belongs to controlled data-tier jobs |

The earlier diagnostic's claim that broadcast is missing is historical: the
current tree contains DB-backed fan-out and two-instance tests. The adaptation
needs to preserve it through APIs, not replace it with sticky sessions.

## Platform foundation available for reuse

[NodeRegistry](../../proto/enois/control/v1/nodes.proto) provides node/session
registration and heartbeats. [Applications](../../proto/enois/control/v1/applications.proto)
provides deployment, assignments, readiness reports, and scoped tunnel leases.
The [gateway](../gateway.md) routes via worker-initiated unary long polling;
normal requests do not synchronously contact the CP.

[WorkerApplication](../../src/interop/internal/application/WorkerApplication.java)
can forward to an operator-installed loopback HTTP process. It does not start or
stop that external process, hand its data credentials to it, or verify its jar.
[Artifacts](../../src/interop/internal/runtime/Artifacts.java) verifies the
installed worker/common bundle, not the Java application artifact.

M3 adds durable desired state, explicit trusted backend roles, scoped data/task
credentials, and generic durable jobs/media. Its controller currently accepts only
`text.uppercase.v1` and `media.invert.v1` as task capabilities; adding a real Java
task requires platform validation/dispatch changes as well as a task executor. It does not provide Java domain APIs,
production user identity, complete browser HTTP forwarding, streaming, data-node
admission/HA, or immediate global revocation. These are integration/M4 boundaries,
not evidence of failed M3 delivery.
