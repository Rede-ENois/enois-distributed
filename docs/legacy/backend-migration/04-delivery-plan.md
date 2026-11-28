# 04 — Delivery plan

The J6 functional slice passed on the development hosts on 2026-11-20 using
the temporary `DadosApplication` data owner. J6 was accepted for the current
development release after signup and login worked through Cloudflare on
2026-11-27. J7 follows the original
[trusted data-plane design](../system/data_plane.md), with native `enois-data`
as the Data Access API and the Java backend as a trusted REST replica.
[J7 architecture and tunnel setup](https://github.com/foxxocloud/enois-distributed-deploy/blob/main/docs/j7-architecture.md)

M3 review, testing and deployment remain an independent prerequisite owned by
the current M3 work. This plan neither changes that work nor treats generic M3
acceptance as Java/backend acceptance. Do not schedule external/community
migration before M4.

## Dependency order

```mermaid
flowchart LR
    M3[M3 accepted on trusted infrastructure] --> J0[J0 inventory and contract baseline]
    J0 --> J1[J1 Java runtime isolation]
    J0 --> J2[J2 agent context and probes]
    J0 --> J3[J3 authoritative Java data APIs]
    J0 --> J4[J4 gateway compatibility]
    J1 --> J5[J5 shared state and background ownership]
    J3 --> J5
    J2 --> J6[J6 first integrated vertical slice]
    J3 --> J6
    J4 --> J6
    J5 --> J6
    J6 --> Native[Native Data Access and J6 contract parity]
    Native --> J7[J7 remaining API, media and task coverage]
    J7 --> J8[J8 transition rehearsal and acceptance]
```

J1–J4 can be developed independently once their shared contracts are agreed.
Actual concurrent work needs separate ownership/checkouts to avoid colliding
with M3 changes. A vertical slice proves a path; the integrated application is
not complete until every route it advertises has the required adaptations.

## Work packages

| ID | Scope and concrete delivery | Main source areas | Exit evidence |
| --- | --- | --- | --- |
| J0 | Produce route/header/transport manifest; persistence and transaction graph; scheduled-job and secret/state ownership tables; legacy state/participant inventory. Freeze the first supported app/version and compatibility matrix | Backend controllers/route registries, application services, persistence adapters, properties, migrations and scheduled methods; platform schemas | Each exposed route and scheduled method has an owner; compound transactions and direct JDBC callers identified; frontend baseline captured |
| J1 | Assemble Java REST runtime independently of data authority. Design Java data assembly and shared domain dependencies; remove legacy CP/scheduler/signing and SQL bootstrap from replica wiring | `RedeApplication`, Spring scan/bean wiring, persistence and Flyway configuration, `network` control services | REST assembly boots with no DB credentials/connection, no schema action, no legacy enrollment or authority endpoints, and only permitted local jobs |
| J2 | Implement secure current-workload-context handoff, renewal/withdrawal, Java health/version adaptation, process lifecycle contract and Java artifact attestation | Platform `ApplicationAgent`, `WorkerApplication`, `HttpFrames`, artifact/assignment validation; backend probes | Token rotates without restart; expiry/assignment loss fails closed; wrong local peer rejected; exact Java artifact/version checked; process readiness differs from agent liveness |
| J3 | Expose authorized Java domain Data Access APIs; retain MariaDB adapters and real transaction boundaries; move sessions/idempotency/audit/outbox/migrations to the data tier | `identity`, `feed`, `idempotency`, `shared/outbox`, JDBC/JPA consumers; `enois-data` integration seam | Compound writes commit atomically; durable replay survives lost replies; unauthorized/stale commands fail; schema migration has one owner; replicas use only APIs |
| J4 | Extend gateway and worker forwarding for session/CSRF/CORS/idempotency/redirect headers; agree external paths; design SSE and media routes | Platform HTTP framing/gateway routing and tests; Java filters/auth/CORS/streams/media | Real browser login/refresh/logout and authorized writes work through ingress; unknown/probe paths are handled correctly; selected streaming/media design has bounded behavior |
| J5 | Adapt broadcast/sessions/shared security state; classify and relocate every durable/side-effecting scheduled task; preserve outbox receipts and external-effect idempotency | `shared/broadcast`, caches, message streams, throttles, retention/publish/notification/integration workers | Cross-replica invalidation and user events; shared session/revocation behavior; no duplicate scheduled business effects; no replica DB calls |
| J6 | First end-to-end trusted Java slice: auth, public read, text publication and readback across two ready replicas plus a compatible spare | Java API/data clients, CP grants/deployment, gateway, acceptance fixtures | Frontend requests use the gateway; writes on A visible on B; replica loss selects spare; no DB configuration/connectivity on replicas; committed data and replay preserved |
| J7 | Extend native `enois-data` and reach J6 contract parity, then complete advertised APIs, private/message flows, bulk media/storage semantics, and one useful versioned delegated task | Kof Data Access and dispatcher, MariaDB adapters, Java REST clients, trusted media path, storage catalog/placement migration | J6 passes against native Data Access; complete route manifest passes; private media and privacy/deletion revisions enforced; task interruption/duplication cannot publish stale or duplicate effects; helpers may all disappear |
| J8 | Rehearse legacy-state/identity/task transition, restore and Java rollback; capture operational budgets and final evidence | Isolated staging, transition manifest, release artifacts, data backups and acceptance tests | [Validation matrix](05-validation-and-transition.md) passes; operator-approved transition/rollback inputs exist; full integration gate reviewed before public cutover |

Each implementation package should name its API/schema version, tests, affected
repositories, and rollback compatibility before coding. Keep platform integration
changes and Java changes traceable to the same contract; neither repo may claim
the other side exists based on documentation alone.

## J7 data ownership and cutover

`enois-data` owns grant verification, application data operations, storage
transactions, task attempts and media publication. The Java replica keeps the
frontend REST contract and reaches the native endpoint using the existing
worker-issued Data Access context. Kof owns policy. Driver calls and codecs can
use the platform's existing JVM interop boundary. The MariaDB credential belongs
to the native data node. The gateway and execution roles use their existing
platform transports and scoped grants.

1. Establish the native MariaDB adapter and verify ownership, recovery and
   durable task state in an isolated database. The version 1 adapter persists
   generic Data Access state. The business data still uses the existing tables.
2. Implement J6-equivalent session lookup, login, verification, refresh, logout,
   post read and transactional publication against the existing schema. Verify
   cookie behavior, permissions, fenced grants, idempotency and the outbox on a
   representative database copy.
3. Re-run J6 against `enois-data`, then switch the development inventory to the
   native service with a single owner for application writes. Retire the J6 data
   JAR from deployment at that handoff.
4. Complete the J7 route inventory, private/media and SSE paths, and delegated
   task using the same native authority. Preserve storage revisions and test
   disappearing helpers and stale completions before J8.

The existing replica client uses `/internal/data/v1` and validates
`X-Enois-Data-Protocol: 1` during readiness. Post read uses viewer-aware
visibility and enrichment. Post publication resolves the user, checks panic
mode, and commits the post, replay record and outbox together. Session routes
resolve and rotate the existing tokens and preserve the repeated `Set-Cookie`
headers. The native adapter's generic `/v1/apps/` operations exercise storage and
task recovery. Native password login, session lookup, refresh rotation, logout,
second-factor issuance and verification, registration, and email confirmation
and resend use the current MariaDB identity and idempotency tables. The native
text publication command supports standalone public `INSIGHT` posts without
attachments. Notification listing, unread counts, and read acknowledgements
use the same session and domain data in both owners. Native feed listing and
post readback cover social posts without attachments or quoted reposts,
including polls with viewer-specific selections. Both owners advance the
first-page `FOR_YOU` marker using the same MariaDB table. The listing checks
connection visibility, blocks, mutes, private channels, deletions, and expiry.
It supports topic preferences, community membership for `FOR_YOU`, and
chronological and trending cursors. Both owners serve inbox, archive, search,
unread totals, conversation detail, history, and per-viewer archive and
restore commands. Message history preserves ciphertext, reply visibility,
and attachment identifiers.
Development v0.1.14 uses the J6 data JAR while the remaining routes and
operational cutover are completed.
[Native verification](05-validation-and-transition.md#native-data-access-rehearsal) ·
[Current replica client](https://github.com/Rede-ENois/enois-backend/blob/feat/distributed-cp/src/main/java/com/socialcoisa/replica/ClienteDados.java) ·
[Replica compatibility contract](03-integration-contracts.md#java-integration-slice)

The first J6 browser test used existing accounts. The development compatibility
update extends it with signup, challenge issuance, and email confirmation and
resend. Native `enois-data` can issue a one-time signup challenge, accept a new
registration and consume or reissue links created by either data owner.
The isolated J6 browser rehearsal can opt into the native endpoints via
`DATA_ENOIS_J6_PREVIEW_ENABLED`. Full frontend acceptance still requires
reposts, poll voting and media enrichment, publication of the remaining
post types, message sending and other private operations, and the remaining
route inventory. The 16 mappings shared with J4 are part of that inventory,
including OAuth, SSE, imports and media transfer. The J0 inventory also lists
865 mappings under J7. Feed and inbox coverage is a subset of that inventory.
[Backend route inventory](https://github.com/Rede-ENois/enois-backend/blob/feat/distributed-cp/docs/rede-distribuida/j0/rotas.csv)

The platform can delegate bounded PNG thumbnails to trusted media processors.
The application media cutover also requires its user-owned upload and
moderation rules, storage catalog, and private serving path.
[Thumbnail task contract](../applications.md#bounded-png-thumbnails)

## Detailed inventory required by J0

The initial source review found the important boundaries but does not cover all
2,056 Java files. Expand it into reviewable manifests before claiming a complete
conversion:

- **Route manifest:** method/path, public external path, authentication, request
  and response headers, body/response limits, streaming/deadlines, error contract,
  persistence operations, idempotency behavior and migration coverage.
- **Persistence map:** every domain port, concrete JPA/JDBC/SQL caller and direct
  repository use outside ports; its transaction group, locks/counters/uniqueness,
  read consistency, cross-domain effects and proposed authoritative operation.
- **Runtime map:** all 66 scheduled annotation occurrences, event listeners,
  startup runners, local files, caches, rate/dedup/security state, subprocesses
  and integrations; classify local, durable data-tier, or approved task ownership.
- **State map:** legacy node keys/approvals/audit, outstanding task attempts,
  idempotency rows, sessions, public content versions/cursors, object catalog,
  replica locations, version/retention policies and physical byte roots.
- **Compatibility map:** frontend-required behavior, app/runtime/artifact/API/
  schema versions, rolling-upgrade support and old-state replay rules.

## Decisions for maintainer review

These decisions do not block writing the plan. They block the corresponding
implementation or public cutover and should not be silently decided by an agent.

| Decision | Recommended direction | Needed by |
| --- | --- | --- |
| Native data authority | Use `enois-data` for authoritative operations and MariaDB storage. Preserve the J6 contract at the transition to J7 | J7 |
| Agent-to-Java workload-context mechanism | Authenticated private local IPC with immutable snapshots and bounded renewal; keep tunnel credentials in the agent | J2 |
| Java artifact delivery/compatibility | Operator-installed immutable artifact with independent digest; retain existing platform bundle attestation | J2/J6 |
| Public path/origin contract | Preserve current frontend URLs and auth semantics with explicit ingress rewrites and trusted proxy context | J4 |
| SSE and large-media transport | Streaming-capable data-plane ingress under agreed authentication; do not enlarge the buffered tunnel to fit bulk traffic | J4/J7 |
| First real delegated capability | A bounded trusted media operation if its cost, validation, and existing behavior support it; otherwise select a measured useful pure task | J7 |
| Legacy participants and auxiliary features | Fresh scoped platform approval; preserve business records. Defer unsupported community roles or keep isolated legacy capability ownership until M4 | J0/J8 |
| Acceptance budgets and release scope | Measured latency/error/queue/connection budgets and an explicit supported route manifest; no silent endpoint loss | J0/J8 |

## Principal risks and their gates

| Risk | Consequence | Required gate |
| --- | --- | --- |
| Remote CRUD replacing one SQL transaction | Partial posts, lost outbox intent, wrong counters or stale authorization | J3 atomic-operation failure and race tests |
| Session/CORS/CSRF/header loss | Broken browser login or protection behavior | J4 real-browser and independent HTTP tests |
| Grant expiry/handoff mismatch | Ready-looking replicas cannot use data, or retain stale authority | J2 renewal/withdrawal/expiry tests |
| Both old and new schedulers own work | Repeated notifications/jobs/publication | J5/J8 per-capability single-owner transition |
| Legacy storage features lost behind a fixture | Missing objects, incorrect retention/durability or access | J7 catalog/bytes and contract parity checks |
| Replica-local rate limits or dedup state multiply | Behavior changes as replica count increases | J5 cross-replica concurrency/limit tests |
| App version attests only worker bundle | Wrong Java artifact can be routed as the intended version | J2 independent application artifact check |
| Rollback changes database authority or loses replay state | Duplicate or conflicting writes during recovery | J8 compatibility and one-writer rehearsal |

No delivery estimate is assigned from file counts. Estimate implementation only
after J0 exposes transaction and API coverage; persistence extraction is the
critical dependency, not the enrollment call.
