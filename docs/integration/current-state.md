# Current integration state

Snapshot: **2026-11-29**, development environment. The platform is
`enois-distributed v0.1.15`; the application is `enois-backend` version `0.1.0`
on `feat/distributed-cp`; the live data owner is the J6 Java data JAR, not native
`enois-data`.

## Summary

- The platform path works end to end for a deliberately small API slice.
- J6 is accepted on development. J7 is partially delivered: the native data
  owner is rehearsed, but the development hosts still run the J6 data JAR.
- The live gateway exposes auth, signup/email, text-post publication/readback,
  feed listing and seen marker, notifications, and conversation reads/archive.
- 18 of 865 J7 mappings are exposed. 847 J7 mappings, all 16 J4/J7 special
  transports, and the 138 legacy network mappings remain outside the live slice.
- The real frontend is not fully compatible yet. Message sending, comments,
  reactions, polls, reposts, media, OAuth, SSE, profiles, groups, and most other
  domains are not integrated.

## Milestones and work packages

| Item | Status | Evidence / qualification |
| --- | --- | --- |
| M0 network foundation | Complete | gRPC, etcd, CP, `enoisctl`. |
| M1 worker membership | Implemented | Enrollment, heartbeat, reconnect, inspection. |
| Managed CP/etcd clusters | Implemented | Three CP/etcd voters; CP02 active controller. |
| M2 application path | Implemented with generic fixtures | Gateway, worker tunnels, trusted Data Access. |
| M3 recovery/delegation | Implemented with generic fixtures | Durable grants/deployments, jobs, media fixture. Formal M3 review/testing is still an independent prerequisite in the migration plan. |
| J0 | Complete | Route, persistence, schedule, port, state inventories. |
| J1-J5 | Implemented | Runtime isolation, context handoff, data APIs, gateway compatibility, shared-state adaptations. |
| J6 | Accepted on development | Login, refresh, logout, session lookup, text post write/read, spare replacement, replay. Signup/login through Cloudflare passed 2026-11-27. |
| J7 | In progress | Native data rehearsals pass; live data owner remains Java. Route parity incomplete. |
| J8 | Not started | No representative restore/rollback/public-cutover gate. |
| M4 | Not started | No data-node join, HA, or community execution. |

The J6 acceptance was for the current development release, not a production
cutover. The J7 document still describes `v0.1.14`; the hosts run `v0.1.15`.

## Live control-plane state

Observed through CP02:

| Item | Value |
| --- | --- |
| Active controller | `enois-cp02` |
| Controller endpoint | `http://172.16.3.81:50051` |
| Controller epoch | `14` |
| Deployment | `enois-backend`, version `0.1.0`, revision `620fe104-2a24-4cfe-a079-2fe87f34e342`, generation `63` |
| Desired replicas | `2` of candidates `enois-java1`, `enois-java2`, `enois-java3` |
| Ready replicas | `enois-java1`, `enois-java2` |
| Online nodes | `enois-java1`, `enois-java2`, `enois-java3` |
| Worker runtime digest | `5f45c13e81437ccdaf004b1a5b0d4ede6c9c63163398c1ea27614b9d30bc36b0` |
| Data service registration | `enois-data01`, `https://172.16.3.83:8090`, version `1.0.0` |
| Data credential reference | `data-access-signing-key` |

Grants:

| Node | Roles | App | Versions |
| --- | --- | --- | --- |
| `enois-data01` | `DATA_SERVICE` | `enois-backend` | `1.0.0` |
| `enois-java1` | `BACKEND_REPLICA` | `enois-backend` | `0.1.0` |
| `enois-java2` | `BACKEND_REPLICA` | `enois-backend` | `0.1.0` |
| `enois-java3` | `BACKEND_REPLICA` | `enois-backend` | `0.1.0` |
| `j6-java-a` | `BACKEND_REPLICA` | `enois-backend` | `0.1.0` |
| `j6-java-b` | `BACKEND_REPLICA` | `enois-backend` | `0.1.0` |
| `j6-java-c` | `BACKEND_REPLICA` | `enois-backend` | `0.1.0` |

