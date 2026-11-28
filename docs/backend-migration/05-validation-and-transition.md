# 05 — Validation and transition requirements

The local process tests below provide evidence for specific contracts. J8
acceptance requires the full matrix against the representative staging release,
including the operator-reviewed ownership transition and rollback.

## Acceptance evidence

### J6 local process test

`scripts/test-java-integration.py` runs a packaged gateway, control plane,
three agents and Java replicas, a trusted Java data service, and real etcd.
The script provisions its own TLS and persistent H2 fixtures. It exercises
the browser-facing HTTPS API with a cookie jar, including CORS, CSRF, login,
refresh rotation and logout. It checks publication on one replica, readback
on another, spare placement after the writing Java process stops, and replay
with the original idempotency key.

Build the platform runtime and use `./mvnw -Preplica,dados-distribuidos package`
in the backend. The script takes explicit paths to both Java JARs, an H2 JAR,
a JDK, etcd, and the platform runtime. Run it with `--help` for the arguments.
The H2 test uses the real Java storage code and has no SQL listener. MariaDB
11.4, replica network-denial rules, a production-compatible proxy, and a
browser running the real frontend remain staging acceptance checks.

Run the same browser contract against the packaged native data owner by
passing `--native-mariadb` in place of `--h2-jar`. The harness initializes a
disposable MariaDB schema with the backend JAR's Flyway migrations, stops the
bootstrap process, and starts native `enois-data`. The same gateway and three
Java replicas exercise signup, cookies, publication, readback, and spare
takeover. The native run also exercises panic mode, age and consent, viewer
blocks and non-public or expired posts, and rollback on an outbox insert failure.

On November 27, 2026, the gateway browser-contract rehearsal passed against the
native owner on disposable MariaDB 13.0 using all 324 packaged Flyway migrations.
It verified a spare takeover and one durable `PostPublished` event after replay.
The Java/H2 regression passed on the same platform build. A representative
development database, the real frontend, and the deployment handoff remain
separate acceptance checks.

The November 28, 2026 rehearsal checked authenticated feed listing with
both owners. The native run on disposable MariaDB 13.0.2 checked equal-time
and trending cursor boundaries, topic and type filters, the first-page seen
marker, connection and community visibility, and exclusion of private-channel,
deleted, and expired posts. It read article bodies and page HTML on the detail
route and checked feed access after a spare replica took over and after
rollback to the Java owner. Both owners also passed the notification context,
pagination, and acknowledgement checks. The native-to-Java rollback replayed
an acknowledgement with the same idempotency key.

The feed marker and poll rehearsal passed on November 28, 2026. Both owners
returned an empty `204` for a valid marker write, enforced session and CSRF
checks at the browser API, kept the marker forward-only, and capped future
values at server time. The native run also checked poll option order, zero
counts, distinct voters, per-viewer selections, legacy defaults, and
private-channel exclusion. After spare replica takeover and rollback to the
Java data owner, the same MariaDB schema preserved the marker and poll
results. The separate native identity and state restore regression also
passed.

The conversation rehearsal passed on November 28, 2026, on disposable
MariaDB with all 324 Flyway migrations. It checked the inbox, search,
archive, unread totals, detail, and history through the gateway. The checks
covered participant authorization, per-viewer hiding, ciphertext and reply
visibility, and equal-time history pagination. Archive and restore preserved
the other participant's inbox. A spare replica served the inbox after failover,
and the Java owner replayed the native archive receipt after rollback without
archiving the conversation again. The separate workload handoff probe
verified that the local ingress proof survives data lease renewal and changes
on reassignment.

The rollback rehearsal also passed with MariaDB at UTC−03:00 and both data
owners using UTC JDBC sessions. After native Data Access stopped, the Java
owner served the native-issued session, read the post and replayed the same
publication receipt without creating a second outbox event. A new session
issued by the Java owner retained its configured one-hour lifetime. Use
the same connection timezone settings in the Java rollback unit.

### Native Data Access rehearsal

`scripts/test-native-mariadb.py` starts a disposable MariaDB instance and the
packaged native `enois-data`. Both connections use verified TLS. The fixture
creates the account tables used by version 1 login, sessions, second-factor
verification and email verification. It runs the HTTP contract with scoped
replica grants and restores a single-transaction SQL dump to a second
disposable schema.

```sh
python3 scripts/test-native-mariadb.py --runtime target/enois
```

