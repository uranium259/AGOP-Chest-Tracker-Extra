#!/usr/bin/env python3
"""Headless Minecraft Java 1.21.1 protocol bot that validates Servux direct data.

The bot performs a real 1.21.1 (protocol 767) offline-mode login against a local
Fabric server, walks through configuration into play, then talks to the
``servux:litematics`` plugin channel:

* C2S type 2 (MetadataRequest)  -> S2C type 1 (Metadata {version, servux})
* C2S type 7 (BulkEntityRequest, chunkPos + NBT {Task,minY,maxY})
  -> S2C type 9 split chunks, reassembled to varint transactionId + NBT
     {Task:"BulkEntityReply", chunkX, chunkZ, TileEntities:[...]}

It then asserts the contents of the test chest at (0, -60, 11) and writes a
JSON report (``report.json`` by default).  No Minecraft client, no third-party
libraries, no GUI, and no destructive actions on the server.

Usage:
    python bot.py --host 127.0.0.1 --port 25565 --username fkbottest1234
    python bot.py --report report.json --chunk 0,0 --chunk -1,0

Exit code 0 = every assertion passed, 1 = failure (details printed and stored
in the report).
"""

from __future__ import annotations

import argparse
import json
import os
import random
import socket
import string
import sys
import time
import traceback
from datetime import datetime, timezone

from mcproto import (
    PROTOCOL_VERSION_1_21_1,
    Connection,
    ProtocolError,
    Reader,
    Writer,
    nbt_bulk_entity_request,
    nbt_empty_compound,
    offline_uuid,
)

# ---------------------------------------------------------------------------
# Packet ids for Minecraft Java 1.21.1 (protocol 767)
# ---------------------------------------------------------------------------
PKT_HANDSHAKE = 0x00

LOGIN_DISCONNECT = 0x00
LOGIN_SUCCESS = 0x02
LOGIN_SET_COMPRESSION = 0x03
LOGIN_PLUGIN_REQUEST = 0x04

LOGIN_START = 0x00
LOGIN_ACKNOWLEDGED = 0x03
LOGIN_PLUGIN_RESPONSE = 0x02

CFG_COOKIE_REQUEST = 0x00
CFG_PLUGIN_MESSAGE = 0x01
CFG_DISCONNECT = 0x02
CFG_FINISH = 0x03
CFG_KEEP_ALIVE = 0x04
CFG_PING = 0x05
CFG_RESET_CHAT = 0x06
CFG_REGISTRY_DATA = 0x07
CFG_ADD_RESOURCE_PACK = 0x09
CFG_FEATURE_FLAGS = 0x0C
CFG_TAGS = 0x0D
CFG_SELECT_KNOWN_PACKS = 0x0E

CFG_SB_CLIENT_INFORMATION = 0x00
CFG_SB_PLUGIN_MESSAGE = 0x02
CFG_SB_FINISH = 0x03
CFG_SB_KEEP_ALIVE = 0x04
CFG_SB_PONG = 0x05
CFG_SB_KNOWN_PACKS = 0x07

PLAY_KEEP_ALIVE = 0x26
PLAY_CUSTOM_PAYLOAD = 0x19
PLAY_POSITION = 0x40
PLAY_PING = 0x35
PLAY_LOGIN = 0x2B
PLAY_DISCONNECT = 0x1D
PLAY_START_CONFIGURATION = 0x69
PLAY_MAP_CHUNK = 0x27
PLAY_SYSTEM_CHAT = 0x6C

PLAY_SB_TELEPORT_CONFIRM = 0x00
PLAY_SB_CUSTOM_PAYLOAD = 0x12
PLAY_SB_KEEP_ALIVE = 0x18
PLAY_SB_PONG = 0x27

# ---------------------------------------------------------------------------
# Servux packet types (fi.dy.masa.servux.network.packet.ServuxLitematicaPacket)
# Verified against servux-fabric-1.21-0.3.17.jar: the numeric wire values are
# not the enum ordinals, e.g. S2C split data is 11 and START is 10.
# ---------------------------------------------------------------------------
SERVUX_CHANNEL = "servux:litematics"
REGISTER_CHANNEL = "minecraft:register"
SVX_S2C_METADATA = 1
SVX_C2S_METADATA_REQUEST = 2
SVX_C2S_BLOCK_ENTITY_REQUEST = 3
SVX_C2S_ENTITY_REQUEST = 4
SVX_S2C_BLOCK_NBT_RESPONSE_SIMPLE = 5
SVX_S2C_ENTITY_NBT_RESPONSE_SIMPLE = 6
SVX_C2S_BULK_ENTITY_NBT_REQUEST = 7
SVX_S2C_NBT_RESPONSE_START = 10
SVX_S2C_NBT_RESPONSE_DATA = 11
SVX_C2S_NBT_RESPONSE_START = 12
SVX_C2S_NBT_RESPONSE_DATA = 13

