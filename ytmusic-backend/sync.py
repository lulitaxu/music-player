import base64
import hashlib
import hmac
import json
import os
import secrets
import time
import uuid
from datetime import datetime, timezone
from pathlib import Path
from urllib.parse import urlencode

import requests

EPOCH = "1970-01-01T00:00:00+00:00"
REDIRECT_TO = "http://127.0.0.1:8077/sync/auth/callback"
TABLES = ("playlists", "playlist_tracks", "likes", "library_tracks", "playback_positions")
ON_CONFLICT = {
    "profiles": "user_id",
    "playlists": "id",
    "playlist_tracks": "playlist_id,track_id",
    "likes": "user_id,track_id",
    "library_tracks": "user_id,track_key",
    "playback_positions": "user_id,track_id",
}
ROW_KEYS = {
    "playlists": lambda r: r["id"],
    "playlist_tracks": lambda r: f"{r['playlist_id']}\x00{r['track_id']}",
    "likes": lambda r: r["track_id"],
    "library_tracks": lambda r: r["track_key"],
    "playback_positions": lambda r: r["track_id"],
}
SETTINGS_KEYS = ("name", "theme", "accentMode", "customAccent", "vizStyle", "motion", "crossfade", "animatedArt")


class SyncError(Exception):
    pass


def now_iso():
    return datetime.now(timezone.utc).isoformat()


def parse_ts(value):
    if not value:
        return datetime(1970, 1, 1, tzinfo=timezone.utc)
    try:
        dt = datetime.fromisoformat(str(value).replace("Z", "+00:00"))
    except ValueError:
        return datetime(1970, 1, 1, tzinfo=timezone.utc)
    if dt.tzinfo is None:
        dt = dt.replace(tzinfo=timezone.utc)
    return dt


def track_key(track):
    title = str(track.get("title") or "").lower()
    artist = str(track.get("artist") or "").lower()
    duration = track.get("duration_s")
    duration = int(duration) if isinstance(duration, (int, float)) else 0
    return hashlib.sha256(f"{title}|{artist}|{duration}".encode()).hexdigest()


def clean_track(track):
    if not isinstance(track, dict):
        return {}
    return {k: v for k, v in track.items() if k not in ("updated_at", "deleted_at", "synced_at")}


def canonical(record):
    return json.dumps(record, sort_keys=True, default=str)


def content_of(record):
    return canonical({k: v for k, v in record.items() if k not in ("updated_at", "deleted_at", "user_id")})


def merge_records(local_rows, remote_rows, key_fn):
    merged = {}
    for row in remote_rows or []:
        merged[key_fn(row)] = row
    for row in local_rows or []:
        key = key_fn(row)
        current = merged.get(key)
        if current is None or parse_ts(row.get("updated_at")) >= parse_ts(current.get("updated_at")):
            if current is None or parse_ts(row.get("updated_at")) > parse_ts(current.get("updated_at")) or content_of(row) != content_of(current):
                if current is None or parse_ts(row.get("updated_at")) >= parse_ts(current.get("updated_at")):
                    merged[key] = row
    return merged


def apply_newer(base, incoming, key_fn):
    out = dict(base)
    for row in incoming or []:
        key = key_fn(row)
        current = out.get(key)
        if current is None or parse_ts(row.get("updated_at")) > parse_ts(current.get("updated_at")):
            out[key] = row
    return out


def state_dir():
    base = os.environ.get("XDG_STATE_HOME") or str(Path.home() / ".local" / "state")
    return Path(base) / "arzxsh"


def _write_private(path, data):
    folder = path.parent
    folder.mkdir(parents=True, exist_ok=True)
    try:
        os.chmod(folder, 0o700)
    except OSError:
        pass
    # O_NOFOLLOW: a pre-planted symlink at the secret path must
    # fail the write, never truncate the link target with key
    # material (audit 2026-12-12).
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC
                 | getattr(os, "O_NOFOLLOW", 0), 0o600)
    try:
        os.write(fd, json.dumps(data).encode())
    finally:
        os.close(fd)
    try:
        os.chmod(path, 0o600)
    except OSError:
        pass


