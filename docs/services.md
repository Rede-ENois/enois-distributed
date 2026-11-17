# Control-plane system service

`enois-cp init` and `enois-cp join` require **root** on a Linux host running
systemd. They install a persistent service, enable it at boot, start it in the
background, and return after the CP completes admission. The service runs as
root in this implementation. Use an executable from a trusted build/release.

## One service supervises both processes

Each node has a unit named `enois-cp@<CP_NODE_ID>.service`, for example
`enois-cp@cp-01.service`. Systemd restarts the CP after exit. The CP supervises
its local etcd child and restarts it after failure. Both start at boot through
the enabled unit.

This preserves one owner for the database. Repeating setup for an active matching
node enables the existing unit without restarting it. Saved etcd data and
configuration are retained. An unrelated `etcd.service`, occupied etcd listener,
or conflicting operator-owned CP unit is never overwritten or imported. Choose
free endpoints or deliberately migrate that existing service first.

The unit waits for a readiness notification after learner promotion and CP
admission. A failed startup leaves the enabled unit and saved state available;
systemd retries every five seconds. Stopping the unit stops both processes,
including leftover processes in its control group.

## Install and join

From the source checkout, after building:

```sh
sudo env CP_NODE_ID=cp-01 ./scripts/enois-cp init
```

For an extracted release, use `./bin/enois-cp`. Specify advertised endpoints as
described in the [cluster guide](clusters.md) when other hosts must reach the CP.
Setup generates the shared token and downloads/verifies etcd unless `ETCD_BIN`
is supplied. Non-root invocation fails before node setup and requests `sudo`.

To join another CP, issue its scoped token separately with `register-cp`.

During approval, `CP_ENDPOINT` points to the **existing** CP; all three positional
URLs point to the **new** CP. The [registration address table](clusters.md#2-approve-another-cp)
shows each argument. Use those same new-node URLs in `join` below.

On the joining host, preserve the shared and scoped credentials through sudo:

```sh
export CP_ADMIN_TOKEN='<shared administrator token>'
export CP_JOIN_TOKEN='<CP-issued join token>'
sudo --preserve-env=CP_ADMIN_TOKEN,CP_JOIN_TOKEN env \
  CP_NODE_ID=cp-02 CP_ADVERTISE_ENDPOINT=http://10.0.0.12:50051 \
  ETCD_ENDPOINT=http://10.0.0.12:2379 ETCD_PEER_ENDPOINT=http://10.0.0.12:2380 \
  CP_SEED_ENDPOINT=http://10.0.0.11:50051 ./scripts/enois-cp join
```

The unit and environment file contain no admission secrets. The shared token
lives in private `admin.token`; the pending join token lives in private `node.pb`
and is cleared on activation.

## Installed files

| Location | Contents |
| --- | --- |
| `/var/lib/enois/<node-id>/` | Default private state: credentials, journal, etcd binaries/data/log |
| `/opt/enois/<node-id>/<content-hash>/` | Persistent executable, dependency, and Java runtime copy |
| `/etc/enois/<node-id>.env` | Private non-secret runtime settings and absolute state/binary paths |
| `/etc/systemd/system/enois-cp@<node-id>.service` | Managed systemd unit |

`CP_STATE_DIR` overrides the state path; relative paths become absolute at setup.
Service paths and existing parents must be root-owned and not writable by other
users; symlinked service/state paths are rejected. Keep state under `/var/lib`
or another trusted system location, rather than a user's home or `/tmp`.
Migrating an existing foreground node requires preserving its data in a trusted
directory and making the complete state tree root-owned before setup.
Stop the foreground node before migrating its state. An explicit `ETCD_BIN` for
the root-run service must also resolve to a protected, root-owned executable;
its checked absolute path is retained across boots.
Use `sudo` for the local CLI to read root-owned credentials. Its default lookup
finds `/var/lib/enois/<node-id>`; select another node with `CP_NODE_ID` or a custom
directory with `CP_STATE_DIR`.

The installed unit uses its copy under `/opt`, so removing the original download
folder or checkout does not remove the running application. Old application
copies are retained during upgrades. Persistent etcd data is separate.

## Operate, recover, and upgrade

```sh
sudo systemctl status enois-cp@cp-01.service
sudo journalctl -u enois-cp@cp-01.service -f
sudo systemctl restart enois-cp@cp-01.service
sudo systemctl stop enois-cp@cp-01.service
sudo systemctl disable --now enois-cp@cp-01.service
```

CP output goes to the journal; etcd output remains in `CP_STATE_DIR/etcd.log`.
Three voting etcd members are needed to tolerate one outage. On a whole-cluster
reboot, saved services start concurrently and retry until quorum/networking
recover. Admission state alone does not establish current endpoint health.

For an expired pending token or configuration correction, stop the unit, reissue
the same approval if needed, then rerun the original `init` or `join` with the
same state directory and corrected settings. Boot retries use saved credentials;
they do not invent replacement tokens or clusters. Operational settings and an
explicit `ETCD_BIN` are retained when omitted on a repeat setup. M3 settings
`CP_GATEWAY_ENDPOINT`, `CP_GATEWAY_KEY_FILE`, `CP_DATA_KEY_FILE`,
`CP_TUNNEL_TTL_MS`, `CP_CONTROLLER_LEASE_MS` and `CP_READINESS_GRACE_MS`
are also retained; only private key paths are saved, never their contents.
Use absolute protected key paths such as `/etc/enois/gateway.key` and `/etc/enois/data.key` and stop the
unit before changing these settings. See [application operations](applications.md).

For an application upgrade, stop the unit and rerun its original setup command
from the new release, selecting the existing state directory. This installs a
new application copy and updates the unit. Repeating setup while the unit is
active keeps its running application; stop it first to change code/settings.

## Foreground diagnostics and development

If an older generated unit reports `CLUSTER002: no saved node` immediately after
setup, check `systemctl show enois-cp@cp-01.service -p EnvironmentFiles`. A quoted
`EnvironmentFile="/etc/enois/cp-01.env"` directive is ignored by systemd, dropping
`CP_STATE_DIR`. Correct only that directive, then reload and restart:

```sh
sudo sed -i 's|^EnvironmentFile=.*|EnvironmentFile=/etc/enois/cp-01.env|' /etc/systemd/system/enois-cp@cp-01.service
sudo systemctl daemon-reload
sudo systemctl restart enois-cp@cp-01.service
```

This preserves the saved node identity, administrator token, and etcd database.
Use the corresponding node ID for another service. Updated setup commands
generate an unquoted absolute environment-file path.

The explicit `--foreground` option runs a managed node directly, without root or
unit installation. The isolated process tests use this mode:

```sh
CP_STATE_DIR=target/dev-cp ./scripts/enois-cp init --foreground
CP_STATE_DIR=target/dev-cp ./scripts/enois-cp start --foreground
```

`join --foreground` accepts the same approval and shared tokens. Stop an
installed service before running a diagnostic process for its state directory;
exclusive ownership is still enforced. Use sudo for root-owned service state.
The no-argument standalone external-etcd
mode continues in the foreground.

Validation uses `systemd-analyze verify`, an isolated manager fixture for setup,
boot enablement, readiness handoff, reuse and failure recovery, and real CP/etcd
process tests. Tests do not install host units or reboot the host. Unit lifecycle
follows upstream [systemd service](https://www.freedesktop.org/software/systemd/man/latest/systemd.service.html)
and [process termination](https://www.freedesktop.org/software/systemd/man/latest/systemd.kill.html)
semantics.
