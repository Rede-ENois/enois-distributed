# Current architecture

Snapshot: **2026-11-29**, development environment. This document describes what
is running, not the long-term target. The target data owner is native
`enois-data`; the live data owner is still the Java `DadosApplication`.

## Logical view

```mermaid
flowchart TB
    Browser["Browser"] -->|"HTTPS"| Edge["Cloudflare edge + Access"]

    subgraph GatewayHost["enois_gw · 172.16.3.88"]
        Connector["cloudflared connector"]
        Frontend["enois-frontend · Node/Nitro<br/>0.0.0.0:3000 (observed)"]
        Gateway["Kof enois-gateway<br/>127.0.0.1:8080<br/>tunnel :50061"]
        Edge <-->|"outbound tunnel"| Connector
        Connector -->|"UI paths"| Frontend
        Connector -->|"/api paths"| Gateway
        Frontend -->|"server-side /api calls"| Gateway
    end

    subgraph CP["Control plane · 3 CP/etcd hosts"]
        CP02["enois-cp02 · active controller<br/>gRPC :50051<br/>etcd :2379/:2380"]
        CP01["enois-cp01 · CP + etcd voter"]
        CP03["enois-cp03 · CP + etcd voter"]
        CP01 ---|"Raft"| CP02
        CP02 ---|"Raft"| CP03
        CP03 ---|"Raft"| CP01
    end

    subgraph Pool["Java replica pool · 3 dedicated hosts"]
        W1["enois-worker · enois-java1"]
        J1["Java replica · 127.0.0.1:8081"]
        W2["enois-worker · enois-java2"]
        J2["Java replica · 127.0.0.1:8081"]
        W3["enois-worker · enois-java3 · spare"]
        J3["Java replica · 127.0.0.1:8081"]
        W1 -->|"loopback HTTPS + Unix context socket"| J1
        W2 -->|"loopback HTTPS + Unix context socket"| J2
        W3 -->|"loopback HTTPS + Unix context socket"| J3
    end

    Gateway <-->|"worker-initiated gRPC tunnel"| W1
    Gateway <-->|"worker-initiated gRPC tunnel"| W2
    Gateway -.->|"when assigned and ready"| W3
    CP02 -.->|"enrollment, grants, assignments, readiness"| W1
    CP02 -.->|"enrollment, grants, assignments, readiness"| W2
    CP02 -.->|"enrollment, grants, assignments, readiness"| W3

    subgraph DataHost["enois_data01 · 172.16.3.83 · hostname enois-wk01"]
        Data["Live: Java DadosApplication<br/>private HTTPS :8090"]
        Native["Target: native enois-data<br/>not live"]
    end

    J1 -->|"private HTTPS + scoped data grant"| Data
    J2 -->|"private HTTPS + scoped data grant"| Data
    J3 -.->|"when assigned"| Data
    Native -.->|"J7 cutover replaces live owner"| Data

    DB[("MariaDB rede_dev<br/>172.16.3.202:3306<br/>external den environment")]
    Data -->|"verified TLS · sole SQL owner"| DB
```

## Request path

1. The browser calls the public hostname. Cloudflare terminates TLS and applies
   Access.
2. `cloudflared` forwards `/api` to the loopback gateway and other paths to the
   Nitro frontend.
3. The gateway checks the path against its Java-frontend allowlist, admits the
   request, selects a ready worker tunnel, and attaches the selected worker's
   signed lease to the routed request.
4. The assigned worker receives the request over its outbound gRPC tunnel and
   forwards it to the Java replica over pinned loopback HTTPS.
5. The replica reads its current assignment, data endpoint, and expiring data
   grant from the authenticated Unix socket. It calls the Data Access API. It
   has no datasource, SQL credential, Flyway execution, or database route in
   the supported assembly.
6. The data owner authorizes the replica grant, resolves the user session,
   applies domain rules, and commits to MariaDB. It returns the public JSON
   contract through the same path.

The control plane is **not** called per request. The gateway validates signed
leases locally. During a CP outage, existing grants continue only until their
bounded expiry; new placements and renewals wait for the controller.

## Control path

- Each worker enrolls with its node-bound token and sends heartbeats to the
  active controller. The CP tracks sessions and readiness separately from agent
  liveness.
- Administrators grant `BACKEND_REPLICA` or `DATA_SERVICE`, app/version
  eligibility, and deployment candidates. Trust is never inferred from an old
  node approval or API key.
- The CP reconciles desired replica count and candidates, assigns replicas,
  and supplies scoped data and tunnel authority.
