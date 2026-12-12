from __future__ import annotations

import difflib
import json
import os
import re
import threading
import time
import unicodedata

from .base import Adapter

NOTE_LIMIT = 60
DEFAULT_MIN_INTERVAL = 180
AUTH_ERROR_MARKERS = ("login", "challenge", "unauthorized", "auth", "checkpoint", "session")
CACHE_LIMIT = 500
NEGATIVE_CACHE_TTL = 7 * 24 * 3600
TITLE_MATCH_FLOOR = 0.72
ARTIST_MATCH_FLOOR = 0.55
_BRACKETED = re.compile(r"[\(\[\{]([^\)\]\}]*)[\)\]\}]")
_BRACKET_NOISE = re.compile(
    r"\b(official|audio|video|lyric|lyrics|visualizer|remaster(ed)?|hd|4k)\b")
_FEATURING = re.compile(r"\b(feat|ft|featuring|with)\b.*$")
_SUFFIX = re.compile(
    r"\b(official|audio|video|lyric|lyrics|visualizer|remaster(ed)?|sped up|slowed|"
    r"reverb|extended|radio edit|single version|album version)\b.*$"
)


def format_note(title, artist):
    text = f"\U0001f3a7 {title} - {artist}" if artist else f"\U0001f3a7 {title}"
    if len(text) <= NOTE_LIMIT:
        return text
    return text[: NOTE_LIMIT - 1].rstrip() + "\u2026"


def _strip_tail(pattern, text):
    match = pattern.search(text)
    if match and match.start() > 0 and text[: match.start()].strip():
        return text[: match.start()]
    return text


def normalize(text):
    folded = unicodedata.normalize("NFKD", str(text or ""))
    folded = "".join(ch for ch in folded if not unicodedata.combining(ch)).casefold()

    def bracket(match):
        return " " if _BRACKET_NOISE.search(match.group(1)) else f" {match.group(1)} "

    folded = _BRACKETED.sub(bracket, folded)
    folded = _strip_tail(_FEATURING, folded)
    folded = _strip_tail(_SUFFIX, folded)
    folded = re.sub(r"[^\w]+", " ", folded, flags=re.UNICODE)
    return " ".join(folded.split())


def _similarity(left, right):
    a, b = normalize(left), normalize(right)
    if not a or not b:
        return 0.0
    if a == b or a.replace(" ", "") == b.replace(" ", ""):
        return 1.0
    ratio = difflib.SequenceMatcher(None, a, b).ratio()
    spaceless = difflib.SequenceMatcher(None, a.replace(" ", ""), b.replace(" ", "")).ratio()
    tokens_a, tokens_b = set(a.split()), set(b.split())
    overlap = 2 * len(tokens_a & tokens_b) / max(1, len(tokens_a) + len(tokens_b))
    return max(ratio, spaceless, overlap)


def _track_field(track, *names):
    for name in names:
        value = track.get(name) if isinstance(track, dict) else getattr(track, name, None)
        if value:
            return value
    return ""


def track_title(track):
    return str(_track_field(track, "title", "name"))


def track_artist(track):
    return str(_track_field(track, "display_artist", "artist", "subtitle"))


def match_score(title, artist, track):
    title_sim = _similarity(title, track_title(track))
    if title_sim < TITLE_MATCH_FLOOR:
        return None
    if artist:
        artist_sim = _similarity(artist, track_artist(track))
        if artist_sim < ARTIST_MATCH_FLOOR:
            return None
    else:
        artist_sim = 0.0
    return title_sim * 2 + artist_sim


def best_match(title, artist, tracks):
    scored = []
    for track in tracks or []:
        score = match_score(title, artist, track)
        if score is not None:
            scored.append((score, track))
    if not scored:
        return None
    scored.sort(key=lambda item: item[0], reverse=True)
    return scored[0][1]


def cacheable_track(track):
    highlights = _track_field(track, "highlight_start_times_in_ms") or []
    return {
        "id": str(_track_field(track, "id")),
        "audio_asset_id": _track_field(track, "audio_asset_id"),
        "audio_cluster_id": _track_field(track, "audio_cluster_id"),
        "title": track_title(track),
        "display_artist": track_artist(track),
        "highlight_start_times_in_ms": [int(v) for v in highlights if str(v).isdigit()][:5],
    }


