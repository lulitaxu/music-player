from __future__ import annotations

import json
import os
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

from .adapters.discord import DiscordAdapter
from .adapters.instagram import InstagramAdapter
from .adapters.lastfm import LastFmAdapter
from .events import EventError, NowPlayingEvent

MAX_BODY = 16384
DEFAULT_DISCORD_CLIENT_ID = "1581060429185032365"
DEFAULT_DISCORD_PUBLIC_KEY = (
    "856149d2a5bfdc358d017b2562d9d3cff494d318240e43808026b7f8037adce6"
)
HIDE_SCOPES = ("song", "hour", "session")


def discord_client_id():
    return os.environ.get("DISCORD_CLIENT_ID", DEFAULT_DISCORD_CLIENT_ID)


def discord_public_key():
    return os.environ.get("DISCORD_PUBLIC_KEY", DEFAULT_DISCORD_PUBLIC_KEY)


def default_adapters():
    return [
        DiscordAdapter(discord_client_id()),
        InstagramAdapter(
            dry_run=os.environ.get("ARZXSH_IG_DRY_RUN", "1") != "0",
            min_interval=int(os.environ.get("ARZXSH_IG_MIN_INTERVAL", "180")),
        ),
        LastFmAdapter(),
    ]


class PrivacyState:
    def __init__(self, clock=time.time):
        self.clock = clock
        self.hidden_track_key = None
        self.hidden_until = 0.0
        self.private_session = False
        self._lock = threading.Lock()

    def hide(self, scope, track_key=None, duration_s=None):
        with self._lock:
            if scope == "song":
                self.hidden_track_key = track_key
            elif scope == "hour":
                seconds = duration_s if duration_s and 0 < duration_s <= 86400 else 3600
                self.hidden_until = self.clock() + seconds
            elif scope == "session":
                self.private_session = True
            return self.snapshot_locked()

    def unhide(self):
        with self._lock:
            self.hidden_track_key = None
            self.hidden_until = 0.0
            self.private_session = False
            return self.snapshot_locked()

    def suppresses(self, event):
        with self._lock:
            if event.type != "playing":
                return False
            if self.private_session:
                return True
            if self.clock() < self.hidden_until:
                return True
            if self.hidden_track_key:
                if event.track_key == self.hidden_track_key:
                    return True
                self.hidden_track_key = None
            return False

    def snapshot_locked(self):
        return {
            "hidden_track": bool(self.hidden_track_key),
            "hidden_until": self.hidden_until or None,
            "private_session": self.private_session,
        }

    def snapshot(self):
        with self._lock:
            return self.snapshot_locked()


def make_handler(adapters, token="", privacy=None):
    privacy = privacy or PrivacyState()

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def _reply(self, status, payload):
            body = json.dumps(payload).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def _authorized(self):
            return not token or self.headers.get("X-Presence-Token", "") == token

        def _read_json(self):
            length = int(self.headers.get("Content-Length") or 0)
            if length <= 0 or length > MAX_BODY:
                return None
            return json.loads(self.rfile.read(length).decode("utf-8"))

        def do_GET(self):
            if self.path == "/health":
                self._reply(200, {
                    "ok": True,
                    "adapters": {a.name: a.enabled for a in adapters},
                    "disabled_reasons": {
                        a.name: a.disabled_reason for a in adapters
                        if not a.enabled and a.disabled_reason
                    },
                    "privacy": privacy.snapshot(),
                })
            else:
                self._reply(404, {"ok": False, "error": "not found"})

        def do_POST(self):
            if self.path not in ("/now-playing", "/hide", "/unhide"):
                self._reply(404, {"ok": False, "error": "not found"})
                return
            if not self._authorized():
                self._reply(401, {"ok": False, "error": "unauthorized"})
                return
            try:
                data = self._read_json()
            except (ValueError, UnicodeDecodeError):
                data = None
            if not isinstance(data, dict):
                self._reply(400, {"ok": False, "error": "JSON object body required"})
                return
            if self.path == "/unhide":
                self._reply(200, {"ok": True, "privacy": privacy.unhide()})
                return
            if self.path == "/hide":
                scope = data.get("scope", "song")
                if scope not in HIDE_SCOPES:
                    self._reply(400, {"ok": False, "error": f"scope must be one of {HIDE_SCOPES}"})
                    return
                track_key = None
                if scope == "song":
                    title = str(data.get("title") or "").strip().lower()
                    artist = str(data.get("artist") or "").strip().lower()
                    if not title:
                        self._reply(400, {"ok": False, "error": "title is required to hide a song"})
                        return
                    track_key = f"{title}|{artist}"
                duration_s = data.get("duration_s")
                if duration_s is not None and not isinstance(duration_s, (int, float)):
                    duration_s = None
                state = privacy.hide(scope, track_key, duration_s)
                results = {}
                for adapter in adapters:
                    try:
                        results[adapter.name] = adapter.hide()
                    except Exception as exc:
                        results[adapter.name] = f"error: {type(exc).__name__}"
                self._reply(200, {"ok": True, "privacy": state, "results": results})
                return
            try:
                event = NowPlayingEvent.from_dict(data)
            except EventError as exc:
                self._reply(400, {"ok": False, "error": str(exc)})
                return
            if privacy.suppresses(event):
                self._reply(200, {"ok": True, "hidden": True, "results": {}})
                return
            results = {}
            for adapter in adapters:
                if event.services.get(adapter.name) is False:
                    results[adapter.name] = "off in privacy settings"
                    if event.type == "playing":
                        try:
                            adapter.hide()
                        except Exception:
                            pass
                    continue
                try:
                    results[adapter.name] = adapter.handle(event)
                except Exception as exc:
                    results[adapter.name] = f"error: {type(exc).__name__}"
            self._reply(200, {"ok": True, "results": results})

    return Handler


def main():
    host = os.environ.get("ARZXSH_PRESENCE_HOST", "127.0.0.1")
    port = int(os.environ.get("ARZXSH_PRESENCE_PORT", "8799"))
    token = os.environ.get("ARZXSH_PRESENCE_TOKEN", "")
    if host not in ("127.0.0.1", "localhost", "::1") and not token:
        raise SystemExit("refusing non-localhost bind without ARZXSH_PRESENCE_TOKEN")
    adapters = default_adapters()
    privacy = PrivacyState()
    server = ThreadingHTTPServer((host, port), make_handler(adapters, token, privacy))
    stop_flush = threading.Event()

    def flush_loop():
        while not stop_flush.wait(2):
            for adapter in adapters:
                try:
                    result = adapter.flush()
                except Exception:
                    result = None
                if result:
                    print(f"  {adapter.name}: {result}", flush=True)

    threading.Thread(target=flush_loop, daemon=True).start()
    print(f"arzxsh-presence listening on http://{host}:{port}")
    for adapter in adapters:
        state = "enabled" if adapter.enabled else f"disabled ({adapter.disabled_reason})"
        print(f"  {adapter.name}: {state}")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        stop_flush.set()
        for adapter in adapters:
            adapter.close()
        server.server_close()


if __name__ == "__main__":
    main()
