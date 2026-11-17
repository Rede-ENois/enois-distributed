# Create and grow a control-plane cluster

Managed mode runs one `enois-cp` application and one local etcd member per machine.
The CP starts etcd, which creates its database and Raft data under the node's
state directory. CP topology and worker enrollment hashes are shared through etcd.

The existing `enois-cp` command with no arguments remains standalone mode, using
an externally managed etcd endpoint and a local worker enrollment file. The
cluster commands below are a separate, explicit lifecycle.

## Requirements and addresses

Use a [prebuilt release](releases.md) or build the project on each Linux machine, with `/proc` accessible to the service
user so it can verify its etcd process and listeners. Install GNU tar and allow
HTTPS access to the official etcd release hosts. `init` and `join` download etcd
**v3.6.5** for Linux AMD64 or ARM64, verify its pinned SHA-256, and install it under
`CP_STATE_DIR/bin/`. They configure and start etcd before exposing the CP API.
Run `init` and `join` as root on hosts running systemd. Both install and enable
a background service for the CP and its supervised local etcd; see the
[service guide](services.md) for boot behavior, files, logs, and recovery. Run
the commands on each host; SSH deployment is outside this workflow. For an offline/preinstalled
etcd v3.6 executable, supply `ETCD_BIN=/path/to/etcd` instead.

The examples use source launchers under `scripts/`. With a release archive, use
the corresponding executables under `bin/`; no build tools are needed there.

`init` generates a random 256-bit shared administrator token unless you supply
`CP_ADMIN_TOKEN` (32–1024 characters). It saves the token in
`CP_STATE_DIR/admin.token`, readable/writable only by its owner, and prints its
location without printing the secret. All CPs must use that same token; transfer
it securely to joining CP/administration hosts. A CP join token authorizes one particular
node ID and its three advertised endpoints; worker tokens cannot authorize CPs.
An administrator still issues the token separately before a new node can join.

Each machine needs reachable addresses for:

| Endpoint | Default port | Used by |
| --- | --- | --- |
| CP public API | 50051 | Administrators, workers, and other CPs |
| etcd client API | 2379 | Trusted CP nodes |
| etcd peer traffic | 2380 | etcd members communicating with each other |
| CP API backend | 50052 | Local CP balancer; restrict access to trusted/local infrastructure |

Managed mode currently uses HTTP/plaintext on the private development network.
It does not provision certificates or etcd authentication. Advertised addresses
must identify a reachable host, rather than `0.0.0.0`. Listening addresses may use
wildcards, with the same ports as their advertised addresses. Nodes on one host
need distinct API, client, and peer ports; `CP_BACKEND_PORT=0` can choose a free
backend port. The CP public port must be fixed and match its advertised URL.

## 1. Create the first node

For example, on `10.0.0.11`:

```sh
sudo env CP_NODE_ID=cp-01 CP_STATE_DIR=/srv/enois/cp-01 \
  CP_ADVERTISE_ENDPOINT=http://10.0.0.11:50051 \
  ETCD_ENDPOINT=http://10.0.0.11:2379 ETCD_PEER_ENDPOINT=http://10.0.0.11:2380 \
  ./scripts/enois-cp init
```

Choose a persistent directory for this root-run service. `init` writes an
exclusive local node journal, starts a fresh single-member etcd database, records
a unique cluster identity, and starts the CP API. It prints `ACTIVE` when the CP
has joined its own cluster successfully, then returns with both processes
running in the background. The unit starts them again at boot.

Running `init` again with the same saved bootstrap node resumes that node. It
does not erase or replace its database. Unmanaged existing etcd data and conflicting
node configuration are rejected. Occupied etcd listeners are rejected before
launch, and readiness checks verify that the local listeners belong to the owned
etcd process. Use `systemctl restart` for later service restarts.

## 2. Approve another CP

There are **two different machines** in this command: the existing CP that
issues the token, and the new CP you want to add. In this example, `cp-01` is
already running at `10.0.0.11`; `cp-02` will run at `10.0.0.12`. Replace these
example IPs with your machines' reachable addresses.

| Setting or argument | Whose address/identity? | Example |
| --- | --- | --- |
| `CP_ENDPOINT` | **Existing** CP that issues the token | `http://10.0.0.11:50051` |
| `CP_STATE_DIR` | Local credential source for the administrator; here, cp-01's saved token | `/srv/enois/cp-01` |
| `NEW_NODE_ID` | **New** CP's unique node ID | `cp-02` |
| `NEW_CP_API_URL` | **New** CP's advertised API | `http://10.0.0.12:50051` |
| `NEW_ETCD_CLIENT_URL` | **New** CP's advertised etcd client listener | `http://10.0.0.12:2379` |
| `NEW_ETCD_PEER_URL` | **New** CP's advertised etcd peer listener | `http://10.0.0.12:2380` |

