#!/usr/bin/env python3
"""J6 process acceptance with genuine Java launchers, HTTPS and a persistent H2 fixture."""
import argparse
import base64
from contextlib import ExitStack, closing
import hashlib
import hmac
from email import message_from_bytes, policy
from http.client import HTTPConnection
from http.cookiejar import CookieJar
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import os
from queue import Queue
import re
import secrets
import socket
import ssl
from socketserver import BaseRequestHandler, ThreadingTCPServer
import subprocess
import tempfile
import threading
import time
from urllib.error import HTTPError
from urllib.parse import parse_qs, urlsplit
from urllib.request import HTTPSHandler, HTTPCookieProcessor, Request, build_opener


def execute(args, **kwargs):
    return subprocess.run(args, check=True, capture_output=True, timeout=35, **kwargs)


def ports(count):
    with ExitStack() as stack:
        sockets = [stack.enter_context(socket.socket()) for _ in range(count)]
        for sock in sockets:
            sock.bind(("127.0.0.1", 0))
        return [sock.getsockname()[1] for sock in sockets]


def wait_until(check, description, timeout=45):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            result = check()
            if result:
                return result
        except (OSError, subprocess.CalledProcessError):
            pass
        time.sleep(.2)
    raise AssertionError(f"timed out: {description}")


def fixture_certificate(root, java):
    request = root / "openssl.cnf"
    request.write_text("[req]\ndistinguished_name=dn\nx509_extensions=ext\nprompt=no\n"
                       "[dn]\nCN=127.0.0.1\n[ext]\nsubjectAltName=IP:127.0.0.1\n")
    cert, key, trust = (root / name for name in ("tls.crt", "tls.key", "trust.jks"))
    execute(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
             "-config", str(request), "-keyout", str(key), "-out", str(cert)])
    execute([str(java.with_name("keytool")), "-importcert", "-noprompt", "-alias", "j6",
             "-file", str(cert), "-keystore", str(trust), "-storetype", "JKS", "-storepass:env", "J6_STORE"],
            env=os.environ | {"J6_STORE": secrets.token_urlsafe()})
    pin = hashlib.sha256(ssl.PEM_cert_to_DER_cert(cert.read_text())).hexdigest()
    return cert, key, trust, pin


class GatewayProxy(BaseHTTPRequestHandler):
    def relay(self):
        with closing(HTTPConnection("127.0.0.1", self.server.gateway_port, timeout=10)) as connection:
            body = self.rfile.read(int(self.headers.get("Content-Length", "0")))
            connection.request(self.command, self.path, body=body, headers=dict(self.headers))
            response = connection.getresponse()
            payload = response.read()
            self.send_response(response.status)
            for name, value in response.getheaders():
                if name.lower() not in {"connection", "content-length", "date", "server", "transfer-encoding"}:
                    self.send_header(name, value)
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

    do_GET = do_POST = do_OPTIONS = relay

    def log_message(self, *_):
        pass


class SignupMailRelay(BaseRequestHandler):
    def handle(self):
        connection = self.request
        connection.settimeout(5)
        stream = connection.makefile("rb")
        secure = authenticated = False
        try:
            connection.sendall(b"220 fixture ESMTP\r\n")
            while line := stream.readline(65536):
                command, _, arguments = line.strip().partition(b" ")
                verb = command.upper()
                if verb == b"EHLO":
                    capability = b"AUTH PLAIN" if secure else b"STARTTLS"
                    connection.sendall(b"250-fixture\r\n250 " + capability + b"\r\n")
                elif verb == b"STARTTLS" and not secure:
                    connection.sendall(b"220 Ready\r\n")
                    stream.close()
                    connection = self.server.tls.wrap_socket(connection, server_side=True)
                    stream = connection.makefile("rb")
                    secure = True
                elif verb == b"AUTH" and secure:
                    mechanism, _, value = arguments.partition(b" ")
                    if mechanism.upper() == b"PLAIN" and not value:
                        connection.sendall(b"334 \r\n")
                        value = stream.readline(65536).strip()
                    authenticated = mechanism.upper() == b"PLAIN" and any(
                        hmac.compare_digest(value, credential) for credential in self.server.auth)
                    connection.sendall(b"235 Authenticated\r\n" if authenticated else b"535 Invalid credentials\r\n")
                elif verb == b"QUIT":
                    connection.sendall(b"221 Goodbye\r\n")
                    return
                elif not authenticated:
                    connection.sendall(b"530 Authentication required\r\n")
                elif verb == b"DATA":
                    connection.sendall(b"354 End with dot\r\n")
                    lines = []
                    while chunk := stream.readline(65536):
                        if chunk == b".\r\n":
                            self.server.messages.put(b"".join(lines))
                            connection.sendall(b"250 Accepted\r\n")
                            break
                        lines.append(chunk[1:] if chunk.startswith(b"..") else chunk)
                else:
                    connection.sendall(b"250 OK\r\n")
        finally:
            stream.close()
            connection.close()


