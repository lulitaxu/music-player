from __future__ import annotations

import json
import os
import time
import urllib.parse
import urllib.request
from concurrent.futures import ThreadPoolExecutor

DEFAULT_URL = "http://127.0.0.1:8799"
_state = {"hide_until": 0.0, "hidden_track_key": None, "hidden_track": None}
_executor = ThreadPoolExecutor(max_workers=1, thread_name_prefix="presence")


def endpoint_for(raw_url):
    raw = str(raw_url or "").strip() or DEFAULT_URL
    try:
        parts = urllib.parse.urlsplit(raw)
    except ValueError:
        return None
    if parts.scheme not in ("http", "https") or not parts.hostname:
        return None
    if parts.username or parts.password:
        return None
    try:
        port = parts.port
    except ValueError:
        return None
    if port is not None and not 1 <= port <= 65535:
        return None
    path = parts.path if parts.path not in ("", "/") else "/now-playing"
    return urllib.parse.urlunsplit((parts.scheme, parts.netloc, path, "", ""))


def build_event(event_type, track=None, store=None):
    body = {"type": event_type, "source": "cli"}
    if store is not None:
        body["services"] = {
            "discord": bool(store.setting("presence_discord")),
            "instagram": bool(store.setting("presence_instagram")),
            "lastfm": bool(store.setting("presence_lastfm")),
        }
        audience = store.setting("presence_audience")
        body["ig_audience"] = audience if audience in ("followers", "close_friends") else "followers"
    if track:
        body["title"] = str(track.get("title") or "")[:300]
        body["artist"] = str(track.get("artist") or "")[:300]
        body["album"] = str(track.get("album") or "")[:300]
        artwork = track.get("artwork")
        if isinstance(artwork, str) and artwork.startswith(("https://", "http://")):
            body["cover_url"] = artwork[:1000]
        body["started_at"] = time.time()
        try:
            body["duration_ms"] = max(0, int(float(track.get("duration_s") or 0) * 1000))
        except (TypeError, ValueError):
            body["duration_ms"] = 0
    return body


def _send(endpoint, token, body):
    data = json.dumps(body).encode("utf-8")
    request = urllib.request.Request(
        endpoint, data=data, headers={"Content-Type": "application/json"})
    if token:
        request.add_header("X-Presence-Token", str(token)[:300])
    try:
        with urllib.request.urlopen(request, timeout=0.8) as response:
            response.read(1024)
    except Exception:
        pass


def _track_key(track):
    if not track:
        return None
    return f"{str(track.get('title') or '').strip().lower()}|{str(track.get('artist') or '').strip().lower()}"


def _private(store):
    if os.environ.get("ARZXSH_PRESENCE_PRIVATE") == "1":
        return True
    try:
        return bool(store.setting("presence_private"))
    except Exception:
        return False


def _suppressed(store, track):
    if _private(store):
        return True
    if time.time() < _state["hide_until"]:
        return True
    hidden = _state["hidden_track_key"]
    if hidden and track:
        if _track_key(track) == hidden:
            return True
        _state["hidden_track_key"] = None
        _state["hidden_track"] = None
    return False


def _post_path(store, path, body):
    try:
        if not store.setting("presence_enabled"):
            return
        endpoint = endpoint_for(store.setting("presence_url"))
        if not endpoint:
            return
        parts = urllib.parse.urlsplit(endpoint)
        target = urllib.parse.urlunsplit((parts.scheme, parts.netloc, path, "", ""))
        token = store.setting("presence_token") or ""
    except Exception:
        return
    _executor.submit(_send, target, token, body)


def hide_presence(store, scope, track=None):
    if scope == "song":
        _state["hidden_track_key"] = _track_key(track)
        _state["hidden_track"] = (
            (str(track.get("title") or ""), str(track.get("artist") or ""))
            if track else None)
    elif scope == "hour":
        _state["hide_until"] = time.time() + 3600
    body = {"scope": scope}
    if scope == "song" and track:
        body["title"] = str(track.get("title") or "")
        body["artist"] = str(track.get("artist") or "")
    _post_path(store, "/hide", body)


def unhide_presence(store):
    remaining = _state["hide_until"] - time.time()
    if remaining <= 0:
        _state["hide_until"] = 0.0
    hidden_track = _state["hidden_track"]
    _post_path(store, "/unhide", {})
    if remaining > 0:
        _post_path(store, "/hide", {"scope": "hour", "duration_s": remaining})
    if hidden_track and hidden_track[0]:
        _post_path(store, "/hide", {
            "scope": "song", "title": hidden_track[0], "artist": hidden_track[1]})


def bridge_running(store):
    try:
        endpoint = endpoint_for(store.setting("presence_url"))
        if not endpoint:
            return False
        parts = urllib.parse.urlsplit(endpoint)
        target = urllib.parse.urlunsplit((parts.scheme, parts.netloc, "/health", "", ""))
        request = urllib.request.Request(target, method="GET")
        token = store.setting("presence_token") or ""
        if token:
            request.add_header("X-Presence-Token", str(token)[:300])
        with urllib.request.urlopen(request, timeout=1.5) as response:
            response.read(1024)
            return 200 <= response.status < 300
    except Exception:
        return False


def post_presence(store, event_type, track=None):
    try:
        if not store.setting("presence_enabled"):
            return
        if event_type == "playing" and _suppressed(store, track):
            return
        endpoint = endpoint_for(store.setting("presence_url"))
        if not endpoint:
            return
        body = build_event(event_type, track, store)
        token = store.setting("presence_token") or ""
    except Exception:
        return
    _executor.submit(_send, endpoint, token, body)
