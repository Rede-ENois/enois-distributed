#!/usr/bin/env bash
# Managed three-CP / three-etcd integration, including interrupted join recovery.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."
etcd_bin=${ETCD_BIN:-$(command -v etcd || true)}
etcdctl_bin=${ETCDCTL_BIN:-$(command -v etcdctl || true)}
if [[ -z "$etcdctl_bin" && -n "$etcd_bin" ]]; then etcdctl_bin="$(dirname "$etcd_bin")/etcdctl"; fi
if [[ ! -x "$etcd_bin" || ! -x "$etcdctl_bin" ]]; then
    printf 'Set ETCD_BIN and ETCDCTL_BIN to etcd v3.6 executables; build first.\n' >&2
    exit 1
fi
mkdir -p target
test_dir=$(mktemp -d "$PWD/target/cluster-smoke.XXXXXX")
cp1_pid=
cp2_pid=
cp3_pid=
worker_pid=
proxy_pid=
external_pid=
socket_pid=
cp_launcher=(./scripts/enois-cp)
if [[ ${CP_TEST_AUTO_INSTALL:-0} = 1 ]]; then cp_launcher=(env -u ETCD_BIN ./scripts/enois-cp); fi
admin_token=$(openssl rand -hex 32)
cleanup() {
    for pid in "$worker_pid" "$proxy_pid" "$cp3_pid" "$cp2_pid" "$cp1_pid" "$external_pid" "$socket_pid"; do
        if [[ -n "$pid" ]]; then kill "$pid" 2>/dev/null || true; wait "$pid" 2>/dev/null || true; fi
    done
    # Reap only etcd children belonging to this test, including a SIGKILL orphan.
    python3 - "$test_dir" <<'PY'
import os, pathlib, signal, sys
root = sys.argv[1] + '/'
for entry in pathlib.Path('/proc').iterdir():
    if not entry.name.isdigit(): continue
    try:
        args = (entry / 'cmdline').read_bytes().decode().split('\0')
        if '--data-dir' in args and args[args.index('--data-dir') + 1].startswith(root):
            os.kill(int(entry.name), signal.SIGTERM)
    except (OSError, ValueError, IndexError, UnicodeError): pass
PY
}
trap cleanup EXIT
read -r cp1 cp2 cp3 client1 client2 client3 peer1 peer2 peer3 unavailable_seed proxy_port external_client external_peer external_cp < <(python3 - <<'PY'
import socket
sockets = [socket.socket() for _ in range(14)]
for sock in sockets: sock.bind(('127.0.0.1', 0))
print(*(sock.getsockname()[1] for sock in sockets))
for sock in sockets: sock.close()
PY
)
ctl() { CP_STATE_DIR="$test_dir/cp1" CP_ENDPOINT="http://127.0.0.1:$1" CP_TIMEOUT_MS=5000 env -u CP_ADMIN_TOKEN ./scripts/enoisctl "${@:2}"; }
native() { env -u ETCDCTL_BIN -u ETCDCTL_API "$etcdctl_bin" --endpoints="http://127.0.0.1:$client1" --command-timeout=3s "$@"; }
await_active() {
    local pid=$1 log=$2 node=$3
    local limit=150
    if [[ ${CP_TEST_AUTO_INSTALL:-0} = 1 ]]; then limit=1500; fi
    for ((attempt=0; attempt<limit; attempt++)); do
        if ! kill -0 "$pid" 2>/dev/null; then cat "$log" >&2; return 1; fi
        if rg -q "node $node ACTIVE" "$log"; then return; fi
        sleep 0.2
    done
    cat "$log" >&2
    return 1
}
assert_members() {
    native member list --write-out=json >"$test_dir/members.json"
    python3 - "$test_dir/members.json" "$1" "$2" <<'PY'
import json, sys
members = json.load(open(sys.argv[1]))['members']
assert len(members) == int(sys.argv[2]), 'unexpected member count'
assert sum(bool(m.get('isLearner')) for m in members) == int(sys.argv[3]), 'unexpected learner count'
PY
}
etcd_pid() {
    python3 - "$test_dir/$1/etcd" <<'PY'
import pathlib, sys
found = []
for entry in pathlib.Path('/proc').iterdir():
    if not entry.name.isdigit(): continue
    try:
        args = (entry / 'cmdline').read_bytes().decode().split('\0')
        if '--data-dir' in args and args[args.index('--data-dir') + 1] == sys.argv[1]: found.append(entry.name)
    except (OSError, ValueError, IndexError, UnicodeError): pass
assert len(found) == 1, 'expected exactly one owned etcd process'
print(found[0])
PY
}
resume() {
    CP_STATE_DIR="$test_dir/$1" ETCD_BIN="$etcd_bin" \
        CP_POLL_INTERVAL_MS=200 CP_JOIN_TIMEOUT_MS=20000 env -u CP_ADMIN_TOKEN "${cp_launcher[@]}" start >"$2" 2>&1 &
    resumed_pid=$!
}
# A healthy unrelated etcd listener must never be adopted as a new cluster.
env -u ETCD_BIN -u ETCDCTL_BIN "$etcd_bin" --name external --data-dir "$test_dir/external-etcd" \
    --listen-client-urls "http://127.0.0.1:$external_client" --advertise-client-urls "http://127.0.0.1:$external_client" \
    --listen-peer-urls "http://127.0.0.1:$external_peer" --initial-advertise-peer-urls "http://127.0.0.1:$external_peer" \
    --initial-cluster "external=http://127.0.0.1:$external_peer" >"$test_dir/external-etcd.log" 2>&1 &
