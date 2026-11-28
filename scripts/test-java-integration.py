#!/usr/bin/env python3
"""J6 process acceptance with HTTPS, Java replicas and either H2 or native MariaDB."""
import argparse
import base64
from contextlib import ExitStack, closing
from datetime import UTC, datetime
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


def check_feed_marker(request, other_client, auth_headers):
    def post(value, path="/feed/seen"):
        headers, body = request(path, 204, "POST", json.dumps({"seenUntil": value}).encode(), auth_headers)
        assert not body and headers["Cache-Control"] == "no-store"

    def marker(query="", **options):
        _, body = request("/feed" + query, 200, **options)
        return json.loads(body)["lastSeenAt"]

    preflight, _ = request("/v1/feed/seen", 200, "OPTIONS", headers={
        "Access-Control-Request-Method": "POST", "Access-Control-Request-Headers": "Content-Type,X-CSRF-Protection"})
    assert preflight["Access-Control-Allow-Credentials"] == "true"
    assert preflight["Access-Control-Allow-Origin"]
    valid = "2026-04-01T09:12:03.123456Z"
    _, csrf = request("/feed/seen", 403, "POST", json.dumps({"seenUntil": valid}).encode(),
                      {"Content-Type": "application/json"})
    assert json.loads(csrf)["code"] == "CSRF_REQUIRED"
    for invalid in (b"", b"{}", b"{", b'{"seenUntil":42}', b'{"seenUntil":"bad"}',
                    b'{"seenUntil":"0900-01-01T00:00:00Z"}'):
        _, body = request("/feed/seen", 400, "POST", invalid, auth_headers)
        assert json.loads(body)["code"] == "INVALID_SEEN_UNTIL"
    request("/feed/seen", 413, "POST", b" " * 16385, auth_headers)

    post(valid, "/v1/feed/seen")
    post("2026-04-01T09:12:03Z")
    assert marker() == valid
    assert marker("?tab=ALL") is None
    assert marker(client=other_client) is None
    before = datetime.now(UTC)
    post("9999-12-31T23:59:59Z")
    after = datetime.now(UTC)
    capped = marker()
    assert before.timestamp() - 0.01 <= datetime.fromisoformat(capped).timestamp() <= after.timestamp()
    return capped


MULTIPLE_POLL = {"options": ["Kof", "Java", "SQL"], "counts": [1, 0, 2], "myVotes": [0, 2],
                 "totalVotes": 2, "multipleChoice": True, "endsAt": "2031-07-14T12:30:00Z"}


def seed_conversations(sql, other_id):
    sql("USE j6; SET time_zone='+00:00'; SET @base='2026-09-10 14:20:00';"
        "INSERT INTO conversations (id,kind,title,created_by,created_at,updated_at) VALUES "
        "('conversation_social','DIRECT','Social fixture','j6-user',@base,'2026-09-10 14:23:00'),"
        "('conversation_work','JOB','Professional fixture','j6-user',@base,'2026-09-10 14:22:00'),"
        "('conversation_archived','GROUP','Archive fixture','j6-user',@base,@base);"
        "INSERT INTO conversation_participants (conversation_id,user_id,joined_at,last_read_at,hidden_at) VALUES "
        "('conversation_social','j6-user',@base,@base,NULL),"
        f"('conversation_social','{other_id}',@base,'2026-09-10 14:22:00',NULL),"
        "('conversation_work','j6-user',@base,NULL,NULL),"
        "('conversation_work','notice-author',@base,NULL,NULL),"
        "('conversation_archived','j6-user',@base,NULL,'2026-09-10 14:22:00');"
        "INSERT INTO messages (id,conversation_id,sender_id,text,created_at,media_ids,media_spoiler,e2e,iv,encrypted_keys,reply_to_id) VALUES "
        "('message_old','conversation_social','j6-user','Original',@base,'media_a, media_b',TRUE,FALSE,NULL,NULL,NULL),"
        f"('message_a','conversation_social','{other_id}','Visible','2026-09-10 14:23:00',NULL,FALSE,FALSE,NULL,NULL,'message_old'),"
        "('message_b','conversation_social','j6-user','ciphertext','2026-09-10 14:23:00',NULL,FALSE,TRUE,'fixture-iv','{}','message_hidden'),"
        f"('message_hidden','conversation_social','{other_id}','Hidden from one viewer','2026-09-10 14:24:00',NULL,FALSE,FALSE,NULL,NULL,NULL),"
        "('message_work','conversation_work','notice-author','Work note','2026-09-10 14:22:00',NULL,FALSE,FALSE,NULL,NULL,NULL);"
        "INSERT INTO message_hidden (id,user_id,message_id,created_at) VALUES ('hide-fixture','j6-user','message_hidden',@base);"
        "INSERT INTO message_reactions (id,message_id,user_id,reaction_type,created_at) "
        "VALUES ('react-fixture','message_b','j6-user','LIKE',@base);")


