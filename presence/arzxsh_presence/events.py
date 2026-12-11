from __future__ import annotations

import time
from dataclasses import dataclass, field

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
    value = " ".join(value.split())
    if required and not value:
        raise EventError(f"{name} is required")
    return value[:MAX_TEXT]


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
        return f"{self.title.strip().lower()}|{self.artist.strip().lower()}"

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
        duration_ms = data.get("duration_ms", 0)
        if not isinstance(duration_ms, int) or isinstance(duration_ms, bool):
            raise EventError("duration_ms must be an integer")
        if duration_ms < 0 or duration_ms > 24 * 60 * 60 * 1000:
            raise EventError("duration_ms out of range")
        raw_services = data.get("services") or {}
        if not isinstance(raw_services, dict):
            raise EventError("services must be an object")
        services = {
            name: bool(raw_services[name])
            for name in ("discord", "instagram", "lastfm")
            if name in raw_services
        }
        ig_audience = data.get("ig_audience") or ""
        if ig_audience not in ("", "followers", "close_friends"):
            raise EventError("ig_audience must be followers or close_friends")
        cover_url = _clean_text(data.get("cover_url"), "cover_url")
        if cover_url and not cover_url.startswith(("https://", "http://")):
            raise EventError("cover_url must be http(s)")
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
