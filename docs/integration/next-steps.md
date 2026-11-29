# Next steps

This is the realistic sequence after the 2026-11-29 snapshot. It keeps the
existing J/M naming. It does not assign calendar estimates; the migration plan
explicitly rejects estimates derived from file counts.

## Guiding rules

1. Keep M3 acceptance as an independent platform gate.
2. Finish J7 before J8. Do not treat J6 acceptance as full backend parity.
3. One authoritative owner per capability. Never run the Java data JAR and
   native `enois-data` as concurrent writers for the same data.
4. Preserve the frontend REST contract. Do not expose internal tables, SQL, or
   control-plane endpoints to browsers.
5. Do not add SSE, bulk media, or multipart to the buffered REST tunnel. Give
   them explicit transports.
6. Do not schedule external/community execution before M4.

## Immediate: finish the native data cutover

The native data owner has passed isolated rehearsals, but the development hosts
still run the Java data JAR. The deployment role must be able to install and
start native `enois-data` and deliver the SQL credential only to that unit.

### Work

1. Add the deployment path for native `enois-data` on `enois_data01`
   (`172.16.3.83`):
   - install the native runtime and data key;
   - issue private TLS;
   - deliver the `rede_dev` credential only to the data unit;
   - keep the Java data JAR installed as a rollback artifact;
   - register or update the CP data-service entry.
2. Stop the Java data JAR and start native `enois-data` as the sole SQL owner.
3. Run the J6 browser contract against the native owner through the gateway:
   login, refresh, logout, session lookup, text publication, readback,
   idempotent replay, spare takeover, and cookie/CSRF behavior.
4. Verify the data path with the real replica pool and a representative database
   copy, not only a disposable schema.
5. Retain a tested rollback: stop native, restore the Java owner, preserve
   sessions and replay state, and confirm one writer at each step.
6. After a stable observation window, remove the Java data JAR from the active
   deployment. Keep the artifact and backup until J8.

### Acceptance

- Native `enois-data` is the only process with the SQL credential and the only
  SQL connection owner.
- The J6 contract passes through the real gateway and replicas.
- The CP deployment still reports two ready replicas and one spare.
- A replica restart, spare takeover, and data-owner restart preserve committed
  writes and replay behavior.
- Rollback to the Java owner works without a second writer.
- The data service registry, deployment docs, and live process agree.

### Do not

- Do not switch to native while both owners can write.
- Do not delete the Java data JAR or J6 backups before J8.
- Do not claim native cutover from the `1.0.0` registry entry alone.

## Next: complete J7 route parity

J0 classifies 865 J7 mappings. Only 18 are exposed. Treat the remaining 847 as
batches selected by frontend value and risk, not as one release.

### Batch order

| Batch | Scope | Why this order | Main dependencies |
| --- | --- | --- | --- |
| B1 | Messaging writes and SSE: create conversation, send message, read receipts, reactions, hide message, viewing, `/conversations/stream`. | Private messaging is a core frontend flow and the largest visible gap after the read-only inbox. | Transactional data operations, participant authorization, SSE transport, gateway streaming decision. |
| B2 | Feed interactions: comments, reactions, polls, reposts, saves, drafts, scheduled posts, edit/delete/restore, bulk delete. | Turns the read-only feed into the real feed. | Authoritative post transactions, idempotency, visibility and moderation checks, event/outbox ownership. |
| B3 | Identity/security: 2FA setup/disable, password change/forgot/reset, email change, account deletion, identity verification, OAuth. | Required for real accounts and recovery. | Security review, secret ownership, OAuth redirect/callback contract, rate limits. |
| B4 | Media and storage: upload, attachment serving, range requests, object storage, moderation. | Blocks posts with images/video and most real content. | Dedicated media ingress/origin, privacy/quarantine, range/206/416, storage catalog. |
| B5 | Social graph and remaining domains: profile, groups, communities, calendar, companies, games, roleplay, marketplace, blog, events, and the rest. | Broad parity after the core flows. | Domain-by-domain data operations; J0 dependency graph. |
| B6 | Admin, moderation, jobs, ops, and internal surfaces. | Lower browser priority, higher operational risk. | Explicit admin authority; do not expose control-plane surfaces. |

This order is a recommendation. The J0 manifest and the real frontend call graph
must decide the exact first route in each batch.

### Per-batch acceptance

A route is not integrated until all of these hold:

- Gateway allowlist and method rules include it deliberately.
- `/api` and `/api/v1` aliases behave the same where the frontend uses both.
- Session, cookie, CSRF, CORS, and proxy-context headers are preserved.
- Idempotency and replay behavior match the Java contract.
- Mutable authorization is rechecked at the authoritative commit.
- Java replica and native data owner agree on the operation.
- The real frontend flow passes through Cloudflare, not only a local curl.
- Failure, retry, and rollback behavior is tested.
- The J0 manifest is updated with the owner and status.

### Special transports

Resolve these as explicit designs, not as allowlist exceptions:

| Transport | Required decision |
| --- | --- |
| SSE `/api/conversations/stream` | Streaming-capable ingress, connection limits, cancellation, reconnect, heartbeat, per-listener position. |
| Media upload/serve | Dedicated authenticated transfer/origin; body limits, range/206/416, cache, quarantine, private/public rules. |
| Multipart imports | Bounded upload path, temporary storage, validation, cleanup, and idempotency. |
| OAuth | Redirect/callback URL contract, state storage, secret ownership, provider failure behavior. |

