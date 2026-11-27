#!/usr/bin/env python3
"""M3 process acceptance: real etcd, trusted replicas, delegated jobs and recovery."""
import concurrent.futures
import contextlib
import http.client
import http.server
import os
from pathlib import Path
import secrets
import signal
import socket
import struct
import subprocess
import sys
import tempfile
import threading
import time
import zlib

root = Path(__file__).resolve().parents[1]
runtime = Path(sys.argv[1]).resolve() if len(sys.argv) > 1 else root / "target/enois"
logs = Path(tempfile.mkdtemp(prefix="application-test-", dir=root / "target"))
processes = {}
handles = []
base_env = {k: v for k, v in os.environ.items() if not k.startswith(("CP_", "ETCD_", "WORKER_", "GATEWAY_", "EXAMPLE_", "DATA_"))}
base_env.update(HOME=str(logs), JAVA_TOOL_OPTIONS="-XX:ActiveProcessorCount=2")

def ports(count):
    with contextlib.ExitStack() as stack:
        sockets = [stack.enter_context(socket.socket()) for _ in range(count)]
        for sock in sockets:
            sock.bind(("127.0.0.1", 0))
        return [sock.getsockname()[1] for sock in sockets]

cp_port, gateway_port, tunnel_port, data_port, etcd_port, external_port, peer_port = ports(7)
key = logs / "gateway.key"
data_key = logs / "data.key"
write_key = logs / "write.token"
for file in (key, data_key, write_key):
    file.touch(mode=0o600)
    file.write_text(secrets.token_hex(32))
admin = secrets.token_hex(32)
cp_env = dict(CP_PORT=str(cp_port), CP_BACKEND_PORT="0", CP_ADMIN_TOKEN=admin,
              CP_ENROLLMENT_FILE=str(logs / "workers.properties"), ETCD_TIMEOUT_MS="5000",
              ETCD_ENDPOINT=f"http://127.0.0.1:{etcd_port}", CP_HEARTBEAT_INTERVAL_MS="200",
              CP_OFFLINE_TIMEOUT_MS="2000", CP_GATEWAY_ENDPOINT=f"http://127.0.0.1:{tunnel_port}",
              CP_GATEWAY_KEY_FILE=str(key), CP_DATA_KEY_FILE=str(data_key), CP_TUNNEL_TTL_MS="10000", CP_POLL_INTERVAL_MS="500", CP_CONTROLLER_LEASE_MS="10000")

def start(name, executable, **env):
    handle = (logs / f"{name}.log").open("ab")
    handles.append(handle)
    process = subprocess.Popen(([str(runtime / "bin" / executable)] if isinstance(executable, str) else executable), cwd=logs,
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
                                            "CP_ADMIN_TOKEN": admin, "CP_TIMEOUT_MS": "15000",
                                            "DATA_ENDPOINT": f"http://127.0.0.1:{data_port}", "DATA_OPERATOR_TOKEN_FILE": str(write_key)},
                            text=True, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=30)
    if success:
        assert result.returncode == 0, result.stdout + result.stderr
    return result

def request(path, method="GET", body=None, headers=None, port=None):
    connection = http.client.HTTPConnection("127.0.0.1", port or gateway_port, timeout=8)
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

expected = {"worker-a", "worker-b"}

def healthy_replicas():
    seen = set()
    for _ in range(6):
        status, headers, body = request("/apps/demo/version")
        assert status == 200 and body.strip() == b"1.0.0", (status, body)
        seen.add(headers.get("x-enois-worker"))
    assert len(seen) == 2 and seen <= {"worker-a", "worker-b", "worker-c"}, seen
    for _ in range(6):
        health, _, detail = request("/apps/demo/healthz")
        assert health == 200, (health, detail)
    return seen

def both_ready():
    seen = healthy_replicas()
    assert seen == expected, seen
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
    return True

def etcd_binary():
    import shutil
    import hashlib
    import urllib.request
    import tarfile
    binary = os.environ.get("ETCD_BIN") or shutil.which("etcd")
    if binary:
        return binary
    arch = {"x86_64": "amd64", "aarch64": "arm64"}[os.uname().machine]
    directory = root / "target" / f"test-etcd-3.6.5-{arch}"
    binary = directory / "etcd"
    if binary.exists():
        return str(binary)
    directory.mkdir(exist_ok=True)
    name = f"etcd-v3.6.5-linux-{arch}"
    archive = directory / "download.tar.gz"
    urllib.request.urlretrieve(f"https://storage.googleapis.com/etcd/v3.6.5/{name}.tar.gz", archive)
    digest = {"amd64": "66bad39ed920f6fc15fd74adcb8bfd38ba9a6412f8c7852d09eb11670e88cac3",
              "arm64": "7010161787077b07de29b15b76825ceacbbcedcb77fe2e6832f509be102cab6b"}[arch]
    assert hashlib.sha256(archive.read_bytes()).hexdigest() == digest, "etcd checksum"
    with tarfile.open(archive) as bundle:
        member = bundle.getmember(name + "/etcd")
        assert member.isfile()
        binary.write_bytes(bundle.extractfile(member).read())
    binary.chmod(0o700)
    archive.unlink()
    return str(binary)


