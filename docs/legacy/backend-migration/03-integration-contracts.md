# 03 — Integration contracts and concrete gaps

Status: migration contract and acceptance requirements. The Java integration
slice below is the current implementation. Remaining operation examples describe
the semantics required for future integration.

## Java integration slice

- The `java` worker mode binds the workload to the `enois-backend` app.
  `WORKER_JAVA_VERSION`, `WORKER_JAVA_ARTIFACT` and
  `WORKER_JAVA_ARTIFACT_SHA256` identify the operator-installed JAR.
  `WORKER_JAVA_CONTEXT_SOCKET` is the absolute Unix socket path under a
  private 0700 directory owned by the dedicated agent and application UID.
- The version 1 socket frame supplies assignment identity, data HTTPS
  endpoint and the expiring data grant. A renewal replaces the frame.
  Withdrawal returns an empty connection. Both processes authenticate the
  Unix peer against the directory owner. The Java process checks its own JAR
  before using the snapshot.
- `WORKER_BACKEND_ENDPOINT` points to the Java HTTPS listener on loopback.
  `WORKER_JAVA_TLS_CERT_SHA256` pins the listener's leaf certificate.
  Health reports require the expected assignment version from `/readyz`,
  which checks the authorized Java data API over HTTPS.
- For frontend routing, set `GATEWAY_JAVA_FRONTEND=true` with
  `GATEWAY_HTTP_HOST=127.0.0.1` or `::1`. With Cloudflare Tunnel, a native
  `cloudflared` connector on the gateway host forwards HTTP to this loopback
  listener. Cloudflare serves browser HTTPS. The allowlist currently
  serves login, second-factor verification, refresh, logout, session lookup,
  registration, email confirmation and resend, post readback, and publication
  under `/api` and the corresponding v1 aliases. It also admits feed and
  notification reads, feed marker writes, and the two notification
  acknowledgement commands.
  Registration also exposes
  `GET /auth/config` and `GET /auth/signup-challenge`. These routes carry
  session and CORS headers. Browser-cookie writes require CSRF. Signup,
  publication and notification acknowledgements preserve the idempotency key.
  The generic `/apps` path
  reserves the `enois-backend` ID for the frontend API routes.
- The data component uses the existing CP access lease wire format and
  verifies its HMAC with the trusted data key. API v1 currently supports
  authorized readiness, browser session operations, session lookup, post readback and a private
  publication command with the existing durable idempotency scope. Update both
  gateway and worker for the extended HTTP allowlist. Existing generic data
  clients keep their original header set.
- In the development Java compatibility deployment, the replica forwards
  signup and email verification to the same private Data Access API as login.
  The data owner applies the existing signup guards and sends mail over SMTP.
  Native Data Access implements the same registration and verification
  operations. Both owners support notification reads and acknowledgements.
  Both owners serve authenticated `GET /feed` and `POST /feed/seen`.
  The write takes an ISO timestamp in `seenUntil` and returns `204`. The
  owner clamps a future timestamp to server time and atomically retains the
  larger of the stored and submitted values. Reads include `lastSeenAt` on
  the first `FOR_YOU` page. Native listing and post readback cover social
  posts without attachments or quoted reposts, and include poll options,
  vote counts, and the viewer's selections. Pure reposts in `FOR_YOU` and
  poll voting still need a native implementation.
- Both owners support authenticated reads for the inbox, archive, search,
  unread count, conversation detail, and message history. Detail and history
  require current membership. Each viewer's hidden messages are excluded from
  history, quoted previews, inbox previews, and unread counts. The history
  projection preserves ciphertext and attachment identifiers. The buffered
  tunnel can return a shorter page with a continuation cursor when messages
  approach its response limit. Archive and restore scope updates to the
  authenticated viewer and commit the Java-compatible command receipt with
  the state change. Both browser aliases preserve cookie CSRF and replay keys.
- For session writes and signup reads, the gateway discards inbound `X-Enois-*`
  headers and supplies the TCP peer address. The assigned worker authenticates
  that address to Java using the current data grant and the pinned HTTPS listener.
  The gateway sees the cloudflared connector's loopback address. IP-based
  controls need an authenticated client-address handoff to distinguish visitors
  behind the connector.