external_pid=$!
external_native() { env -u ETCDCTL_BIN -u ETCDCTL_API "$etcdctl_bin" --endpoints="http://127.0.0.1:$external_client" --command-timeout=3s "$@"; }
for ((attempt=0; attempt<50; attempt++)); do
    if external_native endpoint health >"$test_dir/external-health.log" 2>&1; then break; fi
    if ! kill -0 "$external_pid" 2>/dev/null; then cat "$test_dir/external-etcd.log" >&2; exit 1; fi
    sleep 0.1
done
external_native put /external/sentinel untouched >"$test_dir/external-write.log"
if CP_STATE_DIR="$test_dir/refuse-foreign" CP_NODE_ID=foreign-attempt CP_PORT="$external_cp" CP_BACKEND_PORT=0 \
    CP_ADVERTISE_ENDPOINT="http://127.0.0.1:$external_cp" ETCD_ENDPOINT="http://127.0.0.1:$external_client" \
    ETCD_PEER_ENDPOINT="http://127.0.0.1:$external_peer" CP_ADMIN_TOKEN="$admin_token" ETCD_BIN="$etcd_bin" \
    ./scripts/enois-cp init --foreground >"$test_dir/refuse-foreign.log" 2>&1; then exit 1; fi
rg -q 'listener is already occupied' "$test_dir/refuse-foreign.log"
test "$(external_native get /external/sentinel --print-value-only)" = untouched
external_native get /enois/cluster/state --write-out=json >"$test_dir/external-state.json"
python3 - "$test_dir/external-state.json" <<'PY'
import json, sys
assert json.load(open(sys.argv[1])).get('count', 0) == 0, 'bootstrap mutated an unrelated etcd database'
PY
kill "$external_pid"
wait "$external_pid" || test "$?" = 143
external_pid=
CP_STATE_DIR="$test_dir/cp1" CP_NODE_ID=cp-01 CP_PORT="$cp1" CP_BACKEND_PORT=0 \
    CP_ADVERTISE_ENDPOINT="http://127.0.0.1:$cp1" ETCD_ENDPOINT="http://127.0.0.1:$client1" \
    ETCD_PEER_ENDPOINT="http://127.0.0.1:$peer1" ETCD_BIN="$etcd_bin" \
    CP_POLL_INTERVAL_MS=200 CP_JOIN_TIMEOUT_MS=20000 env -u CP_ADMIN_TOKEN "${cp_launcher[@]}" init --foreground >"$test_dir/cp1.log" 2>&1 &
cp1_pid=$!
await_active "$cp1_pid" "$test_dir/cp1.log" cp-01
admin_token=$(cat "$test_dir/cp1/admin.token")
test "${#admin_token}" = 43
test "$(stat -c %a "$test_dir/cp1/admin.token")" = 600
assert_members 1 0