The `j6-java-*` grants are leftovers from the J6 acceptance layout. Their
workers and replicas still run on the CP hosts, mostly against CP01 and old
artifacts. They are not part of the CP02 deployment and should be removed only
after confirming they serve no traffic.

## Live endpoint slice

The gateway maps both `/api/...` and `/api/v1/...` to the same Java routes. The
following are allowlisted and implemented:

| Method | Public path | Expected behavior | Notes |
| --- | --- | --- | --- |
| GET | `/api/auth/config` | 200 | Signup configuration. |
| GET | `/api/auth/signup-challenge` | 200 | One-time signup challenge. |
| GET | `/api/auth/me` | 401 anonymous, 200 with session | Session lookup. |
| POST | `/api/auth/login` | Session response | Cookie/session writes require CSRF. |
| POST | `/api/auth/refresh` | Rotated session | Requires CSRF for cookie writes. |
| POST | `/api/auth/logout` | 204/200 | Requires CSRF for cookie writes. |
| POST | `/api/auth/2fa/verify` | Session response | Second-factor completion. |
| POST | `/api/auth/signup` | 201 | Idempotency key required. |
| POST | `/api/auth/email/verify` | Session/verification response | Confirmation link. |
| POST | `/api/auth/email/resend` | 202 | Rate-limited. |
| GET | `/api/feed` | 200 with session, 401 anonymous | Social feed listing. |
| POST | `/api/feed/seen` | 204 | ISO `seenUntil`; forward-only marker. |
| POST | `/api/feed/posts` | 201 | Text/public `INSIGHT` posts only; no attachments or quoted reposts. |
| GET | `/api/feed/posts/{postId}` | 200 known, 404 unknown | Viewer-aware readback. |
| GET | `/api/notifications` | 200 with session, 401 anonymous | Context/pagination supported. |
| GET | `/api/notifications/unread-summary` | 200 | Context-aware summary. |
| POST | `/api/notifications/read-all` | 200 | Idempotency key required. |
| POST | `/api/notifications/{id}/read` | 200 | Idempotency key required. |
| GET | `/api/conversations` | 200 with session, 401 anonymous | Inbox. |
| GET | `/api/conversations/archived` | 200 | Per-viewer archive. |
| GET | `/api/conversations/search` | 200 | Search. |
| GET | `/api/conversations/unread-count` | 200 | Unread totals. |
| GET | `/api/conversations/{id}` | 200 | Participant-only detail. |
| GET | `/api/conversations/{id}/messages` | 200 | Participant-only history. |
| POST | `/api/conversations/hide` | 200 | Per-viewer archive command. |
| POST | `/api/conversations/unhide` | 200 | Restore command. |

Observed status classes on 2026-11-29:

| Probe | Result |
| --- | --- |
| `GET /healthz` on gateway | 200 |
| `GET /api/auth/config` | 200 |
| `GET /api/auth/signup-challenge` | 200 |
| `GET /api/auth/me` | 401, routed by `enois-java1` or `enois-java2` |
| `GET /api/feed` | 401 |
| `GET /api/notifications` | 401 |
| `GET /api/conversations` | 401 |
| `GET /api/feed/posts/abc` | 404 |
| `GET /api/conversations/stream` | 404 |
| `GET /api/version` | 404 |
| `GET /api/feed/seen` | 405 |

`/api/version` is not the replica probe. The replica exposes `/health`,
`/version`, and `/readyz` on loopback. The public J2/J6 `/api/health` and
`/api/version` mappings are not in the gateway allowlist.

The live replica `/version` payload reports `0.0.1-SNAPSHOT` even though the
platform deployment is `0.1.0` and verifies the Java artifact digest. Do not use
that payload as the release identity.

