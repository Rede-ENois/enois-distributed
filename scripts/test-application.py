#!/usr/bin/env python3
"""M2 process acceptance: joined workers -> gateway -> backend -> shared durable data."""
import concurrent.futures
import contextlib
import http.client
import http.server
import os
from pathlib import Path
import secrets
import signal
import socket
import subprocess
import sys
import tempfile
import threading
import time

root = Path(__file__).resolve().parents[1]
runtime = Path(sys.argv[1]).resolve() if len(sys.argv) > 1 else root / "target/enois"
logs = Path(tempfile.mkdtemp(prefix="application-test-", dir=root / "target"))
processes = {}
handles = []
base_env = {k: v for k, v in os.environ.items() if not k.startswith(("CP_", "ETCD_", "WORKER_", "GATEWAY_", "EXAMPLE_"))}
base_env.update(HOME=str(logs), JAVA_TOOL_OPTIONS="-XX:ActiveProcessorCount=2")

def ports(count):
    with contextlib.ExitStack() as stack:
        sockets = [stack.enter_context(socket.socket()) for _ in range(count)]
        for sock in sockets:
            sock.bind(("127.0.0.1", 0))
        return [sock.getsockname()[1] for sock in sockets]

cp_port, gateway_port, tunnel_port, data_port, etcd_port, external_port = ports(6)
key = logs / "gateway.key"
write_key = logs / "write.token"
for file in (key, write_key):
    file.touch(mode=0o600)
    file.write_text(secrets.token_hex(32))
admin = secrets.token_hex(32)
cp_env = dict(CP_PORT=str(cp_port), CP_BACKEND_PORT="0", CP_ADMIN_TOKEN=admin,
              CP_ENROLLMENT_FILE=str(logs / "workers.properties"), ETCD_TIMEOUT_MS="50",
              ETCD_ENDPOINT=f"http://127.0.0.1:{etcd_port}", CP_HEARTBEAT_INTERVAL_MS="200",
              CP_OFFLINE_TIMEOUT_MS="2000", CP_GATEWAY_ENDPOINT=f"http://127.0.0.1:{tunnel_port}",
              CP_GATEWAY_KEY_FILE=str(key), CP_TUNNEL_TTL_MS="10000")

def start(name, executable, **env):
    handle = (logs / f"{name}.log").open("ab")
    handles.append(handle)
    process = subprocess.Popen([str(runtime / "bin" / executable)], cwd=logs,
                               env=base_env | env, stdout=handle, stderr=subprocess.STDOUT)
    processes[name] = process
    return process

def stop(name, abrupt=False):
    process = processes.pop(name, None)
    if process is None:
        return
    process.send_signal(signal.SIGKILL if abrupt else signal.SIGTERM)
    try:
        process.wait(timeout=12)
    except subprocess.TimeoutExpired:
        process.kill()
        process.wait(timeout=5)
        raise AssertionError(f"{name} did not shut down cleanly")

def ctl(*args, success=True):
    result = subprocess.run([str(runtime / "bin/enoisctl"), *args], cwd=logs,
                            env=base_env | {"CP_ENDPOINT": f"http://127.0.0.1:{cp_port}",
                                            "CP_ADMIN_TOKEN": admin, "CP_TIMEOUT_MS": "3000"},
                            text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=15)
    if success:
        assert result.returncode == 0, result.stdout + result.stderr
    return result

def request(path, method="GET", body=None, headers=None):
    connection = http.client.HTTPConnection("127.0.0.1", gateway_port, timeout=8)
    try:
        connection.request(method, path, body=body, headers=headers or {})
        result = connection.getresponse()
        return result.status, {name.lower(): value for name, value in result.getheaders()}, result.read()
    finally:
        connection.close()

