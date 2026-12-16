#!/usr/bin/env python3
"""Relay one rtl_tcp server to a web browser over a secure WebSocket.

A browser cannot open a plain TCP socket, so the web app reaches rtl_tcp through
this bridge. It accepts WebSocket connections (RFC 6455) and relays bytes both
ways, unchanged, to ONE rtl_tcp server fixed by --upstream. The client cannot
choose where the bridge connects.

Python 3.8 or later, standard library only. See README.md for setup.
"""

import argparse
import asyncio
import base64
import hashlib
import hmac
import ipaddress
import logging
import signal
import ssl
import struct
import sys
import time
from urllib.parse import parse_qs, urlsplit

GUID = b"258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
OP_CONT, OP_TEXT, OP_BINARY, OP_CLOSE, OP_PING, OP_PONG = 0x0, 0x1, 0x2, 0x8, 0x9, 0xA

MAX_REQUEST = 8192
HANDSHAKE_TIMEOUT = 10.0
TOKEN_TIMEOUT = 10.0
UPSTREAM_TIMEOUT = 5.0
CLOSE_WAIT = 2.0
READ_CHUNK = 65536
# Bytes queued toward a slow browser before the bridge stops reading from rtl_tcp.
WRITE_HIGH = 1 << 20

log = logging.getLogger("rtl-tcp-bridge")


class ProtocolError(Exception):
    """The client broke RFC 6455. Carries the close code to send."""

    def __init__(self, code, reason):
        super().__init__(reason)
        self.code = code
        self.reason = reason


def parse_hostport(text, default_host):
    """'host:port', ':port' or '[v6]:port' to (host, port)."""
    host, sep, port = text.rpartition(":")
    if not sep:
        raise ValueError(f"expected host:port, got {text!r}")
    host = host.strip("[]") or default_host
    port = int(port)
    if not 0 <= port <= 65535:
        raise ValueError(f"port out of range in {text!r}")
    return host, port


def is_loopback(host):
    if host == "localhost":
        return True
    try:
        return ipaddress.ip_address(host).is_loopback
    except ValueError:
        return False


def norm_origin(origin):
    return origin.strip().rstrip("/").lower()


def accept_key(key):
    return base64.b64encode(hashlib.sha1(key.encode("ascii") + GUID).digest()).decode("ascii")


def encode_frame(opcode, payload=b""):
    """A server frame: final, unmasked."""
    n = len(payload)
    if n < 126:
        head = struct.pack("!BB", 0x80 | opcode, n)
    elif n < 1 << 16:
        head = struct.pack("!BBH", 0x80 | opcode, 126, n)
    else:
        head = struct.pack("!BBQ", 0x80 | opcode, 127, n)
    return head + payload


def close_payload(code, reason=""):
    return struct.pack("!H", code) + reason.encode("utf-8")[:123]


