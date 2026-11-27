#!/usr/bin/env python3
"""Verify native browser sessions, owner fencing and SQL restore with disposable MariaDB data."""
import argparse
import base64
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, contextmanager
import hashlib
import hmac
from http.cookies import SimpleCookie
import json
import os
from pathlib import Path
import secrets
import socket
import ssl
import subprocess
import tempfile
import time
from urllib.error import HTTPError
from urllib.request import HTTPSHandler, ProxyHandler, Request, build_opener


APP = "enois-backend"
SESSION = "/internal/data/v1/session"
LOGOUT = "/internal/data/v1/browser/logout"
REFRESH = "/internal/data/v1/browser/refresh"
ROOT = Path(__file__).resolve().parents[1]


def execute(args, **options):
    return subprocess.run(args, check=True, capture_output=True, timeout=45, **options).stdout


def private_file(path, value):
    with open(path, "x", opener=lambda name, flags: os.open(name, flags, 0o600)) as output:
        output.write(value + "\n")
    return path


def free_ports(count):
    with ExitStack() as sockets:
        listeners = [sockets.enter_context(socket.socket()) for _ in range(count)]
        for listener in listeners:
            listener.bind(("127.0.0.1", 0))
        return [listener.getsockname()[1] for listener in listeners]


@contextmanager
def process(args, log_path, env=None):
    with log_path.open("wb") as log:
        child = subprocess.Popen(args, env=env, stdout=log, stderr=subprocess.STDOUT)
        try:
            yield child
        finally:
            if child.poll() is None:
                child.terminate()
                try:
                    child.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    child.kill()
                    child.wait(timeout=5)


def wait(check, child, label, logs):
    deadline = time.monotonic() + 25
    while time.monotonic() < deadline:
        if child.poll() is not None:
            raise AssertionError(f"{label} exited early\n{logs.read_text()[-4000:]}")
        try:
            check()
            return
        except (OSError, subprocess.CalledProcessError):
            time.sleep(.1)
    raise AssertionError(f"timed out waiting for {label}")


def varint(number):
    encoded = bytearray()
    while number > 127:
        encoded.append((number & 127) | 128)
        number >>= 7
    return bytes(encoded) + bytes([number])


def grant(key, *, audience="data", app=APP, role=1, epoch=1, draining=0, expired=False, node="replica-fixture"):
    issued = time.time_ns() // 1_000_000 - (60_000 if expired else 0)
    strings = {1: audience, 2: node, 3: f"session-{epoch}", 4: app}
    numbers = {5: role, 7: 1, 8: 1, 9: draining, 10: epoch, 11: 1, 12: 1, 13: issued, 14: issued + 45_000}
    payload = b"".join(varint(field << 3 | 2) + varint(len(value)) + value.encode() for field, value in strings.items())
    payload += b"".join(varint(field << 3) + varint(value) for field, value in numbers.items())
    proof = hmac.digest(key, payload, "sha256")
    return ".".join(base64.urlsafe_b64encode(part).decode().rstrip("=") for part in (payload, proof))


