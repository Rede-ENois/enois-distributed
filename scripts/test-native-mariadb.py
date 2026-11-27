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
SECOND_FACTOR = "/internal/data/v1/browser/verify"
ENCRYPTED_TOTP_FIXTURE = "AAAAAAAAAAAAAAAAieIaeQouKThAF/aH67zXSTUlWY5w6GgilvvG2iRJf9/HSGavOOhqvTsjWJQYuAOC"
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


def grant(key, *, audience="data", app=APP, role=1, epoch=1, trusted=1, draining=0, expired=False, node="replica-fixture"):
    issued = time.time_ns() // 1_000_000 - (60_000 if expired else 0)
    strings = {1: audience, 2: node, 3: f"session-{epoch}", 4: app}
    numbers = {5: role, 7: 1, 8: trusted, 9: draining, 10: epoch, 11: 1, 12: 1, 13: issued, 14: issued + 45_000}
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
      refresh_token VARCHAR(255) UNIQUE, refresh_expires_at TIMESTAMP NULL, ip VARCHAR(64),
      sanctions_expires_at TIMESTAMP NULL,
      created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
    ) ENGINE=InnoDB;
    CREATE TABLE blocked_ips (ip VARCHAR(64) PRIMARY KEY) ENGINE=InnoDB;
    CREATE TABLE two_factor_challenges (
      id VARCHAR(255) PRIMARY KEY, user_id VARCHAR(255), method VARCHAR(16), code_hash VARCHAR(255),
      attempts INT NOT NULL DEFAULT 0, expires_at TIMESTAMP NOT NULL, consumed_at TIMESTAMP NULL
    ) ENGINE=InnoDB;
    CREATE TABLE user_two_factor_secrets (
      user_id VARCHAR(255) PRIMARY KEY, totp_secret_encrypted VARCHAR(512), totp_last_step BIGINT
    ) ENGINE=InnoDB;
    CREATE TABLE two_factor_backup_codes (
      code_hash VARCHAR(255) PRIMARY KEY, user_id VARCHAR(255), used_at TIMESTAMP NULL
    ) ENGINE=InnoDB;
    CREATE TABLE known_devices (
      id VARCHAR(64) PRIMARY KEY, user_id VARCHAR(64), fingerprint VARCHAR(128), first_seen_at TIMESTAMP
    ) ENGINE=InnoDB;
    CREATE TABLE notifications (
      id VARCHAR(255) PRIMARY KEY, user_id VARCHAR(255), kind VARCHAR(64), actor_id VARCHAR(255),
      title VARCHAR(500), body VARCHAR(2000), href VARCHAR(500), cta_label VARCHAR(255),
      is_read BOOLEAN, created_at TIMESTAMP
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
    # AES-GCM vector under an all-zero test key, in the legacy IV + ciphertext + tag format.
    factor_key = private_file(root / "factor-key", base64.b64encode(bytes(32)).decode())
    env = {**os.environ, "DATA_APP_ID": APP, "DATA_STORE": "mariadb", "DATA_HOST": "127.0.0.1",
           "DATA_PORT": str(api), "DATA_KEY_FILE": str(key_file), "DATA_ENOIS_ENCRYPTION_KEY_FILE": str(factor_key),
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
            if path in (SESSION, LOGOUT, REFRESH, SECOND_FACTOR):
                assert reply.headers.get("X-Enois-Data-Protocol") == "1", "missing protocol header"
                assert reply.headers.get("Cache-Control") == "no-store", "missing no-store"
            if path == LOGOUT and status in (200, 400, 409):
                cleared = reply.headers.get_all("Set-Cookie")
                assert [cookie.split("=")[0] for cookie in cleared] == [
                    "enois_session", "enois_refresh", "enois_2fa_challenge"]
                assert all("Max-Age=0" in cookie and "Secure" in cookie and "HttpOnly" in cookie for cookie in cleared)
            if path in (REFRESH, SECOND_FACTOR) and cookies is not None:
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

    def add_challenge(code=None, *, method="EMAIL", expiry="DATE_ADD(CURRENT_TIMESTAMP, INTERVAL 5 MINUTE)", database="fixture"):
        challenge = "2fa_" + secrets.token_hex(16)
        stored = "NULL" if code is None else "'" + hashlib.sha256(code.encode()).hexdigest() + "'"
        sql(f"INSERT INTO {database}.two_factor_challenges (id, user_id, method, code_hash, expires_at) "
            f"VALUES ('{challenge}', 'fixture-user', '{method}', {stored}, {expiry})")
        return challenge

    address = "192.0.2.12"
    factor_headers = {"X-Enois-Client-IP": address, "X-Device-Fingerprint": "isolated-browser"}

    def verify_factor(challenge, code, status, credential, *, headers=factor_headers, cookies=None):
        return json.loads(request(SECOND_FACTOR, status, credential=credential, method="POST",
                                  body=json.dumps({"challengeId": challenge, "code": code}).encode(),
                                  extra_headers=headers, cookies=cookies))

    def parsed_cookies(values):
        result = SimpleCookie()
        for value in values:
            result.load(value)
        return result

    def factor_permissions(database):
        return (f"GRANT UPDATE ON {database}.two_factor_challenges TO 'fixture_native'@'127.0.0.1';"
                f"GRANT UPDATE ON {database}.user_two_factor_secrets TO 'fixture_native'@'127.0.0.1';"
                f"GRANT UPDATE ON {database}.two_factor_backup_codes TO 'fixture_native'@'127.0.0.1';"
                f"GRANT INSERT ON {database}.known_devices TO 'fixture_native'@'127.0.0.1';"
                f"GRANT INSERT ON {database}.notifications TO 'fixture_native'@'127.0.0.1';")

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
            + "GRANT SELECT ON fixture.* TO 'fixture_native'@'127.0.0.1';" + factor_permissions("fixture"))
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

            code = f"{secrets.randbelow(1_000_000):06}"
            email_challenge = add_challenge(code)
            untrusted = grant(key_file.read_bytes(), trusted=0, epoch=4, node="untrusted-replica")
            assert verify_factor(email_challenge, code, 401, untrusted)["code"] == "DATA_AUTH"
            assert verify_factor(email_challenge, code, 503, newer, headers={})["code"] == "INGRESS_CONTEXT_REQUIRED"
            sql(f"INSERT INTO fixture.blocked_ips VALUES ('{address}')")
            assert verify_factor(email_challenge, code, 403, newer)["code"] == "IP_BLOCKED"
            sql("DELETE FROM fixture.blocked_ips")
            assert verify_factor(email_challenge.upper(), code, 404, newer)["code"] == "TWO_FACTOR_CHALLENGE_NOT_FOUND"
            expired = add_challenge(code, expiry="DATE_SUB(CURRENT_TIMESTAMP, INTERVAL 1 SECOND)")
            assert verify_factor(expired, code, 410, newer)["code"] == "TWO_FACTOR_CHALLENGE_EXPIRED"
            bounded = add_challenge(code)
            for _ in range(5):
                assert verify_factor(bounded, "incorrect", 400, newer)["code"] == "INVALID_TWO_FACTOR_CODE"
            assert verify_factor(bounded, code, 429, newer)["code"] == "TOO_MANY_ATTEMPTS"
            assert sql(f"SELECT attempts FROM fixture.two_factor_challenges WHERE id='{bounded}'").strip() == b"5"

            factor_cookies = ([], [])
            with ThreadPoolExecutor(max_workers=2) as replicas:
                outcomes = [replicas.submit(verify_factor, email_challenge, code, (200, 409), workload, cookies=values)
                            for workload, values in zip((newer, second_replica), factor_cookies)]
                signins = [outcome.result() for outcome in outcomes]
            assert sum(signin.get("accessScope") == "FULL" for signin in signins) == 1
            assert sum(signin.get("code") == "TWO_FACTOR_CHALLENGE_ALREADY_USED" for signin in signins) == 1
            entered, = [values for values in factor_cookies if values]
            assert len(entered) == 3
            factor_tokens = parsed_cookies(entered)
            assert all(cookie["secure"] and cookie["httponly"] for cookie in factor_tokens.values())
            assert "token" not in signins[0] and "token" not in signins[1]
            verified_access = factor_tokens["enois_session"].value
            assert json.loads(request(SESSION, 200, verified_access, second_replica)) == expected
            verified_hash = hashlib.sha256(verified_access.encode()).hexdigest()
            assert sql(f"SELECT ip FROM fixture.auth_sessions WHERE token='{verified_hash}'").strip() == address.encode()

            sql(f"INSERT INTO fixture.user_two_factor_secrets VALUES ('fixture-user', '{ENCRYPTED_TOTP_FIXTURE}', NULL)")
            counter = time.time_ns() // 30_000_000_000
            digest = hmac.digest(b"12345678901234567890", counter.to_bytes(8, "big"), "sha1")
            offset = digest[-1] & 15
            totp_code = f"{(int.from_bytes(digest[offset:offset+4], 'big') & 0x7fffffff) % 1_000_000:06}"
            assert verify_factor(add_challenge(method="TOTP"), totp_code, 200, newer)["accessScope"] == "FULL"
            assert verify_factor(add_challenge(method="TOTP"), totp_code, 400, second_replica)["code"] == "INVALID_TWO_FACTOR_CODE"
            assert sql("SELECT totp_last_step FROM fixture.user_two_factor_secrets").strip() == str(counter).encode()

            sql("UPDATE fixture.user_two_factor_secrets SET totp_secret_encrypted='unreadable'")
            unreadable = add_challenge(method="TOTP")
            assert verify_factor(unreadable, "incorrect", 409, newer)["code"] == "TWO_FACTOR_SECRET_UNREADABLE"
            recovery = secrets.token_hex(10).upper()
            recovery_hash = hashlib.sha256(recovery.encode()).hexdigest()
            sql(f"INSERT INTO fixture.two_factor_backup_codes VALUES ('{recovery_hash}', 'fixture-user', NULL)")
            assert verify_factor(unreadable, recovery.lower(), 200, newer)["accessScope"] == "FULL"
            assert verify_factor(add_challenge(method="TOTP"), recovery, 409, newer)["code"] == "TWO_FACTOR_SECRET_UNREADABLE"
            assert sql("SELECT COUNT(*) FROM fixture.known_devices").strip() == b"1"
            assert sql("SELECT COUNT(*) FROM fixture.notifications WHERE kind='SEGURANCA'").strip() == b"1"

            sql("INSERT INTO fixture.user_sanctions VALUES ('s3', 'fixture-user', 'SUSPENDED', 'ACTIVE', CURRENT_TIMESTAMP)")
            restricted = []
            assert verify_factor(add_challenge(code), code, 200, newer, cookies=restricted)["accessScope"] == "SANCTIONS_ONLY"
            restricted_tokens = parsed_cookies(restricted)
            assert restricted_tokens["enois_refresh"]["max-age"] == "0"
            restricted_hash = hashlib.sha256(restricted_tokens["enois_session"].value.encode()).hexdigest()
            assert sql("SELECT sanctions_only AND refresh_token IS NULL AND sanctions_expires_at IS NOT NULL "
                       f"FROM fixture.auth_sessions WHERE token='{restricted_hash}'").strip() == b"1"
            sql("UPDATE fixture.user_sanctions SET type='BAN' WHERE id='s3'")
            assert verify_factor(add_challenge(code), code, 403, newer)["code"] == "ACCOUNT_BANNED"
            sql("UPDATE fixture.user_sanctions SET status='REVOKED' WHERE id='s3'")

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
                "GRANT SELECT ON restored.* TO 'fixture_native'@'127.0.0.1';" + factor_permissions("restored"))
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
            assert json.loads(request(SESSION, 200, verified_access, second_replica)) == expected
            assert verify_factor(email_challenge, code, 409, newer)["code"] == "TWO_FACTOR_CHALLENGE_ALREADY_USED"
            sql("CREATE TRIGGER restored.refresh_failure BEFORE INSERT ON restored.auth_sessions FOR EACH ROW "
                "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='fixture forced failure'")
            request(REFRESH, 503, credential=newer, method="POST", extra_headers={"X-Enois-Refresh-Token": new_refresh})
            assert sql(f"SELECT revoked_at IS NULL FROM restored.auth_sessions WHERE token='{new_hash}'").strip() == b"1"
        with process(launch, restore_log, {**env, "DATA_MARIADB_DATABASE": "restored"}) as restored:
            wait(lambda: request("/healthz", 200), restored, "second-factor rollback", restore_log)
            rollback_code = secrets.token_hex(10).upper()
            rollback_code_hash = hashlib.sha256(rollback_code.encode()).hexdigest()
            sql(f"INSERT INTO restored.two_factor_backup_codes VALUES ('{rollback_code_hash}', 'fixture-user', NULL)")
            rollback_factor = add_challenge(method="TOTP", database="restored")
            assert verify_factor(rollback_factor, rollback_code, 503, newer)["code"] == "DATA_UNAVAILABLE"
            assert sql("SELECT attempts = 1 AND consumed_at IS NULL FROM restored.two_factor_challenges "
                       f"WHERE id='{rollback_factor}'").strip() == b"1"
            assert sql("SELECT used_at IS NULL FROM restored.two_factor_backup_codes "
                       f"WHERE code_hash='{rollback_code_hash}'").strip() == b"1"
            print("Restored session rotation, second-factor consumption, logout replay, record, thumbnail intent and stale-grant fence "
                  f"in {time.monotonic() - started:.2f}s")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--runtime", required=True, type=Path, help="path to the packaged platform runtime")
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="enois-native-", dir="/tmp") as workspace:
        verify(args.runtime.resolve(strict=True), Path(workspace))


if __name__ == "__main__":
    main()