def eventually(check, description, timeout=35):
    deadline = time.monotonic() + timeout
    last = None
    while time.monotonic() < deadline:
        for name, process in processes.items():
            if process.poll() is not None:
                raise AssertionError(f"{name} exited: {(logs / (name+'.log')).read_text()}")
        try:
            result = check()
            if result:
                return result
        except (AssertionError, OSError, subprocess.SubprocessError, http.client.HTTPException) as error:
            last = str(error)
        time.sleep(0.2)
    raise AssertionError(f"timed out: {description}; {last}")

def both_ready():
    seen = set()
    for _ in range(6):
        status, headers, body = request("/apps/demo/version")
        assert status == 200 and body.strip() == b"1.0.0", (status, body)
        seen.add(headers.get("x-enois-worker"))
    assert seen == {"worker-a", "worker-b"}, seen
    for _ in range(6):
        health, _, detail = request("/apps/demo/healthz")
        assert health == 200, (health, detail)
    return True

def reads(value, expected_workers=None):
    seen = set()
    for _ in range(8):
        status, headers, body = request("/apps/demo/records/greeting")
        assert status == 200 and body == value, (status, body)
        assert headers["x-enois-version"] == "1.0.0"
        seen.add(headers["x-enois-worker"])
    if expected_workers:
        assert seen == expected_workers, seen