def data(route, method="GET", body=None, headers=None):
    return request("/v1/apps/demo" + route, method, body,
                   {"Authorization": "Bearer " + write_key.read_text()} | (headers or {}), port=data_port)


def job_status(job_id, status):
    output = ctl("job", job_id).stdout
    assert f"status: {status}" in output, output
    return output


def start_worker(node, delay="0", mode="example", backend=""):
    token = ctl("register", node).stdout.strip()
    return start(node, "enois-worker", CP_ENDPOINT=f"http://127.0.0.1:{cp_port}", WORKER_NODE_ID=node,
                 WORKER_TOKEN=token, WORKER_APPS_ENABLED="true", WORKER_APP_MODE=mode,
                 WORKER_BACKEND_ENDPOINT=backend, WORKER_TASK_DELAY_MS=delay)


def png_fixture(width, height, color):
    def chunk(kind, payload):
        value = kind + payload
        return struct.pack(">I", len(payload)) + value + struct.pack(">I", zlib.crc32(value))

    pixels = (b"\0" + bytes(color) * width) * height
    header = struct.pack(">IIBBBBB", width, height, 8, 6, 0, 0, 0)
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", header) + chunk(b"tEXt", b"Fixture\0private-metadata")
            + chunk(b"IDAT", zlib.compress(pixels)) + chunk(b"IEND", b""))