if ctl "$cp1" register-cp cp-02 "http://127.0.0.1:$cp1" "http://127.0.0.1:$client1" "http://127.0.0.1:$peer1" \
    >"$test_dir/conflicting-endpoints.log" 2>&1; then exit 1; fi
rg -q 'RPC failed: 6.*CP API endpoint.*cp-01.*CP_ENDPOINT selects the issuing CP' "$test_dir/conflicting-endpoints.log"
rg -Fq "Issuing CP (CP_ENDPOINT): http://127.0.0.1:$cp1" "$test_dir/conflicting-endpoints.log"
rg -Fq "NEW_CP_API_URL:      http://127.0.0.1:$cp1" "$test_dir/conflicting-endpoints.log"
rg -Fq "NEW_ETCD_CLIENT_URL: http://127.0.0.1:$client1" "$test_dir/conflicting-endpoints.log"
rg -Fq "NEW_ETCD_PEER_URL:   http://127.0.0.1:$peer1" "$test_dir/conflicting-endpoints.log"
assert_members 1 0

if CP_ADMIN_TOKEN=not-the-cluster-administrator-credential CP_ENDPOINT="http://127.0.0.1:$cp1" \
    ./scripts/enoisctl register-cp cp-02 "http://127.0.0.1:$cp2" "http://127.0.0.1:$client2" "http://127.0.0.1:$peer2" \
    >"$test_dir/denied-approval.log" 2>&1; then exit 1; fi
rg -q 'RPC failed: 16' "$test_dir/denied-approval.log"
worker_token=$(ctl "$cp1" register worker-01)
if CP_STATE_DIR="$test_dir/wrong-role" CP_NODE_ID=cp-02 CP_PORT="$cp2" CP_BACKEND_PORT=0 \
    CP_ADVERTISE_ENDPOINT="http://127.0.0.1:$cp2" ETCD_ENDPOINT="http://127.0.0.1:$client2" \
    ETCD_PEER_ENDPOINT="http://127.0.0.1:$peer2" CP_SEED_ENDPOINT="http://127.0.0.1:$cp1" \
    CP_JOIN_TOKEN="$worker_token" CP_ADMIN_TOKEN="$admin_token" ETCD_BIN="$etcd_bin" \
    ./scripts/enois-cp join --foreground >"$test_dir/denied-role.log" 2>&1; then exit 1; fi
rg -q 'join rejected \(16\)' "$test_dir/denied-role.log"
assert_members 1 0

cp2_token=$(ctl "$cp1" register-cp cp-02 "http://127.0.0.1:$cp2" "http://127.0.0.1:$client2" "http://127.0.0.1:$peer2")
assert_members 1 0 # Approval itself does not change quorum or membership.
if CP_STATE_DIR="$test_dir/wrong-admin" CP_NODE_ID=cp-02 CP_PORT="$cp2" CP_BACKEND_PORT=0 \
    CP_ADVERTISE_ENDPOINT="http://127.0.0.1:$cp2" ETCD_ENDPOINT="http://127.0.0.1:$client2" \
    ETCD_PEER_ENDPOINT="http://127.0.0.1:$peer2" CP_SEED_ENDPOINT="http://127.0.0.1:$cp1" \
    CP_JOIN_TOKEN="$cp2_token" CP_ADMIN_TOKEN=wrong-administrator-configuration-0001 ETCD_BIN="$etcd_bin" \
    ./scripts/enois-cp join --foreground >"$test_dir/wrong-admin.log" 2>&1; then exit 1; fi
rg -q 'CP_ADMIN_TOKEN differs' "$test_dir/wrong-admin.log"
assert_members 1 0
if CP_STATE_DIR="$test_dir/cp2" CP_NODE_ID=cp-02 CP_PORT="$cp2" CP_BACKEND_PORT=0 \
    CP_ADVERTISE_ENDPOINT="http://127.0.0.1:$cp2" ETCD_ENDPOINT="http://127.0.0.1:$client2" \
    ETCD_PEER_ENDPOINT="http://127.0.0.1:$peer2" CP_SEED_ENDPOINT="http://127.0.0.1:$cp1" \
    CP_JOIN_TOKEN="$cp2_token" CP_ADMIN_TOKEN="$admin_token" ETCD_BIN="$test_dir/missing-etcd" \
    ./scripts/enois-cp join --foreground >"$test_dir/interrupted-join.log" 2>&1; then exit 1; fi