def check_conversations(request, other_client):
    def get(path, status=200, **options):
        _, body = request(path, status, **options)
        return json.loads(body)

    inbox = get("/v1/conversations")["items"]
    by_id = {row["id"]: row for row in inbox}
    assert set(by_id) == {"conversation_social", "conversation_work"}
    social = by_id["conversation_social"]
    assert social["context"] == "SOCIAL" and social["unread"] == 2
    assert social["lastMessage"] == "ciphertext" and social["lastMessageE2e"] is True
    assert social["lastMessageIv"] == "fixture-iv" and social["lastMessageEncryptedKeys"] == "{}"
    assert social["identities"] == {} and social["otherLastReadAt"] == "2026-09-10T14:22:00Z"
    assert by_id["conversation_work"]["identities"]["notice-author"]["name"] == "Fixture Work"
    assert [row["id"] for row in get("/conversations/archived?context=SOCIAL")["items"]] == ["conversation_archived"]
    assert get("/conversations/unread-count?context=social") == {"count": 2}
    assert get("/conversations/unread-count?context=PROFESSIONAL") == {"count": 1}
    assert get("/conversations/unread-count?context=bad", 400)["code"] == "INVALID_CONTEXT"
    assert [row["id"] for row in get("/conversations/search?q=professional")["items"]] == ["conversation_work"]
    assert get("/conversations?cursor=bad!", 400)["code"] == "INVALID_CURSOR"

    single = "/conversations/conversation_social"
    assert get(single)["lastMessage"] == "ciphertext"
    assert get(single, client=other_client)["lastMessage"] == "Hidden from one viewer"
    assert get("/conversations/conversation_work", 403, client=other_client)["code"] == "NOT_PARTICIPANT"
    assert get("/conversations/conversation_work/messages", 403, client=other_client)["code"] == "NOT_PARTICIPANT"
    assert get("/conversations/conversation_unknown/messages", 403)["code"] == "NOT_PARTICIPANT"
    first = get(single + "/messages?limit=1")
    message, = first["items"]
    assert message["id"] == "message_b" and message["e2e"] is True and message["encryptedKeys"] == "{}"
    assert message["replyToId"] == "message_hidden" and message["replyTo"] is None
    assert message["reactions"] == {"LIKE": 1} and message["myReaction"] == "LIKE"
    second = get(single + "/messages?limit=1&cursor=" + first["nextCursor"])
    message, = second["items"]
    assert message["id"] == "message_a" and message["replyTo"]["id"] == "message_old"
    assert message["replyTo"]["mediaIds"] == ["media_a", "media_b"] and message["replyTo"]["mediaSpoiler"]
    other_messages = get(single + "/messages", client=other_client)["items"]
    other_ciphertext = next(row for row in other_messages if row["id"] == "message_b")
    assert other_ciphertext["replyTo"]["text"] == "Hidden from one viewer" and other_ciphertext["myReaction"] is None