- The worker checks Java readiness and reports it. A live agent alone is not a
  ready application.
- CP02 was the active controller at snapshot time (`controller_epoch: 14`).
  Controller ownership can move.

## Data path

- The live data owner is the Java `DadosApplication` JAR on `172.16.3.83:8090`.
  It uses Spring Data JPA/Hibernate, HikariCP, and MariaDB Connector/J.
- It is the only runtime with the `rede_dev` SQL credential and the only process
  that opens the application database connection.
- Schema is validated, not migrated, by the running service: Flyway is disabled
  and Hibernate uses `validate`. Outbox dispatch is disabled in this deployment.
- The native `enois-data` Kof service implements the same private route family
  and has passed disposable-MariaDB rehearsals. It is registered in the CP as
  `enois-data01` version `1.0.0`, but that registry value is the Data Access
  protocol/service version, not proof that the native binary is running.

## Components

| Component | Where it runs | Responsibility | Current state |
| --- | --- | --- | --- |
| Cloudflare edge and Access | External | Browser TLS and team access policy. | Active. |
| `cloudflared` | `enois_gw` | Outbound tunnel; `/api` to gateway, other paths to frontend. | Active. |
| Nitro frontend | `enois_gw` | Server-rendered UI and server-side API calls. | HTTP 200 on `:3000`; listens on all interfaces, although the J7 target says loopback. |
| `enois-gateway` | `enois_gw` | Admission, allowlist, replica selection, signed-lease validation, bounded tunnels. | `v0.1.15`; `/healthz` 200. |
| `enois-cp` + etcd | `enois_cp01/02/03` | Durable desired state, grants, deployments, controller election. | All three CP/etcd units active; CP02 controller. |
| `enois-worker` | `enois_java1/2/3` | Enrollment, heartbeat, assignment, workload-context handoff, tunnel. | All three active; java1/java2 assigned and ready, java3 spare. |
| Java replica | `enois_java1/2/3` | Public REST contract, orchestration, Data Access client. No SQL. | `0.1.0` deployment; `/readyz` 200 on java1. |
| Java data owner | `enois_data01` (`enois-wk01`) | Authoritative sessions, posts, feed, notifications, conversations, MariaDB transaction boundary. | Active; J6 data JAR. |
| Native `enois-data` | Not deployed | Target authoritative Data Access owner. | Built and rehearsed; not live. |
| MariaDB | External den environment | Authoritative relational store. | `rede_dev`; accessed only by the data owner. |
| Legacy J6 replicas | `enois_cp01/02/03` | Old acceptance layout. | Still installed; bound to CP01 and old artifacts; not part of the CP02 deployment. |

## Running resources

| Host | Address | Services observed | Notes |
| --- | --- | --- | --- |
| `enois_gw` | `172.16.3.88` | `enois-gateway`, `cloudflared`, Nitro frontend | Gateway loopback `:8080`; tunnel `:50061`; frontend `:3000`; `/healthz` 200. |
| `enois_cp01` | `172.16.3.80` | `enois-cp@enois-cp01`, legacy `enois-worker`, legacy `enois-java-replica` | CP/etcd voter; legacy node `j6-java-a`; not the active controller. |
| `enois_cp02` | `172.16.3.81` | `enois-cp@enois-cp02`, legacy worker (restarting), legacy replica | Active controller; legacy node `j6-java-b`; controller endpoint `http://172.16.3.81:50051`. |
| `enois_cp03` | `172.16.3.82` | `enois-cp@enois-cp03`, legacy worker (flapping), legacy replica | CP/etcd voter; legacy node `j6-java-c`; old worker artifact. |
| `enois_java1` | `172.16.3.91` | `enois-worker`, `enois-java-replica` | Assigned, ready; Java `:8081`; `/readyz` 200. |
| `enois_java2` | `172.16.3.92` | `enois-worker`, `enois-java-replica` | Assigned, ready. |
| `enois_java3` | `172.16.3.93` | `enois-worker`, `enois-java-replica` | Online candidate/spare. |
| `enois_data01` | `172.16.3.83` | `enois-data` (Java JAR) | Hostname is `enois-wk01`; private HTTPS `:8090`; sole SQL owner. |
| MariaDB | `172.16.3.202:3306` | External Cilium TCP route to MariaDB | `rede_dev`; verified TLS from the data host. |

Platform release: `enois-distributed-v0.1.15-linux-x86_64`. Worker runtime digest:
`5f45c13e81437ccdaf004b1a5b0d4ede6c9c63163398c1ea27614b9d30bc36b0`.

## Deployment state observed