The socket sends a single bounded frame on connect. The first four bytes
are `ENJ1`. The fields are the app ID, app version, artifact SHA-256,
revision, generation, node ID, session ID, expiry in Unix milliseconds,
data endpoint and data credential, in that order. Strings use Java
`DataOutputStream.writeUTF`. Generation and expiry use big-endian
64-bit integers. The receiver accepts at most 16 KiB and rejects a
truncated frame or trailing bytes.

## Platform contracts to reuse

| Contract | Already implemented | Integration work |
| --- | --- | --- |
| Admission and liveness | [NodeRegistry](../../proto/enois/control/v1/nodes.proto): Register/Heartbeat; per-node enrollment; process/session identity | Use existing agent; retain app readiness as a separate signal |
| Role/deployment policy | [Platform schema](../../proto/enois/runtime/v1/platform.proto) and [DeploymentController](../../src/internal/application/DeploymentController.kf) | Explicit trusted replica/app/version grants; map no legacy authority implicitly |
| Assignment and readiness | [Applications schema](../../proto/enois/control/v1/applications.proto): GetAssignment/Report, revision/generation, data endpoint/grant | Implement secure local context handoff and Java-specific dependency readiness |
| Gateway relay | WorkerTunnel/Exchange; signed lease checked locally by gateway | Extend bounded HTTP compatibility; keep CP off the request path |
| Artifact identity | [Artifacts](../../src/interop/internal/runtime/Artifacts.java) hashes worker/common jars | Add independent Java application identity and compatibility; current digest cannot attest the operator Java jar |

The current HTTP adapter validates a loopback backend URI. It neither supervises
that backend nor exposes a general application deployment/download API. Bundle
and install Java explicitly; version equality alone is not artifact integrity.
Keep platform runtime digest, Java artifact digest, application version,
assignment generation, and data-schema compatibility distinct.

## Workload context between agent and Java

[WorkerApplication.assign](../../src/interop/internal/application/WorkerApplication.java)
refreshes an authenticated Unix-socket snapshot for `java` mode. The `ENJ2`
frame carries the current data lease and a local ingress proof key. The agent
keeps the proof key across data lease renewal for the same assignment and
replaces it when the assignment is withdrawn or its identity changes. Java
checks the proof before forwarding the client address to Data Access.
Update the agent and replica together for `ENJ2`. The new replica can also read
an older agent's `ENJ1` frame during rollback.

- Bind app/node/session, deployment revision/generation, data endpoint, scoped
  credential, and expiry into one context snapshot; never mix old authority with
  a new destination. Validate audience/scope/version before use.
- Allow only the intended Java process/agent identities to use IPC. Loopback
  alone is not peer authentication on a shared host. Never expose a “read current
  token” endpoint through application ingress or logs.
- Rotate on refresh without restarting Java. Reject protected calls after expiry
  or assignment loss; bound any cache and account for clock uncertainty.
- Java needs only data authority. Keep tunnel/enrollment credentials inside the
  agent and CP signing keys inside their trusted services.
- Propagate withdrawal promptly, but retain expiry/fencing as the authoritative
  bound. Do not promise immediate global revocation, which M3 does not provide.
- Separate workload identity from user authority. A trusted replica grant alone
  cannot authorize arbitrary writes on behalf of a supplied user ID.

## Authoritative Data Access operations

Keep MariaDB and reusable Java persistence inside the trusted data tier. Define
versioned, bounded **domain operations**, rather than exposing SQL, table names,
entity persistence, arbitrary callbacks, or an RPC-controlled long transaction.
A successful operation commits all of its invariants inside that boundary.

| Operation family | Minimum semantics to preserve |
| --- | --- |
| Identity/session | Login/refresh/logout/session lookup and revocation, account verification/sanctions, OAuth transient state and token handling, administrative/moderation identity |
| Feed/post/community/profile | Authorized queries with pagination/projections; mutations with current membership/visibility/version checks, associated rows/counters, audit and outbox intent |
| Command idempotency | Stable user/method/canonical-route/key scope, request hash, concurrent claim, durable outcome/status/body replay and conflict behavior |
| Messaging/notifications | Current access checks, atomic message/notification state and durable signal intent, per-instance fan-out |
| Media/object metadata | Ownership, quarantine, policy/current content revision, publication, deletion, digest/version/placement state, authorized transfer grants |
| Durable jobs/outbox | Atomic business change plus intent, job/attempt IDs, leases, bounded retries, cancellation, stale/duplicate-result rejection, transactional effect receipts |
| Maintenance | Bounded retention/reconciliation and controlled schema changes under explicit ownership |

