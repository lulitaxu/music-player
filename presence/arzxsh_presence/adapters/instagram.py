from __future__ import annotations

import os
import threading
import time

from .base import Adapter

NOTE_LIMIT = 60
DEFAULT_MIN_INTERVAL = 180
AUTH_ERROR_MARKERS = ("login", "challenge", "unauthorized", "auth", "checkpoint", "session")


def format_note(title, artist):
    text = f"\U0001f3a7 {title} - {artist}" if artist else f"\U0001f3a7 {title}"
    if len(text) <= NOTE_LIMIT:
        return text
    return text[: NOTE_LIMIT - 1].rstrip() + "\u2026"


class InstagramAdapter(Adapter):
    name = "instagram"

    def __init__(self, session_file=None, dry_run=True, min_interval=DEFAULT_MIN_INTERVAL,
                 audience=None, clock=time.time):
        self.session_file = session_file or os.environ.get("ARZXSH_IG_SESSION_FILE", "")
        self.dry_run = dry_run
        try:
            parsed_interval = int(min_interval)
        except (TypeError, ValueError, OverflowError):
            parsed_interval = DEFAULT_MIN_INTERVAL
        if isinstance(min_interval, bool):
            parsed_interval = DEFAULT_MIN_INTERVAL
        self.min_interval = max(60, parsed_interval)
        raw_audience = audience or os.environ.get("ARZXSH_IG_AUDIENCE", "followers")
        self.audience = raw_audience if raw_audience in ("followers", "close_friends") else "followers"
        self.clock = clock
        self.enabled = bool(self.session_file) or dry_run
        self.disabled_reason = "" if self.enabled else "no session file configured and dry-run is off"
        self._last_posted_at = 0.0
        self._last_track_key = None
        self._pending = None
        self._pending_retries = 0
        self._client = None
        self._last_note_id = None
        self._lock = threading.Lock()

    def _disable(self, reason):
        self.enabled = False
        self.disabled_reason = reason
        self._pending = None
        self._client = None
        return f"disabled: {reason}"

    def _load_client(self):
        if self._client is not None:
            return self._client
        from instagrapi import Client

        client = Client()
        client.load_settings(self.session_file)
        self._client = client
        return client

    def _post(self, event):
        note = format_note(event.title, event.artist)
        if self.dry_run:
            self._last_posted_at = self.clock()
            self._last_track_key = event.track_key
            return f"dry-run: would post note {note!r}"
        if not self.session_file:
            return self._disable("no session file configured")
        if not os.path.isfile(self.session_file):
            return self._disable("session file not found; run scripts/setup_instagram_session.py")
        try:
            client = self._load_client()
        except ImportError:
            return self._disable("instagrapi is not installed; pip install instagrapi")
        except Exception as exc:
            return self._disable(f"session could not be loaded ({type(exc).__name__}); re-run setup")
        audience_name = getattr(event, "ig_audience", "") or self.audience
        try:
            try:
                from instagrapi.mixins.note import NoteAudience

                audience = (
                    NoteAudience.CLOSE_FRIENDS
                    if audience_name == "close_friends"
                    else NoteAudience.MUTUAL_FOLLOWERS
                )
            except Exception:
                audience = 1 if audience_name == "close_friends" else 0
            created = client.create_note(note, audience=audience)
            if isinstance(created, dict):
                self._last_note_id = created.get("id")
            else:
                self._last_note_id = getattr(created, "id", None)
        except Exception as exc:
            if any(marker in type(exc).__name__.lower() for marker in AUTH_ERROR_MARKERS):
                return self._disable(f"session rejected ({type(exc).__name__}); re-run setup")
            self._last_posted_at = self.clock()
            self._pending_retries += 1
            if self._pending_retries >= 3:
                self._pending = None
                return f"instagram error: {type(exc).__name__}"
            self._pending = event
            return f"instagram error: {type(exc).__name__}; queued for retry"
        self._last_posted_at = self.clock()
        self._last_track_key = event.track_key
        return "ok"

    def handle(self, event):
        with self._lock:
            if not self.enabled:
                return f"disabled: {self.disabled_reason}" if self.disabled_reason else "disabled"
            if event.type != "playing":
                self._pending = None
                self._pending_retries = 0
                return "ignored"
            if event.track_key == self._last_track_key:
                self._pending = None
                self._pending_retries = 0
                return "duplicate"
            now = self.clock()
            self._pending_retries = 0
            if now - self._last_posted_at < self.min_interval:
                self._pending = event
                return "queued: latest track held until the note interval passes"
            self._pending = None
            return self._post(event)

    def flush(self):
        with self._lock:
            if not self.enabled or self._pending is None:
                return None
            event = self._pending
            if event.track_key == self._last_track_key:
                self._pending = None
                return None
            now = self.clock()
            if now - self._last_posted_at < self.min_interval:
                return None
            self._pending = None
            return self._post(event)


    def hide(self):
        with self._lock:
            self._pending = None
            self._pending_retries = 0
            if self.dry_run:
                self._last_track_key = None
                return "dry-run: note would be deleted and updates stopped"
            if self._last_note_id is None:
                return "no posted note to delete; updates stopped"
            try:
                client = self._load_client()
                client.delete_note(self._last_note_id)
            except Exception as exc:
                return f"note delete failed ({type(exc).__name__}); it expires within 24 hours"
            self._last_note_id = None
            self._last_track_key = None
            return "note deleted"

    def close(self):
        with self._lock:
            self._pending = None
            self._pending_retries = 0
