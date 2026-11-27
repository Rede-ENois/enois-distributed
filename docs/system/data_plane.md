# Trusted data plane

Status: M3 implements `enois-data`, an authenticated generic record/job/media
service with a single-owner durable adapter. [Application operations](../applications.md)
describes its working API, limits and recovery. The production DB adapters,
secret-provider integration, user identity, cache and HA discussed below remain
design work. The real Java backend is integrated after M3 and before M4.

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

`enois-data` now runs the M3 generic Data Access service and owns record/job
transactions, durable attempt fences and verified media publication.
`enois-example-data` remains a legacy M2 demonstration. Trusted-service placement must be an explicit
administrator decision; ordinary worker enrollment cannot grant that role.

Local development can co-locate these processes. Production isolation also needs
separate service identities and network/host permissions. A root-run CP on the
same host can read other services' files; a diagram or executable split alone
does not enforce credential isolation. Place trusted data services accordingly.

## Dedicated data nodes and database authority (M4)

A **data node** is a dedicated trusted node running `enois-data` as part of the
trusted data plane. It has its own identity, lifecycle and CP membership, just as
a CP node does. Its role is distinct from a backend replica, task worker or CP
voter. Adding a data node must not add an etcd member or grant control-plane
administration. The data service is the API hosted by that node; the data plane
is the wider architectural boundary, not the name of one process.

M3 currently provides the executable, a trusted `data-service` role grant, and
administrator-registered endpoint discovery. `enoisctl data-service ...` writes
that discovery record. The data process itself has no authenticated CP join,
heartbeat or membership lease, and it can start without contacting the CP.
Endpoint registration is therefore not yet the complete data-node lifecycle.

M4 must deliver that lifecycle before multiple data nodes are treated as a
managed group:

1. An administrator approves a stable data-node ID, its endpoint, application/
   database group and permitted primary/standby/read-serving role. The CP issues
   a node-bound bootstrap credential scoped to data-node admission. Worker and
   CP-join tokens cannot admit a data node; a data token cannot add a CP/etcd voter.
2. The data node authenticates its join and exchanges bootstrap approval for its
   own service identity/session. The CP validates the approved binding and records
   membership separately from database readiness and database write authority.
   Ordinary worker enrollment cannot create this trusted membership.
3. The node reports liveness and storage/authority readiness, reconnects after CP
   restart, and supports explicit drain, identity rotation and revocation. CP
   discovery advertises only eligible endpoints with bounded freshness. Joining
   never silently initializes a second independent database or resets saved data.
4. A registered node may serve only operations allowed by its current role and
   database-authority state. Registration alone never makes a node authoritative.
   Protected serving begins after admission and required readiness checks; loss
   of CP connectivity follows a declared bounded validity policy.

### Multiple nodes, one authoritative writer

A logical database group may have several registered data nodes, but **exactly
one may commit authoritative application/job writes while the group is writable**.
During unsafe handoff or loss of authority there may be no writable node; the
system must reject or defer writes rather than permit two independent writers.
The initial deployment has one database group; future independent groups can
have their own authority without creating competing writers for the same data.

| Data-node role | Planned authority |
| --- | --- |
| Primary / authoritative node | Own the group's authoritative write path, atomic record/job/publication commits and controlled migrations through its storage adapter |
| Standby | Recover and verify the required state, remain ineligible for writes until a fenced promotion completes |
| Read-serving/API node | Proxy to the authority or use an explicitly supported read adapter with declared freshness; never accept independent authoritative writes |

Clients address a logical data service/database group rather than pinning each
backend to a physical primary. Discovery can publish multiple eligible API
endpoints and the current authority. Non-primary nodes route authoritative
mutations to that owner or return a bounded unavailability response. Application
requests still do not perform synchronous CP lookups. Backends and task workers
continue to use Data Access APIs and receive no DB credentials or direct DB access.

Primary selection and promotion require a monotonically increasing authority
epoch and enforcement at the authoritative storage/transaction boundary. Every
write and controlled migration must carry current authority; the adapter/store
must reject an old owner's epoch even if that process is still running or its
endpoint remains cached. A CP lease, heartbeat timeout or routing update alone
cannot prevent a partitioned former primary from writing. If an adapter cannot
fence the old owner and establish safe recovery, automatic promotion is disabled.

The CP manages approved membership, desired topology and authority coordination
metadata; it does not hold application data or DB credentials. Database-native
replication/primary election and the data-node primary role are separate concerns
that the selected adapter must reconcile. CP controller ownership is also a
separate lease from database write authority. More CP or data nodes do not
replicate a database by themselves.