def fixture_schema(token_hash, legacy_token):
    return f"""
    CREATE TABLE users (
      id VARCHAR(255) PRIMARY KEY, username VARCHAR(80), name VARCHAR(160), headline VARCHAR(180), email VARCHAR(255),
      email_verified_at TIMESTAMP NULL, totp_enabled_at TIMESTAMP NULL, email_otp_enabled_at TIMESTAMP NULL,
      federated_second_factor_at TIMESTAMP NULL, onboarding_completed_at TIMESTAMP NULL
    ) ENGINE=InnoDB;
    CREATE TABLE user_credentials (user_id VARCHAR(255) PRIMARY KEY, password_usable BOOLEAN) ENGINE=InnoDB;
    CREATE TABLE user_sanctions (id VARCHAR(255) PRIMARY KEY, user_id VARCHAR(255),
      type VARCHAR(20), status VARCHAR(20), created_at TIMESTAMP NOT NULL) ENGINE=InnoDB;
    CREATE TABLE auth_sessions (
      token VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci PRIMARY KEY,
      user_id VARCHAR(255), expires_at TIMESTAMP, revoked_at TIMESTAMP NULL, sanctions_only BOOLEAN,
      refresh_token VARCHAR(255) UNIQUE, refresh_expires_at TIMESTAMP NULL,
      created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
    ) ENGINE=InnoDB;
    CREATE TABLE idempotency_keys (
      id BIGINT AUTO_INCREMENT PRIMARY KEY, user_id VARCHAR(255) NOT NULL, method VARCHAR(16) NOT NULL,
      route VARCHAR(80) NOT NULL, idempotency_key VARCHAR(255) NOT NULL, request_hash VARCHAR(255) NOT NULL,
      status VARCHAR(32) NOT NULL, response_status INT, response_body TEXT, created_at TIMESTAMP NOT NULL,
      expires_at TIMESTAMP NOT NULL, completed_at TIMESTAMP NULL, UNIQUE KEY (user_id, method, route, idempotency_key)
    ) ENGINE=InnoDB;
    INSERT INTO users VALUES ('fixture-user', 'fixture', 'Test "profile"', NULL, 'fixture@example.invalid',
      NULL, NULL, NULL, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP);
    INSERT INTO user_credentials VALUES ('fixture-user', FALSE);
    INSERT INTO auth_sessions (token, user_id, expires_at, revoked_at, sanctions_only, refresh_token) VALUES
      ('{token_hash}', 'fixture-user', DATE_ADD(CURRENT_TIMESTAMP, INTERVAL 1 HOUR), NULL, FALSE, NULL),
      ('{legacy_token}', 'fixture-user', DATE_ADD(CURRENT_TIMESTAMP, INTERVAL 1 HOUR), NULL, FALSE, NULL);
    """