The test checks revoked and expired sessions, sanctions, concurrent refreshes
from two replicas, token hashes at rest, cookie attributes and legacy refresh
compatibility. It also verifies the Java logout replay row, the rollback of
revocation when an insert fails and the recovery of rotated sessions, logout
replay and workload fencing after restore. A queued PNG thumbnail intent also
survives restore with its source still quarantined.
The second-factor rehearsal covers encrypted TOTP, email codes, one-time
recovery codes, the persistent attempt limit, IP blocks, account sanctions,
concurrent completion across replica grants and rollback of factor consumption
when a new session fails to insert.
The login rehearsal checks password hashing and throttling, the reset response,
and challenge issuance and consumption. It uses a local authenticated STARTTLS
relay to verify mail delivery, rejection of failed sends and Data Access
availability during a pending SMTP response.
The email verification rehearsal activates an existing pending signup once,
preserves the birth date and terms acceptance, and requires the configured
second factor for a legacy account link. It checks resend limits, replacement
of old links, the configured HTTPS verification URL, and rejection of a stale
workload grant after SMTP delivery. Restoring the backup preserves the new
account and the consumed legacy proof. A failed session insert rolls back
activation and leaves the pending confirmation link usable after recovery.
The signup rehearsal checks rate and account rules, one-time proof consumption,
and replay during SMTP delivery, from another replica, and after database
restore.
It requires `mariadb-install-db`, `mariadbd`, `mariadb`, `mariadb-dump` and
`openssl` on the local test machine.

On November 27, 2026, a separate disposable MariaDB rehearsal applied all 324
Flyway migrations packaged in the backend data JAR. Native pending-account
activation, password login, new-device notification and TOTP challenge issuance
passed against that schema.

These rehearsals use synthetic data. J8 still needs a representative restore,
legacy identity and task transition, a compatible Java release rollback,
and measured release thresholds. Native browser readiness stays gated on J6
contract parity.

### Staging matrix

Run implementation verification in isolated staging with the actual Java API,
MariaDB adapter, gateway, agents and trusted data services. Two trusted Java
replicas on independent failure domains plus a compatible spare expose failures
that a single local process cannot. Keep generic M3 regression acceptance green.

| Area | Scenario | Pass condition |
| --- | --- | --- |
| Admission | Wrong enrollment token, wrong role/app/version; old legacy API key | No trusted application assignment or gateway/data authority |
| Identity/session | Agent restart, repeated registration, stale session report, CP restart | New ownership/session works; stale readiness and grants cannot resume service |
| Artifact identity | Installed Java jar differs while reported version matches | Replica remains ineligible; worker bundle digest alone is insufficient |
| Context handoff | Grant refresh, loss of agent, IPC peer mismatch, assignment replacement, clock uncertainty | Atomic context replacement; no credential disclosure; expired or withdrawn authority fails closed |
| Java startup | DB credentials absent, SQL port denied, persistence/Flyway beans unavailable | Supported REST assembly starts; protected operations use Data Access APIs; no schema/migration attempt |
| Browser auth | Login, refresh rotation, logout, OAuth return, explicit session client | Cookies/headers and redirects survive every hop; sessions work on another replica and invalidation takes effect |
| Request protection | Cookie writes without CSRF header, disallowed Origin, preflight, spoofed proxy/user headers | Existing rejection behavior preserved; trusted context cannot be forged; credentialed CORS remains correct |
| Public API | Every supported method/path/query/status/body/error; root/public prefix mapping | Matches captured frontend baseline; unsupported legacy/internal control surfaces are not exposed |
| Probes | Agent online with Java down, empty fallback 200, wrong JSON version, unavailable data service | Application remains unready; liveness cannot masquerade as dependency readiness |
| Atomic writes | Interrupt publication before commit, during associated rows/outbox, after commit before reply | All-or-nothing authoritative state; no acknowledged write lost and no missing durable intent |
| Idempotency | Concurrent same key on A/B; changed body; timeout after commit; retry after restart | One authoritative effect and consistent stored replay/conflict behavior |
| Mutable permissions | Revoke membership/session, change visibility or delete media during a write/job | Authoritative commit/publication rechecks current state; stale approval cannot publish |
| Shared reads/signals | Mutation on A with cache/SSE on B; reader lag/reset and replica restart | Scoped fan-out reaches each replica; cache freshness/reconnect contract preserved |
| Background work | Both replicas and data jobs running; owner crash and restart | Only designated claims/owners cause durable effects; no duplicate email/push/publication from replica startup |
| Helper failure | All helpers absent, attempt lease lost/renewed, duplicate/late/invalid completion | Ordinary REST remains bounded and available where dependencies permit; jobs wait/retry within policy; no duplicate/stale publication |
| Media | Private/unpublished input, quarantine, rejected content, cancel/delete/privacy change, large transfer and ranges | No early/private disclosure; validated publication only; streaming/Range/206/416/cache behavior matches contract |
| Storage continuity | Inventory/version/retention restore; interrupted copy/move; missing or mismatched body | IDs and recoverable bytes preserved; only verified copies count; last good source retained until destination confirmed |
| Gateway overload | Slow data, one busy replica, queue saturation, frontend disconnect, request timeout | Bounded queues/deadlines and explicit overload; no automatic uncertain-write replay; health responsive |
| Replica failure | Abrupt kill, partition, drain, incompatible spare | Eligible spare replaces lost capacity; no stale completion or session receives traffic |
| CP outage | Requests within grant validity, lease expiry, return and desired-state recovery | No CP call per request; existing authority expires within documented bound; sessions/readiness rebuild without claiming transparent failover |
| Data outage/restore | Lost API reply, data service restart, DB restore rehearsal | Honest error/unknown outcome, durable replay and jobs preserved to agreed recovery point; no replica SQL fallback |
| Isolation | Replica/helper attempts SQL/etcd access or excessive data API scope | Network denial and authorization rejection; runtime environment has no DB/signing/admin secrets |
| Upgrade/rollback | Mixed compatible Java/data versions, in-flight jobs and old replay entries | Compatibility contract holds; one authoritative owner per capability; no implicit schema downgrade or stale writer |

