"""Minimal Minecraft Java Edition 1.21.1 (protocol 767) wire primitives.

Stdlib only.  Implements the pieces a headless bot needs:

* varint encoding/decoding
* Java modified-UTF-8 strings (used by NBT)
* packet framing, including the zlib compression layer (threshold 256 here)
* network NBT (anonymous root tag, the format used on the wire since 1.20.2)

Nothing in this module knows about gameplay; see ``bot.py`` for the state
machine and the Servux payloads.
"""

from __future__ import annotations

import socket
import struct
import time
import uuid as uuid_mod
import zlib

PROTOCOL_VERSION_1_21_1 = 767


class ProtocolError(Exception):
    """The peer sent something this minimal implementation cannot parse."""


# ---------------------------------------------------------------------------
# varints
# ---------------------------------------------------------------------------
def encode_varint(value: int) -> bytes:
    """Encode a signed 32-bit int as a Minecraft varint."""
    if value < 0:
        value += 1 << 32
    out = bytearray()
    while True:
        byte = value & 0x7F
        value >>= 7
        if value:
            out.append(byte | 0x80)
        else:
            out.append(byte)
            return bytes(out)


def encode_varlong(value: int) -> bytes:
    if value < 0:
        value += 1 << 64
    out = bytearray()
    while True:
        byte = value & 0x7F
        value >>= 7
        if value:
            out.append(byte | 0x80)
        else:
            out.append(byte)
            return bytes(out)


# ---------------------------------------------------------------------------
# binary reader / writer
# ---------------------------------------------------------------------------
class Reader:
    """Cursor over a bytes object with the primitives the protocol needs."""

    __slots__ = ("data", "pos")

    def __init__(self, data: bytes, pos: int = 0):
        self.data = data
        self.pos = pos

    # -- helpers ---------------------------------------------------------
    def remaining(self) -> int:
        return len(self.data) - self.pos

    def rest(self) -> bytes:
        out = self.data[self.pos:]
        self.pos = len(self.data)
        return out

    def read(self, n: int) -> bytes:
        if n < 0 or self.pos + n > len(self.data):
            raise ProtocolError(
                f"buffer underflow: wanted {n} bytes at {self.pos}, have {len(self.data)}"
            )
        out = self.data[self.pos:self.pos + n]
        self.pos += n
        return out

    # -- fixed width -----------------------------------------------------
    def u8(self) -> int:
        return self.read(1)[0]

    def i8(self) -> int:
        return struct.unpack(">b", self.read(1))[0]

    def u16(self) -> int:
        return struct.unpack(">H", self.read(2))[0]

    def i16(self) -> int:
        return struct.unpack(">h", self.read(2))[0]

    def i32(self) -> int:
        return struct.unpack(">i", self.read(4))[0]

    def i64(self) -> int:
        return struct.unpack(">q", self.read(8))[0]

    def f32(self) -> float:
        return struct.unpack(">f", self.read(4))[0]

    def f64(self) -> float:
        return struct.unpack(">d", self.read(8))[0]

    def boolean(self) -> bool:
        return self.u8() != 0

    # -- varints ---------------------------------------------------------
    def varint(self) -> int:
        value = 0
        shift = 0
        for _ in range(5):
            byte = self.u8()
            value |= (byte & 0x7F) << shift
            if not byte & 0x80:
                if value & 0x80000000:
                    value -= 1 << 32
                return value
            shift += 7
        raise ProtocolError("varint is longer than 5 bytes")

    def varlong(self) -> int:
        value = 0
        shift = 0
        for _ in range(10):
            byte = self.u8()
            value |= (byte & 0x7F) << shift
            if not byte & 0x80:
                if value & 0x8000000000000000:
                    value -= 1 << 64
                return value
            shift += 7
        raise ProtocolError("varlong is longer than 10 bytes")

    # -- strings / uuid --------------------------------------------------
    def string(self, max_chars: int = 32767) -> str:
        length = self.varint()
        if length < 0 or length > max_chars * 4:
            raise ProtocolError(f"implausible string length {length}")
        return _decode_java_utf8(self.read(length))

    def uuid(self) -> uuid_mod.UUID:
        return uuid_mod.UUID(bytes=self.read(16))

    # -- network NBT (anonymous root) -----------------------------------
    def nbt_root(self):
        tag_type = self.u8()
        if tag_type == 0:
            raise ProtocolError("NBT root is TAG_End")
        return self._nbt_payload(tag_type)

    def _nbt_payload(self, tag_type: int):
        if tag_type == 1:
            return self.i8()
        if tag_type == 2:
            return self.i16()
        if tag_type == 3:
            return self.i32()
        if tag_type == 4:
            return self.i64()
        if tag_type == 5:
            return self.f32()
        if tag_type == 6:
            return self.f64()
        if tag_type == 7:  # byte array
            return self.read(self.i32())
        if tag_type == 8:  # string
            return self._nbt_string()
        if tag_type == 9:  # list
            element_type = self.u8()
            count = self.i32()
            if count < 0:
                raise ProtocolError("negative NBT list length")
            if count == 0:
                return []
            return [self._nbt_payload(element_type) for _ in range(count)]
        if tag_type == 10:  # compound
            out = {}
            while True:
                child_type = self.u8()
                if child_type == 0:
                    return out
                name = self._nbt_string()
                out[name] = self._nbt_payload(child_type)
        if tag_type == 11:  # int array
            count = self.i32()
            return [self.i32() for _ in range(count)]
        if tag_type == 12:  # long array
            count = self.i32()
            return [self.i64() for _ in range(count)]
        raise ProtocolError(f"unknown NBT tag type {tag_type}")

    def _nbt_string(self) -> str:
        length = self.u16()
        return _decode_java_utf8(self.read(length))


