#!/usr/bin/env python3
"""Unit tests for android-cli-proxy-relay target restrictions and bounds."""
import importlib.util
import os
import pathlib
import socket
import threading
import time
import unittest

os.environ.setdefault("https_proxy", "http://user:pass@proxy.example:8080")
_spec = importlib.util.spec_from_file_location(
    "relay", pathlib.Path(__file__).with_name("android-cli-proxy-relay.py")
)
relay = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(relay)


class TargetAllowedTest(unittest.TestCase):
    def test_connect_public_443_allowed(self):
        self.assertTrue(relay.target_allowed("CONNECT", "dl.google.com:443"))
        self.assertTrue(relay.target_allowed("CONNECT", "8.8.8.8:443"))

    def test_connect_private_and_localhost_refused(self):
        self.assertFalse(relay.target_allowed("CONNECT", "127.0.0.1:443"))
        self.assertFalse(relay.target_allowed("CONNECT", "192.168.1.1:443"))
        self.assertFalse(relay.target_allowed("CONNECT", "10.0.0.1:80"))
        self.assertFalse(relay.target_allowed("CONNECT", "localhost:443"))
        self.assertFalse(relay.target_allowed("CONNECT", "nas.local:443"))
        self.assertFalse(relay.target_allowed("CONNECT", "[::1]:443"))

    def test_nonstandard_ports_refused(self):
        self.assertFalse(relay.target_allowed("CONNECT", "example.com:22"))
        self.assertFalse(relay.target_allowed("CONNECT", "example.com:8080"))
        self.assertFalse(relay.target_allowed("CONNECT", "example.com"))

    def test_absolute_uri_http(self):
        self.assertTrue(relay.target_allowed("GET", "http://example.com/a"))
        self.assertFalse(relay.target_allowed("GET", "http://127.0.0.1/admin"))
        self.assertFalse(relay.target_allowed("GET", "file:///etc/passwd"))

    def test_nonstandard_ip_forms_refused(self):
        # inet_aton 简写/十六进制/八进制/单整数形态同样是回环或私网。
        for target in ("127.1:443", "127.0.1:443", "0x7f000001:443",
                       "0x7f.1:443", "0177.0.0.1:443", "2130706433:443",
                       "10.1:80", "192.168.257:80", "0:443", "127.0.0.1.:443",
                       "[::ffff:127.0.0.1]:443", "[0:0:0:0:0:ffff:7f00:1]:443"):
            self.assertFalse(relay.target_allowed("CONNECT", target), target)
        self.assertFalse(relay.target_allowed("GET", "http://127.1/admin"))
        self.assertFalse(relay.target_allowed("GET", "http://0x7f000001/admin"))
        # 公网非标准形态仍放行，越界数字形态拒绝不当 DNS 名。
        self.assertTrue(relay.target_allowed("CONNECT", "8.8.2056:443"))
        self.assertFalse(relay.target_allowed("CONNECT", "999.1.1.1:443"))
        self.assertFalse(relay.target_allowed("CONNECT", "4294967296:443"))

    def test_userinfo_and_localhost_variants_refused(self):
        self.assertFalse(relay.target_allowed("CONNECT", "example.com@127.0.0.1:443"))
        self.assertFalse(relay.target_allowed("CONNECT", "user@example.com:443"))
        self.assertFalse(relay.target_allowed("GET", "http://example.com@127.0.0.1/"))
        self.assertFalse(relay.target_allowed("CONNECT", "localhost.:443"))
        self.assertFalse(relay.target_allowed("CONNECT", "foo.localhost:443"))
        self.assertFalse(relay.target_allowed("CONNECT", "example.com:443/path"))
        self.assertFalse(relay.target_allowed("GET", "http://example.com:99999/"))