| Item | Value |
| --- | --- |
| App ID | `enois-backend` |
| App version | `0.1.0` |
| Deployment revision | `620fe104-2a24-4cfe-a079-2fe87f34e342` |
| Generation | `63` |
| Desired replicas | `2` of 3 candidates |
| Ready replicas | `enois-java1`, `enois-java2` |
| Data service | `enois-data01`, `https://172.16.3.83:8090`, version `1.0.0` |
| Data credential reference | `data-access-signing-key` |
| Backend grant | `BACKEND_REPLICA`, trusted, app `enois-backend`, version `0.1.0` |
| Data grant | `DATA_SERVICE`, trusted, app `enois-backend`, version `1.0.0` |
| Online nodes seen by CP02 | `enois-java1`, `enois-java2`, `enois-java3` |

## Network and ports

| Path | Port | Exposure | Purpose |
| --- | ---: | --- | --- |
| Public HTTPS | 443 | Cloudflare | Browser access. |
| SSH | 22 | Private management network | Ansible/systemd operations. |
| Frontend | 3000 | Observed all interfaces | Nitro UI. The documented target is loopback. |
| Gateway HTTP | 8080 | Loopback | Cloudflare connector and local checks. |
| Gateway tunnel | 50061 | Private network | Worker-initiated gRPC. |
| CP gRPC | 50051 | Private network | Enrollment, assignments, readiness, admin. |
| CP internal gRPC | 50052 | Local CP | Internal service behind the public listener. |
| etcd client/peer | 2379 / 2380 | Private network | CP/etcd quorum. |
| Java replica HTTPS | 8081 | Loopback | Worker-to-replica forwarding. |
| Workload context | Unix socket | Local filesystem | `ENJ2` assignment/data grant and ingress proof. |
| Data Access HTTPS | 8090 | Private network | Replica-to-data API. |
| MariaDB | 3306 | Private network | Data owner to database only. |

## State and trust boundaries

| State | Owner | Notes |
| --- | --- | --- |
| Desired deployment, grants, controller ownership | CP/etcd | Survives CP restart; not a per-request dependency. |
| Worker sessions, readiness, tunnel leases | CP/worker | Bounded and fenced; no transparent CP failover. |
| Assignment, data endpoint, data grant, ingress proof | Worker to replica over Unix socket | Renewed atomically; expired/withdrawn authority fails closed. |
| User sessions, idempotency, posts, notifications, conversations | Data owner + MariaDB | Single authoritative writer. |
| Public REST behavior | Java replica | No database authority. |
| TLS keys, gateway/data signing keys, worker tokens | Respective services | Not present in replicas or docs. |
| Application SQL credential | Data owner only | Installed on `enois_data01`; redacted here. |

## Invariants

1. Replicas never receive database credentials or a direct database route.
2. The data owner is the only SQL writer for `rede_dev`.
3. The gateway does not call the CP on the request path.
4. A worker being online is not the same as a replica being ready.
5. A legacy node approval or API key grants no trust in the new platform.
6. One capability has one authoritative owner; do not run old and new writers
   for the same data.
7. The buffered REST tunnel is not a streaming or bulk-media transport.

## Failure boundaries

| Failure | Current behavior |
| --- | --- |
| One assigned replica dies | CP selects the eligible spare; gateway routes only to ready tunnels. |
| Worker loses its agent | Replica becomes unready; protected calls fail closed at grant expiry/withdrawal. |
| CP02 fails | Controller ownership can move; existing signed authority lasts until expiry. No transparent worker-session failover. |
| Gateway fails | Public API is down; it is a single development owner. |
| Data owner fails | Replica reads/writes fail; no replica SQL fallback. |
| MariaDB fails | Data owner is unavailable; all integrated reads/writes fail. |
| Helper absent | No live task helper is deployed; ordinary REST is unaffected. |

## Live versus target

| Concern | Live now | J7 target |
| --- | --- | --- |
| Data owner | Java `DadosApplication` JAR | Native `enois-data` |
| Data host | `enois-wk01` (`172.16.3.83`) | `enois_data01` at the same address |
| Data protocol | Java Spring endpoints under `/internal/data/v1` | Kof Data Access with the same private route family |
| Schema ownership | Hibernate validate; Flyway disabled | Controlled native adapter/migration ownership |
| J6 leftovers | Legacy workers/replicas on CP hosts | Removed after cutover |
| Frontend binding | `0.0.0.0:3000` observed | Loopback origin |
| Docs | `v0.1.15` live, J7 doc says `v0.1.14` | Docs match the deployed release |
