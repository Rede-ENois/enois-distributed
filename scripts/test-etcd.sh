#!/usr/bin/env bash
# Optional end-to-end test against a real etcd v3 binary; no Docker required.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."
etcd_bin=${ETCD_BIN:-$(command -v etcd || true)}
etcdctl_bin=${ETCDCTL_BIN:-$(command -v etcdctl || true)}
if [[ -z "$etcdctl_bin" && -n "$etcd_bin" ]]; then etcdctl_bin="$(dirname "$etcd_bin")/etcdctl"; fi
if [[ ! -x "$etcd_bin" || ! -x "$etcdctl_bin" ]]; then
    printf 'Set ETCD_BIN and ETCDCTL_BIN to etcd v3 executables. Build first with scripts/build.sh.\n' >&2
    exit 1
fi
mkdir -p target
test_dir=$(mktemp -d "$PWD/target/etcd-smoke.XXXXXX")
etcd_pid=
cp_pid=
worker_pid=
cp_admin_token=$(openssl rand -hex 32)
worker_token=
cleanup() {
    if [[ -n "$worker_pid" ]]; then kill "$worker_pid" 2>/dev/null || true; wait "$worker_pid" 2>/dev/null || true; fi
    if [[ -n "$cp_pid" ]]; then kill "$cp_pid" 2>/dev/null || true; wait "$cp_pid" 2>/dev/null || true; fi
    if [[ -n "$etcd_pid" ]]; then kill "$etcd_pid" 2>/dev/null || true; wait "$etcd_pid" 2>/dev/null || true; fi
}
trap cleanup EXIT
read -r etcd_port peer_port api_port backend_port < <(python3 - <<'PY'
import socket
sockets = [socket.socket() for _ in range(4)]
for sock in sockets:
    sock.bind(('127.0.0.1', 0))
print(*(sock.getsockname()[1] for sock in sockets))
for sock in sockets:
    sock.close()
PY
)
export ETCD_ENDPOINT="http://127.0.0.1:$etcd_port"
export CP_ENDPOINT="http://127.0.0.1:$api_port"
export ETCDCTL_ENDPOINTS="$ETCD_ENDPOINT"
start_etcd() {
    "$etcd_bin" --name smoke --data-dir "$test_dir/data" \
        --listen-client-urls "$ETCD_ENDPOINT" --advertise-client-urls "$ETCD_ENDPOINT" \
        --listen-peer-urls "http://127.0.0.1:$peer_port" \
        --initial-advertise-peer-urls "http://127.0.0.1:$peer_port" \
        --initial-cluster "smoke=http://127.0.0.1:$peer_port" >>"$test_dir/etcd.log" 2>&1 &
    etcd_pid=$!
    for ((attempt=0; attempt<60; attempt++)); do
        if "$etcdctl_bin" --command-timeout=1s endpoint health >"$test_dir/etcd-health.log" 2>&1; then return; fi
        sleep 0.1
    done
    printf 'etcd did not start; see %s\n' "$test_dir" >&2
    return 1
}
await_value() {
    local expected=$1
    for ((attempt=0; attempt<80; attempt++)); do
        if ! kill -0 "$cp_pid" 2>/dev/null; then
            cat "$test_dir/control-plane.log" >&2
            return 1
        fi
        if ./scripts/enoisctl health >"$test_dir/health.log" 2>&1 && \
            rg -q "value: \"$expected\"" "$test_dir/health.log"; then return; fi
        sleep 0.1
    done
    cat "$test_dir/health.log" >&2
    printf 'Control plane did not serve expected value; see %s\n' "$test_dir" >&2
    return 1
}
start_cp() {
    CP_PORT="$api_port" CP_BACKEND_PORT="$backend_port" CP_NODE_ID=smoke \
        CP_ADMIN_TOKEN="$cp_admin_token" CP_ENROLLMENT_FILE="$test_dir/workers.properties" \
        CP_POLL_INTERVAL_MS=100 ETCD_TIMEOUT_MS=200 \
        CP_HEARTBEAT_INTERVAL_MS=200 CP_OFFLINE_TIMEOUT_MS=2000 \
        ./scripts/enois-cp >>"$test_dir/control-plane.log" 2>&1 &
    cp_pid=$!
}
start_worker() {
    WORKER_TOKEN="$worker_token" WORKER_NODE_ID=worker-01 WORKER_TIMEOUT_MS=300 WORKER_RETRY_MIN_MS=100 WORKER_RETRY_MAX_MS=500 \
        ./scripts/enois-worker >>"$test_dir/worker.log" 2>&1 &
    worker_pid=$!
}
await_node() {
    local expected=$1
    for ((attempt=0; attempt<40; attempt++)); do
        if ./scripts/enoisctl node worker-01 >"$test_dir/node.log" 2>&1 && \
            rg -q "status: $expected" "$test_dir/node.log"; then return; fi
        sleep 0.1
    done
    cat "$test_dir/node.log" "$test_dir/worker.log" >&2
    printf 'Worker did not become %s; see %s\n' "$expected" "$test_dir" >&2
    return 1
}
start_etcd
"$etcdctl_bin" put /enois/config/message initial >/dev/null
start_cp
await_value initial
if WORKER_TOKEN= ./scripts/enois-worker >"$test_dir/missing-token.log" 2>&1; then exit 1; fi
rg -q 'ENROLL001' "$test_dir/missing-token.log"
if CP_ADMIN_TOKEN=not-the-administrative-credential-0001 \
    ./scripts/enoisctl register worker-01 >"$test_dir/denied-enrollment.log" 2>&1; then exit 1; fi