On the first CP host, issue the approval using its saved administrator token:

```sh
EXISTING_CP_IP=10.0.0.11
NEW_CP_IP=10.0.0.12
sudo env CP_STATE_DIR=/srv/enois/cp-01 CP_ENDPOINT="http://${EXISTING_CP_IP}:50051" \
  ./scripts/enoisctl register-cp cp-02 \
  "http://${NEW_CP_IP}:50051" "http://${NEW_CP_IP}:2379" "http://${NEW_CP_IP}:2380"
```

The positional URLs are the new node's **CP API**, **etcd client**, and **etcd peer**
endpoints, in that order. The command returns only the CP join token on stdout.
Approval records the intended identity and endpoint bindings; it does not add an
etcd member or change quorum yet. Tokens expire after 24 hours by default.

All three positional URLs describe **cp-02** and must match its later `join`
configuration. The command contacts **cp-01**, returns a token, and leaves you to
run `join` on cp-02. Different hosts can use the same standard ports. Multiple
nodes on one host need free, distinct listener ports.

Running `register-cp` from the new host does not automatically select that host's
IP. The explicit URLs still decide the registered addresses. `CP_STATE_DIR`
only selects a local administrator credential; it does not choose the new host.

For a separate administration host, supply the shared secret as `CP_ADMIN_TOKEN`.
The CLI prefers an explicit token; otherwise it reads the selected node's
`admin.token` (default service state directory: `/var/lib/enois/cp-01`, read with sudo). Keep this shared
administrator token separate from the node-specific token returned by approval.

Reissuing approval for the same pending node and endpoints rotates its token
while preserving the join operation. An already active node cannot be approved
again, and pending endpoint bindings cannot be changed by retrying approval.

### Understand registration errors

If a new node uses cp-01's API URL, the error identifies the request and owner:

```text
Cannot register CP 'cp-02': CP API endpoint 'http://10.0.0.11:50051' is already assigned to CP 'cp-01' as CP API.
```

The CLI also lists the issuing CP and all three new-node URLs you submitted.
Correct the new-node URLs, keeping `CP_ENDPOINT` pointed at the existing issuer.
Changing the machine where you run the command does not correct those arguments.

Inspect active nodes **and pending reservations** with the same credential and
issuer:

```sh
sudo env CP_STATE_DIR=/srv/enois/cp-01 CP_ENDPOINT=http://10.0.0.11:50051 \
  ./scripts/enoisctl cp-nodes
./scripts/enoisctl register-cp --help
```

A pending node already reserves its URLs. To refresh that node's token, use the
same node ID and the exact saved URLs; a mismatch error prints the reserved
tuple. An already active node should be restarted from its saved state. To add
a different CP, choose its own node ID and reachable listeners. Rejected
approvals do not change cluster membership.

Detailed ownership errors are returned by the issuing CP, so they require an
updated CP service. The updated CLI's request summary and `--help` also work
when an older CP returns only its generic conflict message.

## 3. Join from the new machine

On `10.0.0.12`, use the returned CP token and the same cluster administrator secret:

```sh
export CP_ADMIN_TOKEN='<same-administrator-secret>'
export CP_JOIN_TOKEN='<CP-issued-join-token>'
sudo --preserve-env=CP_ADMIN_TOKEN,CP_JOIN_TOKEN env \
  CP_NODE_ID=cp-02 CP_STATE_DIR=/srv/enois/cp-02 \
  CP_ADVERTISE_ENDPOINT=http://10.0.0.12:50051 \
  ETCD_ENDPOINT=http://10.0.0.12:2379 ETCD_PEER_ENDPOINT=http://10.0.0.12:2380 \
  CP_SEED_ENDPOINT=http://10.0.0.11:50051 \
  ./scripts/enois-cp join
```

The shared administrator token is saved privately on this host too. Download,
checksum, platform, or executable-version failures stop before adding an etcd
learner. After installation, the join proceeds through durable phases:

| Phase | What has happened |
| --- | --- |
| `APPROVED` | The administrator issued a token bound to the node and endpoints. |
| `ADDING` | The coordinator saved the join intent in etcd before requesting membership changes. |
| `LEARNER` | etcd assigned a non-voting member; the new host starts it and catches up. |
| `ETCD_READY` | The approved CP API is listening and etcd has accepted promotion to a voter. |
| `ACTIVE` | The new CP completed admission; the pending join marker and token are cleared. |