rg -q 'ETCD_BIN is not an executable' "$test_dir/interrupted-join.log"
assert_members 1 0 # Installation failures happen before adding a learner.
python3 -u - "$client2" >"$test_dir/occupied-listener.log" 2>&1 <<'PY' &
import signal, socket, sys
sock = socket.socket()
sock.bind(('127.0.0.1', int(sys.argv[1])))
sock.listen()
print('listener ready', flush=True)
signal.pause()
PY
socket_pid=$!
for ((attempt=0; attempt<50; attempt++)); do
    if rg -q 'listener ready' "$test_dir/occupied-listener.log"; then break; fi
    sleep 0.1
done
rg -q 'listener ready' "$test_dir/occupied-listener.log"
if CP_STATE_DIR="$test_dir/cp2" CP_ADMIN_TOKEN="$admin_token" ETCD_BIN="$etcd_bin" \
    "${cp_launcher[@]}" join --foreground >"$test_dir/occupied-join.log" 2>&1; then exit 1; fi
rg -q 'listener is already occupied' "$test_dir/occupied-join.log"
kill "$socket_pid"
wait "$socket_pid" || test "$?" = 143
socket_pid=
assert_members 2 1
native put /enois/test/pending-join still-writable >"$test_dir/pending-write.log"
cp3_token=$(ctl "$cp1" register-cp cp-03 "http://127.0.0.1:$cp3" "http://127.0.0.1:$client3" "http://127.0.0.1:$peer3")
if CP_STATE_DIR="$test_dir/cp3" CP_NODE_ID=cp-03 CP_PORT="$cp3" CP_BACKEND_PORT=0 \
    CP_ADVERTISE_ENDPOINT="http://127.0.0.1:$cp3" ETCD_ENDPOINT="http://127.0.0.1:$client3" \
    ETCD_PEER_ENDPOINT="http://127.0.0.1:$peer3" CP_SEED_ENDPOINT="http://127.0.0.1:$cp1" \
    CP_JOIN_TOKEN="$cp3_token" CP_ADMIN_TOKEN="$admin_token" ETCD_BIN="$etcd_bin" CP_JOIN_TIMEOUT_MS=1000 \
    "${cp_launcher[@]}" join --foreground >"$test_dir/serialized-join.log" 2>&1; then exit 1; fi
rg -q 'join timed out' "$test_dir/serialized-join.log"
assert_members 2 1 # A second join waits while the first learner remains pending.
resume cp2 "$test_dir/cp2.log"
cp2_pid=$resumed_pid
await_active "$cp2_pid" "$test_dir/cp2.log" cp-02
assert_members 2 0 # Resume reused the original learner instead of adding another.

cp3_token=$(ctl "$cp2" register-cp cp-03 "http://127.0.0.1:$cp3" "http://127.0.0.1:$client3" "http://127.0.0.1:$peer3")
source scripts/build-env.sh
"$java_cmd" --enable-native-access=ALL-UNNAMED -cp "target/classes:$(cat target/classpath.txt)" \
    tests/interop/internal/control/testing/ClusterJoinProxy.java "$cp2" "$proxy_port" "$client2" >"$test_dir/join-proxy.log" 2>&1 &
proxy_pid=$!
for ((attempt=0; attempt<100; attempt++)); do
    if rg -q 'Cluster join proxy ready' "$test_dir/join-proxy.log"; then break; fi
    if ! kill -0 "$proxy_pid" 2>/dev/null; then cat "$test_dir/join-proxy.log" >&2; exit 1; fi
    sleep 0.1
done
rg -q 'Cluster join proxy ready' "$test_dir/join-proxy.log"
CP_STATE_DIR="$test_dir/cp3" CP_SEED_ENDPOINTS="http://127.0.0.1:$unavailable_seed,http://127.0.0.1:$proxy_port" \
    CP_JOIN_TOKEN="$cp3_token" CP_ADMIN_TOKEN="$admin_token" ETCD_BIN="$etcd_bin" \
    CP_POLL_INTERVAL_MS=200 CP_JOIN_TIMEOUT_MS=20000 "${cp_launcher[@]}" start >"$test_dir/cp3.log" 2>&1 &
