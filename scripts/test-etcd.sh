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
box_pid=
cleanup() {
    if [[ -n "$box_pid" ]]; then kill "$box_pid" 2>/dev/null || true; wait "$box_pid" 2>/dev/null || true; fi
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
export BOX_ENDPOINT="http://127.0.0.1:$api_port"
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
        if ! kill -0 "$box_pid" 2>/dev/null; then
            cat "$test_dir/box.log" >&2
            return 1
        fi
        if ./scripts/box-client health >"$test_dir/health.log" 2>&1 && \
            rg -q "value: \"$expected\"" "$test_dir/health.log"; then return; fi
        sleep 0.1
    done
    cat "$test_dir/health.log" >&2
    printf 'Box did not serve expected value; see %s\n' "$test_dir" >&2
    return 1
}
start_etcd
"$etcdctl_bin" put /enois/config/message initial >/dev/null
BOX_PORT="$api_port" BOX_BACKEND_PORT="$backend_port" BOX_NODE_ID=smoke \
    BOX_POLL_INTERVAL_MS=100 ETCD_TIMEOUT_MS=200 \
    ./scripts/box >"$test_dir/box.log" 2>&1 &
box_pid=$!
await_value initial
"$etcdctl_bin" get /enois/boxes/smoke/heartbeat --print-value-only >"$test_dir/heartbeat.log"
test -s "$test_dir/heartbeat.log"
./scripts/box-client configure example ignored >"$test_dir/configure.log"
rg -q 'ok: true' "$test_dir/configure.log"
./scripts/box-client register worker-1 localhost:9000 >"$test_dir/register.log"
rg -q 'ok: true' "$test_dir/register.log"
"$etcdctl_bin" put /enois/config/message updated >/dev/null
await_value updated
kill "$etcd_pid"
wait "$etcd_pid" || test "$?" = 143
etcd_pid=
unhealthy=false
for ((attempt=0; attempt<80; attempt++)); do
    if ! ./scripts/box-client health >"$test_dir/unhealthy.log" 2>&1 && \
        rg -q 'error: "etcd' "$test_dir/unhealthy.log"; then unhealthy=true; break; fi
    sleep 0.1
done
test "$unhealthy" = true
./scripts/box-client configure ignored ignored >/dev/null
./scripts/box-client register ignored ignored >/dev/null
start_etcd
await_value updated
kill "$box_pid"
wait "$box_pid" || test "$?" = 143
box_pid=
if ./scripts/box-client health >"$test_dir/stopped.log" 2>&1; then
    printf 'Box still answered after shutdown\n' >&2
    exit 1
fi
printf 'Real etcd test passed: polling, API/client, outage, recovery and shutdown. Logs: %s\n' "$test_dir"