try:
    start("etcd", [etcd_binary(), "--name", "test", "--data-dir", str(logs / "etcd"),
                   "--listen-client-urls", f"http://127.0.0.1:{etcd_port}",
                   "--advertise-client-urls", f"http://127.0.0.1:{etcd_port}",
                   "--listen-peer-urls", f"http://127.0.0.1:{peer_port}",
                   "--initial-advertise-peer-urls", f"http://127.0.0.1:{peer_port}",
                   "--initial-cluster", f"test=http://127.0.0.1:{peer_port}"])
    start("gateway", "enois-gateway", GATEWAY_KEY_FILE=str(key), GATEWAY_HTTP_HOST="127.0.0.1",
          GATEWAY_HTTP_PORT=str(gateway_port), GATEWAY_TUNNEL_PORT=str(tunnel_port))
    data_env = dict(DATA_OPERATOR_TOKEN_FILE=str(write_key), DATA_KEY_FILE=str(data_key), DATA_DIR=str(logs / "database"),
                    DATA_PORT=str(data_port), DATA_APP_ID="demo", DATA_MAX_JOBS="13")
    start("data", "enois-data", **data_env)
    start("cp", "enois-cp", **cp_env)
    eventually(lambda: ctl("nodes").returncode == 0, "CP ready")
    eventually(lambda: ctl("platform").returncode == 0, "durable controller ready")
    assert "RPC failed: 7" in ctl("deploy", "demo", "1.0.0", "worker-a", success=False).stdout
    ctl("grant", "data-01", "data-service", "trusted")
    ctl("data-service", "data-01", f"http://127.0.0.1:{data_port}", "1.0.0")
    for node in ("worker-a", "worker-b", "worker-c"):
        ctl("grant", node, "backend-replica", "trusted", "1", "none", "demo", "1.0.0,9.9.9")
        start_worker(node)
    png_kind = "media.thumbnail.png.v1"
    assert "RPC failed: 7" in ctl("grant", "wrong-role", "worker", "trusted", "1", png_kind, success=False).stdout
    assert "RPC failed: 7" in ctl("grant", "untrusted", "media-processor", "community", "1", png_kind, success=False).stdout
    ctl("grant", "helper", "worker,media-processor", "trusted", "2", f"text.uppercase.v1,media.invert.v1,{png_kind}")
    start_worker("helper", "2500")
    eventually(lambda: all(f'node_id: "{node}"' in ctl("nodes").stdout for node in ("worker-a", "worker-b", "worker-c", "helper")), "four agents joined")
    ctl("deploy", "demo", "9.9.9", "worker-a,worker-b,worker-c", "2", "data-01")
    eventually(lambda: "unsupported example version" in ctl("deployments").stdout, "unsupported artifact unready")
    assert request("/apps/demo/version")[0] == 503
    ctl("rollback", "demo", success=False)  # First deployment has no prior version.
    ctl("deploy", "demo", "1.0.0", "worker-a,worker-b,worker-c", "2", "data-01")
    eventually(both_ready, "two ready backend replicas")
    assert "helper" not in {request("/apps/demo/version")[1].get("x-enois-worker") for _ in range(8)}
    print("M3: role admission, version rejection, two replicas and specialized helper passed", flush=True)
    assert request("/apps/demo/records/greeting", "PUT", b"unauthorized")[0] == 403
    auth = {"Authorization": "Bearer " + write_key.read_text()}
    value = "shared data — É Nóis".encode()
    assert request("/apps/demo/records/greeting", "PUT", value, auth)[0] == 200
    reads(value, expected)
    latencies = []
    def timed_read(_):
        began = time.monotonic()
        result = request("/apps/demo/records/greeting")
        latencies.append((time.monotonic() - began) * 1000)
        return result
    with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool:
        replies = list(pool.map(timed_read, range(16)))
    assert all(status == 200 and body == value for status, _, body in replies), replies
    latencies.sort()
    print(f"M3 load fixture: REST latency p50={latencies[8]:.1f}ms p95={latencies[15]:.1f}ms, four clients, single data-store owner, no JDBC connections", flush=True)
    assert request("/apps/demo/records/big", "PUT", b"x" * (1024*1024+1), auth)[0] == 413
    assert request("/apps/demo/posts/post-1", "PUT", b"hello task", auth)[0] == 201
    eventually(lambda: job_status("post-1", "RUNNING"), "delegated text task claimed")
    assert request("/apps/demo/posts/post-1", "PUT", b"hello task", auth)[0] == 200
    assert request("/apps/demo/posts/post-1", "PUT", b"different", auth)[0] == 409
    eventually(lambda: job_status("post-1", "SUCCEEDED"), "renewed task completes")
    assert 'HELLO TASK' in ctl("job", "post-1").stdout
    # Kill the helper during an attempt. A restarted approved helper reclaims after expiry.
    assert request("/apps/demo/posts/interrupted", "PUT", b"recover me", auth)[0] == 201
    eventually(lambda: job_status("interrupted", "RUNNING"), "helper has in-flight attempt")
    stop("helper", abrupt=True)
    reads(value, expected)
    start_worker("helper")
    recovered = eventually(lambda: job_status("interrupted", "SUCCEEDED"), "interrupted helper task recovered")
    assert "attempts: 2" in recovered, recovered
    image = b"P5\n2 2\n255\n" + bytes([0, 42, 100, 255])
    assert request("/apps/demo/media/quarantine/image", "PUT", image, auth)[0] == 201
    assert data("/media/published/image-job")[0] == 404
    assert request("/apps/demo/jobs/image-job?kind=media.invert.v1&input=image", "POST", b"", auth)[0] == 201
    eventually(lambda: job_status("image-job", "SUCCEEDED"), "specialized media processing and publication")
    assert data("/media/published/image-job", headers={"Range": "bytes=11-12"})[2] == bytes([255, 213])
    assert data("/media/published/image-job", headers={"Range": "bytes=999-"})[0] == 416
    print("M3: atomic handoff, deduplication, lease renewal, interrupted attempt recovery, media quarantine/publication/ranges passed", flush=True)

    stop("helper", abrupt=True)
    png = png_fixture(128, 64, (200, 40, 20, 255))
    png_auth = auth | {"Content-Type": "image/png"}
    quarantine = "/apps/demo/media/quarantine/thumbnail-source"
    submit_thumbnail = f"/apps/demo/jobs/thumbnail?kind={png_kind}&input=thumbnail-source"
    thumb = "/media/published/thumbnail"
    assert request(quarantine, "PUT", png[:-1], png_auth)[0] == 400
    assert request(quarantine, "PUT", png_fixture(1025, 1, (0, 0, 0, 0)), png_auth)[0] == 400
    assert request("/apps/demo/records/thumbnail-source", "PUT", png, auth)[0] == 200
    assert request(submit_thumbnail, "POST", b"", auth)[0] == 400
    assert request("/apps/demo/records/thumbnail-source", "DELETE", headers=auth)[0] == 204
    assert request(quarantine, "PUT", png, png_auth)[0] == 201
    assert request("/apps/demo/records/thumbnail-source")[0] == 404
    assert request(submit_thumbnail, "POST", b"", auth)[0] == 201
    assert request(submit_thumbnail, "POST", b"", auth)[0] == 200
    assert data(thumb)[0] == 404
    reads(value, expected)
    start_worker("helper", "3000")
    eventually(lambda: job_status("thumbnail", "RUNNING"), "PNG thumbnail is claimed")
    stop("helper", abrupt=True)
    assert data(thumb)[0] == 404
    reads(value, expected)
    start_worker("helper")
    finished = eventually(lambda: job_status("thumbnail", "SUCCEEDED"), "PNG thumbnail recovers after helper loss")
    assert "attempts: 2" in finished and "input: " not in finished and "result: " not in finished
    status, headers, thumbnail = data(thumb)
    assert status == 200 and headers["content-type"] == "image/png"
    assert thumbnail.startswith(b"\x89PNG\r\n\x1a\n") and struct.unpack(">II", thumbnail[16:24]) == (96, 48)
    assert b"private-metadata" not in thumbnail
    assert data(thumb, headers={"Range": "bytes=0-7"})[2] == thumbnail[:8]
    assert request(quarantine, "PUT", png_fixture(32, 24, (0, 0, 0, 255)), png_auth)[0] == 201
    assert data(thumb)[0] == 404
    assert request(submit_thumbnail, "POST", b"", auth)[0] == 409
    print("J7: private PNG thumbnail resize, helper recovery and revision fencing passed", flush=True)

    stop("data", abrupt=True)
    eventually(lambda: request("/apps/demo/healthz")[0] != 200, "dependency outage withdraws readiness")
    start("data", "enois-data", **data_env)
    expected = eventually(healthy_replicas, "data recovery")
    eventually(lambda: reads(value, expected), "data recovery reaches both replicas")
    assert "SUCCEEDED" in ctl("job", "image-job").stdout
    stop("cp", abrupt=True)
    eventually(lambda: request("/apps/demo/version")[0] == 503, "bounded controller lease expires", timeout=15)
    start("cp", "enois-cp", **cp_env)
    expected = eventually(healthy_replicas, "CP restart restores desired state without redeploy", timeout=45)
    eventually(lambda: reads(value, expected), "CP recovery reaches both replicas")
    assert "desired_replicas: 2" in ctl("deployments").stdout
    lost = sorted(expected)[0]
    stop(lost, abrupt=True)
    expected = {"worker-a", "worker-b", "worker-c"} - {lost}
    eventually(both_ready, "lost replica replaced from spare pool")
    eventually(lambda: reads(value, expected), "spare serves shared records")
    drained = sorted(expected)[0]
    survivor = next(iter(expected - {drained}))
    ctl("drain", drained)
    eventually(lambda: request("/apps/demo/version")[1].get("x-enois-worker") == survivor, "replica drain")
    time.sleep(3)
    reads(value, {survivor})
    ctl("resume", drained)
    eventually(both_ready, "replica resumes")
    # Helpers are optional for REST; without them durable work queues within its bound.
    ctl("drain", "helper")
    time.sleep(2)
    assert request("/apps/demo/posts/cancelled", "PUT", b"cancel", auth)[0] == 201
    ctl("cancel-job", "cancelled")
    assert "CANCELLED" in ctl("job", "cancelled").stdout
    stop("helper")
    reads(value, expected)
    for i in range(8):
        assert request(f"/apps/demo/posts/queued-{i}", "PUT", b"pending", auth)[0] == 201
    assert request("/apps/demo/posts/overflow", "PUT", b"must reject", auth)[0] == 503
    reads(value, expected)
    metrics = data("/metrics")[2]
    assert b"enois_jobs_queued 8" in metrics and b"enois_jdbc_connections 0" in metrics, metrics
    print(metrics.decode().strip(), flush=True)
    ctl("undeploy", "demo")
    eventually(lambda: request("/apps/demo/version")[0] == 503, "undeploy withdraws tunnels")
    # Preserve the M2 operator-owned loopback HTTP adapter contract.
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
        ctl("grant", "external-replica", "backend-replica", "trusted", "1", "none", "external", "2.3.4")
        start_worker("external-replica", mode="http", backend=f"http://127.0.0.1:{external_port}")
        eventually(lambda: 'node_id: "external-replica"' in ctl("nodes").stdout, "external backend node joins")
        ctl("deploy", "external", "2.3.4", "external-replica", "1", "data-01")
        eventually(lambda: request("/apps/external/custom?hello=world")[2] == b"operator backend: /custom?hello=world", "generic HTTP backend reached")
        payload = b'{"generic":true}'
        status, headers, body = request("/apps/external/custom", "POST", payload, {"Content-Type": "application/json"})
        assert status == 200 and body == payload and headers["content-type"] == "application/json"
        ctl("undeploy", "external")
    finally:
        external.shutdown()
        external.server_close()
    print(f"M3 passed: durable desired state, roles, replica replacement/drain, direct data API, bounded jobs, cancellation, media, CP/data/helper recovery and overload. Logs: {logs}", flush=True)
except BaseException:
    print(f"Application test logs: {logs}", file=sys.stderr)
    raise
finally:
    for name in reversed(list(processes)):
        stop(name)
    for handle in handles:
        handle.close()