## Route inventory

J0 measured 1,029 HTTP mappings in the backend baseline:

| Method | Count |
| --- | ---: |
| GET | 438 |
| POST | 414 |
| DELETE | 97 |
| PUT | 45 |
| PATCH | 34 |
| HEAD | 1 |

Proposed migration stages:

| Stage | Count | Live status |
| --- | ---: | --- |
| J6 | 8 | All 8 exposed. |
| J2/J6 | 2 | Probes exist; public `/api/health` and `/api/version` are not exposed. |
| J7 | 865 | 18 exposed; 847 pending. |
| J4/J7 | 16 | None exposed; OAuth, SSE, multipart, binary media. |
| Legacy: J7/J8 decision | 138 | Deferred; all `network` domain (HTTP, S3, binary). |

The 18 live J7 mappings are: signup, signup challenge, email verify, email
resend, feed listing, feed seen marker, four notification routes, and eight
conversation read/archive routes. Together with the 8 J6 mappings, the live
public slice is **26 route mappings** plus `/api/v1` aliases.

### Largest unintegrated domains

Counts are J7 mappings. "Live" counts only the exposed subset.

| Domain | J7 mappings | Live J7 subset | Notes |
| --- | ---: | ---: | --- |
| moderation | 79 | 0 | Admin/moderation. |
| eroleplay | 65 | 0 | Roleplay domain. |
| jobs | 59 | 0 | Background/job APIs. |
| feed | 52 | 2 | Comments, reactions, polls, reposts, drafts, saves, scheduled posts. |
| games | 44 | 0 | Games. |
| profile | 37 | 0 | Profile, ranking, recommendations. |
| groups | 32 | 0 | Groups. |
| identity | 30 | 4 | 2FA setup, password, email change, OAuth, identity verification. |
| calendar | 24 | 0 | Calendar CRUD, export, subscriptions. |
| companies | 24 | 0 | Companies. |
| calls | 22 | 0 | Calls. |
| cosmetics | 22 | 0 | Cosmetics. |
| communities | 21 | 0 | Communities. |
| services | 21 | 0 | Services. |
| messaging | 18 | 8 | Send/create conversations, receipts, reactions, viewing, SSE. |
| notifications | 8 | 4 | Preferences and digest unsubscribe remain. |
| media | 5 | 0 | Plus 2 binary J4/J7 routes. |
| other domains | remainder | 0 | Includes admin, ops, marketplace, blog, events, push, search, themes, and more. |

### J4/J7 special transports

These 16 mappings are not simple buffered REST:

| Transport | Count | Examples |
| --- | ---: | --- |
| OAuth HTTP | 8 | `/api/auth/oauth/providers`, start/callback/link/token/write-link. |
| Multipart | 5 | Calendar import, LinkedIn import, resume import/prefill. |
| Binary flow | 2 | `/api/media/attachments/{mediaId}`, `/api/storage/{*key}`. |
| SSE | 1 | `/api/conversations/stream`. |

The gateway allowlist and buffered tunnel do not carry these. They need explicit
streaming, transfer, or redirect contracts before they can be called integrated.

## Data-owner coverage

Both data owners implement the same private route family:

| Route family | Java `DadosApplication` | Native `enois-data` | Live owner |
| --- | --- | --- | --- |
| Readiness | Yes | Yes | Java |
| Session lookup | Yes | Yes | Java |
| Login/refresh/logout/2FA verify | Yes | Yes | Java |
| Signup/config/challenge | Yes | Yes | Java |
| Email verify/resend | Yes | Yes | Java |
| Post publish/read | Yes | Yes | Java |
| Feed listing/seen | Yes | Yes | Java |
| Notifications list/summary/ack | Yes | Yes | Java |
| Conversation inbox/archive/search/detail/history | Yes | Yes | Java |
| Message send/create/reactions/receipts | No | No | Not integrated |
| SSE | No | No | Not integrated |
| Media upload/serve/range | No | No | Not integrated |
| OAuth | No | No | Not integrated |
| Remaining domains | No | No | Not integrated |