## Then: J8 transition and acceptance

J8 is the gate before public cutover, not a deployment shortcut.

### Required evidence

1. Representative database restore, not a disposable fixture.
2. Legacy identity/session transition and preserved replay/outbox state.
3. One-owner handoff with old writers fenced.
4. Tested rollback to a compatible Java/data release, or a documented forward
   fix when compatibility is absent.
5. Real frontend acceptance across the supported route manifest.
6. Measured latency, error, queue age, connection, and recovery budgets.
7. Security checks: no replica SQL, no secret leakage, no stale grant service,
   no unauthorized route exposure.
8. Operational runbook with actual endpoints, backups, stop conditions, and
   responsible operators.

### Exit criteria

Use the validation matrix in
`enois-distributed/docs/legacy/backend-migration/05-validation-and-transition.md`
as the checklist. Do not accept "J6 passed" or "native data passed" as a
substitute for the full matrix.

## Later: M4

M4 remains the gate for external contributors and durable data-node operation.
It is not required to finish J7, but it is required before community execution.

M4 work includes:

- first-class CP registration, heartbeat, drain, and revocation for
  `enois-data`;
- multiple data nodes per database group with explicit primary/standby/read
  roles;
- monotonic authority epochs and fencing at the storage/transaction boundary;
- primary crash, partition, stale-primary return, and promotion tests;
- gateway/CP HA and shared worker-session ownership;
- per-node identity, mTLS, scoped authorization, isolation, and restricted
  egress;
- media serving separated from media processing;
- metrics, logs, traces, dashboards, and revocation tests.

Do not enable automatic data-node promotion without fencing and recovery
support.

## Cleanup and operations to do now

These are low-risk and reduce confusion while J7 continues.

| Item | Action |
| --- | --- |
| J6 leftovers | Confirm `j6-java-a/b/c` serve no traffic, then stop/remove the legacy workers and replicas on the CP hosts and delete their grants. |
| CP03 worker | Stop the old `v0.1.5` worker restart loop. |
| Data host | Fix the `enois_data01`/`enois-wk01` hostname mismatch or document the address as canonical. |
| Deploy default | Update `playbooks/group_vars/all.yml` from the stale `0.1.2` default to the intended release. |
| J7 docs | Update `j7-architecture.md` from `v0.1.14` to the live release. |
| Frontend binding | Move Nitro from `0.0.0.0:3000` to loopback unless a reviewed reason requires otherwise. |
| Docs links | Repair top-level links to `docs/legacy/system` and `docs/legacy/ideation`. |
| Observability | Add a dashboard for gateway errors, replica readiness, data latency, and data-owner SQL connections. |
| Trust hygiene | Remove stale grants and document every remaining grant's owner. |

## Suggested sequence

| Now | Next | Later |
| --- | --- | --- |
| Native data deployment support, one-owner cutover, J6 re-acceptance, rollback proof. | B1 messaging, B2 feed, B3 identity/security, B4 media, B5/B6 remaining domains. | J8 full matrix, then M4 data-node lifecycle, HA, and community execution. |
| Remove J6 leftovers and fix release/docs drift. | Real frontend acceptance per batch. | Operational budgets and public cutover. |

## Definition of done for J7

J7 is done when:

- native `enois-data` is the live, sole data owner;
- the J6 contract passes against it through the real gateway and replicas;
- every supported frontend route is in the manifest and passes through the
  gateway;
- private messaging writes and SSE work;
- media transfer and privacy semantics are implemented or explicitly deferred
  with a frontend-compatible fallback;
- one delegated task is proven with interruption/duplicate protection;
- no Java replica has SQL access or credentials;
- the remaining unsupported routes are listed, owned, and hidden from the
  frontend;
- rollback and restore evidence exists.

## Decisions needed

| Decision | Recommended direction | Needed by |
| --- | --- | --- |
| Native data authority | Use native `enois-data` and keep the Java owner only as a tested rollback. | J7 cutover. |
| SSE transport | Dedicated streaming ingress; do not enlarge the buffered tunnel. | B1. |
| Media transport | Dedicated authenticated origin with range and privacy rules. | B4. |
| OAuth secret ownership | Data/identity service, not replicas. | B3. |
| Legacy network capabilities | Retain only with an explicit owner; otherwise defer to M4 or retire. | J7/J8. |
| Acceptance budgets | Measure on representative staging; do not invent numbers. | J8. |

## Risks

| Risk | Consequence | Mitigation |
| --- | --- | --- |
| Remote CRUD replaces a transaction | Partial posts, wrong counters, lost outbox intent. | Keep atomic data operations and test commit failures. |
| Both data owners run | Duplicate or conflicting writes. | Fence the old owner before enabling the new one. |
| Buffered tunnel used for SSE/media | Timeouts, truncated bodies, memory pressure. | Separate transports with explicit limits. |
| Stale J6 grants and replicas | Confusing trust state and wasted capacity. | Remove after traffic confirmation. |
| Route-by-route work without a manifest | Silent endpoint loss and frontend breakage. | Update J0 ownership/status per batch. |
| J8 restore left to the end | Unproven rollback and data loss risk. | Rehearse restore/rollback before public cutover. |
| M4 assumed by J7 | Community execution without identity/HA/fencing. | Keep M4 as a separate gate. |
