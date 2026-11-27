#!/usr/bin/env python3
"""Verify native browser sessions, owner fencing and SQL restore with disposable MariaDB data."""
import argparse
import base64
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, contextmanager
from email import message_from_bytes, policy
import hashlib
import hmac
from http.cookies import SimpleCookie
import json
import os
from pathlib import Path
import re
import secrets
import socket
import ssl
import subprocess
import tempfile
import time
from urllib.error import HTTPError
from urllib.request import HTTPSHandler, ProxyHandler, Request, build_opener

from smtp_fixture import smtp_fixture


APP = "enois-backend"
SESSION = "/internal/data/v1/session"
LOGOUT = "/internal/data/v1/browser/logout"
REFRESH = "/internal/data/v1/browser/refresh"
SECOND_FACTOR = "/internal/data/v1/browser/verify"
LOGIN = "/internal/data/v1/browser/login"
EMAIL_VERIFY = "/internal/data/v1/browser/email/verify"
EMAIL_RESEND = "/internal/data/v1/browser/email/resend"
SIGNUP_CONFIG = "/internal/data/v1/browser/config"
SIGNUP_CHALLENGE = "/internal/data/v1/browser/signup-challenge"
SIGNUP = "/internal/data/v1/browser/signup"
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


def fixture_schema(token_hash, legacy_token, password_hash):
    return f"""
    CREATE TABLE users (
      id VARCHAR(255) PRIMARY KEY, username VARCHAR(80) NOT NULL UNIQUE, name VARCHAR(160) NOT NULL,
      headline VARCHAR(180), email VARCHAR(255) NOT NULL UNIQUE, birth_date DATE,
      open_to_work BOOLEAN NOT NULL, is_mentor BOOLEAN NOT NULL, created_at TIMESTAMP NOT NULL,
      updated_at TIMESTAMP NOT NULL, terms_accepted_at TIMESTAMP NULL, is_admin BOOLEAN NOT NULL DEFAULT FALSE,
      email_verified_at TIMESTAMP NULL, totp_enabled_at TIMESTAMP NULL, email_otp_enabled_at TIMESTAMP NULL,
      federated_second_factor_at TIMESTAMP NULL, onboarding_completed_at TIMESTAMP NULL
    ) ENGINE=InnoDB;
    CREATE TABLE user_credentials (
      user_id VARCHAR(255) PRIMARY KEY, email VARCHAR(255) UNIQUE, password_hash VARCHAR(500),
      password_usable BOOLEAN, reset_needed BOOLEAN NOT NULL DEFAULT FALSE,
      created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP, updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
    ) ENGINE=InnoDB;
    CREATE TABLE pending_signups (
      id VARCHAR(64) PRIMARY KEY, email VARCHAR(255) NOT NULL UNIQUE, name VARCHAR(120) NOT NULL,
      birth_date DATE NOT NULL, password_hash VARCHAR(255) NOT NULL, token_hash VARCHAR(64) NOT NULL UNIQUE,
      expires_at TIMESTAMP NOT NULL, created_at TIMESTAMP NOT NULL,
      resend_count INT NOT NULL DEFAULT 0, last_sent_at TIMESTAMP NULL
    ) ENGINE=InnoDB;
    CREATE TABLE email_verification_tokens (
      token VARCHAR(255) PRIMARY KEY, user_id VARCHAR(255) NOT NULL, expires_at TIMESTAMP NOT NULL,
      used_at TIMESTAMP NULL, created_at TIMESTAMP NOT NULL
    ) ENGINE=InnoDB;
    CREATE TABLE signup_challenge_nonces (
      nonce VARCHAR(64) PRIMARY KEY, expires_at TIMESTAMP NOT NULL, KEY (expires_at)
    ) ENGINE=InnoDB;
    CREATE TABLE password_reset_tokens (token VARCHAR(255) PRIMARY KEY, user_id VARCHAR(255),
      created_at TIMESTAMP NOT NULL, expires_at TIMESTAMP NOT NULL, used_at TIMESTAMP NULL) ENGINE=InnoDB;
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
      attempts INT NOT NULL DEFAULT 0, expires_at TIMESTAMP NOT NULL, consumed_at TIMESTAMP NULL,
      created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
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
    INSERT INTO users (id, username, name, email, open_to_work, is_mentor, created_at, updated_at,
        federated_second_factor_at, onboarding_completed_at)
      VALUES ('fixture-user', 'fixture', 'Test "profile"', 'fixture@example.invalid', FALSE, FALSE,
      CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP);
    INSERT INTO user_credentials (user_id, email, password_hash, password_usable)
      VALUES ('fixture-user', 'fixture@example.invalid', '{password_hash}', FALSE);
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
    trust = root / "smtp-trust.jks"
    execute([str(runtime / "runtime/bin/keytool"), "-importcert", "-noprompt", "-alias", "smtp-fixture",
             "-file", str(cert), "-keystore", str(trust), "-storetype", "JKS", "-storepass:env", "SMTP_STORE_PASSWORD"],
            env={**os.environ, "SMTP_STORE_PASSWORD": secrets.token_urlsafe(16)})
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
    password = " " + secrets.token_urlsafe(24) + " é "
    salt = secrets.token_bytes(16)
    digest = hashlib.pbkdf2_hmac("sha256", password.encode(), salt, 120_000, 32)
    password_hash = "120000:" + base64.b64encode(salt).decode() + ":" + base64.b64encode(digest).decode()
    env = {**os.environ, "DATA_APP_ID": APP, "DATA_STORE": "mariadb", "DATA_HOST": "127.0.0.1",
           "DATA_PORT": str(api), "DATA_KEY_FILE": str(key_file), "DATA_ENOIS_ENCRYPTION_KEY_FILE": str(factor_key),
           "DATA_OPERATOR_TOKEN_FILE": str(private_file(root / "operator", operator)),
           "DATA_MARIADB_HOST": "127.0.0.1", "DATA_MARIADB_PORT": str(db),
           "DATA_MARIADB_DATABASE": "fixture", "DATA_MARIADB_USER": "fixture_native",
           "DATA_MARIADB_PASSWORD_FILE": str(private_file(root / "sql-password", sql_password)),
           "DATA_MARIADB_CA_FILE": str(cert), "DATA_TLS_KEYSTORE_FILE": str(identity),
           "DATA_TLS_KEYSTORE_PASSWORD_FILE": str(tls_password),
           "JAVA_TOOL_OPTIONS": f"-Djavax.net.ssl.trustStore={trust} -Djavax.net.ssl.trustStoreType=JKS"}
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
            if path in (SESSION, LOGOUT, REFRESH, SECOND_FACTOR, LOGIN, EMAIL_VERIFY, EMAIL_RESEND,
                        SIGNUP_CONFIG, SIGNUP_CHALLENGE, SIGNUP):
                assert reply.headers.get("X-Enois-Data-Protocol") == "1", "missing protocol header"
                assert reply.headers.get("Cache-Control") == "no-store", "missing no-store"
            if path == LOGOUT and status in (200, 400, 409):
                cleared = reply.headers.get_all("Set-Cookie")
                assert [cookie.split("=")[0] for cookie in cleared] == [
                    "enois_session", "enois_refresh", "enois_2fa_challenge"]
                assert all("Max-Age=0" in cookie and "Secure" in cookie and "HttpOnly" in cookie for cookie in cleared)
            if path in (REFRESH, SECOND_FACTOR, LOGIN, EMAIL_VERIFY) and cookies is not None:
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

    def login(email, supplied, status, credential, *, headers=factor_headers, cookies=None):
        return json.loads(request(LOGIN, status, credential=credential, method="POST",
                                  body=json.dumps({"email": email, "password": supplied}).encode(),
                                  extra_headers=headers, cookies=cookies))

    def parsed_cookies(values):
        result = SimpleCookie()
        for value in values:
            result.load(value)
        return result

    def factor_permissions(database):
        return (f"GRANT UPDATE, INSERT, DELETE ON {database}.two_factor_challenges TO 'fixture_native'@'127.0.0.1';"
                f"GRANT INSERT, DELETE ON {database}.password_reset_tokens TO 'fixture_native'@'127.0.0.1';"
                f"GRANT UPDATE ON {database}.user_two_factor_secrets TO 'fixture_native'@'127.0.0.1';"
                f"GRANT UPDATE ON {database}.two_factor_backup_codes TO 'fixture_native'@'127.0.0.1';"
                f"GRANT INSERT ON {database}.known_devices TO 'fixture_native'@'127.0.0.1';"
                f"GRANT INSERT ON {database}.notifications TO 'fixture_native'@'127.0.0.1';"
                f"GRANT INSERT, UPDATE ON {database}.users TO 'fixture_native'@'127.0.0.1';"
                f"GRANT INSERT ON {database}.user_credentials TO 'fixture_native'@'127.0.0.1';"
                f"GRANT INSERT, UPDATE, DELETE ON {database}.pending_signups TO 'fixture_native'@'127.0.0.1';"
                f"GRANT INSERT, DELETE ON {database}.signup_challenge_nonces TO 'fixture_native'@'127.0.0.1';"
                f"GRANT INSERT, UPDATE ON {database}.email_verification_tokens TO 'fixture_native'@'127.0.0.1';")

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
    mail_user, mail_password = "fixture-sender@example.invalid", secrets.token_urlsafe(24)
    with smtp_fixture(cert, key, mail_user, mail_password) as smtp, process(database, sql_log) as server:
        env |= {"DATA_ENOIS_SMTP_HOST": "127.0.0.1", "DATA_ENOIS_SMTP_PORT": str(smtp.server_address[1]),
                "DATA_ENOIS_SMTP_USERNAME": mail_user,
                "DATA_ENOIS_SMTP_PASSWORD_FILE": str(private_file(root / "mail-password", mail_password)),
                "DATA_ENOIS_FRONTEND_ORIGIN": "https://fixture.example.invalid/",
                "DATA_ENOIS_SIGNUP_ENABLED": "true"}
        wait(lambda: sql("SELECT 1"), server, "MariaDB", sql_log)
        sql("CREATE DATABASE fixture; CREATE DATABASE restored; USE fixture;" + checkpoint_schema
            + f"INSERT INTO enois_data_state VALUES ('{APP}', 1, 0, '');" + fixture_schema(session_hash, legacy, password_hash)
            + f"CREATE USER 'fixture_native'@'127.0.0.1' IDENTIFIED BY '{sql_password}' REQUIRE SSL;"
            + "GRANT SELECT, UPDATE ON fixture.enois_data_state TO 'fixture_native'@'127.0.0.1';"
            + "GRANT INSERT, UPDATE ON fixture.auth_sessions TO 'fixture_native'@'127.0.0.1';"
            + "GRANT INSERT, UPDATE ON fixture.idempotency_keys TO 'fixture_native'@'127.0.0.1';"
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

            account = "fixture@example.invalid"
            missing_account = "missing@example.invalid"
            assert login(account, password, 401, operator)["code"] == "DATA_AUTH"
            assert login(account, password, 503, newer, headers={})["code"] == "INGRESS_CONTEXT_REQUIRED"
            sql(f"INSERT INTO fixture.blocked_ips VALUES ('{address}')")
            assert login(account, password, 403, newer)["code"] == "IP_BLOCKED"
            sql("DELETE FROM fixture.blocked_ips")
            unknown = login(missing_account, password, 401, newer)
            throttled_headers = {**factor_headers, "X-Enois-Client-IP": "192.0.2.13"}
            for _ in range(5):
                invalid = login(account, password.strip(), 401, newer, headers=throttled_headers)
                assert invalid["code"] == unknown["code"] == "INVALID_CREDENTIALS"
            assert login(account, password, 429, newer, headers=throttled_headers)["code"] == "LOGIN_THROTTLED"
            browser_cookies = []
            sign_in = login("  FIXTURE@EXAMPLE.INVALID ", password, 200, newer, cookies=browser_cookies)
            assert sign_in["user"] == expected and sign_in["accessScope"] == "FULL"
            assert set(sign_in) == {"user", "accessScope", "expiresAt", "refreshExpiresAt"}
            browser_tokens = parsed_cookies(browser_cookies)
            assert len(browser_tokens) == 3
            assert json.loads(request(SESSION, 200, browser_tokens["enois_session"].value, second_replica)) == expected
            login_hash = hashlib.sha256(browser_tokens["enois_session"].value.encode()).hexdigest()
            assert sql(f"SELECT ip FROM fixture.auth_sessions WHERE token='{login_hash}'").strip() == address.encode()

            pending_mail = "pending@example.invalid"
            mail_token = secrets.token_urlsafe(48)
            mail_hash = hashlib.sha256(mail_token.encode()).hexdigest()
            sql("INSERT INTO fixture.pending_signups (id,email,name,birth_date,password_hash,token_hash,"
                f"expires_at,created_at) VALUES ('pending-fixture', '{pending_mail}', 'Ádmin',"
                f" '1993-01-01', '{password_hash}', '{mail_hash}', DATE_ADD(CURRENT_TIMESTAMP, INTERVAL 1 HOUR),"
                " CURRENT_TIMESTAMP)")
            assert login(pending_mail, "incorrect", 401, newer)["code"] == "INVALID_CREDENTIALS"
            assert login(pending_mail, password, 403, newer)["code"] == "EMAIL_NOT_VERIFIED"
            sql("UPDATE fixture.pending_signups SET expires_at=DATE_SUB(CURRENT_TIMESTAMP, INTERVAL 1 SECOND)")
            assert login(pending_mail, password, 401, newer)["code"] == "INVALID_CREDENTIALS"

            def confirm(token, status, credential=newer, cookies=None):
                return json.loads(request(EMAIL_VERIFY, status, credential=credential,
                                          body=json.dumps({"token": token}).encode(), method="POST", cookies=cookies))

            def resend(email, status, *, ip=address, credential=newer):
                return json.loads(request(EMAIL_RESEND, status, credential=credential,
                                          body=json.dumps({"email": email}).encode(), method="POST",
                                          extra_headers={"X-Enois-Client-IP": ip}))

            def verification_link():
                email = message_from_bytes(smtp.messages.get(timeout=3), policy=policy.default)
                match = re.search(r"https://fixture\.example\.invalid/auth/verify\?token=(verify_[\w-]+)",
                                  email.get_body(preferencelist=("plain",)).get_content())
                assert match, "SMTP message had no verification link for the configured frontend"
                return match.group(1)

            assert confirm(mail_token, 401, operator)["code"] == "DATA_AUTH"
            assert confirm("", 400)["code"] == "INVALID_TOKEN"
            assert confirm("missing", 404)["code"] == "INVALID_TOKEN"
            assert confirm(mail_token, 410)["code"] == "TOKEN_EXPIRED"
            assert resend(pending_mail, 401, credential=operator)["code"] == "DATA_AUTH"
            assert resend("missing", 400)["code"] == "INVALID_EMAIL"
            neutral = {"id": None, "status": "VERIFICATION_SENT"}
            assert resend(missing_account, 202) == neutral and smtp.messages.empty()
            for _ in range(3):
                assert resend(pending_mail.upper(), 202) == neutral
                replacement_token = verification_link()
                assert confirm(mail_token, 404)["code"] == "INVALID_TOKEN"
                mail_token = replacement_token
            assert resend(pending_mail, 429)["code"] == "TOO_MANY_REQUESTS"
            assert resend(missing_account, 429)["code"] == "RATE_LIMITED"
            sql("UPDATE fixture.pending_signups SET last_sent_at=DATE_SUB(CURRENT_TIMESTAMP, INTERVAL 2 HOUR)")
            assert resend(pending_mail, 202, ip="192.0.2.23") == neutral
            mail_token = verification_link()
            assert sql("SELECT resend_count FROM fixture.pending_signups").strip() == b"1"
            assert sql(f"SELECT COUNT(*) FROM fixture.users WHERE email='{pending_mail}'").strip() == b"0"
            activation_cookies = []
            activated = confirm(f" {mail_token} ", 200, cookies=activation_cookies)
            activated_user = activated["user"]
            assert activated_user["email"] == pending_mail and activated_user["username"] == "admin-1"
            assert activated_user["emailVerified"] and activated_user["hasPassword"]
            assert activated["accessScope"] == "FULL"
            active_session = parsed_cookies(activation_cookies)["enois_session"].value
            assert json.loads(request(SESSION, 200, active_session, second_replica)) == activated_user
            assert login(pending_mail, password, 200, second_replica)["user"] == activated_user
            assert confirm(mail_token, 404)["code"] == "INVALID_TOKEN"
            assert sql(f"SELECT birth_date, terms_accepted_at IS NOT NULL, is_admin FROM fixture.users "
                       f"WHERE email='{pending_mail}'").strip() == b"1993-01-01\t1\t0"

            sql("UPDATE fixture.user_credentials SET reset_needed=TRUE")
            reset_cookies = []
            initial_reset = login(account, password, 200, newer, cookies=reset_cookies)
            reset = login(account, password, 200, newer, cookies=reset_cookies)
            assert not reset_cookies and reset["passwordExpired"] is True
            assert reset["resetToken"] != initial_reset["resetToken"]
            reset_hash = hashlib.sha256(reset["resetToken"].encode()).hexdigest()
            assert sql("SELECT token FROM fixture.password_reset_tokens").strip() == reset_hash.encode()
            sql("UPDATE fixture.user_credentials SET reset_needed=FALSE")

            sql("UPDATE fixture.users SET totp_enabled_at=CURRENT_TIMESTAMP,email_otp_enabled_at=CURRENT_TIMESTAMP "
                "WHERE id='fixture-user'")
            mfa_cookies = []
            app_challenge = login(account, password, 202, newer, cookies=mfa_cookies)
            assert app_challenge["twoFactorRequired"] is True and app_challenge["method"] == "TOTP"
            assert not mfa_cookies and smtp.messages.empty()
            sql(f"UPDATE fixture.user_two_factor_secrets SET totp_secret_encrypted='{ENCRYPTED_TOTP_FIXTURE}', totp_last_step=NULL")
            counter = time.time_ns() // 30_000_000_000
            digest = hmac.digest(b"12345678901234567890", counter.to_bytes(8, "big"), "sha1")
            offset = digest[-1] & 15
            issued_totp = f"{(int.from_bytes(digest[offset:offset+4], 'big') & 0x7fffffff) % 1_000_000:06}"
            assert verify_factor(app_challenge["challengeId"], issued_totp, 200, second_replica)["accessScope"] == "FULL"

            sql("UPDATE fixture.users SET totp_enabled_at=NULL")
            smtp.awaiting_ack.clear()
            smtp.acknowledge.clear()
            with ThreadPoolExecutor(max_workers=1) as browser:
                pending_mail_login = browser.submit(login, account, password, 202, newer, cookies=mfa_cookies)
                try:
                    assert smtp.awaiting_ack.wait(3), "SMTP never received the code"
                    assert json.loads(request(SESSION, 200, session, second_replica)) == expected
                finally:
                    smtp.acknowledge.set()
                email_login = pending_mail_login.result()
            message = message_from_bytes(smtp.messages.get(timeout=3), policy=policy.default)
            match = re.search(r"\b\d{6}\b", message.get_body(preferencelist=("plain",)).get_content())
            assert match and email_login["method"] == "EMAIL" and not mfa_cookies
            assert verify_factor(email_login["challengeId"], match.group(), 200, second_replica)["accessScope"] == "FULL"
            count_challenges = sql("SELECT COUNT(*) FROM fixture.two_factor_challenges")
            smtp.reject_messages = True
            assert login(account, password, 503, newer)["code"] == "EMAIL_SEND_FAILED"
            assert sql("SELECT COUNT(*) FROM fixture.two_factor_challenges") == count_challenges
            legacy_link = secrets.token_urlsafe(48)
            legacy_link_hash = hashlib.sha256(legacy_link.encode()).hexdigest()
            sql(f"INSERT INTO fixture.email_verification_tokens VALUES ('{legacy_link_hash}', 'fixture-user', "
                "DATE_ADD(CURRENT_TIMESTAMP, INTERVAL 1 HOUR), NULL, CURRENT_TIMESTAMP)")
            assert confirm(legacy_link, 503)["code"] == "EMAIL_SEND_FAILED"
            assert sql(f"SELECT used_at IS NULL FROM fixture.email_verification_tokens "
                       f"WHERE token='{legacy_link_hash}'").strip() == b"1"
            assert sql("SELECT email_verified_at IS NULL FROM fixture.users WHERE id='fixture-user'").strip() == b"1"
            smtp.reject_messages = False
            smtp.awaiting_ack.clear()
            smtp.acknowledge.clear()
            old_mail_replica = grant(key_file.read_bytes(), epoch=1, node="mail-replica")
            new_mail_replica = grant(key_file.read_bytes(), epoch=2, node="mail-replica")
            with ThreadPoolExecutor(max_workers=1) as browser:
                replaced = browser.submit(confirm, legacy_link, 409, old_mail_replica)
                try:
                    assert smtp.awaiting_ack.wait(3), "SMTP never received the verification code"
                    request(SESSION, 200, session, new_mail_replica)
                finally:
                    smtp.acknowledge.set()
                assert replaced.result()["code"] == "DATA_CONFLICT"
            smtp.messages.get(timeout=3)
            assert resend(account, 202, ip="192.0.2.23") == neutral
            assert confirm(legacy_link, 409)["code"] == "TOKEN_ALREADY_USED"
            legacy_link = verification_link()
            verification_cookies = []
            legacy_confirmation = confirm(legacy_link, 200, cookies=verification_cookies)
            legacy_challenge = legacy_confirmation["twoFactor"]
            assert legacy_confirmation["user"] is None and legacy_challenge["method"] == "EMAIL"
            pending_tokens = parsed_cookies(verification_cookies)
            assert pending_tokens["enois_session"]["max-age"] == pending_tokens["enois_refresh"]["max-age"] == "0"
            assert pending_tokens["enois_2fa_challenge"].value == legacy_challenge["challengeId"]
            message = message_from_bytes(smtp.messages.get(timeout=3), policy=policy.default)
            match = re.search(r"\b\d{6}\b", message.get_body(preferencelist=("plain",)).get_content())
            assert match and verify_factor(legacy_challenge["challengeId"], match.group(), 200,
                                           second_replica)["user"]["emailVerified"]
            assert confirm(legacy_link, 409)["code"] == "TOKEN_ALREADY_USED"
            sql("UPDATE fixture.users SET email_otp_enabled_at=NULL")
            expected = {**expected, "emailVerified": True}

            sql("UPDATE fixture.user_sanctions SET status='ACTIVE', type='BAN' WHERE id='s3'")
            assert login(account, password, 403, newer)["code"] == "ACCOUNT_BANNED"
            sql("UPDATE fixture.user_sanctions SET type='SUSPENDED' WHERE id='s3'")
            restricted_login = []
            assert login(account, password, 200, newer, cookies=restricted_login)["accessScope"] == "SANCTIONS_ONLY"
            assert parsed_cookies(restricted_login)["enois_refresh"]["max-age"] == "0"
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
            config = json.loads(request(SIGNUP_CONFIG, 200, credential=newer))
            assert config == {"captchaMode": "CHALLENGE", "turnstileSiteKey": None, "googleLoginEnabled": False}
            request(SIGNUP_CONFIG, 401, credential=operator)
            signup_headers = {"X-Enois-Client-IP": "192.0.2.70", "X-Device-Fingerprint": "signup-device"}

            def signup_challenge(headers=signup_headers):
                prompt = json.loads(request(SIGNUP_CHALLENGE, 200, credential=newer, extra_headers=headers))
                left, right = re.findall(r"\d+", prompt["question"])
                return {"challengeId": prompt["challengeId"], "challengeAnswer": int(left) + int(right)}

            def signup(form, status, key, *, headers=signup_headers, credential=newer):
                return json.loads(request(SIGNUP, status, credential=credential,
                                          body=json.dumps(form).encode(), method="POST",
                                          extra_headers={**headers, "Idempotency-Key": key}))

            new_email = "native-signup@example.invalid"
            new_form = {"email": new_email, "name": "Native Member", "birthDate": "2000-01-01",
                        "password": password, "acceptedTerms": True, **signup_challenge()}
            expected_signup = {"email": new_email, "emailSent": True, "verificationRequired": True}
            assert signup(new_form, 401, "signup-main", credential=operator)["code"] == "DATA_AUTH"
            assert signup(new_form, 400, "")["code"] == "IDEMPOTENCY_KEY_REQUIRED"
            assert signup(new_form, 400, "signup-main")["code"] == "SIGNUP_CAPTCHA_TOO_FAST"
            wrong_binding = {**signup_headers, "X-Device-Fingerprint": "different-device"}
            assert signup(new_form, 400, "signup-main", headers=wrong_binding)["code"] == "SIGNUP_CAPTCHA_INVALID"
            assert signup({**new_form, "birthDate": "2020-01-01"}, 400, "signup-main")["code"] == "INVALID_BIRTH_DATE"
            assert signup({**new_form, "password": "12345678"}, 400, "signup-main")["code"] == "WEAK_PASSWORD"
            rejected_headers = {**signup_headers, "X-Enois-Client-IP": "192.0.2.71"}
            assert signup({**new_form, "name": "probe"}, 403, "signup-main",
                          headers=rejected_headers)["code"] == "SIGNUP_REFUSED"
            time.sleep(3.05)
            smtp.awaiting_ack.clear()
            smtp.acknowledge.clear()
            with ThreadPoolExecutor(max_workers=1) as browser:
                signup_response = browser.submit(signup, new_form, 201, "signup-main")
                try:
                    assert smtp.awaiting_ack.wait(3), "SMTP never received the signup link"
                    assert signup(new_form, 409, "signup-main", credential=second_replica)["code"] == "IDEMPOTENCY_IN_PROGRESS"
                    request(SESSION, 200, session, second_replica)
                    assert sql(f"SELECT COUNT(*) FROM fixture.users WHERE email='{new_email}'").strip() == b"0"
                    assert sql(f"SELECT COUNT(*) FROM fixture.pending_signups WHERE email='{new_email}'").strip() == b"1"
                finally:
                    smtp.acknowledge.set()
                assert signup_response.result() == expected_signup
            new_link = verification_link()
            assert signup(new_form, 201, "signup-main", credential=second_replica) == expected_signup
            assert smtp.messages.empty()
            reuse_headers = {**signup_headers, "X-Enois-Client-IP": "192.0.2.72"}
            assert signup(new_form, 400, "reused-nonce", headers=reuse_headers)["code"] == "SIGNUP_CAPTCHA_REUSED"
            assert login(new_email, password, 403, second_replica)["code"] == "EMAIL_NOT_VERIFIED"
            assert confirm(new_link, 200, second_replica)["user"]["email"] == new_email
            assert login(new_email, password, 200, newer)["user"]["username"] == "native-member"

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
                "GRANT INSERT, UPDATE ON restored.idempotency_keys TO 'fixture_native'@'127.0.0.1';"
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
            assert json.loads(request(SESSION, 200, browser_tokens["enois_session"].value, second_replica)) == expected
            assert json.loads(request(SESSION, 200, active_session, second_replica)) == activated_user
            assert confirm(legacy_link, 409)["code"] == "TOKEN_ALREADY_USED"
            assert signup(new_form, 201, "signup-main", credential=second_replica) == expected_signup
            assert smtp.messages.empty()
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
        retry_email = "rollback@example.invalid"
        retry_token = secrets.token_urlsafe(48)
        retry_hash = hashlib.sha256(retry_token.encode()).hexdigest()
        sql("INSERT INTO restored.pending_signups (id,email,name,birth_date,password_hash,token_hash,expires_at,created_at) "
            f"VALUES ('rollback-fixture','{retry_email}','Rollback','1993-01-01','{password_hash}','{retry_hash}',"
            "DATE_ADD(CURRENT_TIMESTAMP, INTERVAL 1 HOUR),CURRENT_TIMESTAMP)")
        with process(launch, restore_log, {**env, "DATA_MARIADB_DATABASE": "restored"}) as restored:
            wait(lambda: request("/healthz", 200), restored, "email activation rollback", restore_log)
            assert confirm(retry_token, 503)["code"] == "DATA_UNAVAILABLE"
            for table in ("users", "user_credentials"):
                assert sql(f"SELECT COUNT(*) FROM restored.{table} WHERE email='{retry_email}'").strip() == b"0"
            assert sql(f"SELECT token_hash FROM restored.pending_signups WHERE email='{retry_email}'").strip() == retry_hash.encode()
        sql("DROP TRIGGER restored.refresh_failure")
        with process(launch, restore_log, {**env, "DATA_MARIADB_DATABASE": "restored"}) as restored:
            wait(lambda: request("/healthz", 200), restored, "recovered email activation", restore_log)
            assert confirm(retry_token, 200)["user"]["email"] == retry_email
        print("Native signup, login, second factor, email confirmation and resend, session rotation, logout replay, "
              f"and thumbnail intent verified. Restore and recovery checks took {time.monotonic() - started:.2f}s.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--runtime", required=True, type=Path, help="path to the packaged platform runtime")
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="enois-native-", dir="/tmp") as workspace:
        verify(args.runtime.resolve(strict=True), Path(workspace))


if __name__ == "__main__":
    main()