def _read_json(path):
    try:
        data = json.loads(path.read_text())
        return data if isinstance(data, dict) else {}
    except Exception:
        return {}


class Config:
    def __init__(self, url="", anon_key=""):
        # Session tokens ride to this origin (audit 2026-12-12):
        # https anywhere, plain http only to loopback (local
        # Supabase dev). Anything else disables sync instead of
        # sending refresh tokens over cleartext.
        from urllib.parse import urlsplit

        raw = (url or "").strip().rstrip("/")
        try:
            parts = urlsplit(raw)
            host = (parts.hostname or "").lower()
            ok = bool(host) and not parts.username and not parts.password \
                and (parts.scheme == "https" or (
                    parts.scheme == "http"
                    and host in ("127.0.0.1", "localhost", "::1")))
        except ValueError:
            ok = False
        self.url = raw if ok else ""
        self.anon_key = anon_key or ""

    @property
    def enabled(self):
        return bool(self.url and self.anon_key)

    @classmethod
    def from_env(cls):
        return cls(os.environ.get("ARZXSH_SUPABASE_URL", ""), os.environ.get("ARZXSH_SUPABASE_ANON_KEY", ""))


class SessionStore:
    def __init__(self, folder=None):
        self.folder = Path(folder) if folder else state_dir()
        self.path = self.folder / "supabase-session.json"

    def load(self):
        return _read_json(self.path)

    def save(self, session):
        _write_private(self.path, session)

    def clear(self):
        try:
            self.path.unlink()
        except OSError:
            pass


class MirrorStore:
    def __init__(self, folder=None):
        self.folder = Path(folder) if folder else state_dir()
        self.path = self.folder / "sync-mirror.json"

    def load(self):
        data = _read_json(self.path)
        data.setdefault("version", 1)
        data.setdefault("cursors", {})
        data.setdefault("rows", {})
        data.setdefault("profile", None)
        data.setdefault("last_sync", None)
        for table in TABLES:
            data["rows"].setdefault(table, [])
        return data

    def save(self, data):
        _write_private(self.path, data)


def _default_transport(method, url, headers, params, body):
    try:
        resp = requests.request(method, url, headers=headers, params=params, json=body, timeout=20)
    except Exception:
        raise SyncError("Could not reach the sync service. Check your connection and try again.")
    data = None
    if resp.content:
        try:
            data = resp.json()
        except Exception:
            data = None
    return resp.status_code, data


