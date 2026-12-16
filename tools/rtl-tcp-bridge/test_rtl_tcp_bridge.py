"""Tests for rtl_tcp_bridge. Run from the repository root:

    python3 -m unittest discover -s tools/rtl-tcp-bridge -v

Everything runs on 127.0.0.1 against a fake rtl_tcp server started by the test.
"""

import asyncio
import base64
import os
import shutil
import ssl
import struct
import subprocess
import tempfile
import unittest
from unittest import mock

import rtl_tcp_bridge as rb

ORIGIN = "https://example.github.io"
HEADER = b"RTL0" + struct.pack("!II", 5, 29)


class FakeRtlTcp:
    """Sends the RTL0 header and then whatever a test queues; keeps every byte it receives."""

    def __init__(self, stream=b""):
        self.stream = stream
        self.received = bytearray()
        self.connections = 0
        self.closed = asyncio.Event()
        self.writer = None

    async def start(self):
        self.server = await asyncio.start_server(self.handle, "127.0.0.1", 0)
        self.port = self.server.sockets[0].getsockname()[1]

    async def handle(self, reader, writer):
        self.connections += 1
        self.writer = writer
        writer.write(HEADER + self.stream)
        await writer.drain()
        try:
            while True:
                data = await reader.read(65536)
                if not data:
                    break
                self.received += data
        except ConnectionError:
            pass
        finally:
            writer.close()
            self.closed.set()

    async def stop(self):
        self.server.close()
        await self.server.wait_closed()


def frame(opcode, payload=b"", fin=True, mask=True):
    """A client frame, masked unless told otherwise."""
    b0 = (0x80 if fin else 0) | opcode
    n = len(payload)
    m = 0x80 if mask else 0
    if n < 126:
        head = struct.pack("!BB", b0, m | n)
    elif n < 1 << 16:
        head = struct.pack("!BBH", b0, m | 126, n)
    else:
        head = struct.pack("!BBQ", b0, m | 127, n)
    if not mask:
        return head + payload
    key = os.urandom(4)
    return head + key + rb.unmask(payload, key)


class Client:
    def __init__(self, reader, writer, status, head):
        self.r, self.w, self.status, self.head = reader, writer, status, head

    async def send(self, data):
        self.w.write(data)
        await self.w.drain()

    async def recv(self, timeout=5):
        """One server frame as (opcode, payload). Server frames must not be masked."""
        b0, b1 = await asyncio.wait_for(self.r.readexactly(2), timeout)
        assert b0 & 0x80, "server frames are final"
        assert not b1 & 0x80, "server frames are not masked"
        n = b1 & 0x7F
        if n == 126:
            (n,) = struct.unpack("!H", await self.r.readexactly(2))
        elif n == 127:
            (n,) = struct.unpack("!Q", await self.r.readexactly(8))
        return b0 & 0x0F, await asyncio.wait_for(self.r.readexactly(n), timeout)

    async def recv_close(self):
        while True:
            op, payload = await self.recv()
            if op == rb.OP_CLOSE:
                code = struct.unpack("!H", payload[:2])[0]
                return code, payload[2:].decode()

    async def recv_bytes(self, n):
        got = bytearray()
        while len(got) < n:
            op, payload = await self.recv()
            assert op == rb.OP_BINARY, op
            got += payload
        return bytes(got)

    def close(self):
        self.w.close()


async def connect(port, origin=ORIGIN, path="/", ssl_ctx=None):
    r, w = await asyncio.open_connection("127.0.0.1", port, ssl=ssl_ctx, server_hostname="localhost" if ssl_ctx else None)
    key = base64.b64encode(os.urandom(16)).decode()
    req = (
        f"GET {path} HTTP/1.1\r\nHost: localhost\r\nUpgrade: websocket\r\nConnection: keep-alive, Upgrade\r\n"
        f"Sec-WebSocket-Key: {key}\r\nSec-WebSocket-Version: 13\r\n"
        + (f"Origin: {origin}\r\n" if origin is not None else "")
        + "\r\n"
    )
    w.write(req.encode())
    await w.drain()
    head = await asyncio.wait_for(r.readuntil(b"\r\n\r\n"), 5)
    status = int(head.split(b" ")[1])
    if status == 101:
        assert rb.accept_key(key).encode() in head
    return Client(r, w, status, head)