For each operation specify caller workload scope, validated user context,
allowed resources, request/response size, deadline, consistency/version fields,
idempotency and errors. Define API/schema compatibility and rollout ordering.
M3's generic test-write authorization is not the Java session/permission model.
Implement production caller validation and operation authorization rather than
sharing a fixture operator token among replicas. Reuse current application error
codes and frontend response shapes; internal
service errors need an explicit mapping to those public contracts. Do not expose
persistence classes or secrets in API responses.

### Preserve transactions rather than remote CRUD sequences

`PublishPostService.publish` currently performs mutable authorization checks and
saves the post, optional article/poll state, feed distribution and outbox work in
a local transaction. A replica cannot replace each save with an HTTP call and
retain the enclosing `@Transactional` guarantee.

Proposed publication flow:

1. Java REST resolves the user and validates the request shape; it sends a
   bounded publication command with validated user authority, expected revisions,
   and stable idempotency information to the data service.
2. The authoritative Java implementation rechecks mutable permissions and media
   ownership; it atomically records the publication, associated records,
   transaction-bound effects, audit/outbox/job intent, and replay outcome.
3. The service returns a committed result. The replica formats the existing REST
   response; a lost reply is resolved by the same operation ID/replay contract.
4. Async listeners with durable effects consume persisted intent. Process-local
   `AFTER_COMMIT` events must not become the only handoff for work that must
   survive the replica or data process stopping.

The exact set of existing side effects must be traced during J0/J3. Apply the
same analysis to session refresh, messages, media publication, counters, and
financial/domain operations beyond the first slice. Read-check-write permission
races need authoritative validation, not a stale replica assertion.

Retain `IdempotencyApplicationService` semantics at the authoritative operation
boundary. Its current supplier callback and local transaction are not a remote
API. Preserve existing scopes/response replay for migrated commands, including
legacy entries needed across cutover. Do not retry an uncertain write as a new
operation because a gateway/HTTP timeout occurred.

## Gateway HTTP compatibility

[HttpFrames](../../src/interop/internal/application/HttpFrames.java) applies
explicit header lists at both the gateway and the worker. The dedicated
Java ingress adds session and CORS support for the routes listed above.
Generic application traffic uses the bounded REST allowlist.

| Contract | Backend requirement / current mismatch | Planned treatment |
| --- | --- | --- |
| Public paths | Existing controllers use root paths; historical public ingress strips `/api`. Platform strips `/apps/APP_ID` | Preserve the existing public API mapping at ingress; specify rewrite order and callback/cookie URLs; do not add `/api` to every controller |
| Sessions | The frontend ingress carries cookies and `X-Session-Token` to supported Java routes | Keep explicit-token precedence and read the current session from the data authority |
| Login/refresh/logout | `AuthCookieAdvice` issues multiple `Set-Cookie` values; JSON does not carry auth tokens | Preserve separate cookie headers and deletion/expiry/security/path attributes; never comma-join cookies |
| CSRF/CORS | Cookie writes require `X-CSRF-Protection: 1`; origins and credentialed OPTIONS matter | Carry Origin, relevant preflight headers, CSRF and required response CORS/Vary headers; preserve backend checks |
| Idempotency/context | `Idempotency-Key`, device fingerprint and other route-specific headers are used | Inventory real consumers and add a reviewed allowlist; do not forward arbitrary identity headers |
| Redirects/OAuth | Backend callback/external URL and Location semantics | Preserve Location/status and trusted scheme/host context; never follow backend redirects automatically |
| Cache/download | Conditional requests, cache policy, download headers | Preserve semantics by endpoint; sensitive responses remain uncacheable |
| Readiness/version | Java exposes `/health` and JSON `/version`; adapter asks `/healthz` and expects version as raw text | Add an explicit Java probe adapter/configurable contract while preserving public JSON; never count an empty fallback 200 as health |
| SSE | `/conversations/stream` uses cookie auth and `text/event-stream` plus `X-Accel-Buffering: no` | Select a bounded streaming-capable gateway path with cancellation/drain/reconnect; current buffered tunnel cannot carry this stream |
| Media | Current backend accepts much larger files and range responses | Dedicated authenticated transfer/origin path with Range/206/416, cache, conditional and download semantics; do not simply remove tunnel body limits |
| Deadlines/concurrency | Current 1 MiB bodies, five-second deadline; one forwarded request at a time per replica tunnel loop | Measure real REST needs; bound budgets/queues, design concurrency separately from helper slots; keep no automatic gateway replay |
| Proxy identity and rate limits | Replicas see loopback agent rather than the original network peer | Reconstruct only authenticated/validated proxy context; discard spoofable inbound context; verify IP/device/user limits across replicas |