class Writer:
    """Tiny builder for outgoing payloads."""

    __slots__ = ("buf",)

    def __init__(self):
        self.buf = bytearray()

    def raw(self, data: bytes) -> "Writer":
        self.buf += data
        return self

    def u8(self, value: int) -> "Writer":
        self.buf.append(value & 0xFF)
        return self

    def boolean(self, value: bool) -> "Writer":
        return self.u8(1 if value else 0)

    def i16(self, value: int) -> "Writer":
        self.buf += struct.pack(">h", value)
        return self

    def i32(self, value: int) -> "Writer":
        self.buf += struct.pack(">i", value)
        return self

    def i64(self, value: int) -> "Writer":
        self.buf += struct.pack(">q", value)
        return self

    def varint(self, value: int) -> "Writer":
        self.buf += encode_varint(value)
        return self

    def varlong(self, value: int) -> "Writer":
        self.buf += encode_varlong(value)
        return self

    def string(self, value: str) -> "Writer":
        raw = value.encode("utf-8")
        self.varint(len(raw))
        self.buf += raw
        return self

    def data(self) -> bytes:
        return bytes(self.buf)


def _decode_java_utf8(data: bytes) -> str:
    """Decode Java's modified UTF-8 (NBT strings)."""
    if all(b < 0x80 for b in data):
        return data.decode("ascii")
    units: list[int] = []
    i = 0
    n = len(data)
    while i < n:
        b = data[i]
        if b < 0x80:
            units.append(b)
            i += 1
        elif (b & 0xE0) == 0xC0:
            if i + 1 >= n:
                raise ProtocolError("truncated modified UTF-8")
            units.append(((b & 0x1F) << 6) | (data[i + 1] & 0x3F))
            i += 2
        elif (b & 0xF0) == 0xE0:
            if i + 2 >= n:
                raise ProtocolError("truncated modified UTF-8")
            units.append(
                ((b & 0x0F) << 12)
                | ((data[i + 1] & 0x3F) << 6)
                | (data[i + 2] & 0x3F)
            )
            i += 3
        else:
            raise ProtocolError("invalid modified UTF-8 leading byte")
    chars: list[str] = []
    j = 0
    while j < len(units):
        unit = units[j]
        if (
            0xD800 <= unit <= 0xDBFF
            and j + 1 < len(units)
            and 0xDC00 <= units[j + 1] <= 0xDFFF
        ):
            code = 0x10000 + ((unit - 0xD800) << 10) + (units[j + 1] - 0xDC00)
            chars.append(chr(code))
            j += 2
        else:
            chars.append(chr(unit))
            j += 1
    return "".join(chars)


# ---------------------------------------------------------------------------
# NBT payload builders (only what this bot sends)
# ---------------------------------------------------------------------------
def nbt_empty_compound() -> bytes:
    """Anonymous-root empty compound: TAG_Compound followed by TAG_End."""
    return b"\x0a\x00"


def _nbt_header(tag_type: int, name: str) -> bytes:
    raw = name.encode("utf-8")
    return bytes([tag_type]) + struct.pack(">H", len(raw)) + raw