class SupabaseClient:
    def __init__(self, config, session_store, transport=None):
        self.config = config
        self.sessions = session_store
        self.transport = transport or _default_transport
        self._pkce = {}

    def session(self):
        return self.sessions.load()

    def signed_in(self):
        return bool(self.session().get("refresh_token"))

    def user_id(self):
        session = self.session()
        user = session.get("user") or {}
        if user.get("id"):
            return user["id"]
        token = session.get("access_token") or ""
        try:
            payload = token.split(".")[1]
            payload += "=" * (-len(payload) % 4)
            return json.loads(base64.urlsafe_b64decode(payload)).get("sub")
        except Exception:
            return None

    def email(self):
        return (self.session().get("user") or {}).get("email")

    def start_auth(self):
        if not self.config.enabled:
            raise SyncError("Account sync is not set up on this device yet.")
        verifier = secrets.token_urlsafe(48)
        state = secrets.token_urlsafe(24)
        challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest()).rstrip(b"=").decode()
        self._pkce = {"verifier": verifier, "state": state}
        query = urlencode({
            "provider": "google",
            "redirect_to": REDIRECT_TO,
            "code_challenge": challenge,
            "code_challenge_method": "s256",
            "state": state,
        })
        return f"{self.config.url}/auth/v1/authorize?{query}"

    def finish_auth(self, code, state):
        if not self._pkce or not state or not hmac.compare_digest(
                str(state).encode("utf-8", "surrogateescape"),
                (self._pkce.get("state") or "").encode()):
            raise SyncError("That sign-in link is no longer valid. Start sign-in again.")
        verifier = self._pkce["verifier"]
        self._pkce = {}
        status, data = self.transport(
            "POST",
            f"{self.config.url}/auth/v1/token?grant_type=pkce",
            {"apikey": self.config.anon_key, "Content-Type": "application/json"},
            None,
            {"auth_code": code, "code_verifier": verifier},
        )
        if status != 200 or not isinstance(data, dict) or not data.get("access_token"):
            raise SyncError("Sign-in did not complete. Please try again.")
        self._store_tokens(data)
        return data

    def _store_tokens(self, data):
        session = {
            "access_token": data.get("access_token"),
            "refresh_token": data.get("refresh_token"),
            "expires_at": time.time() + float(data.get("expires_in") or 3600),
            "user": data.get("user") or {},
        }
        self.sessions.save(session)
        return session

    def refresh(self):
        session = self.session()
        if not session.get("refresh_token"):
            raise SyncError("You are signed out. Sign in again to sync.")
        status, data = self.transport(
            "POST",
            f"{self.config.url}/auth/v1/token?grant_type=refresh_token",
            {"apikey": self.config.anon_key, "Content-Type": "application/json"},
            None,
            {"refresh_token": session["refresh_token"]},
        )
        if status != 200 or not isinstance(data, dict) or not data.get("access_token"):
            raise SyncError("Your sign-in has expired. Sign in again to sync.")
        return self._store_tokens(data)

    def ensure_fresh(self):
        session = self.session()
        if not session.get("refresh_token"):
            raise SyncError("You are signed out. Sign in again to sync.")
        if float(session.get("expires_at") or 0) - time.time() < 60:
            self.refresh()

    def request(self, method, path, params=None, body=None, retried=False):
        self.ensure_fresh()
        session = self.session()
        headers = {
            "apikey": self.config.anon_key,
            "Authorization": f"Bearer {session.get('access_token')}",
            "Content-Type": "application/json",
        }
        if method == "POST":
            headers["Prefer"] = "resolution=merge-duplicates,return=minimal"
        status, data = self.transport(method, f"{self.config.url}{path}", headers, params, body)
        if status == 401 and not retried:
            self.refresh()
            return self.request(method, path, params=params, body=body, retried=True)
        if status >= 400:
            raise SyncError("Sync did not finish. Please try again.")
        return data

    def pull_table(self, table, uid, cursor):
        params = {
            "select": "*",
            "user_id": f"eq.{uid}",
            "order": "updated_at.asc",
        }
        if cursor:
            params["updated_at"] = f"gt.{cursor}"
        data = self.request("GET", f"/rest/v1/{table}", params=params)
        return data if isinstance(data, list) else []

    def pull_profile(self, uid):
        data = self.request("GET", "/rest/v1/profiles", params={"select": "*", "user_id": f"eq.{uid}"})
        if isinstance(data, list) and data:
            return data[0]
        return None

    def push_rows(self, table, rows):
        if not rows:
            return
        self.request("POST", f"/rest/v1/{table}", params={"on_conflict": ON_CONFLICT[table]}, body=rows)


def playlist_uuid(raw_id):
    try:
        return str(uuid.UUID(str(raw_id)))
    except Exception:
        return str(uuid.uuid5(uuid.NAMESPACE_URL, f"arzxsh-playlist:{raw_id}"))


def cover_to_remote(cover):
    if isinstance(cover, dict):
        if cover.get("kind") == "custom" and isinstance(cover.get("data"), str) and len(cover["data"]) <= 256 * 1024:
            return cover
        if cover.get("kind") == "track" and cover.get("artwork"):
            return {"kind": "track", "artwork": cover["artwork"]}
        return None
    if isinstance(cover, str) and cover:
        if cover.startswith("data:"):
            if len(cover) <= 256 * 1024:
                return {"kind": "custom", "data": cover}
            return None
        return {"kind": "track", "artwork": cover}
    return None


