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
covers the first part: approving workers and keeping track of their connection
to the control plane.

## What works today

The network foundation (**M0**) and worker membership milestone (**M1**) are
implemented. You can start a control plane, approve a worker ID, issue its token,
and watch the agent join, report its health, disconnect, and reconnect.

| Executable | What it does |
| --- | --- |
| `enois-cp` | Runs the control plane: worker enrollment, membership, health reports, and etcd connectivity checks. |
| `enois-worker` | Runs a worker agent that connects to the CP, presents its token, sends heartbeats, and reconnects after network failures. |
| `enoisctl` | Lets an administrator approve worker IDs and inspect node state and diagnostic health. |

Workers initiate the connection; they need no inbound listener. A stopped worker
becomes `OFFLINE` after the heartbeat timeout, five seconds by default. Enrollment
hashes persist on the CP, while live sessions stay in memory, so approved agents
with valid tokens can rejoin after a CP restart.

This is a **development implementation for trusted networks**. It runs one CP,
uses plaintext listeners, and leaves inspection endpoints open to that network.
Application deployment, request routing, node certificates, immediate revocation,
and high availability are still ahead. An `ONLINE` worker currently means its
agent is in contact; it does not mean an application backend is running.

## Try it locally

You need Linux, Bash, the official **Kof 0.7.0 JVM distribution**, **Maven 3.9+**,
and **JDK 21+** for Maven. The launchers use Kof's embedded JDK when available.
OpenSSL is required for the test suite.

Run the commands from the repository root. Use separate terminals for the CP
and worker, since both run in the foreground.

### 1. Build the applications

```sh
./scripts/build.sh
```

If your tools are outside `PATH`, set `KOF` and `MVN` to their executable paths.
`KOF_ROOT` can point runtime discovery to a nonstandard Kof installation. The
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

## Where the project goes next

| Milestone | Outcome | Status |
| --- | --- | --- |
| M0 — Network foundation | gRPC client, server, load balancing, and etcd connectivity. | Implemented |
| M1 — Workers can join | Operator approval, token-gated registration, health reports, and reconnects. | Implemented |
| M2 — An application works end to end | Two workers serve a backend through a gateway and a trusted Data Access API. | Planned |
| M3 — The platform recovers | Readiness-based routing, durable desired state, reconciliation, and replica recovery. | Planned |
| M4 — Controlled external contributors | Node identity, authorization, revocation, isolation, HA, and operational visibility. | Planned |

The [implementation plan](docs/planning/plan.md) defines the acceptance criteria
for each milestone. The [backlog](docs/planning/backlog.md) tracks the work behind
them.

## Working on the project

Executable entry points live in `apps/enois-cp`, `apps/enois-worker`, and
`apps/enoisctl`. Shared Kof code lives in `src`: the gRPC engine under
`engine/grpc`, membership under `internal/control/registry`, and the agent under
`internal/worker`. ID/text validation shared by the CP and worker lives in
`internal/control/NodeValidation.kf`. Small Java helpers under `src/interop` handle
interoperability, protobuf codecs, and credential storage. Wire schemas live in
`proto`, and tests in `tests`.

Run the complete suite with:

```sh
./scripts/test.sh
```

It covers gRPC interoperability and TLS, enrollment and credential rejection,
session expiry, partitions, reconnects, CP restart, and etcd polling. The current
suite has 35 tests. For a separate-process check against real etcd, install etcd
v3 and Python 3, build, then run:

```sh
ETCD_BIN=/path/to/etcd ETCDCTL_BIN=/path/to/etcdctl ./scripts/test-etcd.sh
```

Read [AGENTS.md](AGENTS.md) for the Kof conventions and compiler constraints used
here. When contributing, keep the implementation, its tests, and both README
versions in sync, and use the milestone plan to guide scope.

## Read more

| Document | Start here when you want to… |
| --- | --- |
| [Original vision](docs/ideation/distributed_system.md) · Portuguese | Understand the cooperative network, trust principles, and long-term goals. |
| [System design](docs/system/system_design.md) | Understand component boundaries, sessions, enrollment, data ownership, and coordination. |
| [Control-plane guide](docs/control-plane.md) | Configure the CP, set up etcd, and use its diagnostic API. |
| [Worker guide](docs/workers.md) | Approve a worker, issue a token, run its agent, and troubleshoot reconnects. |
| [gRPC engine](docs/engine/README.md) | Work with transport APIs, credentials, balancing, and interoperability limits. |
| [Implementation plan](docs/planning/plan.md) | Follow the delivery milestones and their success criteria. |
| [Backlog](docs/planning/backlog.md) | Find the next implementation tasks. |