try:
    start("gateway", "enois-gateway", GATEWAY_KEY_FILE=str(key), GATEWAY_HTTP_HOST="127.0.0.1",
          GATEWAY_HTTP_PORT=str(gateway_port), GATEWAY_TUNNEL_PORT=str(tunnel_port))
    data_env = dict(EXAMPLE_WRITE_TOKEN_FILE=str(write_key), EXAMPLE_DATA_DIR=str(logs / "database"),
                    EXAMPLE_DATA_PORT=str(data_port), EXAMPLE_APP_ID="demo")
    start("data", "enois-example-data", **data_env)
    start("cp", "enois-cp", **cp_env)
    eventually(lambda: ctl("nodes").returncode == 0, "CP ready")
    assert "RPC failed: 9" in ctl("deploy", "demo", "1.0.0", "worker-a", success=False).stdout
    for node in ("worker-a", "worker-b"):
        token = ctl("register", node).stdout.strip()
        start(node, "enois-worker", CP_ENDPOINT=f"http://127.0.0.1:{cp_port}", WORKER_NODE_ID=node,
              WORKER_TOKEN=token, WORKER_APPS_ENABLED="true", WORKER_APP_MODE="example",
              EXAMPLE_DATA_ENDPOINT=f"http://127.0.0.1:{data_port}")
    eventually(lambda: all(f'node_id: "{node}"' in ctl("nodes").stdout for node in ("worker-a", "worker-b")), "both workers joined")
    ctl("deploy", "demo", "9.9.9", "worker-a,worker-b")
    eventually(lambda: "unsupported example version" in ctl("deployments").stdout, "unsupported artifact reported unready")
    assert request("/apps/demo/version")[0] == 503
    ctl("deploy", "demo", "1.0.0", "worker-a,worker-b")
    eventually(both_ready, "versioned backend running on both workers")
    print("M2: admission, version rejection, and two ready workers passed", flush=True)
    assert request("/apps/demo/records/greeting", "PUT", b"unauthorized")[0] == 401
    assert request("/apps/demo/records/greeting")[0] == 404
    auth = {"Authorization": "Bearer " + write_key.read_text()}
    value = "shared data — É Nóis".encode()
    writers = set()
    for payload in (b"first committed value", value):
        status, headers, _ = request("/apps/demo/records/greeting", "PUT", payload, auth)
        assert status == 204
        writers.add(headers["x-enois-worker"])
    assert writers == {"worker-a", "worker-b"}, writers
    reads(value, {"worker-a", "worker-b"})
    with concurrent.futures.ThreadPoolExecutor(max_workers=6) as pool:
        replies = list(pool.map(lambda _: request("/apps/demo/records/greeting"), range(12)))
    assert all(status == 200 and body == value for status, _, body in replies), replies
    assert request("/apps/demo/records/big", "PUT", b"x" * (1024*1024+1), auth)[0] == 413
    print("M2: authorized writes, consistent reads, concurrency, and body limits passed", flush=True)
    stop("data")
    eventually(lambda: request("/apps/demo/healthz")[0] != 200, "data outage reflected in readiness")
    start("data", "enois-example-data", **data_env)
    eventually(both_ready, "data service recovers")
    reads(value, {"worker-a", "worker-b"})
    print("M2: data service restart preserved records", flush=True)
    stop("cp")
    reads(value, {"worker-a", "worker-b"})  # No synchronous CP dependency in routing.
    eventually(lambda: request("/apps/demo/version")[0] == 503, "CP outage lease expires without a CP lookup", timeout=18)
    start("cp", "enois-cp", **cp_env)
    eventually(lambda: ctl("deployments").stdout.strip() == "", "CP restart has explicit empty M2 desired state")
    eventually(lambda: request("/apps/demo/version")[0] == 503, "workers withdraw absent assignment after CP restart")
    eventually(lambda: all(f'node_id: "{node}"' in ctl("nodes").stdout for node in ("worker-a", "worker-b")), "workers rejoin restarted CP")
    ctl("deploy", "demo", "1.0.0", "worker-a,worker-b")
    eventually(both_ready, "explicit redeployment after CP restart")
    reads(value, {"worker-a", "worker-b"})
    print("M2: CP-independent routing, lease expiry, and explicit redeployment passed", flush=True)
    stop("worker-a", abrupt=True)
    time.sleep(3)
    reads(value, {"worker-b"})
    ctl("undeploy", "demo")
    eventually(lambda: request("/apps/demo/version")[0] == 503, "undeploy withdraws backend and tunnel")

    # A replaceable local HTTP backend does not need the example schema or data service.
    class External(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            body = {"/healthz": b"ready", "/version": b"2.3.4"}.get(self.path, b"operator backend: " + self.path.encode())
            self.send_response(200)
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
        def do_POST(self):
            body = self.rfile.read(int(self.headers.get("Content-Length", "0")))
            self.send_response(200)
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Content-Type", self.headers.get("Content-Type", "application/octet-stream"))
            self.end_headers()
            self.wfile.write(body)
        def log_message(self, *args):
            pass
    external = http.server.ThreadingHTTPServer(("127.0.0.1", external_port), External)
    threading.Thread(target=external.serve_forever, daemon=True).start()
    try:
        token = ctl("register", "worker-c").stdout.strip()
        start("worker-c", "enois-worker", CP_ENDPOINT=f"http://127.0.0.1:{cp_port}", WORKER_NODE_ID="worker-c",
              WORKER_TOKEN=token, WORKER_APPS_ENABLED="true", WORKER_APP_MODE="http",
              WORKER_BACKEND_ENDPOINT=f"http://127.0.0.1:{external_port}")
        eventually(lambda: 'node_id: "worker-c"' in ctl("nodes").stdout, "generic worker joined")
        ctl("deploy", "external", "2.3.4", "worker-c")
        eventually(lambda: request("/apps/external/custom?hello=world")[2] == b"operator backend: /custom?hello=world", "generic local HTTP backend reached")
        payload = b'{"generic":true}'
        status, headers, body = request("/apps/external/custom", "POST", payload, {"Content-Type": "application/json"})
        assert status == 200 and body == payload and headers["content-type"] == "application/json"
        ctl("undeploy", "external")
    finally:
        external.shutdown()
        external.server_close()
    print(f"M2 passed: two joined workers, version/readiness, public reads, authorized writes, shared persistence, data restart, CP outage/restart, worker loss, undeploy, generic backend. Logs: {logs}")
except BaseException:
    print(f"Application test logs: {logs}", file=sys.stderr)
    raise
finally:
    for name in list(processes):
        stop(name)
    for handle in handles:
        handle.close()
