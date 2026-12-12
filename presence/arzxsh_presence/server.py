from __future__ import annotations

import hmac
import json
import os
import signal
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlsplit

from .adapters.discord import DiscordAdapter
from .adapters.instagram import InstagramAdapter
from .adapters.lastfm import LastFmAdapter
from .events import EventError, NowPlayingEvent, track_key_for
from .log import log, log_error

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


def _env_int(name, default):
    try:
        return int(os.environ.get(name, default))
    except (TypeError, ValueError):
        return default


def default_adapters():
    return [
        DiscordAdapter(discord_client_id()),
        InstagramAdapter(
            dry_run=os.environ.get("ARZXSH_IG_DRY_RUN", "1") != "0",
            min_interval=_env_int("ARZXSH_IG_MIN_INTERVAL", 180),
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
                valid = (
                    isinstance(duration_s, (int, float))
                    and not isinstance(duration_s, bool)
                    and 0 < duration_s <= 86400
                )
                seconds = duration_s if valid else 3600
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
        if self.hidden_until and self.clock() >= self.hidden_until:
            self.hidden_until = 0.0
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
    dispatch_lock = threading.Lock()

    class Handler(BaseHTTPRequestHandler):
        server_version = "arzxsh-presence"
        sys_version = ""
        timeout = 15

        def log_message(self, *args):
            pass

        def _cors_origin(self):
            origin = (self.headers.get("Origin") or "").strip()
            if not origin:
                return None
            try:
                parts = urlsplit(origin)
            except ValueError:
                return None
            if parts.scheme not in ("http", "https") or not parts.hostname:
                return None
            hostname = parts.hostname.lower()
            if hostname in ("127.0.0.1", "localhost", "::1") or hostname.endswith(".local"):
                return origin
            return None

        def _reply(self, status, payload):
            body = json.dumps(payload, default=str).encode("utf-8")
            try:
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                origin = self._cors_origin()
                if origin:
                    self.send_header("Access-Control-Allow-Origin", origin)
                    self.send_header("Vary", "Origin")
                self.end_headers()
                self.wfile.write(body)
            except OSError:
                pass

        def do_OPTIONS(self):
            origin = self._cors_origin()
            if self._path() not in ("/health", "/now-playing", "/hide", "/unhide") or not origin:
                self._reply(403, {"ok": False, "error": "origin not allowed"})
                return
            try:
                self.send_response(204)
                self.send_header("Access-Control-Allow-Origin", origin)
                self.send_header("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
                self.send_header(
                    "Access-Control-Allow-Headers", "Content-Type, X-Presence-Token")
                self.send_header("Access-Control-Max-Age", "600")
                self.send_header("Content-Length", "0")
                self.send_header("Vary", "Origin")
                self.end_headers()
            except OSError:
                pass

        def _authorized(self):
            if not token:
                return True
            supplied = self.headers.get("X-Presence-Token", "")
            return hmac.compare_digest(
                supplied.encode("utf-8", "surrogateescape"),
                token.encode("utf-8", "surrogateescape"),
            )

        def _host_allowed(self):
            if token:
                return True
            host = (self.headers.get("Host") or "").strip().lower()
            if host.startswith("["):
                hostname = host[1:].split("]", 1)[0]
            elif host.count(":") == 1:
                hostname = host.rsplit(":", 1)[0]
            else:
                hostname = host
            return hostname in ("127.0.0.1", "localhost", "::1")

        def _path(self):
            try:
                return urlsplit(self.path).path
            except ValueError:
                return ""

        def _read_json(self):
            length = int(self.headers.get("Content-Length") or 0)
            if length <= 0 or length > MAX_BODY:
                return None
            return json.loads(self.rfile.read(length).decode("utf-8"))

        def do_GET(self):
            if self._path() != "/health":
                self._reply(404, {"ok": False, "error": "not found"})
                return
            if not self._host_allowed() or not self._authorized():
                self._reply(401, {"ok": False, "error": "unauthorized"})
                return
            self._reply(200, {
                "ok": True,
                "adapters": {a.name: a.enabled for a in adapters},
                "disabled_reasons": {
                    a.name: a.disabled_reason for a in adapters
                    if not a.enabled and a.disabled_reason
                },
                "privacy": privacy.snapshot(),
            })

        def do_POST(self):
            path = self._path()
            if path not in ("/now-playing", "/hide", "/unhide"):
                self._reply(404, {"ok": False, "error": "not found"})
                return
            if not self._host_allowed() or not self._authorized():
                self._reply(401, {"ok": False, "error": "unauthorized"})
                return
            content_type = (self.headers.get("Content-Type") or "").split(";", 1)[0].strip().lower()
            if content_type != "application/json":
                self._reply(415, {"ok": False, "error": "Content-Type must be application/json"})
                return
            try:
                data = self._read_json()
            except (ValueError, UnicodeDecodeError):
                data = None
            if not isinstance(data, dict):
                self._reply(400, {"ok": False, "error": "JSON object body required"})
                return
            with dispatch_lock:
                self._dispatch(path, data)

        def _dispatch(self, path, data):
            if path == "/unhide":
                state = privacy.unhide()
                log("unhide: presence visible again")
                self._reply(200, {"ok": True, "privacy": state})
                return
            if path == "/hide":
                scope = data.get("scope", "song")
                if scope not in HIDE_SCOPES:
                    self._reply(400, {"ok": False, "error": f"scope must be one of {HIDE_SCOPES}"})
                    return
                track_key = None
                if scope == "song":
                    title = data.get("title")
                    artist = data.get("artist") or ""
                    if not isinstance(title, str) or not title.strip():
                        self._reply(400, {"ok": False, "error": "title is required to hide a song"})
                        return
                    if not isinstance(artist, str):
                        self._reply(400, {"ok": False, "error": "artist must be a string"})
                        return
                    track_key = track_key_for(title, artist)
                state = privacy.hide(scope, track_key, data.get("duration_s"))
                log(f"hide: scope={scope}")
                results = {}
                for adapter in adapters:
                    try:
                        results[adapter.name] = adapter.hide()
                    except Exception as exc:
                        results[adapter.name] = f"error: {type(exc).__name__}"
                    log(f"  {adapter.name}: {results[adapter.name]}")
                self._reply(200, {"ok": True, "privacy": state, "results": results})
                return
            try:
                event = NowPlayingEvent.from_dict(data)
            except EventError as exc:
                self._reply(400, {"ok": False, "error": str(exc)})
                return
            if privacy.suppresses(event):
                log("hidden event suppressed")
                self._reply(200, {"ok": True, "hidden": True, "results": {}})
                return
            log(f"event: {event.type} source={event.source} title={event.title!r} artist={event.artist!r}")
            results = {}
            for adapter in adapters:
                if event.services.get(adapter.name) is False:
                    try:
                        adapter.hide()
                        results[adapter.name] = "off in privacy settings"
                    except Exception as exc:
                        results[adapter.name] = (
                            f"off in privacy settings; clear failed ({type(exc).__name__})"
                        )
                    log(f"  {adapter.name}: {results[adapter.name]}")
                    continue
                try:
                    results[adapter.name] = adapter.handle(event)
                except Exception as exc:
                    results[adapter.name] = f"error: {type(exc).__name__}"
                log(f"  {adapter.name}: {results[adapter.name]}")
            self._reply(200, {"ok": True, "results": results})

    return Handler

def main():
    host = os.environ.get("ARZXSH_PRESENCE_HOST", "127.0.0.1")
    try:
        port = int(os.environ.get("ARZXSH_PRESENCE_PORT", "8799"))
    except ValueError:
        log_error("ARZXSH_PRESENCE_PORT must be a number")
        raise SystemExit(78) from None
    if not 0 <= port <= 65535:
        log_error("ARZXSH_PRESENCE_PORT out of range")
        raise SystemExit(78)
    token = os.environ.get("ARZXSH_PRESENCE_TOKEN", "")
    if host not in ("127.0.0.1", "localhost", "::1") and not token:
        log_error("refusing non-localhost bind without ARZXSH_PRESENCE_TOKEN")
        raise SystemExit(78)
    adapters = default_adapters()
    privacy = PrivacyState()
    server = ThreadingHTTPServer((host, port), make_handler(adapters, token, privacy))
    server.daemon_threads = True
    stop_flush = threading.Event()

    def flush_loop():
        while not stop_flush.wait(2):
            for adapter in adapters:
                try:
                    result = adapter.flush()
                except Exception:
                    result = None
                if result:
                    log(f"  {adapter.name}: {result}")

    threading.Thread(target=flush_loop, daemon=True).start()

    def request_shutdown(signum, frame):
        threading.Thread(target=server.shutdown, daemon=True).start()

    signal.signal(signal.SIGTERM, request_shutdown)
    signal.signal(signal.SIGINT, request_shutdown)
    log(f"arzxsh-presence listening on http://{host}:{port}")
    for adapter in adapters:
        state = "enabled" if adapter.enabled else f"disabled ({adapter.disabled_reason})"
        log(f"  {adapter.name}: {state}")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        stop_flush.set()
        for adapter in adapters:
            try:
                result = adapter.close()
            except Exception:
                result = None
            if result:
                log(f"  {adapter.name}: {result}")
        server.server_close()


if __name__ == "__main__":
    main()
