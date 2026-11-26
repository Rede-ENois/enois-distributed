# 02 — Target structure and ownership

The [J6 development architecture](https://github.com/foxxocloud/enois-distributed-deploy/blob/main/docs/j6-architecture.md)
shows the services and connections used in acceptance. This document records
the original integration proposal.
The [J7 cutover](04-delivery-plan.md#j7-data-ownership-and-cutover) places the
authoritative Data Access API in native `enois-data`.

## Process composition

Use the existing `enois-worker` as the platform agent for each trusted Java
replica. Keep Java application code and its domain language. There is no need to
rewrite the backend in Kof or copy CP enrollment/tunnel policy into Spring.

```mermaid
flowchart LR
    Browser[Frontend] --> Gateway[enois-gateway]
    CP[enois-cp] --> Etcd[(etcd: platform metadata)]
    Agent -->|registration, heartbeat, assignments| CP
    subgraph Replica[Trusted replica host or shared network namespace]
        Agent[enois-worker agent]
        Java[Java REST application]
        Agent -->|loopback HTTP| Java
        Agent -. proposed local workload context .-> Java
    end
    Agent -->|outbound tunnel / request results| Gateway
    Java -->|authorized domain operations| Data[Trusted Data Access boundary]
    Data --> DB[(MariaDB)]
    Data --> Jobs[(Jobs / outbox)]
    Data --> Objects[(Media and object storage)]
    Helper[Trusted task worker] -->|claim / renew / candidate result| Data
    Browser -->|authorized bulk transfer| Media[Trusted media ingress / origin]
    Media --> Data
    Media --> Objects
```

CP arrows carry platform metadata and grants. Requests travel from gateway to
agent over the agent-established tunnel, then to Java over loopback. Media is a
separate data-plane route; its exact ingress topology is a review decision.

The Java process is operator-managed in the current HTTP mode. Its supervisor,
artifact installation, graceful shutdown, memory limits, and dependency ordering
must be designed with the integration package. Separate containers require a
shared network namespace or equivalent topology that satisfies the adapter's
loopback-only backend endpoint; a container service-name URL does not satisfy it.

## Java source and packaging direction

Prefer extracting responsibilities from the existing hexagonal modules over a
wholesale rewrite. The following are **proposed build boundaries**, not existing
module names, executable names, or a prescribed Maven reorganization:

| Proposed boundary | Contains | Runtime restrictions |
| --- | --- | --- |
| Java REST replica assembly | Controllers, filters, frontend DTOs, request orchestration, pure validation, task coordination, Data Access clients, local caches and SSE emitters | No JDBC/JPA bindings, datasource, Flyway execution, authoritative disk state, or legacy membership/scheduler/signing beans |
| Shared Java domain/contracts | Pure value types and rules needed by both REST and authoritative operations; versioned internal request/result models | No broad component scanning that accidentally installs persistence or controllers |
| Java authoritative data implementation | Existing persistence adapters and transaction-dependent use cases, session/idempotency/audit/outbox storage, query adapters, controlled maintenance | Runs only within the trusted data-service boundary with restricted DB identity |
| Task implementations | Selected versioned media/computation operations and validators | Purpose-scoped input/output access and bounded resources; no full backend/session authority |

For the first data adaptation, reuse Java persistence and transaction-sensitive
logic within a trusted Java data-service component exposed through the Data
Access boundary. Agree how this component composes with `enois-data` before
implementation: an authenticated internal service adapter or an in-process
integration must have one clear authorization/transaction owner. The current
Kof generic journal APIs cannot represent the whole Java schema. Avoid moving
application DB/domain policy into thin platform interop helpers merely to fit
that fixture. No new platform executable is assumed by this plan.

REST/domain orchestration stays in Java. Rules depending on mutable persisted
state must also be checked at authoritative commit, using shared Java rules or
a complete authoritative use case. An HTTP client for each existing CRUD method
cannot preserve a multi-repository transaction by itself.

## Responsibility changes

| Responsibility now embedded in Java | Target owner / disposition |
| --- | --- |
| Node enrollment, role approval, live membership | `enois-cp`; admin actions use `enoisctl` or a future scoped administration API |
| Assignment, replica selection, spare replacement | Existing CP deployment controller and agent |
| Public REST routing and capacity admission | `enois-gateway`; Java retains application authorization/rate rules |
| User login, permissions, public/private API behavior | Java REST/application layer plus authoritative identity/data operations |
| DB driver, connection pools, transactions, idempotency, durable audit | Trusted data-service implementation |
| Flyway/schema ownership | Controlled data-tier migration job; never every replica at startup |
| Durable task intent, attempts, result validation/publication | Trusted job/data APIs with selected worker implementations |
| Application scheduling and external effects | Explicit data-tier/job owners, not all REST replicas |
| Content/body catalog and object durability | Trusted storage/data services; map existing semantics before replacement |
| Local cache entries and open SSE connections | Each Java replica; shared signals via Data Access APIs |
| Legacy participant requests and consent/audit history | Application records retained under data authority; operational membership migrates separately |

## Mapping old profiles

This is a mapping of responsibilities, **not an automatic grant conversion**.
A legacy profile, approval, or API key proves no trust under the new CP policy.

| Legacy profile | Target direction | Restriction |
| --- | --- | --- |
| `NODE_API` | Trusted `backend-replica` only after full Java adaptation | Old `API_REQUEST` is a route probe, not this capability |
| `NODE_LOCAL` | Explicit trusted role(s) selected by operator | “Local” does not mean CP voter, DB access, or every role |
| `NODE_WORKER` | `worker` with approved task kind/version and slot budget | Translate supported tasks individually |
| `NODE_MEDIA` | `media-processor`; separate media-serving role if needed | No automatic private-input or published-serving grant |
| `NODE_EDGE` | Future explicit public cache/origin capability | M3 has no equivalent full legacy cache protocol; defer or retain a bounded legacy service |
| `NODE_READ_REPLICA` | Optional public projection service/task | No DB access or trusted full-backend grant |
| Storage profiles/types | Explicit storage/data capability design | Do not map object-copy hosts to DB-owning data nodes |
| `NODE_EMERGENCY` | Operator-approved reserve placement and drain/recovery procedures | No automatic authority promotion |

Legacy names can remain in historical records; platform policy uses platform
roles. M4 remains the gate for external community execution. The initial Java
pool contains only operator-trusted replicas and trusted task executors.

## Replica admission and serving lifecycle

1. The operator installs a verified Java artifact and a compatible platform runtime
   on an approved trusted host, with no application DB configuration or DB network
   route. Java may boot unassigned but must not perform protected data operations.
2. An administrator separately grants `backend-replica`, app/version eligibility,
   and enrollment through existing CP mechanisms. Never copy the administrator
   token or gateway/data signing keys onto the replica.
3. `enois-worker` calls `NodeRegistry/Register` with its node-bound token and
   process instance ID, obtains a session, and heartbeats independently of Java.
4. The CP reconciles desired deployment count/candidates and supplies an assignment
   through `Applications/GetAssignment`. A live agent alone is not a ready app.
5. A **new local handoff** supplies the current data endpoint, scoped data grant,
   assignment identity, and expiry to Java. Java validates compatibility and
   dependency readiness without contacting CP on the request path.
6. The agent checks the agreed health/version contract, reports readiness, and
   initiates gateway polling with the current tunnel grant. Routing requires both
   eligible signed authority and current local readiness.
7. Grant refresh replaces Java's workload context atomically. Assignment loss,
   stale identity, drain, incompatible artifact, or expired credentials stops new
   protected work and withdraws readiness; in-flight outcomes follow deadlines.
8. The supervisor closes application resources after bounded draining. A restarted
   agent gets a fresh session; it must not revive saved tunnel/data grants.

[Platform schemas](../../proto/enois/control/v1/applications.proto) and
[agent behavior](../../src/internal/worker/ApplicationAgent.kf) already implement
steps 3–4 and the generic readiness/tunnel loop. Steps involving Java context,
its probe compatibility, and lifecycle coordination are new work. CP sessions
remain local to their owner; this plan does not promise transparent CP failover.
During a CP outage, existing signed authority lasts only until its bounded expiry.

## Configuration and secret separation

| Process | Required configuration/authority | Must stay elsewhere |
| --- | --- | --- |
| CP | Platform admission/admin credentials, etcd, gateway/data signing configuration | Application DB credentials, application records, bulk payloads |
| Gateway | HTTP/tunnel listeners, local lease verification material and route limits | DB configuration, application session issuance, CP calls per request |
| Replica agent | `CP_ENDPOINT`, `WORKER_NODE_ID`, `WORKER_TOKEN`, `WORKER_APPS_ENABLED=true`, `WORKER_APP_MODE=http`, `WORKER_BACKEND_ENDPOINT` | Administrator tokens, signing keys, DB credentials |
| Java REST replica | Loopback listener, explicit replica assembly/profile, local workload-context interface, public URL/origin settings, allowed external-service configuration | Datasource/SQL/Flyway authority, broad object-store credentials, CP administrator authority |
| Trusted data implementation | Private service endpoint, restricted DB account/pool, migrations and durable state, data authorization configuration | Automatic CP voter authority or community enrollment equivalence |
| Task worker | Approved capabilities/slots and short-lived task-specific grants | Frontend session cookies, unrestricted DB/object-store credentials |

The Java replica launcher and workload-context settings are documented in the
[Java integration contract](03-integration-contracts.md#java-integration-slice).
Audit SMTP/OAuth, push, signing, moderation, and other
integration secrets separately: move them to their owning trusted service where
possible and give REST replicas only the minimum required authority.

The database isolation gate is behavioral as well as configurational: denied DB
networking and successful API workflows must prove it. Disabling Flyway alone or
hiding JDBC behind an in-process interface does not establish this boundary.