def check_conversation_archive(request, other_client, auth_headers):
    path = "/conversations/hide"
    selection = b'{"ids":["conversation_social","conversation_social"]}'
    headers = auth_headers | {"Idempotency-Key": "archive-conversation-fixture"}
    _, csrf = request(path, 403, "POST", selection, {"Content-Type": "application/json"})
    assert json.loads(csrf)["code"] == "CSRF_REQUIRED"
    _, empty = request(path, 400, "POST", b'{"ids":[]}', headers)
    assert json.loads(empty)["code"] == "EMPTY_CONVERSATION_LIST"
    _, hidden = request("/v1" + path, 200, "POST", selection, headers)
    _, replay = request(path, 200, "POST", selection, headers)
    assert hidden == replay and json.loads(hidden) == {"hidden": 1}
    _, changed = request(path, 409, "POST", b'{"ids":["conversation_work"]}', headers)
    assert json.loads(changed)["code"] == "IDEMPOTENCY_PAYLOAD_CONFLICT"
    _, home = request("/conversations?context=SOCIAL", 200)
    assert not json.loads(home)["items"]
    _, peer = request("/conversations?context=SOCIAL", 200, client=other_client)
    assert [item["id"] for item in json.loads(peer)["items"]] == ["conversation_social"]
    _, outside = request(path, 200, "POST", b'{"ids":["conversation_work"]}', headers, other_client)
    assert json.loads(outside) == {"hidden": 0}
    _, restored = request("/conversations/unhide", 200, "POST", selection, headers)
    assert json.loads(restored) == {"restored": 1}
    _, home = request("/conversations?context=SOCIAL", 200)
    assert [item["id"] for item in json.loads(home)["items"]] == ["conversation_social"]
    return selection, headers, hidden


def check_native_polls(request, sql, other_id, other_client, bare):
    sql("USE j6; SET time_zone='+00:00';"
        "INSERT INTO posts (id,author_id,type,content,created_at,visibility,reactions,comments,saves,shares,"
        "status,author_identity,channel_id) VALUES "
        "('feed-poll-multi','j6-user','POLL','Poll fixture',CURRENT_TIMESTAMP,'PUBLIC',0,0,0,0,'ACTIVE','SOCIAL',NULL),"
        "('feed-poll-old','j6-user','POLL','Legacy poll',CURRENT_TIMESTAMP,'PUBLIC',0,0,0,0,'ACTIVE','SOCIAL',NULL),"
        "('feed-poll-private','j6-user','POLL','Private poll',CURRENT_TIMESTAMP,'PUBLIC',0,0,0,0,'ACTIVE','SOCIAL','private');"
        "INSERT INTO poll_options (id,post_id,position,text) VALUES "
        "('opt-2','feed-poll-multi',2,'SQL'),('opt-0','feed-poll-multi',0,'Kof'),('opt-1','feed-poll-multi',1,'Java'),"
        "('opt-old-0','feed-poll-old',0,'First'),('opt-old-1','feed-poll-old',1,'Second'),"
        "('opt-private','feed-poll-private',0,'Private');"
        "INSERT INTO poll_votes (id,post_id,user_id,option_position,created_at) VALUES "
        "('vote-2','feed-poll-multi','j6-user',2,CURRENT_TIMESTAMP),"
        "('vote-0','feed-poll-multi','j6-user',0,CURRENT_TIMESTAMP),"
        f"('vote-peer','feed-poll-multi','{other_id}',2,CURRENT_TIMESTAMP);"
        "INSERT INTO poll_configs (post_id,multiple_choice,ends_at) VALUES "
        "('feed-poll-multi',TRUE,'2031-07-14 12:30:00');")
    _, feed = request("/v1/feed?tab=ALL&type=POLL", 200)
    polls = {item["id"]: item["poll"] for item in json.loads(feed)["items"]}
    assert set(polls) == {"feed-poll-multi", "feed-poll-old"}
    assert polls["feed-poll-multi"] == MULTIPLE_POLL
    assert polls["feed-poll-old"] == {"options": ["First", "Second"], "counts": [0, 0], "myVotes": [],
                                     "totalVotes": 0, "multipleChoice": False, "endsAt": None}
    path = "/feed/posts/feed-poll-multi"
    _, detail = request(path, 200, client=other_client)
    assert json.loads(detail)["poll"] == MULTIPLE_POLL | {"myVotes": [2]}
    _, public_detail = request(path, 200, client=bare)
    assert json.loads(public_detail)["poll"] == MULTIPLE_POLL | {"myVotes": []}
    request("/feed/posts/feed-poll-private", 404)