`PrepareJoin` reuses an already assigned member after a lost response or retry.
The CP binds both of its API listeners before promotion. An already committed
promotion is reconciled from actual voter/member identity if the seed response
is lost; recovery can advance directly from `LEARNER` to `ACTIVE`. The coordinator checks
the approved etcd member/cluster identity and CP node ID; etcd itself decides
whether the learner has caught up enough to be promoted. Joins are serialized
through an etcd revision comparison and a durable pending-operation marker.

This follows [etcd's learner reconfiguration process](https://etcd.io/docs/v3.6/op-guide/runtime-configuration/).
Adding a learner leaves the voting quorum unchanged until promotion. A cluster
with two voters requires both to remain available; use three voters to tolerate
one member failure. Keep etcd's strict reconfiguration checks enabled.

Repeat approval and join for `cp-03`, for example at `10.0.0.13`. Approval can be
issued through any active CP in the cluster. For seed failover during a pending
join, set `CP_SEED_ENDPOINTS` to a comma-separated list of active CP API URLs.

## Inspect the cluster and approve workers

```sh
sudo env CP_STATE_DIR=/srv/enois/cp-02 CP_ENDPOINT=http://10.0.0.12:50051 \
  ./scripts/enoisctl cp-nodes
```

This returns the cluster identity, pending join ID, registered CPs, their etcd
member IDs, endpoints, and admission phases. Token hashes and administrator
fingerprints are omitted. `ACTIVE` records completed admission, rather than a
continuous process-health check. Use the CP diagnostic health API and etcd's
endpoint health/status commands to inspect current availability.

Worker approval still uses `enoisctl register NODE_ID`. In managed mode, hashes
and expiry live in etcd, so a token issued by one CP can be validated by another.
See the [worker guide](workers.md). Worker sessions and heartbeat reports are
still local to the CP serving that agent: pin each worker to one CP endpoint and
inspect it there. Global worker-session ownership and transparent worker failover
are subsequent work; a cluster of managed CPs does not yet provide those guarantees.
M2 application assignments are also local to their CP. Pin deployment commands
and their workers to one CP; see [application operations](applications.md).

## Restart and recover interrupted operations

An installed node starts at boot. Restart it through systemd; the token and
verified local etcd installation are reused:

```sh
sudo systemctl restart enois-cp@cp-02.service
```

The journal retains node identity, endpoints, assigned member ID, cluster IDs,
and the pending join plan. It has owner-only permissions and is replaced
atomically. A pending raw join token is private and is erased after activation.
A completed node restarts from its own data without a new admission token.
For interrupted setup, stop the service and rerun its original `init` or `join`
with the same state directory. A direct diagnostic process uses
`start --foreground`; stop the installed service first.
Preserve `admin.token`, `node.pb`, and the `etcd/` directory; etcd owns its WAL and
database. An external binary's absolute `ETCD_BIN` path is retained in service configuration.
Existing nodes created before automatic credentials require their original
`CP_ADMIN_TOKEN` once to create `admin.token`. An initialized node with a missing
credential never generates a replacement silently; restore it or supply the
original secret. An explicit token that differs from the saved file is rejected.

- **Failure after adding a learner:** fix the executable, network, or local
  startup problem and restart its service. The original member ID is reused. The voting
  cluster remains usable while that unstarted learner is pending.
- **Download or installation failure:** correct connectivity, disk space, or GNU
  tar, then repeat setup; incomplete downloads are discarded. Installed executables
  are checked for corruption on restart. To reinstall a damaged bundle, stop the
  CP and remove only its versioned `bin/etcd-v3.6.5-<platform>` directory, then
  restart the service. Preserve the separate `etcd/` data directory.
- **An expired or replaced pending token:** reissue `register-cp` for the same ID
  and endpoints, stop the service, then repeat `join` with the new `CP_JOIN_TOKEN`.
- **A different join is pending:** the new join waits and eventually times out.
  Resume the earlier operation first. Pending operations do not expire and
  silently discard membership; automatic abandonment/removal is not implemented.
- **The CP is killed abruptly:** systemd cleans up its service processes and
  restarts the CP using saved state. In foreground mode, surviving owned etcd
  orphans are adopted on resume. Unrelated processes are never killed.
- **etcd exits after activation:** the running CP attempts to restart its local
  etcd using the existing journal and data. Check the node's `etcd.log` if retries
  fail. Normal CP shutdown stops its owned etcd child.
- **Missing initialized data, identity conflicts, or a second local owner:**
  startup fails closed. Restore the correct data/configuration; no command wipes
  the directory or uses `--force-new-cluster` to bypass recovery.
- **Restarting a whole cluster:** start enough saved nodes concurrently to restore
  quorum. Do not wait for one isolated voter to report Active before starting the
  others. Loss of voting quorum or member replacement needs deliberate etcd
  operator recovery; this feature does not invent a new cluster from surviving data.

An incomplete command leaves saved state for service recovery or foreground diagnosis. Member
removal and automatic rollback of abandoned joins are outside this batch. Avoid
manual etcd membership changes while a managed join is pending.

## Configuration

| Variable | Default | Purpose |
| --- | --- | --- |
| `CP_NODE_ID` | `cp-01` | Stable node identity; saved on first setup |
| `CP_STATE_DIR` | `/var/lib/enois/<CP_NODE_ID>` for services | Private token, journal, lock, etcd binaries/data/log; foreground defaults to `var/enois-cp/<CP_NODE_ID>` |
| `CP_ADVERTISE_ENDPOINT` | `http://127.0.0.1:<CP_PORT>` | Reachable CP API URL; must match `CP_PORT` |
| `CP_PORT` / `CP_BACKEND_PORT` | `50051` / `50052` | Public and backend listener ports; backend may be 0 |
| `ETCD_ENDPOINT` | `http://127.0.0.1:2379` | This node's advertised etcd client URL |
| `ETCD_PEER_ENDPOINT` | `http://127.0.0.1:2380` | This node's advertised etcd peer URL |
| `ETCD_LISTEN_CLIENT_ENDPOINT` | `ETCD_ENDPOINT` | Local bind URL, same port as advertisement |
| `ETCD_LISTEN_PEER_ENDPOINT` | `ETCD_PEER_ENDPOINT` | Local peer bind URL, same port as advertisement |
| `ETCD_BIN` | verified node-local v3.6.5 download | Optional preinstalled v3.6 executable path/name; bypasses download |
| `CP_SEED_ENDPOINT` | required for first join | An active managed CP API URL |
| `CP_SEED_ENDPOINTS` | overrides the single seed | Comma-separated seed API URLs; retries transport failures across seeds |
| `CP_JOIN_TOKEN` | required for first join | CP-issued token bound to the pending node and endpoints |
| `CP_JOIN_TIMEOUT_MS` | `180000` | Deadline per join/readiness phase, 1000–3600000 ms |
| `CP_ADMIN_TOKEN` | generated on init; saved token on restart | Shared secret required on first join; optional explicit init credential |
| `CP_TOKEN_TTL_MS` | `86400000` | Lifetime for newly issued CP and worker approvals |

Identity and listener settings in an existing journal are authoritative. Explicit
conflicting overrides are rejected. Administrator secret rotation across a
managed cluster is not implemented; preserve the saved credential across restarts.
`CP_ENROLLMENT_FILE` is used only in standalone mode. Managed worker enrollment
and CP membership require a healthy etcd quorum, while existing local worker
sessions can keep reporting during an etcd outage.

## Validation

```sh
./scripts/test.sh
ETCD_BIN=/path/to/etcd ETCDCTL_BIN=/path/to/etcdctl ./scripts/test-cluster.sh
# Also exercise real downloads on every managed node (requires network access):
CP_TEST_AUTO_INSTALL=1 ETCD_BIN=/path/to/etcd ETCDCTL_BIN=/path/to/etcdctl ./scripts/test-cluster.sh
```

The suite tests private generated credentials, download/checksum failure,
installation reuse, and executable corruption with local HTTP fixtures. The
process test creates an isolated three-CP/three-etcd cluster and verifies
generated token reuse, administrative and token scope, interrupted learner startup, serialized joins,
seed failover, pending-token refresh, cross-CP worker enrollment, recovery after
promotion commits before its checkpoint or response, orphan adoption, one-member
outage, private journal cleanup, and refusal to adopt unrelated etcd listeners or
recreate missing initialized data. Logs remain under `target/cluster-smoke.*`.
The [standalone smoke test](../scripts/test-etcd.sh) continues to cover external
etcd, worker token enrollment, recovery, and shutdown.

The pinned artifacts and SHA-256 values come from the
[official v3.6.5 release](https://github.com/etcd-io/etcd/releases/tag/v3.6.5).
Downloads try GitHub and then the official Google Storage mirror. Setup uses the
configured advertised/listening URLs and strict reconfiguration checks; it does
not modify firewalls or global `PATH`. Init/join install the CP systemd service;
the explicit foreground mode leaves system services untouched.