def signup_mail_token(relay, expected_origin):
    message = message_from_bytes(relay.messages.get(timeout=5), policy=policy.default)
    html = message.get_body(preferencelist=("html",)).get_content()
    link = re.search(r'href="([^"]+/auth/verify\?token=[^"]+)"', html)
    assert link, "the signup email did not contain a confirmation link"
    url = urlsplit(link.group(1))
    assert url.scheme + "://" + url.netloc == expected_origin
    return parse_qs(url.query)["token"][0]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for argument in ("runtime", "replica-jar", "data-jar", "h2-jar", "java", "etcd"):
        parser.add_argument("--" + argument, required=True, type=lambda path: Path(path).resolve(strict=True))
    args = parser.parse_args()
    root = Path(tempfile.mkdtemp(prefix="ej6-", dir=Path("/tmp").resolve()))
    cert, tls_key, trust, pin = fixture_certificate(root, args.java)
    java_trust = [f"-Djavax.net.ssl.trustStore={trust}", "-Djavax.net.ssl.trustStoreType=JKS"]
    java_tls = ["--server.ssl.enabled=true", f"--server.ssl.certificate=file:{cert}",
                f"--server.ssl.certificate-private-key=file:{tls_key}"]
    runtime = args.runtime / "bin"
    cp, gateway, tunnel, data, etcd, etcd_peer, *replica_ports = ports(9)
    processes = {}
    network = f"http://127.0.0.1:{etcd}"
    data_endpoint = f"https://127.0.0.1:{data}"
    origin = "https://frontend.example.invalid"
    admin = secrets.token_hex(32)
    for name in ("gateway.key", "data.key"):
        path = root / name
        path.touch(0o600)
        path.write_text(secrets.token_hex(32))
    env = {key: os.environ[key] for key in ("PATH", "TMPDIR", "LANG") if key in os.environ}
    env |= {"HOME": str(root), "JAVA_TOOL_OPTIONS": "-XX:ActiveProcessorCount=2"}

    def start(name, argv, settings=None):
        with (root / f"{name}.log").open("ab") as log:
            processes[name] = subprocess.Popen(argv, cwd=root, env=env | (settings or {}),
                                                stdout=log, stderr=subprocess.STDOUT)

    def stop(name, crash=False):
        process = processes.pop(name)
        if process.poll() is None:
            process.kill() if crash else process.terminate()
            try:
                process.wait(timeout=12)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=5)

    def ctl(*argv):
        return execute([runtime / "enoisctl", *argv], cwd=root, text=True,
                       env=env | {"CP_ENDPOINT": f"http://127.0.0.1:{cp}",
                                  "CP_ADMIN_TOKEN": admin, "CP_TIMEOUT_MS": "8000"}).stdout

    db_url = f"jdbc:h2:file:{root / 'j6'};MODE=MySQL;DB_CLOSE_DELAY=-1"
    mail = ThreadingTCPServer(("127.0.0.1", 0), SignupMailRelay)
    mail.daemon_threads = True
    mail.tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    mail.tls.load_cert_chain(cert, tls_key)
    mail.messages = Queue()
    mail_user, mail_password = "fixture-sender@example.invalid", secrets.token_urlsafe(24)
    mail.auth = tuple(base64.b64encode(f"{identity}\0{mail_user}\0{mail_password}".encode())
                      for identity in ("", mail_user))
    threading.Thread(target=mail.serve_forever, daemon=True).start()
    data_command = [args.java, *java_trust, f"-Dloader.path={args.h2_jar}", "-cp", args.data_jar,
                    "org.springframework.boot.loader.launch.PropertiesLauncher", "--spring.profiles.active=dev",
                    "--server.address=127.0.0.1", f"--server.port={data}", f"--spring.datasource.url={db_url}",
                    "--rede.auth.cookie-secure=true", "--rede.auth.signup-enabled=true", f"--rede.frontend.url={origin}",
                    "--spring.mail.host=127.0.0.1", f"--spring.mail.port={mail.server_address[1]}",
                    f"--spring.mail.username={mail_user}", "--spring.mail.properties.mail.smtp.ssl.checkserveridentity=true",
                    f"--rede.dados.chave-arquivo={root / 'data.key'}", *java_tls]
    data_env = {"MAIL_PASSWORD": mail_password,
                "REDE_SECURITY_ENCRYPTION_KEY": base64.b64encode(secrets.token_bytes(32)).decode()}

    def data_ready():
        process = processes["data"]
        assert process.poll() is None, f"data exited, see {root / 'data.log'}"
        return "Started DadosApplication" in (root / "data.log").read_text()

    proxy = None
    print(f"J6 logs: {root}", flush=True)
    try:
        start("data", data_command, data_env)
        wait_until(data_ready, "data schema initialized")
        stop("data")
        (root / "data.log").unlink()
        account = "j6-browser@example.invalid"
        password = secrets.token_urlsafe(24)
        salt = secrets.token_bytes(16)
        digest = hashlib.pbkdf2_hmac("sha256", password.encode(), salt, 120000)
        salt_text, digest_text = (base64.b64encode(value).decode() for value in (salt, digest))
        seed = root / "seed.sql"
        seed.write_text("insert into users (id, username, name, email, open_to_work, is_mentor, created_at, updated_at,"
                        " email_verified_at, birth_date) values ('j6-user','j6-user','J6',"
                        f"'{account}',false,false,timestamp '2020-01-01 00:00:00',current_timestamp,current_timestamp, date '1990-01-01');\n"
                        "insert into user_credentials (user_id,email,password_hash,created_at,updated_at) "
                        f"values ('j6-user','{account}','120000:{salt_text}:{digest_text}',current_timestamp,current_timestamp);\n")
        execute([args.java, "-cp", args.h2_jar, "org.h2.tools.RunScript", "-url", db_url,
                 "-user", "sa", "-script", seed])
        seed.unlink()
        start("data", data_command, data_env)
        wait_until(data_ready, "data restarted with fixture")

        start("etcd", [args.etcd, "--name", "j6", "--data-dir", str(root / "etcd"),
                       "--listen-client-urls", network, "--advertise-client-urls", network,
                       "--listen-peer-urls", f"http://127.0.0.1:{etcd_peer}",
                       "--initial-advertise-peer-urls", f"http://127.0.0.1:{etcd_peer}",
                       "--initial-cluster", f"j6=http://127.0.0.1:{etcd_peer}"])
        start("gateway", [runtime / "enois-gateway"], {"GATEWAY_KEY_FILE": str(root / "gateway.key"),
              "GATEWAY_HTTP_HOST": "127.0.0.1", "GATEWAY_HTTP_PORT": str(gateway),
              "GATEWAY_TUNNEL_PORT": str(tunnel), "GATEWAY_JAVA_FRONTEND": "true"})
        start("cp", [runtime / "enois-cp"], {"CP_PORT": str(cp), "CP_BACKEND_PORT": "0", "CP_ADMIN_TOKEN": admin,
              "CP_ENROLLMENT_FILE": str(root / "workers.properties"), "ETCD_ENDPOINT": network,
              "CP_GATEWAY_ENDPOINT": f"http://127.0.0.1:{tunnel}", "CP_GATEWAY_KEY_FILE": str(root / "gateway.key"),
              "CP_DATA_KEY_FILE": str(root / "data.key"), "CP_HEARTBEAT_INTERVAL_MS": "200", "CP_OFFLINE_TIMEOUT_MS": "2000",
              "CP_TUNNEL_TTL_MS": "10000", "CP_POLL_INTERVAL_MS": "500", "CP_CONTROLLER_LEASE_MS": "10000"})
        wait_until(lambda: ctl("platform"), "CP ready")
        ctl("grant", "data-j6", "data-service", "trusted")
        ctl("data-service", "data-j6", data_endpoint, "1.0.0")
        nodes = ("java-a", "java-b", "java-c")
        digest = hashlib.sha256(args.replica_jar.read_bytes()).hexdigest()
        for node, port in zip(nodes, replica_ports):
            private = root / node
            private.mkdir(mode=0o700)
            sock = str(private / "ctx.sock")
            ctl("grant", node, "backend-replica", "trusted", "1", "none", "enois-backend", "0.1.0")
            start(node + "-agent", [runtime / "enois-worker"], {
                "CP_ENDPOINT": f"http://127.0.0.1:{cp}", "WORKER_NODE_ID": node,
                "WORKER_TOKEN": ctl("register", node).strip(), "WORKER_APPS_ENABLED": "true", "WORKER_APP_MODE": "java",
                "WORKER_BACKEND_ENDPOINT": f"https://127.0.0.1:{port}", "WORKER_JAVA_CONTEXT_SOCKET": sock,
                "WORKER_JAVA_VERSION": "0.1.0", "WORKER_JAVA_ARTIFACT": str(args.replica_jar),
                "WORKER_JAVA_ARTIFACT_SHA256": digest, "WORKER_JAVA_TLS_CERT_SHA256": pin})
            start(node, [args.java, *java_trust, "-jar", args.replica_jar, f"--server.port={port}", *java_tls,
                         f"--rede.replica.context-socket={sock}", f"--rede.replica.cors-origins={origin}"])
        wait_until(lambda: all(f'node_id: "{node}"' in ctl("nodes") for node in nodes), "three Java agents joined")
        ctl("deploy", "enois-backend", "0.1.0", ",".join(nodes), "2", "data-j6")

        public = ssl.create_default_context(cafile=str(cert))
        server_tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        server_tls.load_cert_chain(cert, tls_key)
        proxy = ThreadingHTTPServer(("127.0.0.1", 0), GatewayProxy)
        proxy.gateway_port = gateway
        proxy.socket = server_tls.wrap_socket(proxy.socket, server_side=True)
        threading.Thread(target=proxy.serve_forever, daemon=True).start()
        jar = CookieJar()
        browser = build_opener(HTTPSHandler(context=public), HTTPCookieProcessor(jar))
        bare = build_opener(HTTPSHandler(context=public))
        url = f"https://127.0.0.1:{proxy.server_port}/api"

        def request(path, expected, method="GET", body=None, headers=None, client=browser):
            request = Request(url + path, data=body, method=method, headers={"Origin": origin} | (headers or {}))
            try:
                reply = client.open(request, timeout=8)
            except HTTPError as error:
                reply = error
            with closing(reply):
                assert reply.status == expected, (method, path, reply.status, expected)
                return reply.headers, reply.read()

        seen = set()

        def ready_pair():
            try:
                headers, _ = request("/auth/me", 401)
            except AssertionError:
                return False
            seen.add(headers["X-Enois-Worker"])
            return len(seen) == 2

        wait_until(ready_pair, "two ready Java replicas")
        initial = set(seen)
        spare, = set(nodes) - initial
        direct_port = replica_ports[nodes.index(next(iter(initial)))]
        direct = Request(f"https://127.0.0.1:{direct_port}/auth/login", data=b"{}", method="POST",
                         headers={"Content-Type": "application/json", "X-Enois-Client-IP": "198.51.100.1",
                                  "X-Enois-Ingress-Proof": "0" * 64})
        try:
            with closing(bare.open(direct, timeout=8)):
                raise AssertionError("replica accepted a forged ingress context")
        except HTTPError as failure:
            assert failure.code == 503
            failure.close()
        preflight, _ = request("/auth/login", 200, "OPTIONS", headers={
            "Access-Control-Request-Method": "POST", "Access-Control-Request-Headers": "Content-Type,X-CSRF-Protection"})
        assert preflight["Access-Control-Allow-Origin"] == origin
        assert preflight["Access-Control-Allow-Credentials"] == "true"
        auth_headers = {"Content-Type": "application/json", "X-CSRF-Protection": "1"}

        registration_jar = CookieJar()
        registration = build_opener(HTTPSHandler(context=public), HTTPCookieProcessor(registration_jar))
        _, config = request("/auth/config", 200, client=registration)
        assert json.loads(config)["captchaMode"] == "CHALLENGE"
        device = {"X-Device-Fingerprint": secrets.token_hex(32)}
        _, challenge_body = request("/v1/auth/signup-challenge?source=fixture", 200, headers=device, client=registration)
        challenge = json.loads(challenge_body)
        question = re.search(r"(\d+)\s*\+\s*(\d+)", challenge["question"])
        assert question, "unexpected fixture challenge"
        time.sleep(3.1)
        new_account = f"signup-{secrets.token_hex(8)}@example.invalid"
        signup = {"name": "Signup Fixture", "email": new_account, "password": secrets.token_urlsafe(24),
                  "acceptedTerms": True, "birthDate": "1990-01-01",
                  "challengeId": challenge["challengeId"], "challengeAnswer": sum(map(int, question.groups()))}
        signup_headers = auth_headers | device | {"Idempotency-Key": secrets.token_hex(16)}
        _, rejected = request("/auth/signup", 400, "POST", json.dumps(signup).encode(),
                              signup_headers | {"X-Device-Fingerprint": secrets.token_hex(32)}, registration)
        assert json.loads(rejected)["code"] == "SIGNUP_CAPTCHA_INVALID"
        headers_a, registered = request("/auth/signup", 201, "POST",
                                        json.dumps(signup).encode(), signup_headers, registration)
        headers_b, replay = request("/auth/signup", 201, "POST",
                                    json.dumps(signup).encode(), signup_headers, registration)
        assert headers_a["X-Enois-Worker"] != headers_b["X-Enois-Worker"]
        assert json.loads(registered) == json.loads(replay)
        assert json.loads(registered)["emailSent"] is True
        request("/auth/me", 401, client=registration)
        token = signup_mail_token(mail, origin)
        assert mail.messages.empty(), "signup replay sent a second email"
        verification = json.dumps({"token": token}).encode()
        issued, _ = request("/auth/email/verify", 200, "POST", verification, auth_headers, registration)
        assert len(issued.get_all("Set-Cookie")) == 3
        _, registered_session = request("/auth/me", 200, client=registration)
        assert json.loads(registered_session)["emailVerified"] is True
        request("/auth/email/resend", 202, "POST", json.dumps({"email": "missing@example.invalid"}).encode(),
                auth_headers, registration)

        headers, login = request("/auth/login", 200, "POST",
                                 json.dumps({"email": account, "password": password}).encode(), auth_headers)
        cookies = headers.get_all("Set-Cookie")
        assert len(cookies) == 3 and all("Secure" in cookie and "HttpOnly" in cookie for cookie in cookies)
        assert json.loads(login)["user"]["id"] == "j6-user"
        assert "token" not in json.loads(login) and "refreshToken" not in json.loads(login)

        old_refresh = next(cookie.value for cookie in jar if cookie.name == "enois_refresh")
        request("/auth/refresh", 403, "POST", b"")
        request("/auth/refresh", 200, "POST", b"", auth_headers)
        assert next(cookie.value for cookie in jar if cookie.name == "enois_refresh") != old_refresh
        request("/auth/refresh", 401, "POST", b"", auth_headers | {"Cookie": "enois_refresh=" + old_refresh}, bare)

        publication = b'{"type":"INSIGHT","content":"Publicacao do ensaio J6","topic":"TECNOLOGIA"}'
        idem = auth_headers | {"Idempotency-Key": secrets.token_hex(16)}
        writes, result = request("/feed/posts", 201, "POST", publication, idem)
        post = "/feed/posts/" + json.loads(result)["id"]
        writer = writes["X-Enois-Worker"]
        other, = initial - {writer}

        def reads(worker):
            headers, payload = request(post, 200)
            assert json.loads(payload)["id"] == json.loads(result)["id"]
            return headers["X-Enois-Worker"] == worker

        wait_until(lambda: reads(other), "post visible on the other replica")
        stop(writer, crash=True)

        after_failure = set()

        def replacement():
            try:
                headers, body = request(post, 200)
            except AssertionError:
                return False
            assert json.loads(body)["id"] == json.loads(result)["id"]
            worker = headers["X-Enois-Worker"]
            if worker in {other, spare}:
                after_failure.add(worker)
            return after_failure == {other, spare}

        wait_until(replacement, "spare replaces the stopped Java process", timeout=60)
        _, replay = request("/feed/posts", 201, "POST", publication, idem)
        assert replay == result
        request("/feed/posts", 409, "POST", publication.replace(b"ensaio", b"outro"), idem)
        access = next(cookie.value for cookie in jar if cookie.name == "enois_session")
        request("/auth/logout", 200, "POST", b"", auth_headers | {"Idempotency-Key": secrets.token_hex(16)})
        assert all(cookie.name not in {"enois_session", "enois_refresh"} for cookie in jar)
        request("/auth/me", 401)
        request("/auth/me", 401, headers={"X-Session-Token": access}, client=bare)
        request(post, 200)
        stop("data")
        counts = execute([args.java, "-cp", args.h2_jar, "org.h2.tools.Shell", "-url", db_url, "-user", "sa",
                          "-password", "", "-sql",
                          "select count(*) as POST_EVENTS from outbox_events e join posts p on e.aggregate_id=p.id "
                          "where p.author_id='j6-user' and e.event_type='PostPublished'"], text=True).stdout
        assert counts.splitlines()[1].strip() == "1", "publication produced more than one outbox event"
        print("J6 H2 passed: verified signup, session lifecycle, publication, spare takeover and durable replay")
    finally:
        if proxy is not None:
            proxy.shutdown()
            proxy.server_close()
        for name in reversed(tuple(processes)):
            stop(name)
        mail.shutdown()
        mail.server_close()


if __name__ == "__main__":
    main()