The native owner is rehearsed against disposable MariaDB with the packaged
Flyway migrations. It is not the live owner. Its CP registration version
`1.0.0` is not evidence that the native process is running.

## What works for the frontend today

- Login, refresh, logout, second-factor completion.
- Signup configuration, challenge, registration, email confirmation and resend.
- Session lookup.
- Text/public post publication and single-post readback.
- Feed listing and seen marker.
- Notification listing, unread summary, and acknowledgements.
- Conversation inbox, archive, search, unread count, detail, history, hide and
  unhide.

## What does not work yet

- Sending messages or creating conversations.
- Comments, reactions, poll voting, reposts, saves, drafts, scheduled posts,
  shares, seals, post edit/delete/restore.
- Media upload, attachment serving, storage transfer, range requests.
- OAuth providers and callbacks.
- Conversation SSE.
- Profile, social graph, groups, communities, calendar, companies, games,
  moderation, jobs, admin, and the remaining domains.
- `/api/health` and `/api/version` public probes.
- Full frontend acceptance, representative-database restore, and J8 rollback.

## Acceptance evidence

- **J6 process test:** packaged gateway, CP, three agents, three Java replicas,
  trusted data service, real etcd, cookie/CORS/CSRF, login, refresh rotation,
  logout, cross-replica read, spare takeover, idempotent replay.
- **J6 MariaDB:** two replicas plus spare against MariaDB; signup/login through
  Cloudflare on 2026-11-27.
- **Native data rehearsals:** 2026-11-27 native browser contract with 324
  Flyway migrations, spare takeover, durable outbox event; 2026-11-28 feed,
  marker, poll, notifications, conversations, rollback to the Java owner.
- **Live probes:** gateway health, auth config/challenge, anonymous 401s,
  unknown post 404, SSE 404, version 404, seen GET 405.

## Known inconsistencies and cleanup items

| Item | Observation | Impact |
| --- | --- | --- |
| J6 leftovers | Legacy `enois-worker`/`enois-java-replica` units still run on `enois_cp01/02/03`; workers use CP01 and old artifacts; `j6-java-*` grants remain. | Wasted capacity, stale trust entries, confusing operator view. |
| CP03 worker | Old `v0.1.5` worker (`j6-java-c`) was flapping/restarting. | No effect on CP02 deployment, but it is noisy and stale. |
| Data host identity | Inventory name `enois_data01`, actual hostname `enois-wk01`. | Operational confusion; use the address or fix the hostname. |
| Data owner identity | CP registry says `enois-data01` version `1.0.0`; the unit runs the Java JAR. | Do not infer native cutover from the registry. |
| Replica version payload | `/version` reports `0.0.1-SNAPSHOT`; deployment is `0.1.0`. | Use platform deployment/artifact identity, not this payload. |
| J7 doc version | `j7-architecture.md` describes `v0.1.14`; hosts run `v0.1.15`. | Docs lag the release. |
| Deploy default | `playbooks/group_vars/all.yml` defaults to release `0.1.2`; live is `v0.1.15`. | A manual run without an override could select the wrong release. |
| Frontend binding | Nitro listens on `0.0.0.0:3000`; the documented target is loopback. | Unnecessary network exposure. |
| Docs paths | Top-level README links to `docs/system` and `docs/ideation`; those now live under `docs/legacy`. | Broken links and stale current-state claims. |

## Not proven

- The real frontend across all its screens and API calls.
- A representative production-sized database copy.
- Full J7 route parity.
- One-owner handoff from the Java data JAR to native `enois-data` on the
  development hosts.
- J8 restore, rollback, operational budgets, and public-cutover readiness.
- M4 data-node lifecycle, database authority fencing, gateway HA, and community
  execution.