cp3_pid=$!
await_active "$cp3_pid" "$test_dir/cp3.log" cp-03
rg -q 'checkpoint remains LEARNER' "$test_dir/join-proxy.log"
assert_members 3 0
ctl "$cp3" cp-nodes >"$test_dir/cluster.log"
test "$(rg -c 'phase: ACTIVE' "$test_dir/cluster.log")" = 3
if rg -q 'token_hash' "$test_dir/cluster.log"; then exit 1; fi
NODE_CP2_TOKEN="$cp2_token" NODE_CP3_TOKEN="$cp3_token" python3 - "$test_dir" <<'PY'
import os, pathlib, stat, sys
for name, token in [('cp2', os.environ['NODE_CP2_TOKEN']), ('cp3', os.environ['NODE_CP3_TOKEN'])]:
    journal = pathlib.Path(sys.argv[1]) / name / 'node.pb'
    assert token.encode() not in journal.read_bytes(), 'completed node journal retained a join credential'
    assert stat.S_IMODE(journal.stat().st_mode) == 0o600
PY

CP_ENDPOINT="http://127.0.0.1:$cp3" WORKER_NODE_ID=worker-01 WORKER_TOKEN="$worker_token" \
    WORKER_RETRY_MIN_MS=100 WORKER_RETRY_MAX_MS=500 ./scripts/enois-worker >"$test_dir/worker.log" 2>&1 &
worker_pid=$!
for ((attempt=0; attempt<40; attempt++)); do
    if ctl "$cp3" node worker-01 >"$test_dir/worker-state.log" 2>&1 && rg -q 'status: ONLINE' "$test_dir/worker-state.log"; then break; fi
    sleep 0.2
done
rg -q 'status: ONLINE' "$test_dir/worker-state.log" # Token issued by CP1 works at CP3.

before_pid=$(etcd_pid cp1)
kill -KILL "$cp1_pid"
wait "$cp1_pid" || test "$?" = 137
cp1_pid=
resume cp1 "$test_dir/cp1-restart.log"
cp1_pid=$resumed_pid
await_active "$cp1_pid" "$test_dir/cp1-restart.log" cp-01
test "$(etcd_pid cp1)" = "$before_pid" # Exact owned orphan was adopted.

if CP_STATE_DIR="$test_dir/cp1" CP_ADMIN_TOKEN="$admin_token" ETCD_BIN="$etcd_bin" \
    ./scripts/enois-cp start >"$test_dir/duplicate-owner.log" 2>&1; then exit 1; fi
rg -q 'another process owns CP_STATE_DIR' "$test_dir/duplicate-owner.log"
kill "$cp3_pid"
wait "$cp3_pid" || test "$?" = 143
cp3_pid=
native put /enois/test/member-down quorum-still-writes >"$test_dir/quorum-write.log"
resume cp3 "$test_dir/cp3-restart.log"
cp3_pid=$resumed_pid
await_active "$cp3_pid" "$test_dir/cp3-restart.log" cp-03
assert_members 3 0
for ((attempt=0; attempt<40; attempt++)); do
    if ctl "$cp3" node worker-01 >"$test_dir/worker-rejoined.log" 2>&1 && rg -q 'status: ONLINE' "$test_dir/worker-rejoined.log"; then break; fi
    sleep 0.2
done
rg -q 'status: ONLINE' "$test_dir/worker-rejoined.log"

mkdir "$test_dir/lost-data"
cp "$test_dir/cp3/node.pb" "$test_dir/lost-data/node.pb"
if CP_STATE_DIR="$test_dir/lost-data" CP_ADMIN_TOKEN="$admin_token" ETCD_BIN="$etcd_bin" \
    ./scripts/enois-cp start >"$test_dir/lost-data.log" 2>&1; then exit 1; fi
rg -q 'initialized etcd data is missing' "$test_dir/lost-data.log"
assert_members 3 0
for secret in "$admin_token" "$worker_token" "$cp2_token" "$cp3_token"; do
    if rg -Fq "$secret" "$test_dir"/*.log; then printf 'Credential leaked to a log.\n' >&2; exit 1; fi
done
printf 'Managed cluster passed: init, scoped approval, learner resume, three CPs, shared tokens, orphan adoption, one-member outage, and safe restart. Logs: %s\n' "$test_dir"