M4 acceptance must cover wrong-role/token joins, restart/rejoin, drain/revocation,
primary crash and network partition, returning stale primaries, concurrent
promotion attempts, standby catch-up, bounded read consistency, and acknowledged
write/job/publication preservation. Include backup/restore and migration ownership.
Two independent `DATA_DIR` copies are not replicas, and multiple processes must
not open M3's single-owner journal as a substitute for this protocol.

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

### Native MariaDB adapter for J7

`enois-data` selects its existing journal by default. `DATA_STORE=mariadb`
selects an opt-in adapter for the generic record, job and media state. Kof uses
the same Data Access handlers and a MariaDB row for durable compare-and-set
commits. One connection holds a database advisory lock per application and
each state update checks that connection's ownership. A lost connection
requires a restart and reacquisition. This is a single-server authority model
for the integration increment. M4 owns database promotion and failover.

A controlled migration owner applies
[schema version 1](../../scripts/sql/enois-data-mariadb-v1.sql) in an isolated
application database and inserts `(app_id, schema_version, revision, state_bytes)`
with the intended `DATA_APP_ID`, `1`, `0`, and an empty blob. The runtime account
needs `SELECT` and `UPDATE` on that table. The data node reads
`DATA_MARIADB_HOST`, `DATA_MARIADB_PORT` (default `3306`),
`DATA_MARIADB_DATABASE`, `DATA_MARIADB_USER`, `DATA_MARIADB_PASSWORD_FILE`
(mode `0600`), and `DATA_MARIADB_CA_FILE`. The adapter requires verified TLS
and sets the MariaDB connection and session to UTC for compatibility with
the Java data owner's session and publication timestamps.
[Connector/J TLS configuration](https://mariadb.com/docs/connectors/mariadb-connector-j/using-tls-ssl-with-mariadb-java-connector) ·
[Connector/J timezone settings](https://mariadb.com/docs/connectors/mariadb-connector-j/about-mariadb-connector-j)

Networked access in MariaDB mode requires native HTTPS. Configure
`DATA_TLS_KEYSTORE_FILE` with a private `0600` PKCS#12 identity and
`DATA_TLS_KEYSTORE_PASSWORD_FILE` with its private password file. Clients trust
the service certificate or CA and continue to present their scoped grants.

With `DATA_APP_ID=enois-backend`, native Data Access accepts version 1 password
login, session lookup, refresh, logout and second-factor verification with a current trusted
replica grant. `POST /internal/data/v1/browser/refresh` revokes the old pair
and inserts the new pair in one transaction. The database receives token
hashes, and the browser receives tokens in Secure, HttpOnly cookies. The
access and refresh lifetimes use
`AUTH_ACCESS_TOKEN_TTL_MINUTES` (60) and `AUTH_REFRESH_TOKEN_TTL_DAYS` (30).
Logout commits revocation and its replay record on the same MariaDB connection.

`POST /internal/data/v1/browser/verify` accepts the existing email code,
TOTP and recovery code formats. It records each attempt before validation
and commits successful challenge consumption, factor replay protection and
session issuance together. The native data service reads the existing TOTP
encryption key from `DATA_ENOIS_ENCRYPTION_KEY_FILE` (mode `0600`, 32 bytes
encoded in base64). Reuse the key that encrypted the current account secrets.

Password login checks the existing PBKDF2 records, pending signup state, IP
blocks, sanctions and reset flags. It can create a session, issue a password
reset token or create an email or TOTP challenge. Email delivery uses STARTTLS
with certificate and hostname verification. Set `DATA_ENOIS_SMTP_HOST`,
`DATA_ENOIS_SMTP_PORT` (default `587`), `DATA_ENOIS_SMTP_USERNAME` and
`DATA_ENOIS_SMTP_PASSWORD_FILE` (mode `0600`). The listener releases the shared
data lock during SMTP delivery and discards the new challenge on send failure.

`POST /internal/data/v1/browser/email/verify` consumes a legacy link or a
pending signup proof. It commits account activation or verification together
with session or second-factor issuance. Resend uses
`POST /internal/data/v1/browser/email/resend` and caps new links per mailbox
and ingress IP. Set `DATA_ENOIS_FRONTEND_ORIGIN` to the frontend's HTTPS origin
without an API path. The relay sends links to `/auth/verify` on that origin.

The database account needs reads on `auth_sessions`, `users`,
`user_credentials`, `user_sanctions`, `idempotency_keys`, `blocked_ips`,
`two_factor_challenges`, `user_two_factor_secrets`, `two_factor_backup_codes`,
`known_devices`, `pending_signups` and `email_verification_tokens`. It needs inserts and updates on
`auth_sessions`, updates on the three second-factor tables, inserts and deletes
on `two_factor_challenges` and `password_reset_tokens`, and inserts on
`idempotency_keys`, `known_devices` and `notifications`. Email verification and
resend also require inserts and updates on `users` and `email_verification_tokens`,
inserts on `user_credentials`, and updates and deletes on `pending_signups`.

The native browser configuration, signup challenge and signup routes are
`/internal/data/v1/browser/config`, `/internal/data/v1/browser/signup-challenge`
and `/internal/data/v1/browser/signup`. Set `DATA_ENOIS_SIGNUP_ENABLED=true`
along with the SMTP settings and HTTPS frontend origin to allow registration.
The built-in challenge uses `DATA_ENOIS_ENCRYPTION_KEY_FILE`. To select
Turnstile, configure `DATA_ENOIS_TURNSTILE_SITE_KEY` and
`DATA_ENOIS_TURNSTILE_SECRET_FILE`. Native Data Access records the challenge
nonce, pending signup and replay receipt in one transaction. The database
account also needs reads, inserts and deletes on `signup_challenge_nonces`,
inserts on `pending_signups` and updates on `idempotency_keys`.
[Turnstile server-side validation](https://developers.cloudflare.com/turnstile/get-started/server-side-validation/)

The J6 text slice uses `POST /internal/data/v1/posts` and
`GET /internal/data/v1/posts/{id}`. It serves standalone public `INSIGHT` posts
without attachments and applies author and viewer restrictions to that slice.
Post publication requires a valid session and checks panic mode, age and parental
consent, sanctions, account age, and recent publication limits. The post, tags,
outbox event and replay receipt commit together. The database account needs
reads on `posts`, `post_tags`, `post_media`, `post_reposts`, `reactions`,
`user_blocks`, `user_mutes`, `parental_links` and `system_flags`. It needs
inserts on `posts`, `post_tags` and `outbox_events` for this slice.

Native notifications use `GET /internal/data/v1/notifications`,
`GET /internal/data/v1/notifications/unread-summary`,
`POST /internal/data/v1/notifications/{id}/read` and
`POST /internal/data/v1/notifications/read-all`. The data owner resolves the
recipient from the session. Reads apply context, blocking and mute rules and
paginate by timestamp and ID. Acknowledgements commit with their idempotency
receipt. This slice also needs reads on `corporate_profiles`, `communities`,
`groups`, `events` and `event_attendees`, and updates on `notifications`.

`DATA_ENOIS_J6_PREVIEW_ENABLED=true` enables the protected browser readiness
probe for a migrated MariaDB schema. Use this for the isolated J6 browser
rehearsal. The browser and failover evidence, the remaining post formats and
frontend routes, and the one-owner deployment handoff gate the live cutover.
[J7 delivery plan](../backend-migration/04-delivery-plan.md#j7-data-ownership-and-cutover)

## Refinements to the original image

The image remains an ideation artifact. These written decisions refine its labels:

1. **CP APIs manage the network.** Application reads/writes use trusted backend
   replicas and their Data Access API. Routing them
   through CP handlers would add CP availability and capacity to every data request, reversing M2's independent request path.
   A shared DNS name or front proxy can expose separate control and data routes;
   the data routes must reach independent services even when CP handlers stop.
   A stricter single-entry policy would need a data-plane proxy, not a CP database
   proxy. M3 discovers the data endpoint through administrator-granted service records.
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

The M2 file store and M3 journal each permit one process owner. Independent
copies create separate authorities; sharing their directory is unsupported.
Multiple registered data nodes must follow the single-authority group model
above, using a storage/replication adapter that can enforce safe authority handoff.
Additional API/read nodes do not gain independent write authority. Replicating
the API does not replicate data.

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
| Non-authoritative data node lost | Route eligible reads/API calls to another ready member of the same group; retain the current write authority |
| Authoritative data node lost or partitioned | Stop unsafe writes; promote a caught-up eligible standby only with storage-enforced fencing and a new authority epoch |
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
| M4, data-node membership | Dedicated CP-approved data-node admission, scoped identity, heartbeat/readiness, restart, drain and revocation | Worker/CP tokens cannot join as data nodes; membership alone grants no database write authority |
| M4, availability | Multiple registered data nodes per database group, one fenced authoritative writer, eligible read/standby nodes and gateway HA; validate DB/media backup/restore | Old primaries cannot commit; safe promotion and failures preserve acknowledged records and declared consistency |
| Later optimization | Trusted cache, then approved worker/media-edge caching if justified | Measured benefit, isolation, invalidation and stale-data tests |

The [backend execution plan](backend_execution.md#sequence-and-acceptance-gates)
and [milestone plan](../planning/plan.md) define the ordered acceptance gates.
Recovery of frontend replicas, execution workers and trusted data services needs
separate placement permissions. Treat database/media backups, restore objectives
and replication as their own operational work. A cluster of CP nodes or three
Data Access replicas does not itself make the database highly available.