def cover_to_local(cover):
    if isinstance(cover, dict):
        if cover.get("kind") == "custom":
            return cover.get("data")
        if cover.get("kind") == "track":
            return cover.get("artwork")
        return None
    return cover if isinstance(cover, str) and cover else None


def rows_from_state(state, uid, library_tracks):
    state = state or {}
    pinned = set()
    for raw in state.get("pinned") or []:
        pinned.add(playlist_uuid(raw))
    playlists, playlist_tracks = [], []
    for idx, item in enumerate(state.get("playlists") or []):
        if not isinstance(item, dict) or not item.get("id"):
            continue
        pid = playlist_uuid(item["id"])
        row = {
            "id": pid,
            "user_id": uid,
            "name": item.get("name") or "Playlist",
            "pinned": pid in pinned or bool(item.get("pinned")),
            "cover": cover_to_remote(item.get("cover")),
            "sort_order": item.get("sort_order", idx),
            "created_at": item.get("created_at") or item.get("updated_at") or EPOCH,
            "updated_at": item.get("updated_at") or EPOCH,
            "deleted_at": item.get("deleted_at"),
        }
        playlists.append(row)
        for pos, track in enumerate(item.get("tracks") or []):
            if not isinstance(track, dict) or not track.get("id"):
                continue
            playlist_tracks.append({
                "playlist_id": pid,
                "user_id": uid,
                "track_id": str(track["id"]),
                "position": pos,
                "track": clean_track(track),
                "updated_at": track.get("updated_at") or item.get("updated_at") or EPOCH,
                "deleted_at": track.get("deleted_at"),
            })
    likes = []
    for track in state.get("likes") or []:
        if not isinstance(track, dict) or not track.get("id"):
            continue
        likes.append({
            "user_id": uid,
            "track_id": str(track["id"]),
            "track": clean_track(track),
            "created_at": track.get("created_at") or track.get("updated_at") or EPOCH,
            "updated_at": track.get("updated_at") or EPOCH,
            "deleted_at": track.get("deleted_at"),
        })
    library = []
    for track in library_tracks or []:
        if not isinstance(track, dict):
            continue
        library.append({
            "user_id": uid,
            "track_key": track_key(track),
            "track": clean_track(track),
            "updated_at": track.get("updated_at") or EPOCH,
            "deleted_at": track.get("deleted_at"),
        })
    positions = []
    for item in state.get("positions") or []:
        if not isinstance(item, dict) or not item.get("track_id"):
            continue
        positions.append({
            "user_id": uid,
            "track_id": str(item["track_id"]),
            "position_s": float(item.get("position_s") or 0),
            "track": clean_track(item.get("track") or {}),
            "updated_at": item.get("updated_at") or EPOCH,
        })
    settings = state.get("settings") or {}
    profile = {
        "user_id": uid,
        "display_name": settings.get("name") if isinstance(settings, dict) else None,
        "settings": settings if isinstance(settings, dict) else {},
        "updated_at": state.get("settings_updated_at") or EPOCH,
    }
    return {
        "playlists": playlists,
        "playlist_tracks": playlist_tracks,
        "likes": likes,
        "library_tracks": library,
        "playback_positions": positions,
    }, profile


