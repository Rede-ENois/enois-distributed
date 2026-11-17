#!/usr/bin/env bash
# Run all packaged executables from another directory with no build tools on PATH.
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."
if [[ $# != 1 ]]; then printf 'Usage: scripts/test-release.sh ARCHIVE.tar.gz\n' >&2; exit 2; fi
source_root=$PWD
archive=$(readlink -f "$1")
(cd "$(dirname "$archive")" && sha256sum --check "$(basename "$archive").sha256")
test_dir=$(mktemp -d "$PWD/target/release-smoke.XXXXXX")
cp_pid=
worker_pid=
cleanup() {
    for pid in "$worker_pid" "$cp_pid"; do
        if [[ -n "$pid" ]]; then kill "$pid" 2>/dev/null || true; wait "$pid" 2>/dev/null || true; fi
    done
}
trap cleanup EXIT
tar -xzf "$archive" -C "$test_dir"
release=$(find "$test_dir" -mindepth 1 -maxdepth 1 -type d -name 'enois-distributed-*')
test -n "$release"
mkdir -p "$test_dir/path" "$test_dir/home" "$test_dir/work"
for command in bash basename dirname readlink cat; do ln -s "$(command -v "$command")" "$test_dir/path/$command"; done
version=$(cat "$release/VERSION")
for app in enois-cp enois-worker enoisctl enois-gateway enois-example-data enois-data; do
    test "$(env -i PATH="$test_dir/path" "$release/bin/$app" --version)" = "$app $version"
done
env -i PATH="$test_dir/path" "$release/bin/enoisctl" register-cp --help >"$test_dir/register-cp-help.log"
rg -q 'register-cp NEW_NODE_ID NEW_CP_API_URL NEW_ETCD_CLIENT_URL NEW_ETCD_PEER_URL' "$test_dir/register-cp-help.log"
rg -q 'CP_ENDPOINT: existing CP that issues the join token' "$test_dir/register-cp-help.log"
if [[ $(id -u) != 0 ]]; then
    for mode in init join; do
        if env -i PATH="$test_dir/path" CP_STATE_DIR="$test_dir/refused-$mode" \
            "$release/bin/enois-cp" "$mode" >"$test_dir/root-$mode.log" 2>&1; then
            printf 'Non-root %s unexpectedly succeeded.\n' "$mode" >&2; exit 1
        fi
        rg -q 'SERVICE001:.*sudo' "$test_dir/root-$mode.log"
        test ! -e "$test_dir/refused-$mode"
    done
fi
read -r cp_port etcd_port < <(python3 - <<'PY'
import socket
sockets = [socket.socket() for _ in range(2)]
for sock in sockets: sock.bind(('127.0.0.1', 0))
print(*(sock.getsockname()[1] for sock in sockets))
for sock in sockets: sock.close()
PY
)
admin_token=$(openssl rand -hex 32)
ctl() {
    env -i PATH="$test_dir/path" HOME="$test_dir/home" CP_ENDPOINT="http://127.0.0.1:$cp_port" \
        CP_ADMIN_TOKEN="$admin_token" CP_TIMEOUT_MS=1000 "$release/bin/enoisctl" "$@"
}
cd "$test_dir/work"
env -i PATH="$test_dir/path" HOME="$test_dir/home" CP_PORT="$cp_port" CP_BACKEND_PORT=0 CP_NODE_ID=release-cp \
    CP_ADMIN_TOKEN="$admin_token" CP_ENROLLMENT_FILE=workers.properties ETCD_TIMEOUT_MS=100 \
    ETCD_ENDPOINT="http://127.0.0.1:$etcd_port" "$release/bin/enois-cp" >"$test_dir/cp.log" 2>&1 &
cp_pid=$!
for ((attempt=0; attempt<60; attempt++)); do
    if ! kill -0 "$cp_pid" 2>/dev/null; then cat "$test_dir/cp.log" >&2; exit 1; fi
    if ctl nodes >"$test_dir/nodes.log" 2>&1; then break; fi
    sleep 0.2
done
worker_token=$(ctl register release-worker)
test "${#worker_token}" = 43
test -f workers.properties # Runtime state belongs to the caller's directory.
env -i PATH="$test_dir/path" HOME="$test_dir/home" CP_ENDPOINT="http://127.0.0.1:$cp_port" \
    WORKER_NODE_ID=release-worker WORKER_TOKEN="$worker_token" "$release/bin/enois-worker" >"$test_dir/worker.log" 2>&1 &
worker_pid=$!
for ((attempt=0; attempt<60; attempt++)); do
    if ! kill -0 "$worker_pid" 2>/dev/null; then cat "$test_dir/worker.log" >&2; exit 1; fi
    if ctl node release-worker >"$test_dir/worker-state.log" 2>&1 && rg -q 'status: ONLINE' "$test_dir/worker-state.log"; then break; fi
    sleep 0.2
done
rg -q 'status: ONLINE' "$test_dir/worker-state.log"
printf 'Executable release passed: bundled JVM, isolated PATH, all six apps, enrollment and worker heartbeat. Logs: %s\n' "$test_dir"

python3 "$source_root/scripts/test-application.py" "$release"
