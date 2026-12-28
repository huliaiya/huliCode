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


if __name__ == "__main__":
    unittest.main()