T0 = time.monotonic()


def log(message: str) -> None:
    print(f"[{time.monotonic() - T0:7.2f}s] {message}", flush=True)


class BotError(Exception):
    """Fatal protocol/state error."""


class BotTimeout(BotError):
    """A wait for a specific server message expired."""


class BotDisconnected(BotError):
    """The server sent a disconnect packet."""


# ---------------------------------------------------------------------------
# Payload builders
# ---------------------------------------------------------------------------
def build_client_information(locale: str = "en_us", view_distance: int = 8) -> bytes:
    """Configuration clientbound 0x00 Client Information (1.21.1 fields)."""
    writer = Writer()
    writer.string(locale)
    writer.u8(view_distance)
    writer.varint(0)          # chat mode: enabled
    writer.boolean(True)      # chat colors
    writer.u8(0x7F)           # displayed skin parts: all
    writer.varint(1)          # main hand: right
    writer.boolean(False)     # enable text filtering
    writer.boolean(True)      # allow server listings (present in 1.21.1)
    return writer.data()


def chunk_pos_long(chunk_x: int, chunk_z: int) -> int:
    """ChunkPos.toLong(): x in the low 32 bits, z in the high 32 bits."""
    value = (chunk_x & 0xFFFFFFFF) | ((chunk_z & 0xFFFFFFFF) << 32)
    if value >= 1 << 63:
        value -= 1 << 64
    return value


def build_bulk_request_body(chunk_x: int, chunk_z: int) -> bytes:
    writer = Writer()
    writer.varint(SVX_C2S_BULK_ENTITY_NBT_REQUEST)
    writer.i64(chunk_pos_long(chunk_x, chunk_z))
    writer.raw(nbt_bulk_entity_request("BulkEntityRequest", -64, 320))
    return writer.data()


def jsonable(value):
    """Convert parsed NBT values into JSON-safe structures."""
    if isinstance(value, dict):
        return {str(key): jsonable(item) for key, item in value.items()}
    if isinstance(value, (list, tuple)):
        return [jsonable(item) for item in value]
    if isinstance(value, bytes):
        return value.hex()
    if isinstance(value, (bool, int, float, str)) or value is None:
        return value
    return str(value)