class BridgeTest(unittest.IsolatedAsyncioTestCase):
    token = None
    stream = b""

    async def asyncSetUp(self):
        self.up = FakeRtlTcp(self.stream)
        await self.up.start()
        self.bridge = rb.Bridge(("127.0.0.1", self.up.port), [ORIGIN + "/"], self.token, 4096)
        self.server = await asyncio.start_server(self.bridge.handle, "127.0.0.1", 0, limit=rb.MAX_REQUEST)
        self.port = self.server.sockets[0].getsockname()[1]
        self.clients = []

    async def asyncTearDown(self):
        for c in self.clients:
            c.close()
        self.server.close()
        await self.server.wait_closed()
        await self.up.stop()

    async def open(self, **kw):
        c = await connect(self.port, **kw)
        self.clients.append(c)
        return c


class AccessTest(BridgeTest):
    async def test_origin_refused(self):
        c = await self.open(origin="https://evil.example.com")
        self.assertEqual(c.status, 403)
        await asyncio.sleep(0.1)
        self.assertEqual(self.up.connections, 0)

    async def test_no_origin_refused(self):
        c = await self.open(origin=None)
        self.assertEqual(c.status, 403)
        await asyncio.sleep(0.1)
        self.assertEqual(self.up.connections, 0)

    async def test_origin_match_ignores_case_and_trailing_slash(self):
        c = await self.open(origin="HTTPS://Example.GitHub.io")
        self.assertEqual(c.status, 101)

    async def test_plain_http_refused(self):
        r, w = await asyncio.open_connection("127.0.0.1", self.port)
        w.write(f"GET / HTTP/1.1\r\nHost: localhost\r\nOrigin: {ORIGIN}\r\n\r\n".encode())
        head = await asyncio.wait_for(r.readuntil(b"\r\n\r\n"), 5)
        w.close()
        self.assertIn(b" 400 ", head)

    async def test_second_client_refused(self):
        a = await self.open()
        self.assertEqual((await a.recv_bytes(12))[:4], b"RTL0")
        b = await self.open()
        self.assertEqual(b.status, 101)
        self.assertEqual(await b.recv_close(), (1013, "another client is using the radio"))
        self.assertEqual(self.up.connections, 1)
        # the first keeps working
        await a.send(frame(rb.OP_BINARY, b"\x01\x00\x00\x00\x07"))
        await asyncio.sleep(0.1)
        self.assertEqual(bytes(self.up.received), b"\x01\x00\x00\x00\x07")

    async def test_slot_frees_when_client_leaves(self):
        a = await self.open()
        await a.recv_bytes(12)
        await a.send(frame(rb.OP_CLOSE, struct.pack("!H", 1000)))
        self.assertEqual((await a.recv_close())[0], 1000)
        await asyncio.wait_for(self.up.closed.wait(), 5)
        b = await self.open()
        self.assertEqual((await b.recv_bytes(12))[:4], b"RTL0")
        self.assertEqual(self.up.connections, 2)


class TokenTest(BridgeTest):
    token = "s3cret-token"

    async def test_token_in_query_accepted(self):
        c = await self.open(path="/rtl?token=s3cret-token")
        self.assertEqual(await c.recv_bytes(12), HEADER)

    async def test_token_in_query_refused(self):
        c = await self.open(path="/rtl?token=wrong")
        self.assertEqual(await c.recv_close(), (1008, "token refused"))
        self.assertEqual(self.up.connections, 0)

    async def test_token_in_first_text_frame_accepted(self):
        c = await self.open()
        await c.send(frame(rb.OP_TEXT, b"s3cret-token"))
        self.assertEqual(await c.recv_bytes(12), HEADER)

    async def test_token_in_first_text_frame_refused(self):
        c = await self.open()
        await c.send(frame(rb.OP_TEXT, b"s3cret-tokeX"))
        self.assertEqual(await c.recv_close(), (1008, "token refused"))
        self.assertEqual(self.up.connections, 0)

    async def test_binary_before_token_refused(self):
        c = await self.open()
        await c.send(frame(rb.OP_BINARY, b"\x01\x00\x00\x00\x07"))
        self.assertEqual(await c.recv_close(), (1008, "token required"))
        self.assertEqual(self.up.connections, 0)

    async def test_no_token_times_out(self):
        with mock.patch.object(rb, "TOKEN_TIMEOUT", 0.2):
            c = await self.open()
            self.assertEqual(await c.recv_close(), (1008, "token required"))
        self.assertEqual(self.up.connections, 0)


