from __future__ import annotations

import json
import os
import socket
import struct
import tempfile
import threading
import time
import uuid

from ..log import log
from .base import Adapter

OP_HANDSHAKE = 0
OP_FRAME = 1
ACTIVITY_LISTENING = 2
MAX_FRAME = 1048576


def build_activity(event):
    activity = {
        "type": ACTIVITY_LISTENING,
        "details": event.title[:128],
        "state": (event.artist or "arzxsh")[:128],
        "timestamps": {"start": int(event.started_at * 1000)},
        "instance": False,
    }
    if event.duration_ms > 0:
        activity["timestamps"]["end"] = int(event.started_at * 1000) + event.duration_ms
    if event.cover_url:
        activity["assets"] = {"large_image": event.cover_url}
        if event.album:
            activity["assets"]["large_text"] = event.album[:128]
    return activity


def build_set_activity(event, pid=None):
    return {
        "cmd": "SET_ACTIVITY",
        "args": {
            "pid": pid if pid is not None else os.getpid(),
            "activity": build_activity(event) if event.type == "playing" else None,
        },
        "nonce": uuid.uuid4().hex,
    }


def _ipc_paths():
    bases = []
    for var in ("XDG_RUNTIME_DIR", "TMPDIR", "TMP", "TEMP"):
        value = os.environ.get(var)
        if value:
            bases.append(value)
    bases.append(tempfile.gettempdir())
    seen = set()
    for base in bases:
        if base in seen:
            continue
        seen.add(base)
        for subdir in ("", "app/com.discordapp.Discord", "snap.discord"):
            for index in range(10):
                yield os.path.join(base, subdir, f"discord-ipc-{index}")


class DiscordAdapter(Adapter):
    name = "discord"

    def __init__(self, client_id):
        self.client_id = str(client_id or "").strip()
        self.enabled = bool(self.client_id)
        self.disabled_reason = "" if self.enabled else "DISCORD_CLIENT_ID not set; create an app named arzxsh at discord.com/developers/applications"
        self._sock = None
        self._last_connect_attempt = 0.0
        self._lock = threading.RLock()

    def _send(self, opcode, payload):
        data = json.dumps(payload).encode("utf-8")
        self._sock.sendall(struct.pack("<II", opcode, len(data)) + data)

    def _recv(self):
        header = b""
        while len(header) < 8:
            chunk = self._sock.recv(8 - len(header))
            if not chunk:
                raise ConnectionError("discord ipc closed")
            header += chunk
        opcode, length = struct.unpack("<II", header)
        if opcode not in (OP_HANDSHAKE, OP_FRAME) or length > MAX_FRAME:
            raise ConnectionError("discord ipc protocol error")
        body = b""
        while len(body) < length:
            chunk = self._sock.recv(length - len(body))
            if not chunk:
                raise ConnectionError("discord ipc closed")
            body += chunk
        payload = json.loads(body.decode("utf-8"))
        if isinstance(payload, dict) and payload.get("evt") == "ERROR":
            raise ConnectionError("discord ipc error frame")
        return opcode, payload

    def _connect(self):
        now = time.time()
        if now - self._last_connect_attempt < 5:
            return False
        self._last_connect_attempt = now
        for path in _ipc_paths():
            if not os.path.exists(path):
                continue
            sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            sock.settimeout(3)
            try:
                sock.connect(path)
                self._sock = sock
                self._send(OP_HANDSHAKE, {"v": 1, "client_id": self.client_id})
                self._recv()
                self._last_connect_attempt = 0.0
                log(f"discord: connected via {path}")
                return True
            except (OSError, ConnectionError, ValueError) as exc:
                log(f"discord: connect failed at {path} ({type(exc).__name__}: {exc})")
                sock.close()
                self._sock = None
        log("discord: not reachable (is Discord desktop running?)")
        return False

    def handle(self, event):
        with self._lock:
            return self._handle_locked(event)

    def _handle_locked(self, event):
        if not self.enabled:
            return f"disabled: {self.disabled_reason}"
        for attempt in range(2):
            if self._sock is None and not self._connect():
                return "discord not reachable"
            try:
                self._send(OP_FRAME, build_set_activity(event))
                self._recv()
                return "ok"
            except (OSError, ConnectionError, ValueError) as exc:
                log(f"discord: ipc error ({type(exc).__name__}: {exc}), reconnecting")
                self.close()
                if attempt == 1:
                    return "discord ipc error"
        return "discord ipc error"

    def hide(self):
        from ..events import NowPlayingEvent

        return self.handle(NowPlayingEvent(type="stopped"))

    def close(self):
        with self._lock:
            if self._sock is not None:
                log("discord: disconnected")
                try:
                    self._sock.close()
                except OSError:
                    pass
                self._sock = None