def verify(runtime, root):
    cert, key, config = (root / name for name in ("tls.pem", "tls.key", "openssl.cnf"))
    config.write_text("[req]\ndistinguished_name=dn\nx509_extensions=ext\nprompt=no\n"
                      "[dn]\nCN=127.0.0.1\n[ext]\nsubjectAltName=IP:127.0.0.1\n")
    execute(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
             "-config", config, "-out", cert, "-keyout", key])
    tls_password = private_file(root / "tls-password", secrets.token_hex(32))
    identity = root / "data.p12"
    execute(["openssl", "pkcs12", "-export", "-in", cert, "-inkey", key, "-out", identity,
             "-passout", f"file:{tls_password}"])
    identity.chmod(0o600)
    opener = build_opener(ProxyHandler({}), HTTPSHandler(context=ssl.create_default_context(cafile=str(cert))))

    db, api, second = free_ports(3)
    socket_path = root / "db.sock"
    client = ["mariadb", "--no-defaults", f"--socket={socket_path}", "-u", "root", "--batch", "--skip-column-names"]
    execute(["mariadb-install-db", "--no-defaults", f"--datadir={root / 'db'}",
             "--auth-root-authentication-method=normal", "--skip-test-db"])
    sql_password, operator, signing_key = (secrets.token_hex(32) for _ in range(3))
    session = secrets.token_urlsafe()
    session_hash = hashlib.sha256(session.encode()).hexdigest()
    legacy = "Legacy_" + secrets.token_urlsafe()
    key_file = private_file(root / "signing", signing_key)
    env = {**os.environ, "DATA_APP_ID": APP, "DATA_STORE": "mariadb", "DATA_HOST": "127.0.0.1",
           "DATA_PORT": str(api), "DATA_KEY_FILE": str(key_file),
           "DATA_OPERATOR_TOKEN_FILE": str(private_file(root / "operator", operator)),
           "DATA_MARIADB_HOST": "127.0.0.1", "DATA_MARIADB_PORT": str(db),
           "DATA_MARIADB_DATABASE": "fixture", "DATA_MARIADB_USER": "fixture_native",
           "DATA_MARIADB_PASSWORD_FILE": str(private_file(root / "sql-password", sql_password)),
           "DATA_MARIADB_CA_FILE": str(cert), "DATA_TLS_KEYSTORE_FILE": str(identity),
           "DATA_TLS_KEYSTORE_PASSWORD_FILE": str(tls_password)}
    sql_log, native_log, restore_log = (root / name for name in ("sql.log", "native.log", "restore.log"))
    launch = [runtime / "bin/enois-data"]

    def request(path, status, token=None, credential=None, body=None, *, method=None, extra_headers=None, cookies=None):
        headers = dict(extra_headers or {})
        if credential:
            headers["Authorization"] = f"Bearer {credential}"
        if token:
            headers["X-Session-Token"] = token
        request = Request(f"https://127.0.0.1:{api}{path}", data=body,
                          method=method or ("GET" if body is None else "PUT"), headers=headers)
        try:
            reply = opener.open(request, timeout=3)
        except HTTPError as error:
            reply = error
        with reply:
            acceptable = status if isinstance(status, tuple) else (status,)
            assert reply.code in acceptable, f"{path} returned {reply.code}, expected {status}"
            if path in (SESSION, LOGOUT, REFRESH):
                assert reply.headers.get("X-Enois-Data-Protocol") == "1", "missing protocol header"
                assert reply.headers.get("Cache-Control") == "no-store", "missing no-store"
            if path == LOGOUT and status in (200, 400, 409):
                cleared = reply.headers.get_all("Set-Cookie")
                assert [cookie.split("=")[0] for cookie in cleared] == [
                    "enois_session", "enois_refresh", "enois_2fa_challenge"]
                assert all("Max-Age=0" in cookie and "Secure" in cookie and "HttpOnly" in cookie for cookie in cleared)
            if path == REFRESH and cookies is not None:
                cookies.extend(reply.headers.get_all("Set-Cookie") or [])
            return reply.read()

    def sql(query):
        return execute(client, input=query.encode())

    def add_session(token, refresh=None, *, legacy=False):
        token_hash = hashlib.sha256(token.encode()).hexdigest()
        refresh_value = "NULL" if not refresh else "'" + (refresh if legacy else hashlib.sha256(refresh.encode()).hexdigest()) + "'"
        sql("INSERT INTO fixture.auth_sessions (token, user_id, expires_at, revoked_at, sanctions_only, refresh_token) VALUES "
            f"('{token_hash}', 'fixture-user', DATE_ADD(CURRENT_TIMESTAMP, INTERVAL 1 HOUR), NULL, FALSE, {refresh_value})")
        return token_hash

    database = ["mariadbd", "--no-defaults", f"--datadir={root / 'db'}", f"--socket={socket_path}",
                f"--pid-file={root / 'db.pid'}", f"--port={db}", "--bind-address=127.0.0.1",
                "--skip-name-resolve", f"--ssl-cert={cert}", f"--ssl-key={key}"]
    checkpoint_schema = (ROOT / "scripts/sql/enois-data-mariadb-v1.sql").read_text()
    normal = grant(key_file.read_bytes())
    newer = grant(key_file.read_bytes(), epoch=2)
    second_replica = grant(key_file.read_bytes(), epoch=2, node="replica-fixture-2")
    record = f"/v1/apps/{APP}/records/rollback-fixture"
    thumbnail_job = f"/v1/apps/{APP}/jobs/fixture-thumbnail"
    published_thumbnail = f"/v1/apps/{APP}/media/published/fixture-thumbnail"
    png = bytes.fromhex(
        "89504e470d0a1a0a0000000d49484452000000010000000108060000001f15c489"
        "0000000d49444154789c63d81225f21f00050a0222a1fbdaf30000000049454e44ae426082"
    )
    with process(database, sql_log) as server:
        wait(lambda: sql("SELECT 1"), server, "MariaDB", sql_log)
        sql("CREATE DATABASE fixture; CREATE DATABASE restored; USE fixture;" + checkpoint_schema
            + f"INSERT INTO enois_data_state VALUES ('{APP}', 1, 0, '');" + fixture_schema(session_hash, legacy)
            + f"CREATE USER 'fixture_native'@'127.0.0.1' IDENTIFIED BY '{sql_password}' REQUIRE SSL;"
            + "GRANT SELECT, UPDATE ON fixture.enois_data_state TO 'fixture_native'@'127.0.0.1';"
            + "GRANT INSERT, UPDATE ON fixture.auth_sessions TO 'fixture_native'@'127.0.0.1';"
            + "GRANT INSERT ON fixture.idempotency_keys TO 'fixture_native'@'127.0.0.1';"
            + "GRANT SELECT ON fixture.* TO 'fixture_native'@'127.0.0.1';")
        logout_session, logout_refresh, refresh_session, rollback_session = (secrets.token_urlsafe() for _ in range(4))
        add_session(logout_session)
        add_session(refresh_session, logout_refresh)
        rollback_hash = add_session(rollback_session)
        before_rotation, rotation_token = (secrets.token_urlsafe() for _ in range(2))
        prior_hash = add_session(before_rotation, rotation_token)
        sql("UPDATE fixture.auth_sessions SET expires_at=DATE_SUB(CURRENT_TIMESTAMP, INTERVAL 1 SECOND),"
            f"refresh_expires_at=DATE_ADD(CURRENT_TIMESTAMP, INTERVAL 1 HOUR) WHERE token='{prior_hash}'")
        logout_headers = {"Idempotency-Key": "logout-fixture", "X-Enois-Refresh-Token": logout_refresh}
        legacy_scope = "session:" + hashlib.sha256(json.dumps(logout_session).encode()).hexdigest()
        legacy_hash = hashlib.sha256(json.dumps({"token": legacy_scope}, separators=(",", ":")).encode()).hexdigest()
        with process(launch, native_log, env) as native:
            wait(lambda: request("/healthz", 200), native, "native data", native_log)
            request("/internal/data/v1/ready", 404, credential=normal)
            for invalid in (None, operator, grant(key_file.read_bytes(), app="demo"),
                            grant(key_file.read_bytes(), audience="tasks"), grant(key_file.read_bytes(), role=2),
                            grant(key_file.read_bytes(), draining=1), grant(key_file.read_bytes(), expired=True)):
                assert json.loads(request(SESSION, 401, session, invalid))["code"] == "DATA_AUTH"
            for invalid in (None, session_hash, legacy.swapcase()):
                assert json.loads(request(SESSION, 401, invalid, normal))["code"] == "UNAUTHENTICATED"
            expected = {"id": "fixture-user", "username": "fixture", "name": 'Test "profile"', "headline": None,
                        "email": "fixture@example.invalid", "emailVerified": False, "twoFactorEnabled": True,
                        "identityVerified": True, "hasPassword": False, "onboardingCompleted": True}
            assert json.loads(request(SESSION, 200, session, normal)) == expected
            assert json.loads(request(SESSION, 200, legacy, normal)) == expected
            sql("INSERT INTO fixture.user_sanctions VALUES ('s1', 'fixture-user', 'BAN', 'ACTIVE', CURRENT_TIMESTAMP)")
            request(SESSION, 401, session, normal)
            sql("UPDATE fixture.user_sanctions SET status='REVOKED' WHERE id='s1'")
            for change in ("sanctions_only=TRUE", "expires_at=DATE_SUB(CURRENT_TIMESTAMP, INTERVAL 1 SECOND)",
                           "revoked_at=CURRENT_TIMESTAMP"):
                sql(f"UPDATE fixture.auth_sessions SET {change} WHERE token='{session_hash}'")
                request(SESSION, 401, session, normal)
                sql("UPDATE fixture.auth_sessions SET sanctions_only=FALSE, revoked_at=NULL, "
                    f"expires_at=DATE_ADD(CURRENT_TIMESTAMP, INTERVAL 1 HOUR) WHERE token='{session_hash}'")
            request(SESSION, 200, session, newer)
            request(SESSION, 409, session, normal)
            rotation_headers = {"X-Enois-Refresh-Token": rotation_token}
            request(REFRESH, 401, credential=operator, method="POST", extra_headers=rotation_headers)
            request(REFRESH, 409, credential=normal, method="POST", extra_headers=rotation_headers)
            request(REFRESH, 405, credential=newer, extra_headers=rotation_headers)
            missing = request(REFRESH, 400, credential=newer, method="POST")
            assert json.loads(missing)["code"] == "INVALID_REFRESH_TOKEN"
            request(REFRESH, 400, credential=newer, method="POST", body=b"{", extra_headers=rotation_headers)
            request(REFRESH, 413, credential=newer, method="POST", body=b"x" * 16385, extra_headers=rotation_headers)
            stored_refresh = hashlib.sha256(rotation_token.encode()).hexdigest()
            request(REFRESH, 401, credential=newer, method="POST", body=json.dumps({"refreshToken": stored_refresh}).encode(),
                    extra_headers=rotation_headers)
            sql("INSERT INTO fixture.user_sanctions VALUES ('s2', 'fixture-user', 'SUSPENDED', 'ACTIVE', CURRENT_TIMESTAMP)")
            request(REFRESH, 401, credential=newer, method="POST", extra_headers=rotation_headers)
            sql("UPDATE fixture.user_sanctions SET status='REVOKED' WHERE id='s2'")
            legacy_refresh = "Legacy_" + secrets.token_urlsafe()
            add_session(secrets.token_urlsafe(), legacy_refresh, legacy=True)
            assert json.loads(request(REFRESH, 200, credential=newer, method="POST",
                                      body=json.dumps({"refreshToken": legacy_refresh}).encode(),
                                      extra_headers={"X-Enois-Refresh-Token": "ignored"}))["user"] == expected
            lost_verification = secrets.token_urlsafe()
            add_session(secrets.token_urlsafe(), lost_verification)
            sql("UPDATE fixture.users SET federated_second_factor_at=NULL WHERE id='fixture-user'")
            response = request(REFRESH, 403, credential=newer, method="POST",
                               extra_headers={"X-Enois-Refresh-Token": lost_verification})
            assert json.loads(response)["code"] == "EMAIL_NOT_VERIFIED"
            sql("UPDATE fixture.users SET federated_second_factor_at=CURRENT_TIMESTAMP WHERE id='fixture-user'")
            request(REFRESH, 401, credential=newer, method="POST", extra_headers={"X-Enois-Refresh-Token": lost_verification})
            rotated_cookies = ([], [])
            with ThreadPoolExecutor(max_workers=2) as replicas:
                outcomes = [replicas.submit(request, REFRESH, (200, 401), credential=workload, method="POST",
                                            extra_headers=rotation_headers, cookies=cookies)
                            for workload, cookies in zip((newer, second_replica), rotated_cookies)]
                responses = [json.loads(outcome.result()) for outcome in outcomes]
            assert sum(response.get("code") == "INVALID_REFRESH_TOKEN" for response in responses) == 1
            issued, = [response for response in responses if response.get("accessScope") == "FULL"]
            assert issued["user"] == expected and set(issued) == {"user", "accessScope", "expiresAt", "refreshExpiresAt"}
            cookie_values, = [cookies for cookies in rotated_cookies if cookies]
            assert len(cookie_values) == 3
            cookies = SimpleCookie()
            for cookie in cookie_values:
                cookies.load(cookie)
            assert list(cookies) == ["enois_session", "enois_refresh", "enois_2fa_challenge"]
            assert all(cookie["secure"] and cookie["httponly"] and cookie["path"] == "/" for cookie in cookies.values())
            assert cookies["enois_session"]["samesite"] == "Lax" and cookies["enois_refresh"]["samesite"] == "Strict"
            assert int(cookies["enois_refresh"]["max-age"]) > int(cookies["enois_session"]["max-age"]) > 0
            assert cookies["enois_2fa_challenge"]["max-age"] == "0"
            new_access = cookies["enois_session"].value
            new_refresh = cookies["enois_refresh"].value
            assert json.loads(request(SESSION, 200, new_access, second_replica)) == expected
            request(REFRESH, 401, credential=newer, method="POST", extra_headers=rotation_headers)
            new_hash = hashlib.sha256(new_access.encode()).hexdigest()
            new_refresh_hash = hashlib.sha256(new_refresh.encode()).hexdigest()
            assert sql(f"SELECT revoked_at IS NOT NULL FROM fixture.auth_sessions WHERE token='{prior_hash}'").strip() == b"1"
            assert sql(f"SELECT refresh_token FROM fixture.auth_sessions WHERE token='{new_hash}'").strip() == new_refresh_hash.encode()
            request(LOGOUT, 401, logout_session, operator, method="POST")
            request(LOGOUT, 400, logout_session, newer, method="POST")
            request(SESSION, 200, logout_session, newer)
            expected_logout = {"status": "LOGGED_OUT"}
            with ThreadPoolExecutor(max_workers=2) as replicas:
                outcomes = [replicas.submit(request, LOGOUT, 200, logout_session, workload,
                                            method="POST", extra_headers=logout_headers)
                            for workload in (newer, second_replica)]
                assert all(json.loads(outcome.result()) == expected_logout for outcome in outcomes)
            request(SESSION, 401, logout_session, newer)
            request(SESSION, 401, refresh_session, newer)
            row = sql("SELECT user_id, request_hash, status, response_status FROM fixture.idempotency_keys")
            assert row.decode().strip().split("\t") == [legacy_scope, legacy_hash, "COMPLETED", "200"]
            sql("UPDATE fixture.idempotency_keys SET request_hash='different'")
            conflict = request(LOGOUT, 409, logout_session, newer, method="POST", extra_headers=logout_headers)
            assert json.loads(conflict)["code"] == "IDEMPOTENCY_PAYLOAD_CONFLICT"
            sql(f"UPDATE fixture.idempotency_keys SET request_hash='{legacy_hash}'")
            request(record, 200, credential=operator, body=b"fixture checkpoint")
            request(f"/v1/apps/{APP}/media/quarantine/fixture-png", 201, credential=operator, body=png,
                    extra_headers={"Content-Type": "image/png"})
            queued_thumbnail = request(thumbnail_job + "?kind=media.thumbnail.png.v1&input=fixture-png", 201,
                                       credential=operator, body=b"", method="POST")
            assert png not in queued_thumbnail
            request(published_thumbnail, 404, credential=operator)
            duplicate = subprocess.run(launch, env={**env, "DATA_PORT": str(second)}, capture_output=True, timeout=12)
            assert duplicate.returncode and b"already has an owner" in duplicate.stderr
            sql("CREATE TRIGGER fixture.failure BEFORE INSERT ON fixture.idempotency_keys FOR EACH ROW "
                "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='fixture forced failure'")
            request(LOGOUT, 503, rollback_session, newer, method="POST", extra_headers={"Idempotency-Key": "rollback"})
            assert sql(f"SELECT revoked_at IS NULL FROM fixture.auth_sessions WHERE token='{rollback_hash}'").strip() == b"1"
            sql("DROP TRIGGER fixture.failure")
            dump = execute(["mariadb-dump", "--no-defaults", f"--socket={socket_path}", "-u", "root",
                            "--single-transaction", "fixture"])
            execute(client + ["restored"], input=dump)
            sql("GRANT SELECT, UPDATE ON restored.enois_data_state TO 'fixture_native'@'127.0.0.1';"
                "GRANT INSERT, UPDATE ON restored.auth_sessions TO 'fixture_native'@'127.0.0.1';"
                "GRANT INSERT ON restored.idempotency_keys TO 'fixture_native'@'127.0.0.1';"
                "GRANT SELECT ON restored.* TO 'fixture_native'@'127.0.0.1';")
        started = time.monotonic()
        with process(launch, restore_log, {**env, "DATA_MARIADB_DATABASE": "restored"}) as restored:
            wait(lambda: request("/healthz", 200), restored, "restored native data", restore_log)
            assert request(record, 200, credential=operator) == b"fixture checkpoint"
            assert request(thumbnail_job, 200, credential=operator) == queued_thumbnail
            request(published_thumbnail, 404, credential=operator)
            assert json.loads(request(SESSION, 200, session, newer)) == expected
            request(SESSION, 409, session, normal)
            request(SESSION, 200, rollback_session, newer)
            request(SESSION, 401, logout_session, newer)
            assert json.loads(request(LOGOUT, 200, logout_session, newer, method="POST",
                                      extra_headers=logout_headers)) == expected_logout
            assert json.loads(request(SESSION, 200, new_access, second_replica)) == expected
            sql("CREATE TRIGGER restored.refresh_failure BEFORE INSERT ON restored.auth_sessions FOR EACH ROW "
                "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='fixture forced failure'")
            request(REFRESH, 503, credential=newer, method="POST", extra_headers={"X-Enois-Refresh-Token": new_refresh})
            assert sql(f"SELECT revoked_at IS NULL FROM restored.auth_sessions WHERE token='{new_hash}'").strip() == b"1"
            print("Restored session rotation, logout replay, record, thumbnail intent and stale-grant fence "
                  f"in {time.monotonic() - started:.2f}s")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--runtime", required=True, type=Path, help="path to the packaged platform runtime")
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="enois-native-", dir="/tmp") as workspace:
        verify(args.runtime.resolve(strict=True), Path(workspace))


if __name__ == "__main__":
    main()
