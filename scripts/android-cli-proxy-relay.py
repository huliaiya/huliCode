#!/usr/bin/env python3
"""Local CONNECT relay for Java/Gradle behind an authenticated HTTP proxy.

Some sandboxes expose egress only through an authenticated proxy in
``https_proxy``. curl handles it, but Java's HttpURLConnection tunneling
fails against that proxy's 407 response. This relay listens on localhost
(no auth for Java) and forwards CONNECT / HTTP requests to the upstream
proxy with credentials read from the environment. Credentials are never
written to disk or printed.

Usage: android-cli-proxy-relay.py [port]   (default 18080)
"""
import base64
import os
import select
import socket
import sys
import threading
import urllib.parse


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
            readable, _, _ = select.select(sockets, [], [], 120)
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


def handle(client):
    try:
        request = b""
        while b"\r\n\r\n" not in request and len(request) < 65536:
            chunk = client.recv(4096)
            if not chunk:
                client.close()
                return
            request += chunk
        head, _, rest = request.partition(b"\r\n\r\n")
        lines = head.decode("iso-8859-1").split("\r\n")
        if not lines:
            client.close()
            return
        method = lines[0].split(" ", 1)[0].upper()
        if UPSTREAM is None:
            client.sendall(b"HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n")
            client.close()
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
        server.sendall(("\r\n".join(kept) + "\r\n\r\n").encode("iso-8859-1") + rest)
        if method == "CONNECT":
            # Forward upstream response head to client, then tunnel raw bytes.
            response = b""
            while b"\r\n\r\n" not in response and len(response) < 65536:
                chunk = server.recv(4096)
                if not chunk:
                    break
                response += chunk
            head2, _, rest2 = response.partition(b"\r\n\r\n")
            client.sendall(head2 + b"\r\n\r\n")
            if rest2:
                client.sendall(rest2)
            if b" 200" not in head2.split(b"\r\n", 1)[0]:
                client.close()
                server.close()
                return
        relay(client, server)
    except OSError:
        try:
            client.close()
        except OSError:
            pass


def main():
    port = int(sys.argv[1]) if len(sys.argv) > 1 else 18080
    if UPSTREAM is None:
        print("no https_proxy upstream configured", file=sys.stderr)
        return 2
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind(("127.0.0.1", port))
    srv.listen(64)
    print(f"proxy relay listening on 127.0.0.1:{port}", flush=True)
    while True:
        client, _ = srv.accept()
        threading.Thread(target=handle, args=(client,), daemon=True).start()


if __name__ == "__main__":
    raise SystemExit(main())