rg -q 'RPC failed: 16' "$test_dir/denied-enrollment.log"
if WORKER_TOKEN=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA WORKER_NODE_ID=worker-01 \
    timeout 10s ./scripts/enois-worker >"$test_dir/denied-worker.log" 2>&1; then
    exit 1
else
    test "$?" = 1
fi
rg -q 'WORKER003' "$test_dir/denied-worker.log"
worker_token=$(CP_ADMIN_TOKEN="$cp_admin_token" ./scripts/enoisctl register worker-01)
test "${#worker_token}" = 43
if ./scripts/enoisctl node worker-01 >"$test_dir/not-joined.log" 2>&1; then exit 1; fi
rg -q 'RPC failed: 5' "$test_dir/not-joined.log"
start_worker
await_node ONLINE
./scripts/enoisctl nodes >"$test_dir/nodes.log"
rg -q 'node_id: "worker-01"' "$test_dir/nodes.log"
"$etcdctl_bin" get /enois/boxes/smoke/heartbeat --print-value-only >"$test_dir/heartbeat.log"
test -s "$test_dir/heartbeat.log"
./scripts/enoisctl configure example ignored >"$test_dir/configure.log"
rg -q 'ok: true' "$test_dir/configure.log"
"$etcdctl_bin" put /enois/config/message updated >/dev/null
await_value updated
kill "$etcd_pid"
wait "$etcd_pid" || test "$?" = 143
etcd_pid=
unhealthy=false
for ((attempt=0; attempt<80; attempt++)); do
    if ! ./scripts/enoisctl health >"$test_dir/unhealthy.log" 2>&1 && \
        rg -q 'error: "etcd' "$test_dir/unhealthy.log"; then unhealthy=true; break; fi
    sleep 0.1
done
test "$unhealthy" = true
await_node ONLINE
./scripts/enoisctl configure ignored ignored >/dev/null
CP_ADMIN_TOKEN="$cp_admin_token" ./scripts/enoisctl register worker-02 >/dev/null
start_etcd
await_value updated
kill -KILL "$worker_pid"
wait "$worker_pid" || test "$?" = 137
worker_pid=
await_node OFFLINE
start_worker
await_node ONLINE
kill "$cp_pid"
wait "$cp_pid" || test "$?" = 143
cp_pid=
start_cp
await_value updated
await_node ONLINE
kill "$cp_pid"
wait "$cp_pid" || test "$?" = 143
cp_pid=
if ./scripts/enoisctl health >"$test_dir/stopped.log" 2>&1; then
    printf 'Control plane still answered after shutdown\n' >&2
    exit 1
fi
printf 'Real etcd test passed: token enrollment, rejection without approval, worker join/expiry, CP restart, outage/recovery and shutdown. Logs: %s\n' "$test_dir"