class InstagramAdapter(Adapter):
    name = "instagram"

    def __init__(self, session_file=None, dry_run=True, min_interval=DEFAULT_MIN_INTERVAL,
                 audience=None, clock=time.time, music_notes=None, cache_file=None,
                 state_file=None):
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
        if music_notes is None:
            music_notes = os.environ.get("ARZXSH_IG_MUSIC_NOTES", "1") != "0"
        self.music_notes = bool(music_notes)
        if cache_file is None:
            cache_file = os.environ.get("ARZXSH_IG_MUSIC_CACHE", "")
            if not cache_file and self.session_file:
                cache_file = os.path.join(
                    os.path.dirname(os.path.abspath(self.session_file)), "ig-music-cache.json")
        self.cache_file = cache_file
        self._music_cache = None
        self.clock = clock
        self.enabled = bool(self.session_file) or dry_run
        self.disabled_reason = "" if self.enabled else "no session file configured and dry-run is off"
        self._last_posted_at = 0.0
        self._last_track_key = None
        self._pending = None
        self._pending_retries = 0
        self._client = None
        self._client_session_mtime = None
        self._disabled_session_mtime = None
        self._last_note_id = None
        self._note_wanted = False
        self._resume_bypass_key = None
        self._last_bypass_at = 0.0
        self._delete_pending = False
        self._delete_retry_at = 0.0
        if state_file is None:
            state_file = os.environ.get("ARZXSH_IG_NOTE_STATE", "")
            if not state_file and self.session_file:
                state_file = os.path.join(
                    os.path.dirname(os.path.abspath(self.session_file)), "ig-note-state.json")
        self.state_file = state_file
        self._stale_note_id = self._load_note_state() if not dry_run else None
        self._lock = threading.Lock()

    def _load_note_state(self):
        if not self.state_file or not os.path.isfile(self.state_file):
            return None
        try:
            with open(self.state_file, encoding="utf-8") as handle:
                data = json.load(handle)
        except (OSError, ValueError):
            return None
        note_id = data.get("note_id") if isinstance(data, dict) else None
        return note_id if isinstance(note_id, (str, int)) and note_id else None

    def _save_note_state(self):
        if not self.state_file or self.dry_run:
            return
        try:
            directory = os.path.dirname(os.path.abspath(self.state_file))
            os.makedirs(directory, exist_ok=True)
            tmp = self.state_file + ".tmp"
            with open(tmp, "w", encoding="utf-8") as handle:
                json.dump({"note_id": self._last_note_id}, handle)
            os.chmod(tmp, 0o600)
            os.replace(tmp, self.state_file)
        except OSError:
            pass

    def _clear_note_state(self):
        self._stale_note_id = None
        if not self.state_file:
            return
        try:
            os.unlink(self.state_file)
        except OSError:
            pass

    def _session_mtime(self):
        try:
            return os.path.getmtime(self.session_file) if self.session_file else None
        except OSError:
            return None

    def _disable(self, reason):
        self.enabled = False
        self.disabled_reason = reason
        self._pending = None
        self._client = None
        self._client_session_mtime = None
        self._disabled_session_mtime = self._session_mtime()
        return f"disabled: {reason}"

    def _maybe_recover(self):
        if self.enabled or self.dry_run or not self.session_file:
            return
        mtime = self._session_mtime()
        if mtime is not None and mtime != self._disabled_session_mtime:
            self.enabled = True
            self.disabled_reason = ""
            self._disabled_session_mtime = None

    def _load_client(self):
        mtime = self._session_mtime()
        if self._client is not None and self._client_session_mtime is None:
            self._client_session_mtime = mtime
            return self._client
        if self._client is not None and mtime == self._client_session_mtime:
            return self._client
        from instagrapi import Client

        client = Client()
        client.load_settings(self.session_file)
        self._client = client
        self._client_session_mtime = mtime
        return client

    def _cache_key(self, event):
        return f"{normalize(event.title)}|{normalize(event.artist)}"

    def _load_cache(self):
        if self._music_cache is not None:
            return self._music_cache
        self._music_cache = {}
        if self.cache_file and os.path.isfile(self.cache_file):
            try:
                with open(self.cache_file, encoding="utf-8") as handle:
                    data = json.load(handle)
                if isinstance(data, dict):
                    for key, value in list(data.items())[:CACHE_LIMIT]:
                        if isinstance(key, str) and (value is None or isinstance(value, dict)):
                            self._music_cache[key] = value
            except (OSError, ValueError):
                self._music_cache = {}
        return self._music_cache

    def _save_cache(self):
        if not self.cache_file:
            return
        try:
            directory = os.path.dirname(os.path.abspath(self.cache_file))
            os.makedirs(directory, exist_ok=True)
            tmp = self.cache_file + ".tmp"
            with open(tmp, "w", encoding="utf-8") as handle:
                json.dump(self._music_cache, handle)
            os.chmod(tmp, 0o600)
            os.replace(tmp, self.cache_file)
        except OSError:
            pass

    def _evict_cache(self, event):
        cache = self._load_cache()
        if cache.pop(self._cache_key(event), None) is not None:
            self._save_cache()

    def _find_music_track(self, client, event):
        cache = self._load_cache()
        key = self._cache_key(event)
        if key in cache:
            entry = cache[key]
            track = entry.get("track") if isinstance(entry, dict) and "track" in entry else entry
            cached_at = entry.get("cached_at") if isinstance(entry, dict) else None
            if track is None:
                fresh = (
                    isinstance(cached_at, (int, float))
                    and not isinstance(cached_at, bool)
                    and self.clock() - cached_at < NEGATIVE_CACHE_TTL
                )
                if fresh:
                    return None
            elif (
                isinstance(track, dict)
                and (track.get("audio_asset_id") or track.get("id"))
                and track.get("audio_cluster_id")
                and match_score(event.title, event.artist, track) is not None
            ):
                return track
            cache.pop(key, None)
        tracks = client.search_music(f"{event.title} {event.artist}".strip()[:200])
        match = best_match(event.title, event.artist, tracks)
        cached = cacheable_track(match) if match is not None else None
        if cached is not None and not (cached["audio_asset_id"] or cached["id"]):
            cached = None
        if cached is not None and not cached["audio_cluster_id"]:
            cached = None
        cache[key] = {"track": cached, "cached_at": self.clock()}
        while len(cache) > CACHE_LIMIT:
            cache.pop(next(iter(cache)))
        self._save_cache()
        return cached

    def _post(self, event):
        note = format_note(event.title, event.artist)
        if self.dry_run:
            self._last_posted_at = self.clock()
            self._last_track_key = event.track_key
            if self.music_notes:
                return f"dry-run: would post music note for {event.title} - {event.artist} (text fallback {note!r})"
            return f"dry-run: would post note {note!r}"
        if not self.session_file:
            return self._disable("no session file configured")
        if not os.path.isfile(self.session_file):
            return self._disable("session file not found; run scripts/setup_instagram_session.py")
        try:
            client = self._load_client()
        except ImportError:
            return self._disable("instagrapi is not installed; pip install 'instagrapi>=3.2.13'")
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
            created = None
            posted_music = False
            if self.music_notes and hasattr(client, "search_music") and hasattr(client, "create_music_note"):
                try:
                    track = self._find_music_track(client, event)
                    if track is not None:
                        created = client.create_music_note(track, text="", audience=audience)
                        if created is None:
                            raise RuntimeError("music note creation returned nothing")
                        posted_music = True
                except Exception as exc:
                    if any(marker in type(exc).__name__.lower() for marker in AUTH_ERROR_MARKERS):
                        raise
                    self._evict_cache(event)
                    created = None
                    posted_music = False
            if created is None:
                created = client.create_note(note, audience=audience)
            if isinstance(created, dict):
                self._last_note_id = created.get("id")
            else:
                self._last_note_id = getattr(created, "id", None)
            self._stale_note_id = None
            self._delete_pending = False
            self._save_note_state()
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
        return "ok: music note" if posted_music else "ok"

    def _delete_note_locked(self):
        if self.dry_run:
            self._last_note_id = None
            return "dry-run: note would be deleted"
        note_id = self._last_note_id if self._last_note_id is not None else self._stale_note_id
        if note_id is None:
            self._delete_pending = False
            return "no posted note to delete"
        try:
            client = self._load_client()
            client.delete_note(note_id)
        except Exception as exc:
            self._delete_pending = True
            self._delete_retry_at = self.clock() + 30
            return f"note delete failed ({type(exc).__name__}); will retry, expires within 24 hours"
        self._last_note_id = None
        self._delete_pending = False
        self._clear_note_state()
        return "note deleted"

    def _clear_locked(self):
        self._pending = None
        self._pending_retries = 0
        self._note_wanted = False
        cleared_key = self._last_track_key
        result = self._delete_note_locked()
        if not self._delete_pending:
            self._last_track_key = None
            if cleared_key:
                self._resume_bypass_key = cleared_key
        return result

    def handle(self, event):
        with self._lock:
            self._maybe_recover()
            if event.type != "playing":
                return f"{event.type}: {self._clear_locked()}"
            if not self.enabled:
                return f"disabled: {self.disabled_reason}" if self.disabled_reason else "disabled"
            self._note_wanted = True
            self._delete_pending = False
            if event.track_key == self._last_track_key:
                self._pending = None
                self._pending_retries = 0
                return "duplicate"
            now = self.clock()
            self._pending_retries = 0
            if event.track_key == self._resume_bypass_key:
                self._resume_bypass_key = None
                if now - self._last_bypass_at >= self.min_interval:
                    self._last_bypass_at = now
                    self._pending = None
                    return self._post(event)
            else:
                self._resume_bypass_key = None
            if now - self._last_posted_at < self.min_interval:
                self._pending = event
                return "queued: latest track held until the note interval passes"
            self._pending = None
            return self._post(event)

    def flush(self):
        with self._lock:
            self._maybe_recover()
            if not self._note_wanted and not self.dry_run:
                if self._stale_note_id is not None and self._last_note_id is None:
                    if not self.enabled:
                        return None
                    return f"stale note from previous run: {self._delete_note_locked()}"
                if self._delete_pending and self.clock() >= self._delete_retry_at:
                    if not self.enabled:
                        return None
                    return self._delete_note_locked()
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
            result = self._clear_locked()
            self._resume_bypass_key = None
            if self.dry_run:
                return "dry-run: note would be deleted and updates stopped"
            if result == "no posted note to delete":
                return "no posted note to delete; updates stopped"
            return result

    def close(self):
        with self._lock:
            result = self._clear_locked()
            self._resume_bypass_key = None
            return result