class RelayTest(BridgeTest):
    stream = bytes(range(256)) * 400 + b"\x7f\x80\x81"

    async def test_relay_both_ways_split_at_odd_sizes(self):
        c = await self.open()
        want = HEADER + self.stream
        self.assertEqual(await c.recv_bytes(len(want)), want)
        cmds = b"".join(bytes([op]) + struct.pack("!I", v) for op, v in [(1, 433_920_000), (2, 2_400_000), (4, 300), (5, 0xFFFFFFFE)])
        # one message per command, each written to the socket a few bytes at a time
        wire = b"".join(frame(rb.OP_BINARY, cmds[i:i + 5]) for i in range(0, len(cmds), 5))
        for i in range(0, len(wire), 3):
            await c.send(wire[i:i + 3])
        # and a fragmented message: 7 + 1 + 2 bytes in three frames, with a ping between them
        more = b"\x03\x00\x00\x00\x01\x04\x00\x00\x01\xf0"
        await c.send(frame(rb.OP_BINARY, more[:7], fin=False))
        await c.send(frame(rb.OP_CONT, more[7:8], fin=False))
        await c.send(frame(rb.OP_PING, b"mid"))
        self.assertEqual(await c.recv(), (rb.OP_PONG, b"mid"))
        await c.send(frame(rb.OP_CONT, more[8:], fin=True))
        await asyncio.sleep(0.2)
        self.assertEqual(bytes(self.up.received), cmds + more)

    async def test_large_server_frames_use_long_lengths(self):
        self.assertEqual(rb.encode_frame(2, b"x" * 70000)[:2], b"\x82\x7f")
        self.assertEqual(rb.encode_frame(2, b"x" * 300)[:4], b"\x82\x7e\x01\x2c")
        self.assertEqual(rb.encode_frame(2, b"x" * 5)[:2], b"\x82\x05")

    async def test_unmasked_frame_refused(self):
        c = await self.open()
        await c.recv_bytes(12)
        await c.send(frame(rb.OP_BINARY, b"\x01\x00\x00\x00\x07", mask=False))
        self.assertEqual(await c.recv_close(), (1002, "client frames must be masked"))
        await asyncio.wait_for(self.up.closed.wait(), 5)
        self.assertEqual(bytes(self.up.received), b"")

    async def test_masking_is_undone(self):
        self.assertEqual(rb.unmask(rb.unmask(b"hello world", b"\x01\x02\x03\x04"), b"\x01\x02\x03\x04"), b"hello world")
        self.assertEqual(rb.unmask(b"\x00\x00\x00\x00\x00", b"\xaa\xbb\xcc\xdd"), b"\xaa\xbb\xcc\xdd\xaa")

    async def test_ping_pong(self):
        c = await self.open()
        await c.recv_bytes(12)
        await c.send(frame(rb.OP_PING, b"hello"))
        op, payload = await c.recv()
        while op == rb.OP_BINARY:
            op, payload = await c.recv()
        self.assertEqual((op, payload), (rb.OP_PONG, b"hello"))

    async def test_close_closes_upstream(self):
        c = await self.open()
        await c.recv_bytes(12)
        await c.send(frame(rb.OP_CLOSE, struct.pack("!H", 1000) + b"bye"))
        self.assertEqual((await c.recv_close())[0], 1000)
        await asyncio.wait_for(self.up.closed.wait(), 5)

    async def test_client_vanishing_closes_upstream(self):
        c = await self.open()
        await c.recv_bytes(12)
        c.w.transport.abort()
        await asyncio.wait_for(self.up.closed.wait(), 5)

    async def test_oversize_frame_refused(self):
        c = await self.open()
        await c.recv_bytes(12)
        await c.send(frame(rb.OP_BINARY, bytes(5000)))
        self.assertEqual(await c.recv_close(), (1009, "frame too big"))
        await asyncio.wait_for(self.up.closed.wait(), 5)
        self.assertEqual(bytes(self.up.received), b"")

    async def test_oversize_fragmented_message_refused(self):
        c = await self.open()
        await c.recv_bytes(12)
        for _ in range(3):
            await c.send(frame(rb.OP_BINARY if _ == 0 else rb.OP_CONT, bytes(2000), fin=False))
        self.assertEqual(await c.recv_close(), (1009, "message too big"))