def check_native_feed(request, sql, post_id, other_id, other_client):
    def page(query="", client=None):
        options = {"client": client} if client else {}
        _, body = request("/v1/feed" + query, 200, **options)
        result = json.loads(body)
        assert set(result) == {"items", "nextCursor", "lastSeenAt"}
        return result

    def ids(result):
        return [item["id"] for item in result["items"]]

    def walk(query):
        seen = []
        next_query = query
        for _ in range(15):
            result = page(next_query)
            current = ids(result)
            assert len(current) == 1 and not set(seen).intersection(current), result
            seen.extend(current)
            if result["nextCursor"] is None:
                return seen
            next_query = query + "&cursor=" + result["nextCursor"]
        raise AssertionError("feed pagination never reached its last page")

    rows = [
        ("feed-tie-a", "j6-user", "INSIGHT", "PUBLIC", 5, "TECNOLOGIA", 10),
        ("feed-tie-b", "j6-user", "QUESTION", "PUBLIC", 5, "CIENCIA", 10),
        ("feed-connections", other_id, "INSIGHT", "CONNECTIONS", 7, "EDUCACAO", 9),
        ("feed-peer", other_id, "PROJECT", "PUBLIC", 3, "TECNOLOGIA", 8),
        ("feed-community", other_id, "NEWS", "PUBLIC", 1, "TECNOLOGIA", 7),
        ("feed-channel", other_id, "INSIGHT", "PUBLIC", 100, "TECNOLOGIA", 6),
        ("feed-expired", other_id, "MOMENT", "PUBLIC", 100, "TECNOLOGIA", 5),
        ("feed-blocked-topic", other_id, "INSIGHT", "PUBLIC", 0, "POLITICA", 4),
        ("feed-deleted", other_id, "INSIGHT", "PUBLIC", 100, "TECNOLOGIA", 3),
    ]
    values = ",".join(f"('{ident}','{author}','{kind}','{ident}',"
                      f"DATE_ADD(@feed_start, INTERVAL {elapsed} SECOND),'{visibility}',"
                      f"{reactions},0,0,0,'ACTIVE','SOCIAL','{topic}')"
                      for ident, author, kind, visibility, reactions, topic, elapsed in rows)
    sql("USE j6; SET @feed_start=DATE_SUB(CURRENT_TIMESTAMP,INTERVAL 15 MINUTE);"
        "INSERT INTO posts (id,author_id,type,content,created_at,visibility,reactions,comments,saves,shares,"
        f"status,author_identity,topic) VALUES {values};"
        "INSERT INTO user_preferences (user_id,liked_topics,blocked_topics,updated_at) "
        "VALUES ('j6-user','CIENCIA','POLITICA',CURRENT_TIMESTAMP);"
        "INSERT INTO feed_seen_markers (user_id,last_seen_at,updated_at) "
        "VALUES ('j6-user','2026-03-01 09:00:00',CURRENT_TIMESTAMP);"
        "INSERT INTO communities (id,name,description,created_by,created_at,updated_at) "
        "VALUES ('feed-group','Feed fixture','Fixture','j6-user',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP);"
        "UPDATE posts SET community_id='feed-group' WHERE id IN ('feed-community','feed-channel');"
        "UPDATE posts SET channel_id='private-feed-channel' WHERE id='feed-channel';"
        "UPDATE posts SET expires_at=@feed_start WHERE id='feed-expired';"
        "UPDATE posts SET deleted_at=@feed_start WHERE id='feed-deleted';"
        "UPDATE posts SET resolved_at=@feed_start,accepted_comment_id='feed-answer' WHERE id='feed-tie-b';"
        "INSERT INTO reactions (id,post_id,user_id,reaction_type,created_at) "
        "VALUES ('feed-reaction','feed-peer','j6-user','LIKE',CURRENT_TIMESTAMP),"
        f"('feed-hidden-reaction','{post_id}','{other_id}','LIKE',CURRENT_TIMESTAMP);"
        "INSERT INTO saved_posts (id,post_id,user_id,created_at) "
        "VALUES ('feed-save','feed-community','j6-user',CURRENT_TIMESTAMP),"
        "('feed-private-save','feed-channel','j6-user',CURRENT_TIMESTAMP);")

    assert ids(page()) == ["feed-tie-b", post_id, "feed-tie-a"]
    assert page()["lastSeenAt"] == "2026-03-01T09:00:00Z"
    assert page("?tab=ALL")["lastSeenAt"] is None
    assert set(ids(page("?tab=ALL"))) == {post_id, "feed-tie-a", "feed-tie-b", "feed-peer", "feed-community"}
    assert "feed-connections" in ids(page("?tab=ALL", other_client))
    assert ids(page("?tab=PROJECTS")) == ["feed-peer"]
    assert ids(page("?tab=UNSEEN")) == ["feed-community"]
    interacted = page("?tab=INTERACTED")
    assert ids(interacted) == ["feed-peer", "feed-community"]
    assert interacted["items"][0]["currentUserReaction"] == "LIKE"
    assert interacted["items"][0]["reactionSummary"] == {"LIKE": 1}
    assert interacted["items"][1]["community"] == {"id": "feed-group", "name": "Feed fixture", "joined": False}
    question = page("?tab=ALL&type=INSIGHT&type=PROJECT,QUESTION&resolved=true")["items"]
    assert len(question) == 1 and question[0]["type"] == "QUESTION" and question[0]["resolved"]
    assert question[0]["acceptedCommentId"] == "feed-answer"
    assert walk("?tab=ALL&type=QUESTION,INSIGHT&limit=1") == [post_id, "feed-tie-b", "feed-tie-a", "feed-blocked-topic"]
    assert walk("?tab=TRENDING&limit=1") == ["feed-tie-b", "feed-tie-a", "feed-peer", "feed-community",
                                             post_id, "feed-blocked-topic"]
    first = page("?limit=1")
    assert ids(first) == [post_id] and first["items"][0]["tags"] == ["fixture"]
    assert page("?limit=1&cursor=" + first["nextCursor"])["lastSeenAt"] is None
    assert ids(page("?limit=1&cursor=" + first["items"][0]["createdAt"])) == ["feed-tie-b"]
    for params, code in [("tab=invalid", "BAD_REQUEST"), ("type=INSIGHT,UNKNOWN", "BAD_REQUEST"),
                         ("limit=word", "BAD_REQUEST"), ("resolved=maybe", "BAD_REQUEST"),
                         ("cursor=bad!", "INVALID_CURSOR"), ("tab=TRENDING&cursor=bad!", "INVALID_CURSOR")]:
        _, body = request("/feed?" + params, 400)
        assert json.loads(body)["code"] == code

    sql("USE j6; INSERT INTO user_connections (requester_user_id,receiver_user_id,status,created_at) "
        f"VALUES ('{other_id}','j6-user','ACCEPTED',CURRENT_TIMESTAMP);")
    assert "feed-connections" in ids(page("?tab=RECENT"))
    assert "feed-community" not in ids(page())
    sql("USE j6; INSERT INTO community_members (community_id,user_id,role,joined_at) "
        "VALUES ('feed-group','j6-user','MEMBER',CURRENT_TIMESTAMP);")
    assert "feed-community" in ids(page()) and "feed-channel" not in ids(page())
    sql("USE j6; INSERT INTO user_mutes (muter_id,muted_id,created_at,expires_at) "
        f"VALUES ('j6-user','{other_id}',CURRENT_TIMESTAMP,DATE_SUB(CURRENT_TIMESTAMP,INTERVAL 1 MINUTE));")
    assert "feed-connections" in ids(page())
    sql(f"UPDATE j6.user_mutes SET expires_at=NULL WHERE muter_id='j6-user' AND muted_id='{other_id}'")
    muted = page("?tab=ALL")
    assert ids(muted) == [post_id, "feed-tie-b", "feed-tie-a"] and muted["items"][0]["reactionSummary"] == {}
    sql(f"DELETE FROM j6.user_mutes WHERE muter_id='j6-user' AND muted_id='{other_id}';"
        "INSERT INTO j6.user_blocks (blocker_id,blocked_id,created_at) "
        f"VALUES ('{other_id}','j6-user',CURRENT_TIMESTAMP);")
    assert ids(page("?tab=ALL")) == [post_id, "feed-tie-b", "feed-tie-a"]
    request("/feed/posts/feed-peer", 404)
    sql(f"DELETE FROM j6.user_blocks WHERE blocker_id='{other_id}' AND blocked_id='j6-user'")
    request("/feed/posts/feed-channel", 404)
    request("/feed/posts/feed-connections", 200)
    _, other_post = request("/feed/posts/feed-peer", 200)
    assert json.loads(other_post)["type"] == "PROJECT"
    sql("USE j6; INSERT INTO posts (id,author_id,type,content,created_at,visibility,reactions,comments,saves,shares,"
        "status,author_identity,topic,page_html) VALUES "
        "('feed-article','j6-user','ARTICLE','Article summary',CURRENT_TIMESTAMP,'PUBLIC',0,0,0,0,'ACTIVE','SOCIAL',"
        "'TECNOLOGIA',NULL),"
        "('feed-page','j6-user','PAGE','Page title',CURRENT_TIMESTAMP,'PUBLIC',0,0,0,0,'ACTIVE','SOCIAL',"
        "'TECNOLOGIA','<p>Page fixture</p>');"
        "INSERT INTO articles (post_id,body,created_at) VALUES ('feed-article','Article fixture',CURRENT_TIMESTAMP);")
    articles = page("?tab=ALL&type=ARTICLE,PAGE")["items"]
    assert {item["id"] for item in articles} == {"feed-article", "feed-page"}
    assert all(item["pageHtml"] is None and item["articleBody"] is None for item in articles)
    _, article = request("/feed/posts/feed-article", 200)
    assert json.loads(article)["articleBody"] == "Article fixture"
    _, html_page = request("/feed/posts/feed-page", 200)
    assert json.loads(html_page)["pageHtml"] == "<p>Page fixture</p>"

    sql("USE j6; DELETE FROM user_connections WHERE "
        f"requester_user_id='{other_id}' AND receiver_user_id='j6-user';"
        "INSERT INTO blogs (id,user_id,slug,title,created_at,updated_at) "
        f"VALUES ('feed-blog','{other_id}','feed-blog','Blog fixture',CURRENT_TIMESTAMP,CURRENT_TIMESTAMP);"
        "INSERT INTO posts (id,author_id,type,content,created_at,visibility,reactions,comments,saves,shares,"
        "status,author_identity,topic) VALUES "
        f"('feed-blog-post','{other_id}','BLOG','Blog fixture',CURRENT_TIMESTAMP,'PUBLIC',0,0,0,0,"
        "'ACTIVE','SOCIAL','TECNOLOGIA');")
    assert "feed-blog-post" not in ids(page())
    sql("INSERT INTO j6.blog_subscriptions (id,blog_id,user_id,created_at) "
        "VALUES ('feed-subscription','feed-blog','j6-user',CURRENT_TIMESTAMP)")
    assert "feed-blog-post" in ids(page())
    assert "feed-blog-post" not in ids(page("?tab=ALL"))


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
            "feed_seen_markers": "INSERT, UPDATE",
            "conversation_participants": "UPDATE",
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
        request("/feed", 401, client=bare)
        request("/feed/seen", 405, client=bare)
        request("/feed/seen", 401, "POST", b'{"seenUntil":"2026-04-01T00:00:00Z"}', auth_headers, bare)
        request("/conversations", 401, client=bare)
        request("/v1/conversations/unread-count", 401, client=bare)
        request("/conversations/conversation_social/messages", 401, client=bare)
        request("/conversations", 405, "POST", b"{}", auth_headers, bare)
        request("/conversations/hide", 401, "POST", b'{"ids":["conversation_social"]}', auth_headers, bare)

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
            check_native_feed(request, sql, post_id, registration_id, registration)
            check_native_polls(request, sql, registration_id, registration, bare)
            seed_conversations(sql, registration_id)
            check_conversations(request, registration)
            archive_selection, archive_headers, archive_response = check_conversation_archive(request, registration, auth_headers)
            sql("INSERT INTO j6.system_flags (name,flag_value,updated_at) VALUES ('panic_mode','true',CURRENT_TIMESTAMP) "
                "ON DUPLICATE KEY UPDATE flag_value='true'")
            _, panic = request("/feed/seen", 429, "POST", b'{"seenUntil":"2026-04-01T00:00:00Z"}', auth_headers)
            assert json.loads(panic)["code"] == "PANIC_MODE"
            sql("UPDATE j6.system_flags SET flag_value='false' WHERE name='panic_mode'")
        final_marker = check_feed_marker(request, registration, auth_headers)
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
        if args.native_mariadb:
            def spare_feed():
                headers, body = request("/feed?tab=ALL&type=QUESTION", 200)
                assert [item["id"] for item in json.loads(body)["items"]] == ["feed-tie-b"]
                return headers["X-Enois-Worker"] == spare

            wait_until(spare_feed, "native feed remains visible through the spare replica")

            def spare_inbox():
                headers, body = request("/conversations?context=SOCIAL", 200)
                assert [item["id"] for item in json.loads(body)["items"]] == ["conversation_social"]
                return headers["X-Enois-Worker"] == spare

            wait_until(spare_inbox, "private inbox remains available through the spare replica")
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
            author_posts = "SELECT COUNT(*) FROM j6.posts WHERE author_id='j6-user'"
            before_failure = sql(author_posts).strip()
            sql("CREATE TRIGGER j6.outbox_failure BEFORE INSERT ON j6.outbox_events FOR EACH ROW "
                "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='fixture forced failure'")
            failed_idem = auth_headers | {"Idempotency-Key": "publication-db-failure"}
            request("/feed/posts", 503, "POST", publication.replace(b"ensaio", b"rollback"), failed_idem)
            assert sql(author_posts).strip() == before_failure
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
            _, rollback_feed = request("/feed?tab=ALL&type=QUESTION", 200)
            assert [item["id"] for item in json.loads(rollback_feed)["items"]] == ["feed-tie-b"]
            _, rollback_marker = request("/feed", 200)
            assert json.loads(rollback_marker)["lastSeenAt"] == final_marker
            _, rollback_poll = request("/feed/posts/feed-poll-multi", 200)
            assert json.loads(rollback_poll)["poll"] == MULTIPLE_POLL
            check_conversations(request, registration)
            _, archive_replay = request("/conversations/hide", 200, "POST", archive_selection, archive_headers)
            assert archive_replay == archive_response
            _, inbox = request("/conversations?context=SOCIAL", 200)
            assert [item["id"] for item in json.loads(inbox)["items"]] == ["conversation_social"]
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
        print(f"Browser acceptance with {owner} passed: signup, sessions, notifications, feed listing, publication and spare takeover")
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