def nbt_bulk_entity_request(task: str = "BulkEntityRequest",
                            min_y: int = -64, max_y: int = 320) -> bytes:
    """Compound {Task:str, minY:int, maxY:int} with an anonymous root."""
    out = bytearray(b"\x0a")
    raw = task.encode("utf-8")
    out += _nbt_header(8, "Task") + struct.pack(">H", len(raw)) + raw
    out += _nbt_header(3, "minY") + struct.pack(">i", min_y)
    out += _nbt_header(3, "maxY") + struct.pack(">i", max_y)
    out += b"\x00"
    return bytes(out)


# ---------------------------------------------------------------------------
# connection / framing
# ---------------------------------------------------------------------------
MAX_PACKET_SIZE = 8 * 1024 * 1024


class Connection:
    """Length-prefixed Minecraft packet stream over a TCP socket.

    Frames are ``varint length`` + body.  When compression is enabled the body
    starts with ``varint uncompressed-length`` followed by zlib data (or 0 and
    the raw body when the packet is below the threshold).
    """

    def __init__(self, sock: socket.socket, sock_timeout: float = 1.0):
        self.sock = sock
        self.sock.settimeout(sock_timeout)
        self.buf = bytearray()
        self.compression: int | None = None
        self.bytes_sent = 0
        self.bytes_received = 0
        self.packets_sent = 0
        self.packets_received = 0

    # -- low level -------------------------------------------------------
    def _poke(self, deadline: float) -> None:
        while len(self.buf) == 0:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise TimeoutError("timed out waiting for data from server")
            self.sock.settimeout(min(remaining, 1.0))
            try:
                chunk = self.sock.recv(65536)
            except socket.timeout:
                continue
            if not chunk:
                raise ConnectionError("server closed the connection")
            self.buf += chunk
            self.bytes_received += len(chunk)

    def _take(self, n: int, deadline: float) -> bytes:
        while len(self.buf) < n:
            self._poke(deadline)
        out = bytes(self.buf[:n])
        del self.buf[:n]
        return out

    def _read_varint(self, deadline: float) -> int:
        value = 0
        shift = 0
        for _ in range(5):
            byte = self._take(1, deadline)[0]
            value |= (byte & 0x7F) << shift
            if not byte & 0x80:
                if value & 0x80000000:
                    value -= 1 << 32
                return value
            shift += 7
        raise ProtocolError("varint is longer than 5 bytes")

    # -- packets ---------------------------------------------------------
    def recv_packet(self, deadline: float) -> bytes:
        """Return one decoded packet: ``varint id + payload`` bytes."""
        length = self._read_varint(deadline)
        if length <= 0 or length > MAX_PACKET_SIZE:
            raise ProtocolError(f"invalid packet length {length}")
        body = self._take(length, deadline)
        if self.compression is not None:
            reader = Reader(body)
            data_length = reader.varint()
            if data_length:
                if data_length > MAX_PACKET_SIZE:
                    raise ProtocolError(f"invalid uncompressed length {data_length}")
                try:
                    body = zlib.decompress(reader.rest())
                except zlib.error as exc:
                    raise ProtocolError(f"bad zlib packet: {exc}") from exc
                if len(body) != data_length:
                    raise ProtocolError("compressed packet length mismatch")
            else:
                body = reader.rest()
        self.packets_received += 1
        return body

    def send_packet(self, packet_id: int, payload: bytes = b"") -> None:
        body = encode_varint(packet_id) + payload
        if self.compression is None:
            frame = encode_varint(len(body)) + body
        elif len(body) >= self.compression:
            compressed = zlib.compress(body)
            inner = encode_varint(len(body)) + compressed
            frame = encode_varint(len(inner)) + inner
        else:
            inner = b"\x00" + body
            frame = encode_varint(len(inner)) + inner
        self.sock.sendall(frame)
        self.bytes_sent += len(frame)
        self.packets_sent += 1

    def close(self) -> None:
        try:
            self.sock.close()
        except OSError:
            pass


def offline_uuid(name: str) -> uuid_mod.UUID:
    """Vanilla offline-mode UUID: nameUUIDFromBytes("OfflinePlayer:<name>")."""
    import hashlib

    digest = bytearray(hashlib.md5(("OfflinePlayer:" + name).encode("utf-8")).digest())
    digest[6] = (digest[6] & 0x0F) | 0x30  # version 3
    digest[8] = (digest[8] & 0x3F) | 0x80  # IETF variant
    return uuid_mod.UUID(bytes=bytes(digest))
