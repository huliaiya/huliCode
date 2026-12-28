#!/usr/bin/env python3
"""Local CONNECT relay for Java/Gradle behind an authenticated HTTP proxy.

Some sandboxes expose egress only through an authenticated proxy in
``https_proxy``. curl handles it, but Java's HttpURLConnection tunneling
fails against that proxy's 407 response. This relay listens on localhost
(no auth for Java) and forwards CONNECT / HTTP requests to the upstream
proxy with credentials read from the environment. Credentials are never
written to disk or printed.

The listener has no local authentication (Java/Gradle has no credential
plumbing here), so abuse by other local processes is bounded instead:
a hard cap on concurrent connections, head-read deadlines (slow-loris),
an idle tunnel timeout, and CONNECT/absolute-URI targets restricted to
ports 80/443 with private/loopback literal hosts refused.

Usage: android-cli-proxy-relay.py [port]   (default 18080)
"""
import base64
import ipaddress
import os
import select
import socket
import sys
import threading
import time
import urllib.parse

MAX_CONNECTIONS = 32
HEAD_READ_TIMEOUT = 30.0  # seconds to receive a full request/response head
HEAD_MAX_BYTES = 65536
TUNNEL_IDLE_TIMEOUT = 120.0
ALLOWED_TARGET_PORTS = {80, 443}

_slots = threading.BoundedSemaphore(MAX_CONNECTIONS)


def upstream():
    raw = os.environ.get("https_proxy") or os.environ.get("HTTPS_PROXY") or ""
    if not raw:
        return None
    u = urllib.parse.urlparse(raw)
    if not u.hostname or not u.port:
        return None
    auth = None
    if u.username:
        user = urllib.parse.unquote(u.username)
        password = urllib.parse.unquote(u.password or "")
        auth = base64.b64encode(f"{user}:{password}".encode()).decode()
    return u.hostname, u.port, auth


UPSTREAM = upstream()


def relay(a, b):
    sockets = [a, b]
    try:
        while True:
            readable, _, _ = select.select(sockets, [], [], TUNNEL_IDLE_TIMEOUT)
            if not readable:
                break
            for src in readable:
                data = src.recv(65536)
                if not data:
                    return
                dst = b if src is a else a
                dst.sendall(data)
    except OSError:
        pass
    finally:
        for s in sockets:
            try:
                s.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
            s.close()


def read_head(sock):
    """Read until CRLFCRLF with a total deadline and size cap.

    Returns (head_bytes, rest_bytes) or None on timeout/close/oversize.
    """
    data = b""
    deadline = time.monotonic() + HEAD_READ_TIMEOUT
    while b"\r\n\r\n" not in data:
        if len(data) >= HEAD_MAX_BYTES:
            return None
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            return None
        sock.settimeout(remaining)
        try:
            chunk = sock.recv(4096)
        except OSError:
            return None
        if not chunk:
            return None
        data += chunk
    head, _, rest = data.partition(b"\r\n\r\n")
    return head, rest


def target_allowed(method, target):
    """Only proxy to public hosts on 80/443.

    CONNECT targets are authority-form host:port; plain HTTP proxy
    requests carry an absolute URI. Private/loopback/link-local literal
    IPs and localhost names are refused so the relay cannot be used by
    other local processes to reach LAN services with upstream credentials.
    """
    if method == "CONNECT":
        host, _, port = target.rpartition(":")
        host = host.strip("[]")
        try:
            port = int(port)
        except ValueError:
            return False
    else:
        u = urllib.parse.urlparse(target)
        if u.scheme not in ("http", "https") or not u.hostname:
            return False
        host = u.hostname
        port = u.port or (443 if u.scheme == "https" else 80)
    if port not in ALLOWED_TARGET_PORTS or not host:
        return False
    lowered = host.lower()
    if lowered == "localhost" or lowered.endswith(".local"):
        return False
    try:
        ip = ipaddress.ip_address(host)
    except ValueError:
        return True  # DNS name; upstream proxy resolves it
    return ip.is_global


def handle(client):
    server = None
    try:
        got = read_head(client)
        if got is None:
            return
        head, rest = got
        lines = head.decode("iso-8859-1").split("\r\n")
        if not lines:
            return
        parts = lines[0].split(" ")
        method = parts[0].upper() if parts else ""
        target = parts[1] if len(parts) > 1 else ""
        if not target_allowed(method, target):
            client.sendall(b"HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n")
            return
        if UPSTREAM is None:
            client.sendall(b"HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n")
            return
        host, port, auth = UPSTREAM
        server = socket.create_connection((host, port), timeout=30)
        # Strip any Proxy-Authorization from the client, add upstream auth.
        kept = [lines[0]] + [
            line for line in lines[1:]
            if not line.lower().startswith("proxy-authorization:")
            and not line.lower().startswith("proxy-connection:")
        ]
        if auth:
            kept.append(f"Proxy-Authorization: Basic {auth}")
        kept.append("Proxy-Connection: keep-alive")
        server.settimeout(HEAD_READ_TIMEOUT)
        server.sendall(("\r\n".join(kept) + "\r\n\r\n").encode("iso-8859-1") + rest)
        if method == "CONNECT":
            # Forward upstream response head to client, then tunnel raw bytes.
            got = read_head(server)
            if got is None:
                return
            head2, rest2 = got
            client.settimeout(HEAD_READ_TIMEOUT)
            client.sendall(head2 + b"\r\n\r\n")
            if rest2:
                client.sendall(rest2)
            if b" 200" not in head2.split(b"\r\n", 1)[0]:
                return
        client.settimeout(None)
        server.settimeout(None)
        relay(client, server)
    except OSError:
        pass
    finally:
        for sock in (client, server):
            if sock is not None:
                try:
                    sock.close()
                except OSError:
                    pass


def handle_bounded(client):
    if not _slots.acquire(blocking=False):
        try:
            client.settimeout(5)
            client.sendall(
                b"HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\n\r\n"
            )
        except OSError:
            pass
        finally:
            client.close()
        return
    try:
        handle(client)
    finally:
        _slots.release()


def main():
    port = int(sys.argv[1]) if len(sys.argv) > 1 else 18080
    if UPSTREAM is None:
        print("no https_proxy upstream configured", file=sys.stderr)
        return 2
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", port))
    srv.listen(MAX_CONNECTIONS)
    print(f"proxy relay listening on 127.0.0.1:{port}", flush=True)
    while True:
        client, _ = srv.accept()
        threading.Thread(target=handle_bounded, args=(client,), daemon=True).start()


if __name__ == "__main__":
    raise SystemExit(main())
