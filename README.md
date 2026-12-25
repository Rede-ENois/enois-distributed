# É Nóis Distributed

English | [Português (Brasil)](README.pt-BR.md)

É Nóis Distributed is a project to help Énóis grow through computing resources
shared by people and organizations it explicitly authorizes. A contributor could
offer a VPS or a physical server. Énóis could add machines from its own
infrastructure when demand rises. Together, those machines would provide more
capacity and help the platform recover from failures.

The goal is a cooperative network where each participant has a clear role and
limited permissions. Contributing a server should help sustain the platform while
sensitive data and administrative decisions remain under trusted control.

This repository builds that infrastructure in **Kof on the JVM**, starting with
the communication and worker membership needed to connect those machines.
The [original vision](docs/ideation/distributed_system.md), written in Portuguese,
explains the wider ambition.

## What we are building toward

The network should eventually distribute application requests, background jobs,
content delivery, and other approved workloads according to available capacity.
Local machines should be able to absorb traffic spikes, and nodes in other
locations should help reduce dependence on one server, provider, or region.

A few principles guide that work:

- **Participation requires approval.** Every node needs an explicit authorization
  and a defined scope of work. Contributing compute does not grant administrative
  authority.
- **Data stays under trusted control.** The application database remains
  authoritative, and workers should use narrowly scoped APIs rather than receive
  database credentials.
- **Failures need boundaries.** A disconnected or compromised node should not
  take down the rest of the network or gain additional privileges.
- **Recovery must be observable and tested.** Health reports, reconciliation,
  operational visibility, and failure tests are part of the design.

These are goals for the platform as it develops. The current implementation
covers worker admission and an end-to-end application path: two joined workers
can serve the same backend through a gateway and trusted data service.

## What works today

The network foundation (**M0**) and worker membership milestone (**M1**) are
implemented, together with **M2** and **M3**: trusted replica recovery and bounded delegated jobs. You can
start a control plane, approve a worker ID, issue its token,
and watch the agent join, report its health, disconnect, and reconnect. Managed
CP/etcd cluster bootstrap and token-approved CP joins are also available; see the
[cluster guide](docs/clusters.md).

Managed `init` generates and saves the shared CP administrator token. `init` and
`join` download and verify etcd automatically on Linux AMD64/ARM64; provide
`ETCD_BIN` to use an existing v3.6 installation. Setup needs GNU tar and HTTPS
access to the release hosts. Default `init`/`join` require root and systemd,
install a background service, and enable both CP and its supervised etcd at boot.
See the [service guide](docs/services.md) for operation and foreground diagnostics.

| Executable | What it does |
| --- | --- |
| `enois-cp` | Runs the control plane; can create, join, and restart a managed CP/etcd node, or use an external etcd in standalone mode. |
| `enois-worker` | Runs a worker agent that connects to the CP, presents its token, sends heartbeats, and reconnects after network failures. |
| `enoisctl` | Approves nodes, inspects membership, and deploys/inspects/removes application assignments. |
| `enois-gateway` | Exposes HTTP APIs and routes requests through ready, worker-initiated tunnels. |
| `enois-data` | Owns authenticated record/job APIs, durable storage and verified media publication. |
| `enois-example-data` | Retains the legacy M2 key/value fixture. |

Workers initiate the connection; they need no inbound listener. A stopped worker
becomes `OFFLINE` after the heartbeat timeout, five seconds by default. Enrollment
hashes persist in the standalone CP file or in shared etcd for managed clusters.
Live worker sessions remain local to their connected CP, so approved agents with
valid tokens can rejoin that CP after it restarts.

This is a **development implementation for trusted networks**. Managed clusters
coordinate CP admission through etcd, while worker session ownership and automatic
failover between CPs remain future work. The launchers use plaintext listeners;
worker inspection is open to that network. Application deployment and routing
use one leased CP controller and expiring credentials. Desired state now survives
CP restart; node certificates, full HA and immediate revocation remain ahead. An `ONLINE` worker
currently means its agent is in contact; it does not mean an application backend
is running.

## Try it locally

For a prebuilt application with its own Java runtime, use the
[executable release guide](docs/releases.md). Updates to `main` publish versioned
Linux x86_64 archives containing all six executables and their Java runtime.

You need Linux, Bash, the official **Kof 0.8.0 JVM distribution**, **Maven 3.9+**,
and **JDK 21+** for Maven to build from source. Built applications include their own Java runtime.
OpenSSL, ripgrep (`rg`), and the systemd analysis tools are required for the test suite.