# ---------------------------------------------------------------------------
# Bot
# ---------------------------------------------------------------------------
class ServuxBot:
    def __init__(self, args: argparse.Namespace):
        self.host = args.host
        self.port = args.port
        self.username = args.username
        self.uuid = offline_uuid(self.username)
        self.chunks = args.chunk
        self.timeout = args.timeout
        self.verbose = args.verbose
        self.connect_timeout = args.connect_timeout

        self.sock: socket.socket | None = None
        self.conn: Connection | None = None
        self.play_started = False

        self.compression_threshold: int | None = None
        self.login_success: dict | None = None
        self.join_seen = False
        self.position: list[float] | None = None
        self.position_seen = False
        self.teleport_id: int | None = None

        self.metadata: dict | None = None
        self.metadata_payload_size = 0
        self.metadata_hex = ""

        self.split_total: int | None = None
        self.split_buf: bytearray | None = None
        self.split_packets = 0

        self.chunk_replies: dict[tuple[int, int], dict] = {}
        self.transaction_ids: list[int] = []
        self.loaded_chunks: set[tuple[int, int]] = set()
        self.system_messages: list[dict] = []
        self.bulk_retries = 0
        self.registration_sent = False

        self.other_payloads: list[str] = []
        self.config_counts: dict[int, int] = {}
        self.play_counts: dict[int, int] = {}
        self.error: str | None = None

        self.assertions: list[dict] = []
        self.containers: list[dict] = []

    # -- plumbing --------------------------------------------------------
    def connect(self) -> None:
        log(f"connecting to {self.host}:{self.port} as {self.username} "
            f"(offline uuid {self.uuid})")
        self.sock = socket.create_connection(
            (self.host, self.port), timeout=self.connect_timeout
        )
        self.sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        self.conn = Connection(self.sock)
        log("tcp connection established")

    def close(self) -> None:
        if self.conn is not None:
            self.conn.close()
        elif self.sock is not None:
            try:
                self.sock.close()
            except OSError:
                pass

    def send(self, packet_id: int, payload: bytes = b"") -> None:
        assert self.conn is not None
        self.conn.send_packet(packet_id, payload)

    def recv(self, deadline: float) -> tuple[int, bytes]:
        assert self.conn is not None
        body = self.conn.recv_packet(deadline)
        reader = Reader(body)
        packet_id = reader.varint()
        return packet_id, reader.rest()

    def pump_until(self, predicate, deadline: float, description: str) -> None:
        """Read/dispatch play packets until predicate() is true."""
        while not predicate():
            if time.monotonic() >= deadline:
                raise BotTimeout(f"timed out waiting for {description}")
            try:
                packet_id, payload = self.recv(deadline)
            except TimeoutError:
                raise BotTimeout(f"timed out waiting for {description}") from None
            self.handle_play_packet(packet_id, payload)

    def check(self, name: str, ok: bool, detail) -> bool:
        ok = bool(ok)
        self.assertions.append({"name": name, "ok": ok, "detail": jsonable(detail)})
        log(f"assert {'PASS' if ok else 'FAIL'}: {name}")
        return ok

    # -- protocol phases -------------------------------------------------
    def run(self) -> None:
        self.connect()
        self.handshake()
        self.login()
        self.configuration()
        self.play()

    def handshake(self) -> None:
        writer = Writer()
        writer.varint(PROTOCOL_VERSION_1_21_1)
        writer.string(self.host)
        writer.raw(bytes([(self.port >> 8) & 0xFF, self.port & 0xFF]))  # unsigned short
        writer.varint(2)  # next state: login
        self.send(PKT_HANDSHAKE, writer.data())
        log(f"handshake sent (protocol {PROTOCOL_VERSION_1_21_1}, next state login)")

    def login(self) -> None:
        writer = Writer()
        writer.string(self.username)
        writer.raw(self.uuid.bytes)
        self.send(LOGIN_START, writer.data())
        log("login start sent")

        deadline = time.monotonic() + self.timeout
        while True:
            packet_id, payload = self.recv(deadline)
            if packet_id == LOGIN_SET_COMPRESSION:
                threshold = Reader(payload).varint()
                self.compression_threshold = threshold if threshold >= 0 else None
                assert self.conn is not None
                self.conn.compression = self.compression_threshold
                log(f"set compression threshold={self.compression_threshold}")
            elif packet_id == LOGIN_SUCCESS:
                reader = Reader(payload)
                uuid = reader.uuid()
                username = reader.string()
                properties = []
                count = reader.varint()
                for _ in range(count):
                    prop_name = reader.string()
                    prop_value = reader.string()
                    is_signed = reader.boolean()
                    if is_signed:
                        reader.string()
                    properties.append({"name": prop_name, "value": prop_value,
                                       "signed": is_signed})
                strict_error_handling = reader.boolean()
                self.login_success = {
                    "uuid": str(uuid),
                    "username": username,
                    "properties": properties,
                    "strict_error_handling": strict_error_handling,
                }
                log(f"login success: username={username} uuid={uuid} "
                    f"properties={len(properties)}")
                self.send(LOGIN_ACKNOWLEDGED)
                log("login acknowledged")
                return
            elif packet_id == LOGIN_DISCONNECT:
                reason = self._read_reason(payload)
                raise BotDisconnected(f"disconnected during login: {reason}")
            elif packet_id == LOGIN_PLUGIN_REQUEST:
                message_id = Reader(payload).varint()
                log(f"login plugin request id={message_id}; replying empty")
                response = Writer().varint(message_id).boolean(False).data()
                self.send(LOGIN_PLUGIN_RESPONSE, response)
            else:
                log(f"ignoring unexpected login packet 0x{packet_id:02X}")

    def configuration(self) -> None:
        self.send(CFG_SB_CLIENT_INFORMATION, build_client_information())
        log("client information sent (configuration)")

        deadline = time.monotonic() + self.timeout
        while True:
            packet_id, payload = self.recv(deadline)
            self.config_counts[packet_id] = self.config_counts.get(packet_id, 0) + 1
            if packet_id == CFG_FINISH:
                self.send(CFG_SB_FINISH)
                log("configuration finished (ack sent)")
                return
            if packet_id == CFG_KEEP_ALIVE:
                keep_alive_id = Reader(payload).i64()
                self.send(CFG_SB_KEEP_ALIVE, Writer().i64(keep_alive_id).data())
                log(f"configuration keep-alive {keep_alive_id} answered")
            elif packet_id == CFG_PING:
                ping_id = Reader(payload).i32()
                self.send(CFG_SB_PONG, Writer().i32(ping_id).data())
            elif packet_id == CFG_SELECT_KNOWN_PACKS:
                # reply with an empty list: we are not a modded client
                self.send(CFG_SB_KNOWN_PACKS, Writer().varint(0).data())
                log("known packs replied (empty)")
            elif packet_id == CFG_DISCONNECT:
                raise BotDisconnected(
                    f"disconnected during configuration: {self._read_reason(payload)}"
                )
            elif packet_id == CFG_REGISTRY_DATA:
                if self.verbose:
                    log("registry data packet received")
            elif packet_id == CFG_PLUGIN_MESSAGE:
                self.other_payloads.append("configuration plugin message")
            elif packet_id in (CFG_COOKIE_REQUEST, CFG_RESET_CHAT, CFG_FEATURE_FLAGS,
                               CFG_TAGS, CFG_ADD_RESOURCE_PACK):
                pass
            elif self.verbose:
                log(f"ignoring configuration packet 0x{packet_id:02X}")

    def play(self) -> None:
        self.play_started = True
        log("entered play state")
        deadline = time.monotonic() + self.timeout
        self.pump_until(lambda: self.join_seen, deadline, "play login packet (0x2B)")
        log("join game received")
        # Fabric only delivers S2C plugin payloads to clients that declared the
        # channel, so advertise servux:litematics before requesting any data.
        self.send_channel_registration()

        # Synchronize Player Position proves the server finished placing us.
        try:
            self.pump_until(lambda: self.position_seen,
                            min(deadline, time.monotonic() + 10),
                            "player position")
            log(f"player position: {self.position} (teleport id {self.teleport_id})")
        except BotTimeout:
            log("no player position yet; continuing anyway")

        log("sending Servux metadata request")
        metadata_body = Writer().varint(SVX_C2S_METADATA_REQUEST).raw(
            nbt_empty_compound()).data()
        self.send_plugin_message(metadata_body)

        metadata_deadline = time.monotonic() + self.timeout
        self.pump_until(lambda: self.metadata is not None, metadata_deadline,
                        "Servux metadata reply")
        log(f"Servux metadata: {json.dumps(jsonable(self.metadata), sort_keys=True)} "
            f"({self.metadata_payload_size} bytes)")

        # Wait until the server has actually sent the target chunks.  Servux
        # rejects a bulk request for a chunk that is not loaded server-side,
        # answering with a chat message instead of a bulk packet.
        chunk_deadline = time.monotonic() + min(8.0, self.timeout)
        while not all(chunk in self.loaded_chunks for chunk in self.chunks):
            if time.monotonic() >= chunk_deadline:
                break
            try:
                packet_id, payload = self.recv(chunk_deadline)
            except TimeoutError:
                break
            self.handle_play_packet(packet_id, payload)
        log(f"chunk data received for {len(self.loaded_chunks)} chunks; "
            f"targets loaded={[(chunk in self.loaded_chunks) for chunk in self.chunks]}")

        wanted = set(self.chunks)

        def all_replied() -> bool:
            return all(chunk in self.chunk_replies for chunk in wanted)

        self.send_bulk_requests([chunk for chunk in self.chunks
                                 if chunk not in self.chunk_replies])
        bulk_deadline = time.monotonic() + self.timeout
        next_retry = time.monotonic() + 2.0
        while not all_replied():
            now = time.monotonic()
            if now >= bulk_deadline:
                break
            if now >= next_retry:
                missing = [chunk for chunk in self.chunks
                           if chunk not in self.chunk_replies]
                if missing:
                    self.bulk_retries += 1
                    log(f"no bulk reply yet; re-sending for {missing} "
                        f"(attempt {self.bulk_retries})")
                    self.send_bulk_requests(missing)
                next_retry = now + 2.0
                continue
            try:
                packet_id, payload = self.recv(min(bulk_deadline, next_retry))
            except TimeoutError:
                continue
            self.handle_play_packet(packet_id, payload)

        missing = [chunk for chunk in self.chunks if chunk not in self.chunk_replies]
        if missing:
            log(f"missing bulk replies for chunks: {missing}")
            for message in self.system_messages[-5:]:
                log(f"recent system chat: {self._chat_text(message)}")
        for chunk in self.chunks:
            reply = self.chunk_replies.get(chunk)
            if reply is None:
                continue
            tile_entities = reply.get("TileEntities") or []
            log(f"chunk {chunk} reply: TileEntities={len(tile_entities)} "
                f"Entities={len(reply.get('Entities') or [])}")

    # -- play packet dispatch --------------------------------------------
    def handle_play_packet(self, packet_id: int, payload: bytes) -> None:
        self.play_counts[packet_id] = self.play_counts.get(packet_id, 0) + 1
        if packet_id == PLAY_KEEP_ALIVE:
            keep_alive_id = Reader(payload).i64()
            self.send(PLAY_SB_KEEP_ALIVE, Writer().i64(keep_alive_id).data())
            log(f"play keep-alive {keep_alive_id} answered")
        elif packet_id == PLAY_POSITION:
            reader = Reader(payload)
            x, y, z = reader.f64(), reader.f64(), reader.f64()
            yaw, pitch = reader.f32(), reader.f32()
            reader.u8()  # relative flags
            teleport_id = reader.varint()
            self.position = [x, y, z, yaw, pitch]
            self.teleport_id = teleport_id
            self.position_seen = True
            self.send(PLAY_SB_TELEPORT_CONFIRM, Writer().varint(teleport_id).data())
        elif packet_id == PLAY_CUSTOM_PAYLOAD:
            reader = Reader(payload)
            channel = reader.string()
            data = reader.rest()
            if channel == SERVUX_CHANNEL:
                self.handle_servux_payload(data)
            elif channel == REGISTER_CHANNEL:
                self.send_channel_registration()
                if self.verbose:
                    names = [name for name in data.split(b"\x00") if name]
                    log(f"server channel registration: {len(names)} channels")
            else:
                self.other_payloads.append(f"play:{channel}")
                if self.verbose:
                    log(f"ignoring plugin message on {channel} ({len(data)} bytes)")
        elif packet_id == PLAY_LOGIN:
            self.join_seen = True
        elif packet_id == PLAY_MAP_CHUNK:
            reader = Reader(payload)
            chunk_x, chunk_z = reader.i32(), reader.i32()
            self.loaded_chunks.add((chunk_x, chunk_z))
        elif packet_id == PLAY_SYSTEM_CHAT:
            self.handle_system_chat(payload)
        elif packet_id == PLAY_PING:
            ping_id = Reader(payload).i32()
            self.send(PLAY_SB_PONG, Writer().i32(ping_id).data())
        elif packet_id == PLAY_DISCONNECT:
            raise BotDisconnected(
                f"disconnected during play: {self._read_reason(payload)}"
            )
        elif packet_id == PLAY_START_CONFIGURATION:
            raise ProtocolError("server requested reconfiguration; not supported")
        else:
            if self.verbose:
                log(f"play packet 0x{packet_id:02X} ({len(payload)} bytes)")

    def send_bulk_requests(self, chunks) -> None:
        for chunk_x, chunk_z in chunks:
            log(f"sending bulk entity request for chunk ({chunk_x},{chunk_z})")
            self.send_plugin_message(build_bulk_request_body(chunk_x, chunk_z))

    def handle_system_chat(self, payload: bytes) -> None:
        try:
            content = Reader(payload).nbt_root()
        except ProtocolError:
            return
        self.system_messages.append(content)
        text = self._chat_text(content)
        if text and ("servux" in text.lower() or "litematic" in text.lower()
                     or self.verbose):
            log(f"system chat: {text}")

    @staticmethod
    def _chat_text(component) -> str:
        if isinstance(component, str):
            return component
        if not isinstance(component, dict):
            return ""
        if "text" in component:
            return str(component["text"])
        if "translate" in component:
            args = " ".join(ServuxBot._chat_text(arg)
                            for arg in component.get("with") or [])
            return f"{component['translate']}({args})"
        if "extra" in component:
            return "".join(ServuxBot._chat_text(entry)
                           for entry in component.get("extra") or [])
        return ""

    def send_channel_registration(self) -> None:
        """Advertise our plugin channel with a ``minecraft:register`` payload.

        Fabric's ServerPlayNetworking.canSend() only returns true after the
        client sends this (NUL separated ASCII identifier list).  Servux uses
        that API for the split bulk replies.
        """
        if self.registration_sent:
            return
        writer = Writer()
        writer.string(REGISTER_CHANNEL)
        writer.raw(SERVUX_CHANNEL.encode("ascii"))
        self.send(PLAY_SB_CUSTOM_PAYLOAD, writer.data())
        self.registration_sent = True
        log(f"declared channel {SERVUX_CHANNEL} (minecraft:register)")

    def send_plugin_message(self, body: bytes) -> None:
        writer = Writer()
        writer.string(SERVUX_CHANNEL)
        writer.raw(body)
        self.send(PLAY_SB_CUSTOM_PAYLOAD, writer.data())

    # -- Servux payloads -------------------------------------------------
    def handle_servux_payload(self, data: bytes) -> None:
        reader = Reader(data)
        packet_type = reader.varint()
        if packet_type == SVX_S2C_METADATA:
            metadata = reader.nbt_root()
            self.metadata = metadata
            self.metadata_payload_size = len(data)
            self.metadata_hex = data[:96].hex()
            return
        if packet_type == SVX_S2C_NBT_RESPONSE_DATA:
            self.handle_split_chunk(reader.rest())
            return
        if packet_type == SVX_S2C_NBT_RESPONSE_START:
            single = reader.nbt_root()
            log(f"Servux NBT response start (single packet): "
                f"{json.dumps(jsonable(single), sort_keys=True)[:300]}")
            return
        if packet_type in (SVX_S2C_BLOCK_NBT_RESPONSE_SIMPLE,
                           SVX_S2C_ENTITY_NBT_RESPONSE_SIMPLE):
            log(f"ignoring simple Servux response type {packet_type}")
            return
        log(f"unknown Servux packet type {packet_type} ({len(data)} bytes)")

    def handle_split_chunk(self, chunk: bytes) -> None:
        self.split_packets += 1
        if self.split_buf is None:
            reader = Reader(chunk)
            total = reader.varint()
            if total < 0:
                raise ProtocolError(f"invalid bulk reply size {total}")
            self.split_total = total
            self.split_buf = bytearray(reader.rest())
            log(f"bulk reply stream started: {total} bytes")
        else:
            self.split_buf += chunk
        assert self.split_total is not None
        if len(self.split_buf) >= self.split_total:
            full = bytes(self.split_buf)
            self.split_total = None
            self.split_buf = None
            self.handle_bulk_reply(full)

    def handle_bulk_reply(self, full: bytes) -> None:
        reader = Reader(full)
        transaction_id = reader.varint()
        reply = reader.nbt_root()
        self.transaction_ids.append(transaction_id)
        task = reply.get("Task")
        if task != "BulkEntityReply":
            log(f"unexpected bulk reply task {task!r}")
            return
        chunk_x = reply.get("chunkX")
        chunk_z = reply.get("chunkZ")
        key = (chunk_x, chunk_z)
        self.chunk_replies[key] = reply
        log(f"bulk reply for chunk ({chunk_x},{chunk_z}): transactionId={transaction_id} "
            f"TileEntities={len(reply.get('TileEntities') or [])} "
            f"Entities={len(reply.get('Entities') or [])}")

    # -- report ----------------------------------------------------------
    def build_containers(self) -> None:
        containers = []
        for (chunk_x, chunk_z), reply in sorted(self.chunk_replies.items()):
            for tile_entity in reply.get("TileEntities") or []:
                if not isinstance(tile_entity, dict):
                    continue
                items = tile_entity.get("Items")
                if not items:
                    continue
                containers.append({
                    "chunk": [chunk_x, chunk_z],
                    "pos": [tile_entity.get("x"), tile_entity.get("y"),
                            tile_entity.get("z")],
                    "id": tile_entity.get("id"),
                    "items": [self.item_summary(item) for item in items
                              if isinstance(item, dict)],
                })
        containers.sort(key=lambda entry: (entry["pos"][0] if entry["pos"][0]
                                           is not None else 0,
                                           entry["pos"][2] if entry["pos"][2]
                                           is not None else 0))
        self.containers = containers

    @staticmethod
    def item_summary(item: dict) -> dict:
        summary = {
            "slot": item.get("Slot"),
            "id": item.get("id"),
            "count": item.get("count"),
        }
        components = item.get("components")
        if isinstance(components, dict):
            rendered = {}
            for key, value in components.items():
                if key == "minecraft:container" and isinstance(value, list):
                    rendered[key] = [
                        {
                            "slot": entry.get("slot"),
                            "item": jsonable(entry.get("item") or {}),
                        }
                        for entry in value if isinstance(entry, dict)
                    ]
                else:
                    rendered[key] = jsonable(value)
            summary["components"] = rendered
        return summary

    def te_at(self, x: int, y: int, z: int) -> dict | None:
        for reply in self.chunk_replies.values():
            for tile_entity in reply.get("TileEntities") or []:
                if not isinstance(tile_entity, dict):
                    continue
                if (tile_entity.get("x"), tile_entity.get("y"),
                        tile_entity.get("z")) == (x, y, z):
                    return tile_entity
        return None

    def run_assertions(self) -> None:
        # 1. metadata
        metadata = self.metadata or {}
        version = metadata.get("version")
        servux_version = metadata.get("servux")
        self.check("metadata_received", self.metadata is not None,
                   {"payload_bytes": self.metadata_payload_size,
                    "metadata": metadata})
        self.check("metadata_version_is_1", version == 1,
                   {"version": version})
        self.check("metadata_servux_string", isinstance(servux_version, str)
                   and bool(servux_version), {"servux": servux_version})

        # 2. every requested chunk answered
        for chunk_x, chunk_z in self.chunks:
            reply = self.chunk_replies.get((chunk_x, chunk_z))
            self.check(
                f"chunk_reply_{chunk_x}_{chunk_z}",
                reply is not None,
                {"tile_entities": len(reply.get("TileEntities") or [])
                 if reply else None},
            )

        # 3. chest at (0, -60, 11)
        chest = self.te_at(0, -60, 11)
        self.check("chest_0_-60_11_present",
                   chest is not None and chest.get("id") == "minecraft:chest",
                   {"block_entity": jsonable(chest)})
        chest_items = (chest or {}).get("Items") or []
        slot0 = self.find_slot(chest_items, 0)
        slot5 = self.find_slot(chest_items, 5)
        self.check("chest_slot0_diamond_3",
                   slot0 is not None and slot0.get("id") == "minecraft:diamond"
                   and slot0.get("count") == 3,
                   jsonable(slot0))
        self.check("chest_slot5_shulker_box",
                   slot5 is not None and slot5.get("id") == "minecraft:shulker_box",
                   jsonable(slot5))
        inner_items = self.container_items(slot5 or {})
        netherite = [entry for entry in (inner_items or [])
                     if (entry.get("item") or {}).get("id") == "minecraft:netherite_block"]
        self.check(
            "chest_slot5_shulker_has_5_netherite_block",
            bool(netherite) and netherite[0]["item"].get("count") == 5,
            {"container_items": inner_items},
        )

        # 4. shulker box block at (2, -60, 12)
        shulker = self.te_at(2, -60, 12)
        self.check("shulker_box_2_-60_12_present",
                   shulker is not None
                   and shulker.get("id") == "minecraft:shulker_box",
                   {"block_entity": jsonable(shulker)})
        shulker_items = (shulker or {}).get("Items") or []
        shulker_slot0 = self.find_slot(shulker_items, 0)
        shulker_slot1 = self.find_slot(shulker_items, 1)
        self.check(
            "shulker_box_has_5_netherite_and_7_diamond",
            shulker_slot0 is not None
            and shulker_slot0.get("id") == "minecraft:netherite_block"
            and shulker_slot0.get("count") == 5
            and shulker_slot1 is not None
            and shulker_slot1.get("id") == "minecraft:diamond"
            and shulker_slot1.get("count") == 7,
            {"slot0": jsonable(shulker_slot0), "slot1": jsonable(shulker_slot1)},
        )

        # 5. chest at (-2, -60, 12)
        chest2 = self.te_at(-2, -60, 12)
        self.check("chest_-2_-60_12_present",
                   chest2 is not None and chest2.get("id") == "minecraft:chest",
                   {"block_entity": jsonable(chest2)})
        chest2_slot0 = self.find_slot((chest2 or {}).get("Items") or [], 0)
        self.check(
            "chest_-2_-60_12_has_8_netherite_block",
            chest2_slot0 is not None
            and chest2_slot0.get("id") == "minecraft:netherite_block"
            and chest2_slot0.get("count") == 8,
            jsonable(chest2_slot0),
        )

    @staticmethod
    def find_slot(items, slot: int) -> dict | None:
        for item in items:
            if isinstance(item, dict) and item.get("Slot") == slot:
                return item
        return None

    @staticmethod
    def container_items(item: dict) -> list | None:
        components = item.get("components")
        if not isinstance(components, dict):
            return None
        container = components.get("minecraft:container")
        if not isinstance(container, list):
            return None
        return [
            {"slot": entry.get("slot"), "item": jsonable(entry.get("item") or {})}
            for entry in container if isinstance(entry, dict)
        ]

    def build_report(self) -> dict:
        ok = bool(self.assertions) and all(entry["ok"] for entry in self.assertions)
        report = {
            "generated_at": datetime.now(timezone.utc).isoformat(),
            "ok": ok,
            "error": self.error,
            "bot": {
                "username": self.username,
                "offline_uuid": str(self.uuid),
                "protocol_version": PROTOCOL_VERSION_1_21_1,
            },
            "server": {"host": self.host, "port": self.port},
            "login": {
                "compression_threshold": self.compression_threshold,
                "login_success": self.login_success,
                "join_seen": self.join_seen,
                "player_position": self.position,
            },
            "servux": {
                "channel": SERVUX_CHANNEL,
                "metadata": jsonable(self.metadata),
                "metadata_payload_bytes": self.metadata_payload_size,
                "metadata_hex_prefix": self.metadata_hex,
                "transaction_ids": self.transaction_ids,
                "bulk_split_packets": self.split_packets,
                "bulk_retries": self.bulk_retries,
                "channel_registered": self.registration_sent,
            },
            "chunks_requested": [
                {"chunkX": chunk_x, "chunkZ": chunk_z}
                for chunk_x, chunk_z in self.chunks
            ],
            "chunk_replies": [
                {
                    "chunkX": chunk_x,
                    "chunkZ": chunk_z,
                    "tile_entities": len(reply.get("TileEntities") or []),
                    "entities": len(reply.get("Entities") or []),
                    "tile_entity_ids": [
                        tile_entity.get("id")
                        for tile_entity in reply.get("TileEntities") or []
                        if isinstance(tile_entity, dict)
                    ],
                }
                for chunk_x, chunk_z in self.chunks
                for reply in [self.chunk_replies.get((chunk_x, chunk_z))]
                if reply is not None
            ],
            "server_messages": jsonable(self.system_messages[-10:]),
            "loaded_chunks_seen": len(self.loaded_chunks),
            "containers": self.containers,
            "assertions": self.assertions,
            "stats": {
                "packets_sent": self.conn.packets_sent if self.conn else 0,
                "packets_received": self.conn.packets_received if self.conn else 0,
                "bytes_sent": self.conn.bytes_sent if self.conn else 0,
                "bytes_received": self.conn.bytes_received if self.conn else 0,
                "config_packet_counts": {
                    f"0x{key:02X}": value
                    for key, value in sorted(self.config_counts.items())
                },
                "play_packet_counts": {
                    f"0x{key:02X}": value
                    for key, value in sorted(self.play_counts.items())
                },
            },
        }
        return report

    # -- helpers ---------------------------------------------------------
    @staticmethod
    def _read_reason(payload: bytes) -> str:
        try:
            reason_json = Reader(payload).string()
        except ProtocolError:
            return "<unparseable reason>"
        try:
            return json.dumps(json.loads(reason_json), ensure_ascii=False)[:400]
        except (ValueError, TypeError):
            return reason_json[:400]


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------
def parse_chunks(values: list[str]) -> list[tuple[int, int]]:
    chunks = []
    for value in values:
        for part in value.split(";"):
            part = part.strip()
            if not part:
                continue
            chunk_x, chunk_z = part.split(",")
            chunks.append((int(chunk_x), int(chunk_z)))
    return chunks