class HandshakeTest(unittest.TestCase):
    def test_accept_key_matches_rfc_6455_example(self):
        self.assertEqual(rb.accept_key("dGhlIHNhbXBsZSBub25jZQ=="), "s3pPLMBiTxaQ9kYGzzhZRbK+xOo=")


class ConfigTest(unittest.TestCase):
    def test_non_loopback_without_tls_refused(self):
        with self.assertRaises(SystemExit), mock.patch("sys.stderr"):
            rb.load_config(["--listen", "0.0.0.0:8443", "--allow-origin", ORIGIN])
        with self.assertRaises(SystemExit), mock.patch("sys.stderr"):
            rb.load_config(["--listen", "192.0.2.10:8443", "--allow-origin", ORIGIN])

    def test_non_loopback_with_tls_allowed(self):
        a = rb.load_config(["--listen", "0.0.0.0:8443", "--allow-origin", ORIGIN, "--cert", "c.pem", "--key", "k.pem"])
        self.assertEqual(a.listen, ("0.0.0.0", 8443))

    def test_defaults(self):
        a = rb.load_config(["--allow-origin", ORIGIN])
        self.assertEqual(a.listen, ("127.0.0.1", 8765))
        self.assertEqual(a.upstream, ("127.0.0.1", 1234))
        self.assertIsNone(a.token)

    def test_origin_required(self):
        with self.assertRaises(SystemExit), mock.patch("sys.stderr"):
            rb.load_config([])

    def test_empty_token_file_refused(self):
        with tempfile.NamedTemporaryFile("w", suffix=".txt") as f:
            f.write("  \n")
            f.flush()
            with self.assertRaises(SystemExit), mock.patch("sys.stderr"):
                rb.load_config(["--allow-origin", ORIGIN, "--token-file", f.name])


@unittest.skipUnless(shutil.which("openssl"), "openssl is needed to make a test certificate")
class TlsTest(unittest.IsolatedAsyncioTestCase):
    @classmethod
    def setUpClass(cls):
        cls.dir = tempfile.TemporaryDirectory()
        cls.cert, cls.key = os.path.join(cls.dir.name, "cert.pem"), os.path.join(cls.dir.name, "key.pem")
        subprocess.run(
            ["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1", "-subj", "/CN=localhost",
             "-addext", "subjectAltName=DNS:localhost", "-keyout", cls.key, "-out", cls.cert],
            check=True, capture_output=True,
        )

    @classmethod
    def tearDownClass(cls):
        cls.dir.cleanup()

    async def test_relay_over_tls(self):
        up = FakeRtlTcp(b"\x80" * 100)
        await up.start()
        a = rb.load_config(["--listen", "127.0.0.1:0", "--upstream", f"127.0.0.1:{up.port}", "--allow-origin", ORIGIN,
                            "--cert", self.cert, "--key", self.key])
        _, server = await rb.start(a)
        port = server.sockets[0].getsockname()[1]
        ctx = ssl.create_default_context(cafile=self.cert)
        c = await connect(port, ssl_ctx=ctx)
        self.assertEqual(c.status, 101)
        self.assertEqual(await c.recv_bytes(112), HEADER + b"\x80" * 100)
        await c.send(frame(rb.OP_BINARY, b"\x01\x00\x00\x00\x07"))
        await asyncio.sleep(0.2)
        self.assertEqual(bytes(up.received), b"\x01\x00\x00\x00\x07")
        c.close()
        server.close()
        await server.wait_closed()
        await up.stop()


if __name__ == "__main__":
    unittest.main()