def unmask(payload, key):
    if not payload:
        return payload
    n = len(payload)
    mask = (key * (n // 4 + 1))[:n]
    return (int.from_bytes(payload, "big") ^ int.from_bytes(mask, "big")).to_bytes(n, "big")


async def read_frame(reader, max_frame):
    """One client frame as (fin, opcode, payload). Enforces masking and the size limit."""
    b0, b1 = await reader.readexactly(2)
    fin, rsv, opcode = b0 & 0x80, b0 & 0x70, b0 & 0x0F
    masked, n = b1 & 0x80, b1 & 0x7F
    if rsv:
        raise ProtocolError(1002, "reserved bits set")
    if not masked:
        raise ProtocolError(1002, "client frames must be masked")
    if opcode >= 0x8:
        if not fin or n > 125:
            raise ProtocolError(1002, "bad control frame")
        if opcode not in (OP_CLOSE, OP_PING, OP_PONG):
            raise ProtocolError(1002, "unknown opcode")
    elif opcode not in (OP_CONT, OP_TEXT, OP_BINARY):
        raise ProtocolError(1002, "unknown opcode")
    if n == 126:
        (n,) = struct.unpack("!H", await reader.readexactly(2))
    elif n == 127:
        (n,) = struct.unpack("!Q", await reader.readexactly(8))
        if n >> 63:
            raise ProtocolError(1002, "bad length")
    if n > max_frame:
        raise ProtocolError(1009, "frame too big")
    key = await reader.readexactly(4)
    payload = unmask(await reader.readexactly(n), key)
    return bool(fin), opcode, payload


class Conn:
    """One accepted client: its stream, counters and how it ended."""

    def __init__(self, reader, writer):
        self.reader = reader
        self.writer = writer
        peer = writer.get_extra_info("peername") or ("?", 0)
        self.peer = f"{peer[0]}:{peer[1]}"
        self.origin = "-"
        self.up = 0
        self.down = 0
        self.result = "closed"
        self.start = time.monotonic()
        self.closing = False

    async def send(self, opcode, payload=b""):
        self.writer.write(encode_frame(opcode, payload))
        await self.writer.drain()

    async def close(self, code, reason=""):
        """Start the closing handshake, then give the client a moment to answer."""
        if self.closing:
            return
        self.closing = True
        try:
            await self.send(OP_CLOSE, close_payload(code, reason))
        except (ConnectionError, OSError):
            return
        try:
            deadline = time.monotonic() + CLOSE_WAIT
            while time.monotonic() < deadline:
                _, op, _ = await asyncio.wait_for(read_frame(self.reader, 125 + 4096), deadline - time.monotonic())
                if op == OP_CLOSE:
                    break
        except (asyncio.TimeoutError, asyncio.IncompleteReadError, ProtocolError, ConnectionError, OSError):
            pass


class Bridge:
    def __init__(self, upstream, origins, token=None, max_frame=4096):
        self.upstream = upstream
        self.origins = {norm_origin(o) for o in origins}
        self.token = token.encode("utf-8") if token is not None else None
        self.max_frame = max_frame
        self.busy = False

    async def handle(self, reader, writer):
        c = Conn(reader, writer)
        try:
            await self.serve(c)
        except asyncio.CancelledError:
            c.result = "bridge stopped"
            raise
        except (asyncio.IncompleteReadError, ConnectionError, OSError, ssl.SSLError):
            if c.result == "closed":
                c.result = "client gone"
        finally:
            try:
                writer.close()
            except (ConnectionError, OSError, RuntimeError):
                pass
            log.info(
                "client=%s origin=%s result=%s to_server=%d to_client=%d seconds=%.1f",
                c.peer, c.origin, c.result, c.up, c.down, time.monotonic() - c.start,
            )

    async def serve(self, c):
        try:
            request = await asyncio.wait_for(c.reader.readuntil(b"\r\n\r\n"), HANDSHAKE_TIMEOUT)
        except asyncio.LimitOverrunError:
            c.result = "request too large"
            return await self.http_error(c, 431, "Request Header Fields Too Large")
        except asyncio.TimeoutError:
            c.result = "handshake timeout"
            return
        lines = request.decode("latin-1").split("\r\n")
        parts = lines[0].split(" ")
        headers = {}
        for line in lines[1:]:
            name, sep, value = line.partition(":")
            if sep:
                headers[name.strip().lower()] = value.strip()
        origin = headers.get("origin")
        c.origin = origin or "-"
        if len(parts) != 3 or parts[0] != "GET" or not parts[2].startswith("HTTP/1.1"):
            c.result = "not a WebSocket request"
            return await self.http_error(c, 400, "Bad Request")
        if origin is None or norm_origin(origin) not in self.origins:
            c.result = "origin refused"
            return await self.http_error(c, 403, "Forbidden")
        key = headers.get("sec-websocket-key", "")
        try:
            key_ok = len(base64.b64decode(key, validate=True)) == 16
        except ValueError:
            key_ok = False
        if (
            headers.get("upgrade", "").lower() != "websocket"
            or "upgrade" not in [t.strip() for t in headers.get("connection", "").lower().split(",")]
            or headers.get("sec-websocket-version") != "13"
            or not key_ok
        ):
            c.result = "not a WebSocket request"
            return await self.http_error(c, 400, "Bad Request")

        c.writer.write(
            (
                "HTTP/1.1 101 Switching Protocols\r\n"
                "Upgrade: websocket\r\n"
                "Connection: Upgrade\r\n"
                f"Sec-WebSocket-Accept: {accept_key(key)}\r\n\r\n"
            ).encode("ascii")
        )
        await c.writer.drain()

        if self.token is not None and not await self.check_token(c, parts[1]):
            return
        if self.busy:
            c.result = "busy"
            return await c.close(1013, "another client is using the radio")
        self.busy = True
        try:
            await self.relay(c)
        finally:
            self.busy = False

    async def http_error(self, c, status, text):
        body = f"{status} {text}\n".encode("ascii")
        c.writer.write(
            f"HTTP/1.1 {status} {text}\r\nContent-Type: text/plain\r\nContent-Length: {len(body)}\r\nConnection: close\r\n\r\n".encode("ascii")
            + body
        )
        try:
            await c.writer.drain()
        except (ConnectionError, OSError):
            pass

    async def check_token(self, c, target):
        """The token from ?token= in the URL, or else the first text frame. Compared in constant time."""
        given = parse_qs(urlsplit(target).query).get("token", [None])[0]
        if given is not None:
            got = given.encode("utf-8")
        else:
            try:
                while True:
                    fin, op, payload = await asyncio.wait_for(read_frame(c.reader, self.max_frame), TOKEN_TIMEOUT)
                    if op == OP_PING:
                        await c.send(OP_PONG, payload)
                        continue
                    break
            except asyncio.TimeoutError:
                c.result = "no token"
                await c.close(1008, "token required")
                return False
            except ProtocolError as e:
                c.result = f"protocol error: {e.reason}"
                await c.close(e.code, e.reason)
                return False
            if op != OP_TEXT or not fin:
                c.result = "no token"
                await c.close(1008, "token required")
                return False
            got = payload.strip()
        if not hmac.compare_digest(got, self.token):
            c.result = "token refused"
            await c.close(1008, "token refused")
            return False
        return True

    async def relay(self, c):
        try:
            up_r, up_w = await asyncio.wait_for(asyncio.open_connection(*self.upstream), UPSTREAM_TIMEOUT)
        except (asyncio.TimeoutError, OSError):
            c.result = "rtl_tcp not reachable"
            return await c.close(1011, "the rtl_tcp server is not reachable")
        transport = c.writer.transport
        if transport is not None:
            transport.set_write_buffer_limits(high=WRITE_HIGH)
        down = asyncio.ensure_future(self.to_client(c, up_r))
        up = asyncio.ensure_future(self.to_server(c, up_w))
        try:
            done, _ = await asyncio.wait({down, up}, return_when=asyncio.FIRST_COMPLETED)
        finally:
            for t in (down, up):
                t.cancel()
            await asyncio.gather(down, up, return_exceptions=True)
            up_w.close()
        end = next(iter(done)).result() if done and not next(iter(done)).cancelled() else None
        if end:
            code, reason, result = end
            c.result = result
            if code:
                await c.close(code, reason)

    async def to_client(self, c, up_r):
        """rtl_tcp to the browser. Waiting on drain() is the back-pressure: no read from rtl_tcp while the queue is full."""
        try:
            while True:
                data = await up_r.read(READ_CHUNK)
                if not data:
                    return 1011, "the rtl_tcp server closed the connection", "rtl_tcp closed"
                await c.send(OP_BINARY, data)
                c.down += len(data)
        except (ConnectionError, OSError, ssl.SSLError):
            return 0, "", "client gone"

    async def to_server(self, c, up_w):
        """The browser to rtl_tcp: binary messages relayed, fragments joined, pings answered."""
        message, msg_op = [], None
        try:
            while True:
                fin, op, payload = await read_frame(c.reader, self.max_frame)
                if op == OP_PING:
                    await c.send(OP_PONG, payload)
                    continue
                if op == OP_PONG:
                    continue
                if op == OP_CLOSE:
                    if len(payload) == 1:
                        raise ProtocolError(1002, "bad close frame")
                    code = struct.unpack("!H", payload[:2])[0] if len(payload) >= 2 else 1000
                    c.closing = True
                    try:
                        await c.send(OP_CLOSE, close_payload(code))
                    except (ConnectionError, OSError):
                        pass
                    return 0, "", "closed"
                if op == OP_CONT:
                    if msg_op is None:
                        raise ProtocolError(1002, "continuation without a message")
                elif msg_op is not None:
                    raise ProtocolError(1002, "new message inside a fragmented one")
                else:
                    msg_op = op
                message.append(payload)
                if sum(len(p) for p in message) > self.max_frame:
                    raise ProtocolError(1009, "message too big")
                if not fin:
                    continue
                data, op_done = b"".join(message), msg_op
                message, msg_op = [], None
                if op_done == OP_TEXT:
                    try:
                        data.decode("utf-8")
                    except UnicodeDecodeError:
                        raise ProtocolError(1007, "text is not UTF-8")
                    continue
                if data:
                    up_w.write(data)
                    await up_w.drain()
                    c.up += len(data)
        except ProtocolError as e:
            return e.code, e.reason, f"protocol error: {e.reason}"
        except (asyncio.IncompleteReadError, ConnectionError, OSError, ssl.SSLError):
            c.closing = True
            return 0, "", "client gone"


def build_parser():
    p = argparse.ArgumentParser(description="Relay one rtl_tcp server to a web browser over a secure WebSocket.")
    p.add_argument("--listen", default="127.0.0.1:8765", help="address and port to accept WebSockets on (default 127.0.0.1:8765)")
    p.add_argument("--upstream", default="127.0.0.1:1234", help="the rtl_tcp server to relay (default 127.0.0.1:1234)")
    p.add_argument("--cert", help="TLS certificate chain (PEM)")
    p.add_argument("--key", help="TLS private key (PEM)")
    p.add_argument("--allow-origin", action="append", default=[], metavar="ORIGIN",
                   help="the web app's origin, such as https://example.github.io (required, repeatable)")
    p.add_argument("--token-file", help="file holding a shared token the client must send")
    p.add_argument("--max-frame", type=int, default=4096, help="largest message accepted from a client, in bytes (default 4096)")
    return p


def load_config(argv):
    """Parsed and checked arguments. Raises SystemExit with a message on any problem."""
    p = build_parser()
    a = p.parse_args(argv)
    try:
        a.listen = parse_hostport(a.listen, "127.0.0.1")
        a.upstream = parse_hostport(a.upstream, "127.0.0.1")
    except ValueError as e:
        p.error(str(e))
    if not a.allow_origin:
        p.error("--allow-origin is required: the origin of the web app, such as https://example.github.io")
    if bool(a.cert) != bool(a.key):
        p.error("--cert and --key go together")
    if not a.cert and not is_loopback(a.listen[0]):
        p.error(f"refusing to listen on {a.listen[0]} without TLS: give --cert and --key, or listen on 127.0.0.1 behind a TLS proxy")
    if a.max_frame < 125:
        p.error("--max-frame must be at least 125")
    a.token = None
    if a.token_file:
        try:
            with open(a.token_file, encoding="utf-8") as f:
                a.token = f.read().strip()
        except OSError as e:
            p.error(f"cannot read --token-file: {e}")
        if not a.token:
            p.error("--token-file is empty")
    return a


def tls_context(cert, key):
    ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    ctx.load_cert_chain(cert, key)
    return ctx


async def start(a):
    bridge = Bridge(a.upstream, a.allow_origin, a.token, a.max_frame)
    ctx = tls_context(a.cert, a.key) if a.cert else None
    server = await asyncio.start_server(bridge.handle, a.listen[0], a.listen[1], ssl=ctx, limit=MAX_REQUEST)
    return bridge, server


def quiet_errors(loop, context):
    """One line for a failed TLS handshake (a browser that does not trust the certificate), not a traceback."""
    exc = context.get("exception")
    if isinstance(exc, (ssl.SSLError, ConnectionError)):
        log.info("connection failed before the handshake: %s", exc)
    else:
        loop.default_exception_handler(context)


async def main_async(a):
    asyncio.get_running_loop().set_exception_handler(quiet_errors)
    _, server = await start(a)
    where = ", ".join(f"{s.getsockname()[0]}:{s.getsockname()[1]}" for s in server.sockets)
    log.info("listening on %s (%s), relaying to rtl_tcp at %s:%d", where, "wss" if a.cert else "ws", *a.upstream)
    stop = asyncio.get_running_loop().create_future()
    for sig in (signal.SIGINT, signal.SIGTERM):
        try:
            asyncio.get_running_loop().add_signal_handler(sig, lambda: stop.done() or stop.set_result(None))
        except (NotImplementedError, RuntimeError):
            pass
    async with server:
        await stop
    log.info("stopped")


def main(argv=None):
    a = load_config(sys.argv[1:] if argv is None else argv)
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(message)s")
    try:
        asyncio.run(main_async(a))
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