def parse_args(argv=None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Headless Minecraft 1.21.1 bot validating Servux direct data"
    )
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=25565)
    parser.add_argument(
        "--username",
        default="fkbottest" + "".join(random.choices("0123456789abcdef", k=4)),
    )
    parser.add_argument(
        "--chunk",
        action="append",
        default=None,
        help="chunk coordinates as x,z; may be repeated or ;-separated "
             "(default: 0,0;-1,0)",
    )
    parser.add_argument("--timeout", type=float, default=30.0,
                        help="seconds to wait for each protocol stage")
    parser.add_argument("--connect-timeout", type=float, default=10.0)
    parser.add_argument(
        "--report",
        default=os.path.join(os.path.dirname(os.path.abspath(__file__)),
                             "report.json"),
    )
    parser.add_argument("--verbose", action="store_true")
    args = parser.parse_args(argv)

    if args.chunk:
        args.chunk = parse_chunks(args.chunk)
    else:
        args.chunk = [(0, 0), (-1, 0)]

    if not args.username or len(args.username) > 16:
        parser.error("username must be 1-16 characters")
    if any(character not in string.ascii_letters + string.digits + "_"
           for character in args.username):
        parser.error("username must match [A-Za-z0-9_]+")
    return args


def print_summary(bot: ServuxBot, report: dict) -> None:
    print()
    print("=== Servux metadata ===")
    if bot.metadata:
        print(json.dumps(jsonable(bot.metadata), indent=2, sort_keys=True))
    else:
        print("<no metadata received>")

    print()
    print("=== containers discovered ===")
    for container in bot.containers:
        print(f"- {container['id']} at {tuple(container['pos'])} "
              f"(chunk {tuple(container['chunk'])})")
        for item in container["items"]:
            line = f"    slot {item['slot']}: {item['id']} x{item['count']}"
            container_component = (item.get("components") or {}).get(
                "minecraft:container")
            if container_component:
                contents = ", ".join(
                    f"{entry['item'].get('id')} x{entry['item'].get('count')}"
                    for entry in container_component
                )
                line += f"  [container: {contents}]"
            print(line)

    print()
    print("=== assertions ===")
    failures = []
    for assertion in report["assertions"]:
        marker = "PASS" if assertion["ok"] else "FAIL"
        print(f"[{marker}] {assertion['name']}")
        if not assertion["ok"]:
            failures.append(assertion)
    if failures:
        print()
        print("=== failures ===")
        for failure in failures:
            print(f"[FAIL] {failure['name']}: "
                  f"{json.dumps(failure['detail'], ensure_ascii=False)[:800]}")
    if report.get("error"):
        print()
        print(f"=== error ===\n{report['error']}")


