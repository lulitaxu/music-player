from __future__ import annotations

import time
from dataclasses import dataclass, field
from urllib.parse import urlsplit

EVENT_TYPES = ("playing", "paused", "stopped")
SOURCES = ("android", "desktop", "cli", "unknown")
MAX_TEXT = 300


class EventError(ValueError):
    pass


def _clean_text(value, name, required=False):
    if value is None:
        if required:
            raise EventError(f"{name} is required")
        return ""
    if not isinstance(value, str):
        raise EventError(f"{name} must be a string")
    value = "".join(ch for ch in " ".join(value.split()) if ch >= " " and ch != "\x7f")
    if required and not value:
        raise EventError(f"{name} is required")
    return value[:MAX_TEXT]


def track_key_for(title, artist):
    def part(value):
        cleaned = "".join(ch for ch in " ".join(str(value or "").split()) if ch >= " " and ch != "\x7f")
        return cleaned.lower()[:MAX_TEXT]

    return f"{part(title)}|{part(artist)}"


@dataclass
class NowPlayingEvent:
    type: str = "playing"
    title: str = ""
    artist: str = ""
    album: str = ""
    cover_url: str = ""
    started_at: float = field(default_factory=time.time)
    duration_ms: int = 0
    source: str = "unknown"
    services: dict = field(default_factory=dict)
    ig_audience: str = ""

    @property
    def track_key(self):
        return track_key_for(self.title, self.artist)

    @classmethod
    def from_dict(cls, data):
        if not isinstance(data, dict):
            raise EventError("event must be a JSON object")
        event_type = data.get("type", "playing")
        if event_type not in EVENT_TYPES:
            raise EventError(f"type must be one of {EVENT_TYPES}")
        source = data.get("source", "unknown")
        if source not in SOURCES:
            source = "unknown"
        started_at = data.get("started_at", time.time())
        if not isinstance(started_at, (int, float)) or isinstance(started_at, bool):
            raise EventError("started_at must be a number")
        if not 0 <= started_at <= 4102444800:
            raise EventError("started_at out of range")
        duration_ms = data.get("duration_ms", 0)
        if not isinstance(duration_ms, int) or isinstance(duration_ms, bool):
            raise EventError("duration_ms must be an integer")
        if duration_ms < 0 or duration_ms > 24 * 60 * 60 * 1000:
            raise EventError("duration_ms out of range")
        raw_services = data.get("services") or {}
        if not isinstance(raw_services, dict):
            raise EventError("services must be an object")
        services = {}
        for name in ("discord", "instagram", "lastfm"):
            if name in raw_services:
                if not isinstance(raw_services[name], bool):
                    raise EventError(f"services.{name} must be a boolean")
                services[name] = raw_services[name]
        ig_audience = data.get("ig_audience") or ""
        if not isinstance(ig_audience, str) or ig_audience not in ("", "followers", "close_friends"):
            raise EventError("ig_audience must be followers or close_friends")
        raw_cover = data.get("cover_url")
        if isinstance(raw_cover, str) and any(ch.isspace() or ch < " " for ch in raw_cover):
            raise EventError("cover_url must be http(s)")
        cover_url = _clean_text(raw_cover, "cover_url")
        if cover_url:
            try:
                parts = urlsplit(cover_url)
                has_credentials = bool(parts.username or parts.password)
            except ValueError:
                raise EventError("cover_url must be http(s)") from None
            if parts.scheme not in ("https", "http") or not parts.netloc or has_credentials:
                raise EventError("cover_url must be http(s) without credentials")
        return cls(
            type=event_type,
            title=_clean_text(data.get("title"), "title", required=event_type == "playing"),
            artist=_clean_text(data.get("artist"), "artist"),
            album=_clean_text(data.get("album"), "album"),
            cover_url=cover_url,
            started_at=float(started_at),
            duration_ms=duration_ms,
            source=source,
            services=services,
            ig_audience=ig_audience,
        )

    def to_dict(self):
        return {
            "type": self.type,
            "title": self.title,
            "artist": self.artist,
            "album": self.album,
            "cover_url": self.cover_url,
            "started_at": self.started_at,
            "duration_ms": self.duration_ms,
            "source": self.source,
            "services": self.services,
            "ig_audience": self.ig_audience,
        }