Observe gateway/Java/data latency and error rates, queues and age, active task
attempts, dependency health, total DB connections and pool wait, signal lag,
replica/grant expiry and storage integrity. Set numerical release thresholds
from a representative baseline during J0/J8; none were measured here. Increasing
replicas must not increase DB connection pools on replica hosts or unboundedly
increase data-service load. Redact user content and credentials from evidence.

## Existing verification to retain and adapt

| Source | Reuse |
| --- | --- |
| [SessionCookieTests](../../../enois-backend/src/test/java/com/socialcoisa/rede/identity/adapters/in/web/SessionCookieTests.java), [SessionRefreshTests](../../../enois-backend/src/test/java/com/socialcoisa/rede/identity/adapters/in/web/SessionRefreshTests.java), [AutomatedWritePathsTests](../../../enois-backend/src/test/java/com/socialcoisa/rede/shared/web/AutomatedWritePathsTests.java) | Browser session, refresh and fail-closed write behavior through the full ingress |
| [IdempotencyFlowTests](../../../enois-backend/src/test/java/com/socialcoisa/rede/idempotency/application/IdempotencyFlowTests.java), [OutboxWorkerTests](../../../enois-backend/src/test/java/com/socialcoisa/rede/shared/outbox/OutboxWorkerTests.java) | Durable replay, concurrent operations, receipts with authoritative effects |
| [TwoInstancesBroadcastTests](../../../enois-backend/src/test/java/com/socialcoisa/rede/shared/broadcast/TwoInstancesBroadcastTests.java) | Existing fan-out expectations across API-backed replicas |
| [NetworkReplicaTests](../../../enois-backend/src/test/java/com/socialcoisa/rede/network/adapters/in/web/NetworkReplicaTests.java), [NetworkDisasterTests](../../../enois-backend/src/test/java/com/socialcoisa/rede/network/adapters/in/web/NetworkDisasterTests.java) | Public projection/visibility and legacy failure invariants when migrating corresponding capabilities |
| [Storage replication](../../../enois-backend/src/test/java/com/socialcoisa/rede/network/adapters/in/web/NetworkStorageReplicationTests.java), [delivery](../../../enois-backend/src/test/java/com/socialcoisa/rede/network/adapters/in/web/NetworkStorageDeliveryTests.java), [versioning](../../../enois-backend/src/test/java/com/socialcoisa/rede/network/adapters/in/web/NetworkStorageVersioningTests.java), [rebalancing](../../../enois-backend/src/test/java/com/socialcoisa/rede/network/adapters/in/web/NetworkStorageRebalanceTests.java) | Data/byte continuity and object access/durability contracts |
| [Legacy node executor harness](../../../enois-backend/scripts/tests/node-executor-test.sh) | Catalog cursor, configuration expiry, runtime execution and object-copy expectations where retained |
| [GatewayTest](../../tests/GatewayTest.kf), [M3 process acceptance](../../scripts/test-application.py) | Gateway limits/fencing plus generic role/task/recovery baseline; extend with independent Java/browser clients |