def state_from_rows(rows, profile):
    rows = {k: (list(v.values()) if isinstance(v, dict) else v) for k, v in (rows or {}).items()}
    by_playlist = {}
    track_rows = sorted(rows.get("playlist_tracks") or [], key=lambda r: r.get("position") or 0)
    for row in track_rows:
        if row.get("deleted_at"):
            continue
        track = dict(row.get("track") or {})
        track["updated_at"] = row.get("updated_at")
        by_playlist.setdefault(row["playlist_id"], []).append(track)
    playlists, pinned = [], []
    alive = [r for r in (rows.get("playlists") or []) if not r.get("deleted_at")]
    alive.sort(key=lambda r: (r.get("sort_order") or 0, r.get("created_at") or ""))
    for row in alive:
        item = {
            "id": row["id"],
            "name": row.get("name") or "Playlist",
            "tracks": by_playlist.get(row["id"], []),
            "pinned": bool(row.get("pinned")),
            "cover": cover_to_local(row.get("cover")),
            "sort_order": row.get("sort_order") or 0,
            "created_at": row.get("created_at"),
            "updated_at": row.get("updated_at"),
        }
        playlists.append(item)
        if item["pinned"]:
            pinned.append(row["id"])
    likes = []
    for row in rows.get("likes") or []:
        if row.get("deleted_at"):
            continue
        track = dict(row.get("track") or {})
        track["updated_at"] = row.get("updated_at")
        likes.append(track)
    library = []
    for row in rows.get("library_tracks") or []:
        if not row.get("deleted_at"):
            library.append(row.get("track") or {})
    positions = []
    for row in rows.get("playback_positions") or []:
        positions.append({
            "track_id": row.get("track_id"),
            "position_s": row.get("position_s") or 0,
            "track": row.get("track") or {},
            "updated_at": row.get("updated_at"),
        })
    settings = (profile or {}).get("settings") or {}
    return {
        "playlists": playlists,
        "likes": likes,
        "library": library,
        "positions": positions,
        "pinned": pinned,
        "settings": settings,
        "settings_updated_at": (profile or {}).get("updated_at"),
    }


def _stamp_local_changes(local_rows, mirror_rows, first_sync):
    stamp = now_iso()
    out = {}
    for table in TABLES:
        key_fn = ROW_KEYS[table]
        mirror_by_key = {key_fn(r): r for r in mirror_rows.get(table) or []}
        rows = []
        for row in local_rows.get(table) or []:
            row = dict(row)
            key = key_fn(row)
            old = mirror_by_key.get(key)
            if old is None:
                if parse_ts(row.get("updated_at")) <= parse_ts(EPOCH) and not first_sync:
                    row["updated_at"] = stamp
                rows.append(row)
                continue
            if content_of(row) != content_of(old) or bool(row.get("deleted_at")) != bool(old.get("deleted_at")):
                row["updated_at"] = stamp
            else:
                row["updated_at"] = old.get("updated_at") or row.get("updated_at")
            rows.append(row)
        out[table] = rows
    return out


def _detect_deletions(local_rows, mirror_rows, tables):
    stamp = now_iso()
    out = {table: [] for table in TABLES}
    for table in tables:
        key_fn = ROW_KEYS[table]
        local_keys = {key_fn(r) for r in local_rows.get(table) or []}
        for old in mirror_rows.get(table) or []:
            if old.get("deleted_at"):
                continue
            if key_fn(old) not in local_keys:
                tomb = dict(old)
                tomb["deleted_at"] = stamp
                tomb["updated_at"] = stamp
                out[table].append(tomb)
    return out


