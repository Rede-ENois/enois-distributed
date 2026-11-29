# Integration documentation

This directory records the **current** state of the Java backend integration and
the platform that runs it. It replaces the current-state claims in the older
migration set, which was written before J6 and J7 were implemented.

Snapshot date: **2026-11-29**. Scope: the development deployment on the eight
hosts in `enois-distributed-deploy/inventories/development/hosts.yml`, the
`enois-distributed` platform at `v0.1.15`, and `enois-backend` on
`feat/distributed-cp`. Production and community execution are out of scope.

Source revisions at snapshot time:

| Repository | Revision |
| --- | --- |
| `enois-backend` (`feat/distributed-cp`) | `b4c2ae3f` |
| `enois-distributed` (`main`) | `65a4f6e` |
| `enois-distributed-deploy` (`main`) | `20c5f78` |
| J0 baseline (`enois-backend` `main`) | `9a8062c5` |

## Read this first

| Document | Answers |
| --- | --- |
| [current-state.md](current-state.md) | What is integrated, what is live, which endpoints work, and what is still missing. |
| [architecture.md](architecture.md) | How the current platform is put together, with a readable diagram and a running-resource inventory. |
| [old-vs-new.md](old-vs-new.md) | How the legacy embedded network compares with the current control-plane/worker/data-plane design. |
| [next-steps.md](next-steps.md) | The realistic J7/J8/M4 sequence, acceptance gates, and cleanup work. |

## One-screen status

| Area | Status | Evidence |
| --- | --- | --- |
| M0 network foundation | Complete | gRPC, etcd, CP, `enoisctl`. |
| M1 worker membership | Implemented | Enrollment, heartbeats, reconnect, inspection. |
| Managed CP/etcd cluster | Implemented | Three CP/etcd voters; CP02 is the active controller. |
| M2 application path | Implemented with generic fixtures | Gateway, worker tunnel, trusted data API. |
| M3 recovery/delegation foundations | Implemented with generic fixtures | Durable grants/deployments, jobs, media fixture. Formal M3 review/testing is still cited as an independent prerequisite in the migration plan. |
| J0 inventory | Complete | 1,029 HTTP mappings classified in `enois-backend/docs/rede-distribuida/j0/`. |
| J1-J5 runtime/data/gateway work | Implemented | Backend commits `733755ba` and later. |
| J6 first vertical slice | Accepted on development | Login, refresh, logout, text post write/read, replica replacement, replay. Signup/login through Cloudflare passed on 2026-11-27. |
| J7 native data and remaining routes | In progress | Native data rehearsals pass; live development still uses the J6 Java data JAR. 18 of 865 J7 mappings are exposed. |
| J8 transition rehearsal | Not started | No representative restore/rollback/public-cutover gate yet. |
| M4 external contributors | Not started | No data-node join, HA, or community execution. |

## Current deployment in one paragraph

Cloudflare terminates browser TLS and a `cloudflared` connector forwards `/api`
to the Kof gateway on `enois_gw` (`172.16.3.88`). The gateway routes over
worker-initiated gRPC tunnels to two ready Java replicas on `enois_java1` and
`enois_java2`; `enois_java3` is the eligible spare. Replicas hold no database
credential. They call the Java `DadosApplication` data owner on `172.16.3.83`
over private HTTPS with a scoped, expiring Data Access grant. That data owner is
the only process with the `rede_dev` MariaDB credential. Three CP/etcd hosts own
desired state; CP02 is the active controller. The native `enois-data` binary is
built and rehearsed, but it is **not** the live data owner yet.

## Conventions

- **Live** means observed on the development hosts, not inferred from a document.
- **Working** means reachable through the gateway with the expected status class.
  It does not mean every method, body, or frontend flow has been exercised.
- Route counts come from the J0 manifest. A J0 mapping is not proof of browser
  compatibility; gateway admission, headers, CSRF, CORS, idempotency, and the
  real frontend still have to be checked.
- J* names are Java integration work packages; M* names are platform milestones.
  They are not interchangeable.
- Private IPs and artifact digests are operational identifiers, not secrets.
  Credentials and tokens are deliberately omitted.

## Sources of truth

1. Running services and control-plane state on the development hosts.
2. Source code in `enois-backend` (`feat/distributed-cp`) and `enois-distributed`.
3. `enois-backend/docs/rede-distribuida/j0/` for the measured route inventory.
4. `enois-distributed/docs/planning/plan.md` for milestone intent and gates.
5. `enois-distributed-deploy/docs/j6-architecture.md` and `j7-architecture.md`
   for deployment detail. Note that the J7 document still describes `v0.1.14`
   while the hosts run `v0.1.15`.

## Historical material

`docs/legacy/backend-migration/` is the original J0-J8 proposal. Its README still
says "no implementation or deployment performed", which is no longer true. Use it
for rationale and acceptance criteria, not for current status. The same applies
to `enois-backend/docs/rede-distribuida/`: it describes the legacy embedded
network, not the current deployment.

## Maintenance

Update this directory when any of the following changes:

- platform release or runtime digest;
- deployment version, revision, replica count, or data-service registration;
- gateway allowlist or data Access API surface;
- live data owner (Java JAR versus native `enois-data`);
- milestone or work-package status;
- removal of the J6 leftovers on the CP hosts.
