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
ports 80/443 with private/loopback literal hosts (including inet_aton
shorthand forms) refused. Plain HTTP is one validated request per
connection (body framed by Content-Length/chunked, pipelined or
keep-alive second requests are never forwarded), so a second request
cannot bypass target validation on an authenticated upstream connection.

Usage: android-cli-proxy-relay.py [port]   (default 18080)
"""
import base64
import ipaddress
import os
import re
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
    try:
        u = urllib.parse.urlparse(raw)
        # .port 在端口非数字/越界时抛 ValueError，urlparse 本身对
        # 畸形 IPv6 也抛：异常代理配置按未配置处理，不抛 traceback。
        hostname, port = u.hostname, u.port
    except ValueError:
        return None
    if not hostname or not port:
        return None
    auth = None
    if u.username:
        user = urllib.parse.unquote(u.username)
        password = urllib.parse.unquote(u.password or "")
        auth = base64.b64encode(f"{user}:{password}".encode()).decode()
    return hostname, port, auth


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


def _numeric_part_value(part):
    """inet_aton 风格数字段的值（十进制/0x 十六进制/前导 0 八进制）。

    不是数字形态返回 None（按 DNS 名处理）；数字形态但八进制含 8/9 时
    按十进制取值（部分解析器如此），宁可按 IP 校验也不当 DNS 名放行。
    """
    if re.fullmatch(r"0[xX][0-9a-fA-F]+", part):
        return int(part, 16)
    if not part.isdigit():
        return None
    if len(part) > 1 and part[0] == "0" and all(c in "01234567" for c in part):
        return int(part, 8)
    return int(part, 10)


def _parse_aton_ipv4(host):
    """解析 inet_aton 非标准 IPv4 形态（127.1 / 0x7f000001 / 2130706433 /
    0177.0.0.1 / 127.0.1），curl 等解析器会把它们当 IP，上游代理若同样
    解析就能绕过字面私网校验。

    返回 IPv4Address；host 不是纯数字形态返回 None（DNS 名）；纯数字形态
    但取值越界返回 False（拒绝，不当 DNS 名放行）。
    """
    parts = host.split(".")
    if len(parts) > 4:
        return None
    values = [_numeric_part_value(part) for part in parts]
    if any(value is None for value in values):
        return None
    if any(value > 255 for value in values[:-1]):
        return False
    last_bits = 8 * (5 - len(parts))
    if values[-1] >= (1 << last_bits):
        return False
    addr = values[-1]
    for i, value in enumerate(values[:-1]):
        addr |= value << (8 * (3 - i))
    return ipaddress.IPv4Address(addr)


def _ip_is_public(ip):
    """字面 IP 是否公网：私网/回环/链路本地/保留/组播一律拒绝；
    IPv4 映射/6to4/Teredo 内嵌的 IPv4 同样校验。"""
    embedded = getattr(ip, "ipv4_mapped", None) or getattr(ip, "sixtofour", None)
    if embedded is not None:
        return embedded.is_global
    teredo = getattr(ip, "teredo", None)
    if teredo is not None:
        return teredo[0].is_global and teredo[1].is_global
    return ip.is_global


def _host_allowed(host):
    if not host or "%" in host:
        return False
    host = host[:-1] if host.endswith(".") else host
    if not host:
        return False
    lowered = host.lower()
    if lowered == "localhost" or lowered.endswith(".localhost") \
            or lowered.endswith(".local") or lowered.endswith(".localdomain"):
        return False
    try:
        return _ip_is_public(ipaddress.ip_address(host))
    except ValueError:
        pass
    aton = _parse_aton_ipv4(host)
    if aton is False:
        return False
    if aton is not None:
        return aton.is_global
    # DNS 名：只许字母/数字/连字符/点，空标签与下划线等形态拒绝，
    # 防上游解析器把怪形态解释成别的地址。DNS 解析结果不在此校验
    # （上游代理负责解析，见模块说明）。
    if not re.fullmatch(r"[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?"
                        r"(\.[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?)*", host):
        return False
    return True


def target_allowed(method, target):
    """Only proxy to public hosts on 80/443.

    CONNECT targets are authority-form host:port; plain HTTP proxy
    requests carry an absolute URI. Private/loopback/link-local literal
    IPs (including inet_aton shorthand forms) and localhost names are
    refused so the relay cannot be used by other local processes to
    reach LAN services with upstream credentials. Authority-form with
    userinfo (@) is refused outright: some upstream parsers would take
    the part after @ as the real host.
    """
    if not target or any(ord(c) <= 0x20 or ord(c) == 0x7F for c in target):
        return False
    if method == "CONNECT":
        if "@" in target or "/" in target or "\\" in target or "#" in target:
            return False
        if target.startswith("["):
            match = re.fullmatch(r"\[([^\]]+)\]:(\d+)", target)
            if not match:
                return False
            host, port = match.group(1), int(match.group(2))
        else:
            host, sep, port_text = target.rpartition(":")
            if not sep or ":" in host or not port_text.isdigit():
                return False
            port = int(port_text)
    else:
        if "\\" in target or "#" in target:
            return False
        u = urllib.parse.urlparse(target)
        if u.scheme not in ("http", "https") or not u.hostname:
            return False
        host = u.hostname
        try:
            port = u.port or (443 if u.scheme == "https" else 80)
        except ValueError:
            return False
    if port not in ALLOWED_TARGET_PORTS:
        return False
    return _host_allowed(host)


class _BufferedReader:
    """带预读缓冲的套接字读取器：按 HTTP 报文封框精确转发请求体，
    封框之外的字节（流水线第二请求）直接丢弃、不转发。"""

    def __init__(self, sock, initial=b""):
        self.sock = sock
        self.buf = bytearray(initial)

    def _fill(self):
        chunk = self.sock.recv(65536)
        if not chunk:
            raise ConnectionError("eof while forwarding request body")
        self.buf += chunk

    def forward_exactly(self, dst, count):
        while count > 0:
            if not self.buf:
                self._fill()
            take = min(count, len(self.buf))
            dst.sendall(bytes(self.buf[:take]))
            del self.buf[:take]
            count -= take

    def read_line(self, limit=8192):
        while True:
            idx = self.buf.find(b"\r\n")
            if idx >= 0:
                line = bytes(self.buf[:idx])
                del self.buf[:idx + 2]
                return line
            if len(self.buf) > limit:
                raise ConnectionError("line too long")
            self._fill()


def _header_values(lines, name):
    prefix = name.lower() + ":"
    return [line.split(":", 1)[1].strip() for line in lines[1:]
            if line.lower().startswith(prefix)]


def _forward_plain_body(client, server, lines, rest):
    """按 Content-Length / chunked 封框转发一个明文 HTTP 请求体。

    封框不明确（未知 Transfer-Encoding、TE 与 CL 同现、CL 不一致/非法）
    返回 False 拒绝转发，防请求走私让上游把第二请求当新请求处理。
    """
    reader = _BufferedReader(client, rest)
    encodings = [v.lower() for v in _header_values(lines, "transfer-encoding")]
    lengths = _header_values(lines, "content-length")
    if encodings:
        tokens = [t.strip() for v in encodings for t in v.split(",")]
        if tokens != ["chunked"] or lengths:
            return False
        while True:
            size_line = reader.read_line()
            server.sendall(size_line + b"\r\n")
            try:
                size = int(size_line.split(b";", 1)[0].strip(), 16)
            except ValueError:
                return False
            if size < 0:
                return False
            if size == 0:
                # trailer 行原样转发到空行，数量封顶防无限 trailer。
                for _ in range(100):
                    trailer = reader.read_line()
                    server.sendall(trailer + b"\r\n")
                    if not trailer:
                        return True
                return False
            reader.forward_exactly(server, size)
            crlf = reader.read_line()
            if crlf:
                return False
            server.sendall(b"\r\n")
    if lengths:
        if len(set(lengths)) != 1 or not lengths[0].isdigit():
            return False
        reader.forward_exactly(server, int(lengths[0]))
    # 无体请求：rest 里的流水线字节不转发（第二请求必须新开连接重新校验）。
    return True


def _relay_one_way(src, dst):
    """只把上游响应转发回客户端：明文请求已封框转发完毕，客户端后续
    字节（keep-alive 第二请求）绝不进上游连接。"""
    try:
        while True:
            readable, _, _ = select.select([src], [], [], TUNNEL_IDLE_TIMEOUT)
            if not readable:
                return
            data = src.recv(65536)
            if not data:
                return
            dst.sendall(data)
    except OSError:
        pass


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
        method_token = parts[0] if parts else ""
        method = method_token.upper()
        target = parts[1] if len(parts) > 1 else ""
        # CONNECT 必须大写原样：小写形态上游可能按普通方法处理、与本地
        # 校验口径不一致。方法 token 本身也须合法。
        if not re.fullmatch(r"[!#$%&'*+\-.^_`|~0-9A-Za-z]+", method_token) \
                or (method == "CONNECT" and method_token != "CONNECT") \
                or len(parts) != 3 or not parts[2].startswith("HTTP/"):
            client.sendall(b"HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\n\r\n")
            return
        if not target_allowed(method, target):
            client.sendall(b"HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\n\r\n")
            return
        if UPSTREAM is None:
            client.sendall(b"HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n")
            return
        host, port, auth = UPSTREAM
        server = socket.create_connection((host, port), timeout=30)
        # Strip any Proxy-Authorization from the client, add upstream auth.
        # 明文请求额外剥 hop-by-hop 头并要求上游关连接：一连接只处理一个
        # 已校验请求，keep-alive 第二请求不给绕过 target_allowed 的机会；
        # Expect 剥掉防 100-continue 与封框转发互相等待。
        drop_prefixes = ["proxy-authorization:", "proxy-connection:"]
        if method != "CONNECT":
            drop_prefixes += ["connection:", "keep-alive:", "expect:",
                              "te:", "trailer:", "upgrade:"]
        kept = [lines[0]] + [
            line for line in lines[1:]
            if not any(line.lower().startswith(prefix) for prefix in drop_prefixes)
        ]
        if auth:
            kept.append(f"Proxy-Authorization: Basic {auth}")
        server.settimeout(HEAD_READ_TIMEOUT)
        client.settimeout(HEAD_READ_TIMEOUT)
        if method == "CONNECT":
            kept.append("Proxy-Connection: keep-alive")
            server.sendall(("\r\n".join(kept) + "\r\n\r\n").encode("iso-8859-1") + rest)
            # Forward upstream response head to client, then tunnel raw bytes.
            got = read_head(server)
            if got is None:
                return
            head2, rest2 = got
            client.sendall(head2 + b"\r\n\r\n")
            if rest2:
                client.sendall(rest2)
            if b" 200" not in head2.split(b"\r\n", 1)[0]:
                return
            client.settimeout(None)
            server.settimeout(None)
            relay(client, server)
            return
        kept.append("Proxy-Connection: close")
        kept.append("Connection: close")
        server.sendall(("\r\n".join(kept) + "\r\n\r\n").encode("iso-8859-1"))
        if not _forward_plain_body(client, server, lines, rest):
            return
        # 请求已完整转发：半关上游写端，明示无第二请求；只回传响应。
        try:
            server.shutdown(socket.SHUT_WR)
        except OSError:
            pass
        _relay_one_way(server, client)
    except (OSError, ConnectionError):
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


def parse_port(args):
    """解析可选端口参数：缺省 18080；多余参数/非数字/越界返回 None。

    此前 int(sys.argv[1]) 对异常端口直接抛 ValueError traceback，
    调用方（preview 脚本）只看到堆栈看不到用法。
    """
    if not args:
        return 18080
    if len(args) != 1 or not args[0].isdigit():
        return None
    port = int(args[0])
    return port if 0 <= port <= 65535 else None


def main():
    port = parse_port(sys.argv[1:])
    if port is None:
        print("usage: android-cli-proxy-relay.py [port]  "
              "(port: integer 0-65535, default 18080)", file=sys.stderr)
        return 2
    if UPSTREAM is None:
        print("no https_proxy upstream configured", file=sys.stderr)
        return 2
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    try:
        srv.bind(("127.0.0.1", port))
        srv.listen(MAX_CONNECTIONS)
    except OSError as exc:
        print(f"cannot listen on 127.0.0.1:{port}: {exc.strerror or exc}",
              file=sys.stderr)
        srv.close()
        return 2
    print(f"proxy relay listening on 127.0.0.1:{srv.getsockname()[1]}",
          flush=True)
    while True:
        client, _ = srv.accept()
        threading.Thread(target=handle_bounded, args=(client,), daemon=True).start()


if __name__ == "__main__":
    raise SystemExit(main())