class SyncEngine:
    def __init__(self, client, mirror_store):
        self.client = client
        self.mirrors = mirror_store

    def run_sync(self, ui_state, library_tracks=None):
        if not self.client.config.enabled:
            raise SyncError("Account sync is not set up on this device yet.")
        if not self.client.signed_in():
            raise SyncError("You are signed out. Sign in again to sync.")
        self.client.ensure_fresh()
        uid = self.client.user_id()
        if not uid:
            raise SyncError("Your sign-in has expired. Sign in again to sync.")
        mirror = self.mirrors.load()
        mirror_rows = mirror.get("rows") or {}
        first_sync = not mirror.get("last_sync")
        if library_tracks is None and isinstance(ui_state, dict) and isinstance(ui_state.get("library"), list):
            library_tracks = ui_state.get("library")
        local_rows, local_profile = rows_from_state(ui_state, uid, library_tracks)
        local_rows = _stamp_local_changes(local_rows, mirror_rows, first_sync)
        if isinstance((ui_state or {}).get("settings"), dict):
            old_profile = mirror.get("profile")
            if old_profile and content_of({"settings": local_profile["settings"], "display_name": local_profile["display_name"]}) == content_of({"settings": old_profile.get("settings"), "display_name": old_profile.get("display_name")}):
                local_profile["updated_at"] = old_profile.get("updated_at") or local_profile["updated_at"]
            elif not old_profile and first_sync:
                pass
            elif parse_ts(local_profile["updated_at"]) <= parse_ts(EPOCH):
                local_profile["updated_at"] = now_iso()
        deletion_tables = ["playlists", "playlist_tracks", "likes"]
        if library_tracks is not None:
            deletion_tables.append("library_tracks")
        deletions = _detect_deletions(local_rows, mirror_rows, deletion_tables)
        for table in TABLES:
            local_rows[table] = list(merge_records(local_rows[table], deletions[table], ROW_KEYS[table]).values())
        cursors = dict(mirror.get("cursors") or {})
        remote_rows = {}
        for table in TABLES:
            pulled = self.client.pull_table(table, uid, cursors.get(table))
            for row in pulled:
                row.setdefault("user_id", uid)
                if row.get("updated_at"):
                    if not cursors.get(table) or parse_ts(row["updated_at"]) > parse_ts(cursors[table]):
                        cursors[table] = row["updated_at"]
            base = {ROW_KEYS[table](r): r for r in mirror_rows.get(table) or []}
            remote_rows[table] = apply_newer(base, pulled, ROW_KEYS[table])
        remote_profile = self.client.pull_profile(uid) or mirror.get("profile")
        merged_rows = {}
        for table in TABLES:
            merged_rows[table] = merge_records(local_rows[table], list(remote_rows[table].values()), ROW_KEYS[table])
        for table in TABLES:
            key_fn = ROW_KEYS[table]
            for key, row in list(merged_rows[table].items()):
                remote = remote_rows[table].get(key)
                if remote is None and parse_ts(row.get("updated_at")) <= parse_ts(EPOCH) and not row.get("deleted_at"):
                    row = dict(row)
                    row["updated_at"] = now_iso()
                    merged_rows[table][key] = row
        if remote_profile and parse_ts(remote_profile.get("updated_at")) >= parse_ts(local_profile.get("updated_at")):
            merged_profile = remote_profile
        else:
            merged_profile = local_profile
            if parse_ts(merged_profile["updated_at"]) <= parse_ts(EPOCH):
                merged_profile = dict(merged_profile)
                merged_profile["updated_at"] = now_iso()
        for table in TABLES:
            key_fn = ROW_KEYS[table]
            dirty = []
            for key, row in merged_rows[table].items():
                remote = remote_rows[table].get(key)
                if remote is None or canonical(row) != canonical(remote):
                    dirty.append(row)
            self.client.push_rows(table, dirty)
        if remote_profile is None or canonical(merged_profile) != canonical(remote_profile):
            self.client.push_rows("profiles", [merged_profile])
        stamp = now_iso()
        new_mirror = {
            "version": 1,
            "cursors": cursors,
            "rows": {table: list(merged_rows[table].values()) for table in TABLES},
            "profile": merged_profile,
            "last_sync": stamp,
        }
        self.mirrors.save(new_mirror)
        return state_from_rows(merged_rows, merged_profile), stamp


def default_engine():
    config = Config.from_env()
    sessions = SessionStore()
    client = SupabaseClient(config, sessions)
    return SyncEngine(client, MirrorStore()), client


def status():
    config = Config.from_env()
    sessions = SessionStore()
    client = SupabaseClient(config, sessions)
    mirror = MirrorStore().load()
    return {
        "enabled": config.enabled,
        "signed_in": client.signed_in() if config.enabled else False,
        "email": client.email() if config.enabled else None,
        "last_sync": mirror.get("last_sync"),
    }


def sign_out():
    SessionStore().clear()