Backend MockMvc/H2 tests cannot alone prove gateway header fidelity, MariaDB
transactions/locks, cross-process renewal, streaming, or denied network paths.
Use independent clients, real process boundaries and controlled fault injection
for these requirements. Run the relevant backend compilation/tests and platform
build/tests for implementation changes; documentation review cannot replace them.

## Legacy transition manifest

Before retiring any legacy capability, record the following under restricted
operator handling where it includes identities or sensitive operational state:

| State | Transition requirement |
| --- | --- |
| Node approvals and API keys | Retain historical audit/consent. Issue fresh CP-scoped admission and explicit roles; do not reuse keys as CP/worker credentials or print them in manifests |
| Outstanding tasks | Stop new legacy dispatch for the migrating capability; drain or fence old attempts; map durable IDs and outcomes or explicitly cancel/requeue with idempotency proof |
| Sessions and OAuth state | Keep one authoritative identity store; preserve active session/hash/refresh semantics or plan an explicit user-visible invalidation; no per-replica reissuance |
| Idempotency/outbox/audit | Preserve keys, hashes, replay outcomes, handler receipts and pending intents needed to avoid repeated effects across cutover |
| Public projection cursors | Preserve compatible cursor/content versions or use an explicit bounded full reload with current visibility checks |
| Storage catalog and byte roots | Inventory object IDs/digests, versions, placement status, retention and source paths; verify trusted destination copies before changing serving ownership |
| Legacy authority terms | Archive as historical network state; do not translate numeric values into platform controller or database write epochs |
| Participant limits and placement | Preserve declared capacity/bandwidth and known region data; do not silently authorize greater use or infer trust/physical failure domains |

Leave legacy operational tables in place until their consumers and retention
requirements are resolved. Applied Flyway migrations are immutable; make any
necessary schema changes additive and owned by the data tier. Never delete a
legacy object root just because its metadata has been copied.

## Future Java transition sequence

This sequence prepares the Java integration release, not M3 deployment commands.

1. Accept the M3 baseline and J0 decisions. Capture the frontend contract, data
   backup/restore evidence, compatibility matrix and legacy ownership manifest.
2. Implement and validate data APIs/runtime isolation first. Test with isolated
   restored or synthetic data and network-denied replicas. Never use a temporary
   direct-DB Java replica to bridge missing APIs.
3. Route staging traffic through the new gateway and two Java replicas. Validate
   auth/read/write/media/task flows and faults. A partial slice is internal test
   scope and must not advertise complete backend compatibility.
4. Rehearse the per-capability owner switch. For any shared authoritative state,
   stop/fence old writers and schedulers before enabling the replacement owner.
   Coexistence is allowed only for disjoint capabilities with explicit ownership;
   do not run an independently writable legacy and new task system for one job.
5. Only after coverage and restore/rollback gates pass, prepare a separate
   operator-reviewed Java cutover runbook with actual endpoints, credentials
   delivered privately, backups, maintenance requirements, traffic controls,
   quantitative stop conditions and responsible operators.
6. Retire legacy endpoints/keys/jobs only after drain, data/byte verification,
   observation and retention obligations. Unported auxiliary/community features
   remain deferred or isolated under the approved ownership plan.

## Rollback rules

Before a Java cutover, retain the exact prior Java/platform artifacts, supported
data API/schema versions, authoritative backups and a tested way to restore
traffic and job ownership. Rollback must preserve committed writes and replay
state. The platform `rollback` changes desired version/artifact intent; it does
not restore a database, install the prior operator Java jar or reverse a schema
migration.

If the previous application can use the current Data Access contract and schema,
withdraw/drain the new replicas and route only to the verified compatible
previous version. If compatibility is absent, stop affected writes and use the
operator's tested recovery/forward-fix procedure. Do not restore old direct-DB
replicas into the new topology, enable dual writers, or downgrade applied schema
as an automatic fallback. Resuming the old standalone architecture would be a
separate controlled authority transition, not a platform replica rollback.

Integration exit requires the full route manifest, API-only persistence, shared
session/state behavior, media privacy/durability, one recovered useful delegated
task, and fault/restore evidence. M4 data-node lifecycle, storage-fenced multi-node
promotion, gateway HA and external community execution remain separate gates.
