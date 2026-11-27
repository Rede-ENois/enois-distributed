#!/usr/bin/env python3
"""J6 process acceptance with HTTPS, Java replicas and either H2 or native MariaDB."""
import argparse
import base64
from contextlib import ExitStack, closing
from datetime import datetime
import hashlib
from email import message_from_bytes, policy
from http.client import HTTPConnection
from http.cookiejar import CookieJar
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import os
import re
import secrets
import socket
import ssl
import subprocess
import tempfile
import threading
import time
from urllib.error import HTTPError
from urllib.parse import parse_qs, urlsplit
from urllib.request import HTTPSHandler, HTTPCookieProcessor, Request, build_opener
from zoneinfo import ZoneInfo

from smtp_fixture import start_smtp_fixture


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


def signup_mail_token(relay, expected_origin):
    message = message_from_bytes(relay.messages.get(timeout=5), policy=policy.default)
    content = message.get_body(preferencelist=("html", "plain")).get_content()
    link = re.search(r'https://[^\s"<>]+/auth/verify\?token=[\w-]+', content)
    assert link, "the signup email did not contain a confirmation link"
    url = urlsplit(link.group())
    assert url.scheme + "://" + url.netloc == expected_origin
    return parse_qs(url.query)["token"][0]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for argument in ("runtime", "replica-jar", "data-jar", "java", "etcd"):
        parser.add_argument("--" + argument, required=True, type=lambda path: Path(path).resolve(strict=True))
    database = parser.add_mutually_exclusive_group(required=True)
    database.add_argument("--h2-jar", type=lambda path: Path(path).resolve(strict=True))
    database.add_argument("--native-mariadb", action="store_true")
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
    mail_user, mail_password = "fixture-sender@example.invalid", secrets.token_urlsafe(24)
    mail = start_smtp_fixture(cert, tls_key, mail_user, mail_password)
    data_command = [args.java, *java_trust, f"-Dloader.path={args.h2_jar}", "-cp", args.data_jar,
                    "org.springframework.boot.loader.launch.PropertiesLauncher", "--spring.profiles.active=dev",
                    "--server.address=127.0.0.1", f"--server.port={data}", f"--spring.datasource.url={db_url}",
                    "--rede.auth.cookie-secure=true", "--rede.auth.signup-enabled=true", f"--rede.frontend.url={origin}",
                    "--spring.mail.host=127.0.0.1", f"--spring.mail.port={mail.server_address[1]}",
                    f"--spring.mail.username={mail_user}", "--spring.mail.properties.mail.smtp.ssl.checkserveridentity=true",
                    f"--rede.dados.chave-arquivo={root / 'data.key'}", *java_tls]
    factor_key = base64.b64encode(secrets.token_bytes(32)).decode()
    data_env = {"MAIL_PASSWORD": mail_password, "REDE_SECURITY_ENCRYPTION_KEY": factor_key}

    def data_ready():
        process = processes["data"]
        assert process.poll() is None, f"data exited, see {root / 'data.log'}"
        return "Started DadosApplication" in (root / "data.log").read_text()

    def bootstrap_mariadb():
        def private_file(name, value):
            path = root / name
            with os.fdopen(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w") as output:
                output.write(value + "\n")
            return path

        mariadb_port, = ports(1)
        socket_path = root / "maria.sock"
        datadir = root / "maria"
        execute(["mariadb-install-db", "--no-defaults", f"--datadir={datadir}",
                 "--auth-root-authentication-method=normal", "--skip-test-db"])
        start("mariadb", ["mariadbd", "--no-defaults", f"--datadir={datadir}", f"--socket={socket_path}",
                           f"--pid-file={root / 'maria.pid'}", f"--port={mariadb_port}", "--bind-address=127.0.0.1",
                           "--skip-name-resolve", "--default-time-zone=-03:00", f"--ssl-cert={cert}", f"--ssl-key={tls_key}"])
        command = ["mariadb", "--no-defaults", f"--socket={socket_path}", "-u", "root", "-N", "-B"]

        def sql(source):
            return execute(command, input=source, text=True).stdout

        wait_until(lambda: sql("SELECT 1"), "disposable MariaDB")
        password = secrets.token_hex(32)
        sql("CREATE DATABASE j6 CHARACTER SET utf8mb4 COLLATE utf8mb4_uca1400_ai_ci;"
            f"CREATE USER 'j6_owner'@'127.0.0.1' IDENTIFIED BY '{password}' REQUIRE SSL;"
            "GRANT ALL ON j6.* TO 'j6_owner'@'127.0.0.1';")
        url = (f"jdbc:mariadb://127.0.0.1:{mariadb_port}/j6?sslMode=verify-full&serverSslCert={cert}"
               "&connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&preserveInstants=true")
        bootstrap = [item for item in data_command if not str(item).startswith(("-Dloader.path", "--spring.profiles.",
                                                                                 "--spring.datasource.url="))]
        bootstrap += ["--spring.profiles.active=hml", f"--spring.datasource.url={url}",
                      "--spring.datasource.username=j6_owner", "--spring.flyway.enabled=true",
                      "--spring.jpa.hibernate.ddl-auto=validate", "--rede.dados.outbox-enabled=false",
                      "--rede.media.nsfw.enabled=false"]
        start("data", bootstrap, data_env | {"DB_PASSWORD": password})
        wait_until(data_ready, "MariaDB Flyway migrations applied", timeout=150)
        stop("data")
        (root / "data.log").rename(root / "schema-bootstrap.log")
        schema = (Path(__file__).resolve().parent / "sql/enois-data-mariadb-v1.sql").read_text()
        sql("USE j6;" + schema + "INSERT INTO enois_data_state VALUES ('enois-backend', 1, 0, '');")
        native_password = secrets.token_hex(32)
        native_user = "'j6_native'@'127.0.0.1'"
        sql(f"CREATE USER {native_user} IDENTIFIED BY '{native_password}' REQUIRE SSL;"
            f"GRANT SELECT ON j6.* TO {native_user};")
        for table, privileges in {
            "enois_data_state": "UPDATE", "auth_sessions": "INSERT, UPDATE",
            "idempotency_keys": "INSERT, UPDATE", "users": "INSERT, UPDATE", "user_credentials": "INSERT",
            "pending_signups": "INSERT, UPDATE, DELETE", "email_verification_tokens": "INSERT, UPDATE",
            "signup_challenge_nonces": "INSERT, DELETE", "two_factor_challenges": "INSERT, UPDATE, DELETE",
            "user_two_factor_secrets": "UPDATE", "two_factor_backup_codes": "UPDATE",
            "password_reset_tokens": "INSERT, DELETE", "known_devices": "INSERT", "notifications": "INSERT, UPDATE",
            "posts": "INSERT", "post_tags": "INSERT", "outbox_events": "INSERT",
        }.items():
            sql(f"GRANT {privileges} ON j6.{table} TO {native_user};")
        p12 = root / "data.p12"
        p12_secret = private_file("data-p12-password", secrets.token_hex(32))
        execute(["openssl", "pkcs12", "-export", "-in", cert, "-inkey", tls_key, "-out", p12,
                 "-passout", f"file:{p12_secret}"])
        p12.chmod(0o600)
        settings = {
            "JAVA_TOOL_OPTIONS": env["JAVA_TOOL_OPTIONS"] + " " + " ".join(java_trust),
            "DATA_APP_ID": "enois-backend", "DATA_STORE": "mariadb", "DATA_HOST": "127.0.0.1", "DATA_PORT": str(data),
            "DATA_KEY_FILE": str(root / "data.key"), "DATA_TLS_KEYSTORE_FILE": str(p12),
            "DATA_TLS_KEYSTORE_PASSWORD_FILE": str(p12_secret),
            "DATA_OPERATOR_TOKEN_FILE": str(private_file("data-operator", admin)),
            "DATA_MARIADB_HOST": "127.0.0.1", "DATA_MARIADB_PORT": str(mariadb_port), "DATA_MARIADB_DATABASE": "j6",
            "DATA_MARIADB_USER": "j6_native", "DATA_MARIADB_CA_FILE": str(cert),
            "DATA_MARIADB_PASSWORD_FILE": str(private_file("data-password", native_password)),
            "DATA_ENOIS_ENCRYPTION_KEY_FILE": str(private_file("data-application-key", factor_key)),
            "DATA_ENOIS_SMTP_HOST": "127.0.0.1", "DATA_ENOIS_SMTP_PORT": str(mail.server_address[1]),
            "DATA_ENOIS_SMTP_USERNAME": mail_user, "DATA_ENOIS_SMTP_PASSWORD_FILE": str(private_file("mail-password", mail_password)),
            "DATA_ENOIS_FRONTEND_ORIGIN": origin, "DATA_ENOIS_SIGNUP_ENABLED": "true",
            "DATA_ENOIS_J6_PREVIEW_ENABLED": "true",
        }
        rollback = ["--spring.flyway.enabled=false" if item == "--spring.flyway.enabled=true" else item
                    for item in bootstrap]
        return sql, settings, rollback, data_env | {"DB_PASSWORD": password}

    proxy = None
    print(f"J6 logs: {root}", flush=True)
    try:
        if args.native_mariadb:
            sql, native_settings, rollback_command, rollback_env = bootstrap_mariadb()
        else:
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
        local_day = datetime.now(ZoneInfo("America/Sao_Paulo")).strftime("%d/%m/%Y")
        seed.write_text("insert into users (id, username, name, email, open_to_work, is_mentor, created_at, updated_at,"
                        " email_verified_at, birth_date) values ('j6-user','j6-user','J6',"
                        f"'{account}',false,false,timestamp '2020-01-01 00:00:00',current_timestamp,current_timestamp, date '1990-01-01');\n"
                        "insert into user_credentials (user_id,email,password_hash,created_at,updated_at) "
                        f"values ('j6-user','{account}','120000:{salt_text}:{digest_text}',current_timestamp,current_timestamp);\n"
                        "INSERT INTO users (id,username,name,email,open_to_work,is_mentor,created_at,updated_at) VALUES "
                        "('notice-author','notice-author','Fixture Actor','actor@example.invalid',FALSE,FALSE,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP),"
                        "('notice-muted','notice-muted','Hidden Actor','hidden@example.invalid',FALSE,FALSE,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP);\n"
                        "INSERT INTO corporate_profiles (user_id,username,name,status,created_at,updated_at)"
                        " VALUES ('notice-author','fixture-work','Fixture Work','ACTIVE',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP);\n"
                        "INSERT INTO user_blocks (blocker_id,blocked_id,created_at)"
                        " VALUES ('notice-muted','j6-user',CURRENT_TIMESTAMP);\n"
                        "INSERT INTO user_mutes (muter_id,muted_id,created_at) VALUES "
                        "('j6-user','notice-mute-only',CURRENT_TIMESTAMP);\n"
                        "INSERT INTO communities (id,name,description,created_by,created_at,updated_at)"
                        " VALUES ('notice-community','Fixture Community','Fixture','j6-user',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP);\n"
                        "INSERT INTO groups (id,slug,name,owner_id,status,created_at,updated_at)"
                        " VALUES ('notice-group','notice-group','Fixture Group','j6-user','ACTIVE',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP);\n"
                        "INSERT INTO events (id,title,date,time,format,host,created_by,created_at,updated_at)"
                        f" VALUES ('notice-event','Fixture Event','{local_day}','19:00','ONLINE','Fixture','j6-user',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP);\n"
                        "INSERT INTO event_attendees (event_id,user_id,responded_at)"
                        " VALUES ('notice-event','j6-user',CURRENT_TIMESTAMP);\n"
                        "INSERT INTO notifications (id,user_id,kind,actor_id,title,is_read,href,created_at,actor_count) VALUES "
                        "('notice-job','j6-user','JOB_INTERVIEW','notice-author','Work',FALSE,NULL,TIMESTAMP '2020-01-03 00:00:00',2),"
                        "('notice-shared','j6-user','SEGURANCA',NULL,'Shared',FALSE,NULL,TIMESTAMP '2020-01-03 00:00:00',1),"
                        "('notice-social','j6-user','NEW_COMMUNITY_PROJECT','notice-author','Community',FALSE,"
                        "'/comunidades/notice-community',TIMESTAMP '2020-01-02 00:00:00',1),"
                        "('notice-hidden','j6-user','SYSTEM_NOTICE','notice-muted','Hidden',FALSE,NULL,TIMESTAMP '2020-01-01 00:00:00',1),"
                        "('notice-muted-only','j6-user','SYSTEM_NOTICE','notice-mute-only','Muted',FALSE,NULL,TIMESTAMP '2020-01-01 00:00:00',1),"
                        "('notice-group-post','j6-user','GROUP_NEW_POST','notice-author','Group',FALSE,"
                        "'/grupos/notice-group',TIMESTAMP '2020-01-01 00:00:00',1),"
                        "('notice-attendance','j6-user','EVENT_NEXT_OCCURRENCE','notice-author','Event',FALSE,"
                        "'/eventos?evento=notice-event',TIMESTAMP '2020-01-01 00:00:00',1),"
                        "('notice-message','j6-user','NEW_MESSAGE','notice-author','Chat',FALSE,NULL,TIMESTAMP '2020-01-01 00:00:00',1),"
                        "('notice-other','notice-author','SEGURANCA',NULL,'Other account',FALSE,NULL,TIMESTAMP '2020-01-01 00:00:00',1);\n")
        if args.native_mariadb:
            sql("USE j6;" + seed.read_text())
            start("data", [runtime / "enois-data"], native_settings)
            probe = build_opener(HTTPSHandler(context=ssl.create_default_context(cafile=str(cert))))

            def native_ready():
                assert processes["data"].poll() is None, f"native data exited, see {root / 'data.log'}"
                with closing(probe.open(data_endpoint + "/healthz", timeout=3)) as reply:
                    return reply.status == 200

            wait_until(native_ready, "native data ready with fixture")
        else:
            execute([args.java, "-cp", args.h2_jar, "org.h2.tools.RunScript", "-url", db_url,
                     "-user", "sa", "-script", seed])
            start("data", data_command, data_env)
            wait_until(data_ready, "data restarted with fixture")
        seed.unlink()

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
                payload = reply.read()
                if reply.status != expected:
                    code = ""
                    if reply.headers.get_content_type() == "application/json":
                        try:
                            error_body = json.loads(payload)
                        except (ValueError, UnicodeError):
                            error_body = None
                        if isinstance(error_body, dict):
                            code = error_body.get("code", "")
                    raise AssertionError((method, path, reply.status, expected, code, reply.headers.get("X-Enois-Worker")))
                return reply.headers, payload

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
        request("/notifications", 401, client=bare)
        request("/notifications/unread-summary", 401, client=bare)
        request("/notifications/notice-social/read", 405, client=bare)
        request("/notifications/notice-social/archive", 404, "POST", b"", client=bare)
        if not args.native_mariadb:
            request("/feed", 401, client=bare)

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

        _, notices = request("/notifications", 200)
        by_id = {notice["id"]: notice for notice in json.loads(notices)["items"]}
        assert {"notice-job", "notice-shared", "notice-social", "notice-message"} <= by_id.keys()
        assert not {"notice-hidden", "notice-muted-only", "notice-other"}.intersection(by_id)
        assert by_id["notice-job"]["actorIdentity"] == "CORPORATE" and by_id["notice-job"]["actorName"] == "Fixture Work"
        assert by_id["notice-job"]["actorCount"] == 2
        assert by_id["notice-shared"]["actorId"] is None and by_id["notice-shared"]["context"] == "SHARED"
        assert by_id["notice-social"]["place"]["name"] == "Fixture Community"
        assert by_id["notice-group-post"]["place"]["name"] == "Fixture Group"
        assert by_id["notice-attendance"]["eventDate"] == datetime.strptime(local_day, "%d/%m/%Y").date().isoformat()
        _, summary = request("/notifications/unread-summary?context=SOCIAL", 200)
        observed = json.loads(summary)
        assert observed["byModule"]["COMMUNITY_PROJECTS"] == 1 and "MESSAGES" not in observed["byModule"]
        assert observed["byCommunity"] == {"notice-community": 1}
        assert observed["eventsToday"] == 1
        _, job_notices = request("/notifications?context=PROFESSIONAL&limit=20", 200)
        assert {"notice-job", "notice-shared"} <= {item["id"] for item in json.loads(job_notices)["items"]}
        assert "notice-social" not in {item["id"] for item in json.loads(job_notices)["items"]}
        request("/notifications?context=wrong", 400)
        request("/notifications?cursor=bad%21", 400)
        seen_notices = set()
        query = "/notifications?context=PROFESSIONAL&limit=1"
        for _ in range(10):
            _, body = request(query, 200)
            current = json.loads(body)
            ids = {item["id"] for item in current["items"]}
            assert not seen_notices.intersection(ids)
            seen_notices.update(ids)
            if current["nextCursor"] is None:
                break
            query = "/notifications?context=PROFESSIONAL&limit=1&cursor=" + current["nextCursor"]
        assert {"notice-job", "notice-shared"} <= seen_notices

        read_headers = auth_headers | {"Idempotency-Key": "notice-read-fixture"}
        read_path = "/notifications/notice-social/read"
        request(read_path, 403, "POST", b"", {"Idempotency-Key": "missing-csrf"})
        request(read_path, 400, "POST", b"", auth_headers)
        request(read_path, 403, "POST", b"", read_headers, registration)
        _, marked = request(read_path, 200, "POST", b"", read_headers)
        assert json.loads(marked) == {"id": "notice-social", "status": "READ"}
        _, read_replay = request(read_path, 200, "POST", b"", read_headers)
        assert marked == read_replay
        request("/notifications/notice-job/read", 409, "POST", b"", read_headers)
        request("/notifications/read-all", 200, "POST", b"", auth_headers | {"Idempotency-Key": "notice-all-fixture"})
        _, cleared = request("/notifications/unread-summary", 200)
        assert json.loads(cleared)["total"] == 0

        old_refresh = next(cookie.value for cookie in jar if cookie.name == "enois_refresh")
        request("/auth/refresh", 403, "POST", b"")
        request("/auth/refresh", 200, "POST", b"", auth_headers)
        assert next(cookie.value for cookie in jar if cookie.name == "enois_refresh") != old_refresh
        request("/auth/refresh", 401, "POST", b"", auth_headers | {"Cookie": "enois_refresh=" + old_refresh}, bare)

        publication = b'{"type":"INSIGHT","content":"Publicacao do ensaio J6","topic":"TECNOLOGIA","tags":["fixture"]}'
        idem = auth_headers | {"Idempotency-Key": secrets.token_hex(16)}
        if args.native_mariadb:
            sql("INSERT INTO j6.system_flags VALUES ('panic_mode','true',CURRENT_TIMESTAMP)")
            _, panic = request("/feed/posts", 429, "POST", publication, idem)
            assert json.loads(panic)["code"] == "PANIC_MODE"
            sql("UPDATE j6.system_flags SET flag_value='false' WHERE name='panic_mode';"
                "UPDATE j6.users SET birth_date=NULL WHERE id='j6-user'")
            _, missing_age = request("/feed/posts", 403, "POST", publication, idem)
            assert json.loads(missing_age)["code"] == "BIRTH_DATE_REQUIRED"
            sql("UPDATE j6.users SET birth_date=DATE_SUB(CURRENT_DATE,INTERVAL 17 YEAR) WHERE id='j6-user'")
            _, age = request("/feed/posts", 403, "POST", publication, idem)
            assert json.loads(age)["code"] == "PARENTAL_CONSENT_REQUIRED"
            sql("UPDATE j6.users SET birth_date='1990-01-01' WHERE id='j6-user'")
        writes, result = request("/feed/posts", 201, "POST", publication, idem)
        post_id = json.loads(result)["id"]
        post = "/feed/posts/" + post_id
        if not args.native_mariadb:
            _, feed = request("/v1/feed?tab=RECENT&limit=1&type=INSIGHT", 200)
            assert [item["id"] for item in json.loads(feed)["items"]] == [post_id]
        if args.native_mariadb:
            assert re.fullmatch(r"post_[a-f0-9]{32}", post_id)
            _, long_view = request(post, 200)
            view = json.loads(long_view)
            assert view["authorUsername"] == "j6-user" and view["tags"] == ["fixture"]
            registration_id = json.loads(registered_session)["id"]
            assert re.fullmatch(r"user_[a-f0-9]{32}", registration_id)
            sql("INSERT INTO j6.user_blocks (blocker_id,blocked_id,created_at)"
                f" VALUES ('j6-user','{registration_id}',CURRENT_TIMESTAMP)")
            request(post, 404, client=registration)
            sql(f"DELETE FROM j6.user_blocks WHERE blocker_id='j6-user' AND blocked_id='{registration_id}';"
                f"UPDATE j6.posts SET visibility='CONNECTIONS' WHERE id='{post_id}'")
            request(post, 404, client=bare)
            sql(f"UPDATE j6.posts SET visibility='PUBLIC',expires_at=DATE_SUB(CURRENT_TIMESTAMP,INTERVAL 1 SECOND)"
                f" WHERE id='{post_id}'")
            request(post, 404, client=bare)
            sql(f"UPDATE j6.posts SET expires_at=NULL WHERE id='{post_id}'")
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
        if args.native_mariadb:
            request("/auth/login", 200, "POST",
                    json.dumps({"email": account, "password": password}).encode(), auth_headers)
            request("/auth/me", 200)
            sql("CREATE TRIGGER j6.outbox_failure BEFORE INSERT ON j6.outbox_events FOR EACH ROW "
                "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='fixture forced failure'")
            failed_idem = auth_headers | {"Idempotency-Key": "publication-db-failure"}
            request("/feed/posts", 503, "POST", publication.replace(b"ensaio", b"rollback"), failed_idem)
            assert sql("SELECT COUNT(*) FROM j6.posts WHERE author_id='j6-user'").strip() == "1"
            assert sql("SELECT COUNT(*) FROM j6.idempotency_keys WHERE idempotency_key='publication-db-failure'").strip() == "0"
            sql("DROP TRIGGER j6.outbox_failure")
        stop("data")
        count_query = ("select count(*) as POST_EVENTS from outbox_events e join posts p on e.aggregate_id=p.id "
                       "where p.author_id='j6-user' and e.event_type='PostPublished'")
        if args.native_mariadb:
            count = sql("USE j6;" + count_query).strip()
            (root / "data.log").rename(root / "native-data.log")
            start("data", rollback_command, rollback_env)
            wait_until(data_ready, "previous Java data owner restarted")
            rollback_error = None

            def old_owner_ready():
                nonlocal rollback_error
                try:
                    _, body = request("/auth/me", 200)
                    return json.loads(body)["id"] == "j6-user"
                except AssertionError as failure:
                    rollback_error = failure
                    return False

            try:
                wait_until(old_owner_ready, "Java data owner reads the native session")
            except AssertionError as failure:
                raise AssertionError(f"{failure}. Last response: {rollback_error}") from failure
            _, rollback_post = request(post, 200)
            assert json.loads(rollback_post)["id"] == post_id
            _, rollback_replay = request("/feed/posts", 201, "POST", publication, idem)
            assert rollback_replay == result and sql("USE j6;" + count_query).strip() == "1"
            _, rollback_notice = request(read_path, 200, "POST", b"", read_headers)
            assert rollback_notice == marked
            assert sql("SELECT is_read FROM j6.notifications WHERE id='notice-other'").strip() == "0"
            request("/auth/login", 200, "POST",
                    json.dumps({"email": account, "password": password}).encode(), auth_headers)
            issued = next(cookie.value for cookie in jar if cookie.name == "enois_session")
            digest = hashlib.sha256(issued.encode()).hexdigest()
            expiry = sql("SELECT UNIX_TIMESTAMP(expires_at)-UNIX_TIMESTAMP() FROM j6.auth_sessions "
                         f"WHERE token='{digest}'")
            assert 3500 < int(expiry) <= 3600, "Java rollback wrote the session deadline in the wrong time zone"
            print("Java rollback served the native session, post and publication receipt without a duplicate event")
        else:
            counts = execute([args.java, "-cp", args.h2_jar, "org.h2.tools.Shell", "-url", db_url, "-user", "sa",
                              "-password", "", "-sql", count_query], text=True).stdout
            count = counts.splitlines()[1].strip()
        assert count == "1", "publication produced more than one outbox event"
        owner = "native MariaDB" if args.native_mariadb else "Java/H2"
        feed_checked = ", feed listing" if not args.native_mariadb else ""
        print(f"Browser acceptance with {owner} passed: signup, sessions, notifications{feed_checked}, publication and spare takeover")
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
