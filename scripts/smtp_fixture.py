"""Local authenticated STARTTLS relay for process acceptance."""
import base64
import hmac
from queue import Queue
from socketserver import BaseRequestHandler, ThreadingTCPServer
import ssl
import threading
from contextlib import contextmanager


class SmtpRelay(BaseRequestHandler):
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
                    if self.server.reject_messages:
                        connection.sendall(b"451 Temporary test delivery failure\r\n")
                        continue
                    connection.sendall(b"354 End with dot\r\n")
                    lines = []
                    while chunk := stream.readline(65536):
                        if chunk == b".\r\n":
                            self.server.awaiting_ack.set()
                            if self.server.acknowledge.wait(4):
                                self.server.messages.put(b"".join(lines))
                                connection.sendall(b"250 Accepted\r\n")
                            else:
                                connection.sendall(b"451 Test acknowledgement timed out\r\n")
                            break
                        lines.append(chunk[1:] if chunk.startswith(b"..") else chunk)
                else:
                    connection.sendall(b"250 OK\r\n")
        finally:
            stream.close()
            connection.close()


def start_smtp_fixture(certificate, key, username, password):
    server = ThreadingTCPServer(("127.0.0.1", 0), SmtpRelay)
    server.daemon_threads = True
    server.tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    server.tls.load_cert_chain(certificate, key)
    server.messages = Queue()
    server.reject_messages = False
    server.awaiting_ack = threading.Event()
    server.acknowledge = threading.Event()
    server.acknowledge.set()
    server.auth = tuple(base64.b64encode(f"{identity}\0{username}\0{password}".encode())
                        for identity in ("", username))
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return server


@contextmanager
def smtp_fixture(certificate, key, username, password):
    server = start_smtp_fixture(certificate, key, username, password)
    try:
        yield server
    finally:
        server.acknowledge.set()
        server.shutdown()
        server.server_close()