The walkthrough below uses standalone mode. To create an etcd database together
with the first CP and add more CP/etcd nodes, follow [Create and grow a cluster](docs/clusters.md).

Run the commands from the repository root. This standalone walkthrough runs the
CP and worker in the foreground, so use separate terminals.

### 1. Build the applications

```sh
./scripts/build.sh
```

If your tools are outside `PATH`, set `KOF` and `MVN` to their executable paths.
`KOF_ROOT` points the build to a nonstandard Kof installation. Execution uses the
compiled distribution under `target/enois/` and never builds automatically. The
[build guide](docs/control-plane.md#build) has the details.

### 2. Start the control plane

Choose an administrator secret of at least 32 characters and keep it on your
CP/administration machine. Replace the placeholder below:

```sh
export CP_ADMIN_TOKEN='<administrator-secret-with-at-least-32-characters>'
./scripts/enois-cp
```

The default public port is `50051`. You can try worker membership without etcd;
the CP will log failed etcd polls, but enrollment and heartbeats continue to work.
`enoisctl health` measures those etcd checks and will report unhealthy until they
succeed. To run them too, follow the [etcd setup guide](docs/control-plane.md#start-etcd-and-the-control-plane).

### 3. Approve a worker before starting it

In an administration terminal, set the **same** administrator secret used by the
CP, then register the worker ID:

```sh
export CP_ADMIN_TOKEN='<same-administrator-secret-as-the-cp>'
./scripts/enoisctl register worker-01
```

The CP returns a worker token. Keep that value for the next step. Approval alone
does not make the worker appear Online.

### 4. Start the worker with its token

In a worker terminal, replace the token placeholder with the returned value:

```sh
CP_ENDPOINT=http://127.0.0.1:50051 \
  WORKER_NODE_ID=worker-01 WORKER_TOKEN='<worker-token-issued-by-the-cp>' \
  ./scripts/enois-worker
```

For another machine, build there too and replace `127.0.0.1` with the CP's
reachable address. Give each worker its own ID and token. The worker needs
`WORKER_TOKEN`; keep `CP_ADMIN_TOKEN` on the administration machine.

Tokens are tied to their worker ID and expire after 24 hours by default.
Reissuing a token replaces the previous one for future registrations. Expiry or
replacement does not end an existing session. The [worker guide](docs/workers.md)
explains token storage, configuration, reconnects, and current security limits.

### 5. Inspect the worker

Back in the administration terminal:

```sh
./scripts/enoisctl nodes
./scripts/enoisctl node worker-01
```

Stop the worker, wait about five seconds, and inspect it again to see `OFFLINE`.
Restart it with its valid token to see it rejoin. Preserve the CP's enrollment
file, `var/enois-cp/workers.properties` by default, across CP restarts.

## Run trusted replicas and helper workers

The [application walkthrough](docs/applications.md) starts `enois-gateway`,
`enois-data`, and a CP connected to etcd. Grant backend roles separately from
worker enrollment, then deploy two replicas from a pool with a spare:

```sh
./scripts/enoisctl deploy demo 1.0.0 replica-a,replica-b,replica-c 2 data-01
./scripts/enoisctl deployments
curl http://127.0.0.1:8080/apps/demo/version
```

A lost replica is replaced from eligible spare capacity. Deployment intent, roles
and discovery survive CP restart. Signed grants keep the request path independent
of synchronous CP calls, with a bounded expiry during an outage.

Trusted helpers claim versioned text/media jobs directly from the data service.
Record changes and job intent commit together; attempt leases, result validation
and deduplication protect authoritative publication. The data service also provides
an authenticated media range endpoint. Replicas and helpers receive no database
credentials or direct database access.

These are generic fixtures. Next comes the real Java backend/frontend integration,
with persistence adapted to Data Access APIs. External community execution remains
gated on M4's identity, isolation and authorization work. The data adapter and
gateway each have one owner; this is still a trusted development deployment.

The data service belongs to the trusted data plane and runs as its own
`enois-data` node. M4 will add authenticated CP registration for these nodes and
support multiple data nodes with one authoritative writer per database group.
M3 currently records an approved endpoint; the data process does not yet join or
heartbeat to the CP. See the [data-node design](docs/system/data_plane.md#dedicated-data-nodes-and-database-authority-m4).

## Where the project goes next

| Milestone | Outcome | Status |
| --- | --- | --- |
| M0 — Network foundation | gRPC client, server, load balancing, and etcd connectivity. | Implemented |
| M1 — Workers can join | Operator approval, token-gated registration, health reports, and reconnects. | Implemented |
| M2 — An application works end to end | Two workers serve a generic versioned backend through a gateway and shared persistent Data Access API. | Implemented |
| M3 — Recovery and delegated execution | Durable role placement, replica recovery and bounded media/task delegation. | Implemented with generic fixtures |
| Java backend integration — between M3 and M4 | Validate the real frontend, trusted Java replicas, posts/media and one delegated operation. | Planned |
| M4 — Controlled external contributors | Node identity, registered data-node groups with one fenced database authority, authorization, isolation, HA, and operations. | Planned |

Managed CP/etcd bootstrap is delivered as a foundation for the later recovery
and HA milestones; it does not complete global worker-session failover or gateway HA.

The [implementation plan](docs/planning/plan.md) defines the acceptance criteria
for each milestone. The [backlog](docs/planning/backlog.md) tracks the work behind
them.

## Working on the project

Executable entry points live in `apps/enois-cp`, `apps/enois-worker`,
`apps/enoisctl`, `apps/enois-gateway`, `apps/enois-data`, and `apps/enois-example-data`.
Shared Kof code lives in `src`: the gRPC engine under
`engine/grpc`, membership under `internal/control/registry`, and the agent under
`internal/worker`. ID/text validation shared by the CP and worker lives in
`internal/control/NodeValidation.kf`. Managed node lifecycle and join policy live in
`internal/control/coordinator`. Small Java helpers under `src/interop` handle
interoperability, protobuf codecs, credential storage, HTTP I/O and the replaceable
backend/store examples. Application assignments live in `internal/application`.
Gateway routing, sessions, request queues and lifecycle are Kof in `internal/gateway`;
its thin Java adapters live in `src/interop/internal/gateway`. The
[gateway guide](docs/gateway.md) traces a frontend request to the worker-local
backend. Data authorization and job policy are Kof in `internal/data_access`, with
storage interfaces/adapters in `src/interop/internal/state`. Wire schemas live in `proto`, and tests in `tests`.

Run the complete suite with:

```sh
./scripts/test.sh
```

It covers gRPC interoperability and TLS, enrollment and credential rejection,
session expiry, partitions, reconnects, CP restart, and etcd polling. The current
suite runs M3 process acceptance with real etcd, two active replicas plus a spare,
a helper, durable jobs/media, restart recovery and overload. Python 3 is required.
Set `ETCD_BIN` or let the test download and verify pinned etcd into `target/`. For separate-process
checks against real etcd, install etcd v3.6, build, then run:

```sh
ETCD_BIN=/path/to/etcd ETCDCTL_BIN=/path/to/etcdctl ./scripts/test-etcd.sh
# Three managed CP/etcd nodes, interrupted joins, lost replies, and member failure:
ETCD_BIN=/path/to/etcd ETCDCTL_BIN=/path/to/etcdctl ./scripts/test-cluster.sh
```

Read [AGENTS.md](AGENTS.md) for the Kof conventions and compiler constraints used
here. When contributing, keep the implementation, its tests, and both README
versions in sync, and use the milestone plan to guide scope.

## Read more

| Document | Start here when you want to… |
| --- | --- |
| [Original vision](docs/ideation/distributed_system.md) · Portuguese | Understand the cooperative network, trust principles, and long-term goals. |
| [System design](docs/system/system_design.md) | Understand component boundaries, sessions, enrollment, data ownership, and coordination. |
| [Cluster guide](docs/clusters.md) | Create a cluster, approve CP nodes, resume joins, and restart managed etcd. |
| [System services](docs/services.md) | Install CP/etcd supervision as root, enable boot startup, inspect logs, and upgrade. |
| [Executable releases](docs/releases.md) | Download and run applications, build packages, and understand automatic versions. |
| [Control-plane guide](docs/control-plane.md) | Configure the CP, set up etcd, and use its diagnostic API. |
| [Gateway guide](docs/gateway.md) | Trace HTTP requests through outbound worker tunnels and understand Kof policy versus Java interop. |
| [Application guide](docs/applications.md) | Grant roles, deploy replicas, run delegated jobs/media and test recovery. |
| [Worker guide](docs/workers.md) | Approve a worker, issue a token, run its agent, and troubleshoot reconnects. |
| [gRPC engine](docs/engine/README.md) | Work with transport APIs, credentials, balancing, and interoperability limits. |
| [Implementation plan](docs/planning/plan.md) | Follow the delivery milestones and their success criteria. |
| [Backlog](docs/planning/backlog.md) | Find the next implementation tasks. |

## License

GPL-3.0. The software is provided **"as is"**, with no warranty and no liability of the maintainers
for how third parties use it — see [`DISCLAIMER.md`](DISCLAIMER.md).