def main(argv=None) -> int:
    args = parse_args(argv)
    bot = ServuxBot(args)
    exit_code = 1
    try:
        bot.run()
        bot.build_containers()
        bot.run_assertions()
        exit_code = 0 if all(entry["ok"] for entry in bot.assertions) else 1
    except Exception as exc:  # noqa: BLE001 - report every failure
        bot.error = f"{type(exc).__name__}: {exc}"
        log(f"ERROR: {bot.error}")
        if not isinstance(exc, (BotError, ProtocolError)):
            traceback.print_exc()
        bot.build_containers()
        if bot.metadata is not None or bot.chunk_replies:
            try:
                bot.run_assertions()
            except Exception:  # noqa: BLE001
                pass
    finally:
        bot.close()

    report = bot.build_report()
    report_dir = os.path.dirname(os.path.abspath(args.report))
    if report_dir:
        os.makedirs(report_dir, exist_ok=True)
    with open(args.report, "w", encoding="utf-8") as handle:
        json.dump(report, handle, indent=2, ensure_ascii=False)
        handle.write("\n")

    print_summary(bot, report)
    print()
    print(f"report written to {os.path.abspath(args.report)}")
    print(f"exit code: {exit_code}")
    return exit_code


if __name__ == "__main__":
    sys.exit(main())
