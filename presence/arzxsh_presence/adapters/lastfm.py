from __future__ import annotations

import hashlib
import os
import urllib.parse
import urllib.request

from .base import Adapter

API_ROOT = "https://ws.audioscrobbler.com/2.0/"


def api_signature(params, secret):
    base = "".join(f"{key}{params[key]}" for key in sorted(params) if key not in ("format", "callback"))
    return hashlib.md5((base + secret).encode("utf-8")).hexdigest()


class LastFmAdapter(Adapter):
    name = "lastfm"

    def __init__(self, api_key=None, api_secret=None, session_key=None):
        self.api_key = api_key or os.environ.get("LASTFM_API_KEY", "")
        self.api_secret = api_secret or os.environ.get("LASTFM_API_SECRET", "")
        self.session_key = session_key or os.environ.get("LASTFM_SESSION_KEY", "")
        self.enabled = bool(self.api_key and self.api_secret and self.session_key)
        self.disabled_reason = "" if self.enabled else "Last.fm keys not set"
        self._last_track_key = None

    def build_scrobble_params(self, event):
        params = {
            "method": "track.scrobble",
            "api_key": self.api_key,
            "sk": self.session_key,
            "artist": event.artist,
            "track": event.title,
            "timestamp": str(int(event.started_at)),
        }
        if event.album:
            params["album"] = event.album
        if event.duration_ms:
            params["duration"] = str(event.duration_ms // 1000)
        params["api_sig"] = api_signature(params, self.api_secret)
        params["format"] = "json"
        return params

    def handle(self, event):
        if not self.enabled:
            return "disabled"
        if event.type != "playing" or not event.artist:
            return "ignored"
        if event.track_key == self._last_track_key:
            return "duplicate"
        data = urllib.parse.urlencode(self.build_scrobble_params(event)).encode("utf-8")
        request = urllib.request.Request(API_ROOT, data=data)
        try:
            with urllib.request.urlopen(request, timeout=10) as response:
                response.read()
        except OSError as exc:
            return f"lastfm error: {type(exc).__name__}"
        self._last_track_key = event.track_key
        return "ok"


    def hide(self):
        return "past scrobbles cannot be removed here; future plays are suppressed by the bridge"