The backend's route surface can return empty 200 for unknown paths. Its machine
API index is `/api/v1`; it does not currently publish OpenAPI. Build the endpoint
inventory from controllers/route registries and tests, not a presumed
`/openapi.json`. Probe success must validate payload and actual dependency state.
No WebSocket requirement was established by the inspected SSE code; inventory
other transports before choosing the final ingress design.

### Streaming routes at the dedicated HTTPS ingress

Route `GET /api/conversations/stream` from the existing frontend API origin
to a trusted streaming listener. It validates the current session against the
data service and serves user-scoped events. Preserve `text/event-stream`,
`X-Accel-Buffering: no`, the heartbeat cadence and browser reconnect and
polling. Bound connections per session and globally. A disconnect or drain
closes the upstream stream. Each listener consumes signals with its own
position.

Route legacy `/api/storage/{key}` byte transfers to the trusted media origin.
Preserve object-key encoding, request size limits and range and conditional
responses. The origin checks current object authorization before streaming
and cancels upstream transfers on client disconnect. The versioned frontend
aliases follow the same ingress rules. Validate both routes separately from
the 1 MiB buffered REST path before enabling them.

## Shared state and background ownership

Retain per-replica Caffeine caches and SSE emitters. Expose the existing DB-backed
signal mechanism through bounded data APIs with independent reader positions,
retention, lag/reset behavior and privacy scoping. One replica consuming a signal
must not hide it from others. Preserve TTL/reconnect as recovery for lossy
signals. This transport is separate from durable job delivery.

Classify every scheduled method before two replicas run. Proposed owners:

| Work | Owner |
| --- | --- |
| CP membership/placement/controller leases | Platform CP only |
| Outbox claims and transaction-bound handlers | Trusted data/job service |
| Auth/session retention, content retention, storage lifecycle and reconciliation | Explicit data-tier maintenance owner |
| Scheduled publication, notifications/email/push/external synchronization | Durable data-tier job intent plus idempotent trusted executor |
| Local cache maintenance, stream cleanup and health | Each Java replica if it cannot cause authoritative duplicate effects |

`RedeApplication` globally enables scheduling; disabling only
`NETWORK_SCHEDULER_ENABLED` does not remove every background owner or persistence
bean. Separate assemblies/bean wiring must prove which jobs exist in each runtime.
Include process-local throttles, deduplication guards, risk state and external
integration caches in the shared-state audit; multi-replica rate limits must not
silently multiply the permitted user traffic.

## Delegation and storage preservation

Use a single task owner per migrated capability. Version the input/result schema
and give each execution a stable job ID, attempt ID, deadline, input revision,
scoped object references and slot/resource budget. Workers claim/renew through
the trusted task API; results are candidates until format, ownership, digest and
semantic checks pass. Digests prove byte identity, not correct processing.

The first bundled application capability is `media.thumbnail.png.v1`. A
trusted `media-processor` receives the quarantined source in a leased attempt.
The data node independently validates the thumbnail before publishing it and
withdraws the result when the source revision changes. The application still
needs to connect its user-owned uploads, moderation, and media catalog to this
capability. [Thumbnail task contract](../applications.md#bounded-png-thumbnails)

Keep existing storage object IDs, versions, retention/tombstones, measured size
and SHA-256, placement states and source bytes recoverable. Move the legacy
“replica 0 on the CP” responsibility to trusted storage, not the new platform CP.
Preserve “destination confirmed before removing source,” last-good-copy guards,
participant quota/bandwidth and region diversity. Physical/rack failure domains
cannot be inferred from region or host labels. M3's journal/media fixture does
not supply a replicated MariaDB/object-store migration path.