class PlainHttpSingleRequestTest(unittest.TestCase):
    """明文 HTTP 一连接一请求：流水线/keep-alive 第二请求不转发。"""

    def _run_relay(self, client_bytes, upstream_response=b"HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok"):
        received = []
        listener = socket.socket()
        listener.bind(("127.0.0.1", 0))
        listener.listen(1)
        upstream_port = listener.getsockname()[1]

        def upstream():
            conn, _ = listener.accept()
            conn.settimeout(5)
            data = b""
            try:
                while b"\r\n\r\n" not in data:
                    chunk = conn.recv(4096)
                    if not chunk:
                        break
                    data += chunk
                # 继续读到 EOF（relay 半关写端）：流水线第二请求若被转发会出现在这里。
                conn.settimeout(2)
                while True:
                    chunk = conn.recv(4096)
                    if not chunk:
                        break
                    data += chunk
            except OSError:
                pass
            received.append(data)
            try:
                conn.sendall(upstream_response)
            except OSError:
                pass
            conn.close()
            listener.close()

        thread = threading.Thread(target=upstream, daemon=True)
        thread.start()
        old_upstream = relay.UPSTREAM
        relay.UPSTREAM = ("127.0.0.1", upstream_port, None)
        client, peer = socket.socketpair()
        try:
            peer.settimeout(5)
            peer.sendall(client_bytes)
            handler = threading.Thread(target=relay.handle, args=(client,), daemon=True)
            handler.start()
            response = b""
            try:
                while True:
                    chunk = peer.recv(4096)
                    if not chunk:
                        break
                    response += chunk
            except OSError:
                pass
            handler.join(timeout=5)
            thread.join(timeout=5)
            return received[0] if received else b"", response
        finally:
            relay.UPSTREAM = old_upstream
            peer.close()


    def test_pipelined_second_request_not_forwarded(self):
        sent, response = self._run_relay(
            b"GET http://example.com/a HTTP/1.1\r\nHost: example.com\r\n"
            b"Proxy-Connection: keep-alive\r\n\r\n"
            b"GET http://127.0.0.1/admin HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n"
        )
        self.assertIn(b"example.com/a", sent)
        self.assertNotIn(b"127.0.0.1", sent)
        self.assertIn(b"Proxy-Connection: close", sent)
        self.assertIn(b"200 OK", response)

    def test_chunked_body_forwarded_exactly(self):
        sent, response = self._run_relay(
            b"POST http://example.com/up HTTP/1.1\r\nHost: example.com\r\n"
            b"Transfer-Encoding: chunked\r\n\r\n"
            b"3\r\nabc\r\n0\r\n\r\n"
            b"GET http://127.0.0.1/admin HTTP/1.1\r\n\r\n"
        )
        self.assertIn(b"3\r\nabc\r\n0\r\n\r\n", sent)
        self.assertNotIn(b"127.0.0.1", sent)
        self.assertIn(b"200 OK", response)

    def test_content_length_body_then_pipelined_dropped(self):
        sent, _ = self._run_relay(
            b"POST http://example.com/up HTTP/1.1\r\nHost: example.com\r\n"
            b"Content-Length: 4\r\n\r\ndata"
            b"GET http://10.0.0.1/ HTTP/1.1\r\n\r\n"
        )
        self.assertTrue(sent.endswith(b"data"), sent)
        self.assertNotIn(b"10.0.0.1", sent)


class ReadHeadTest(unittest.TestCase):
    def test_read_head_timeout(self):
        a, b = socket.socketpair()
        old = relay.HEAD_READ_TIMEOUT
        relay.HEAD_READ_TIMEOUT = 0.2
        try:
            start = time.monotonic()
            self.assertIsNone(relay.read_head(a))
            self.assertLess(time.monotonic() - start, 2)
        finally:
            relay.HEAD_READ_TIMEOUT = old
            a.close()
            b.close()

    def test_connection_cap_rejects_excess(self):
        acquired = [relay._slots.acquire(blocking=False)
                    for _ in range(relay.MAX_CONNECTIONS)]
        self.assertTrue(all(acquired))
        a, b = socket.socketpair()
        try:
            thread = threading.Thread(target=relay.handle_bounded, args=(a,))
            thread.start()
            b.settimeout(2)
            self.assertIn(b"503", b.recv(1024))
            thread.join(timeout=2)
        finally:
            b.close()
            for _ in acquired:
                relay._slots.release()


class ParsePortTest(unittest.TestCase):
    """异常端口友好报错：parse_port 返回 None 而不是抛 traceback。"""

    def test_default_and_valid_ports(self):
        self.assertEqual(relay.parse_port([]), 18080)
        self.assertEqual(relay.parse_port(["18081"]), 18081)
        self.assertEqual(relay.parse_port(["0"]), 0)
        self.assertEqual(relay.parse_port(["65535"]), 65535)

    def test_invalid_ports_rejected_without_raising(self):
        for args in (["abc"], ["-1"], ["65536"], ["99999"], ["1.5"],
                     [""], ["18080", "extra"]):
            self.assertIsNone(relay.parse_port(args), args)

    def test_invalid_upstream_port_is_unconfigured_not_traceback(self):
        old = os.environ.get("https_proxy")
        try:
            os.environ["https_proxy"] = "http://proxy.example:99999"
            self.assertIsNone(relay.upstream())
            os.environ["https_proxy"] = "http://proxy.example:notaport"
            self.assertIsNone(relay.upstream())
        finally:
            if old is None:
                os.environ.pop("https_proxy", None)
            else:
                os.environ["https_proxy"] = old


if __name__ == "__main__":
    unittest.main()
