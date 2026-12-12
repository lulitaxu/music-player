from __future__ import annotations

import base64
import hashlib
import json
import os
import secrets
import urllib.error
import urllib.parse
import urllib.request
import uuid
import webbrowser
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path

from .store import Store

EPOCH = "1970-01-01T00:00:00+00:00"
REDIRECT = "http://127.0.0.1:8765/callback"
TABLES = ("playlists", "playlist_tracks", "likes", "library_tracks", "playback_positions")
ON_CONFLICT = {
    "profiles": "user_id",
    "playlists": "id",
    "playlist_tracks": "playlist_id,track_id",
    "likes": "user_id,track_id",
    "library_tracks": "user_id,track_key",
    "playback_positions": "user_id,track_id",
}


class SyncError(Exception):
    pass


def now_iso() -> str:
    return datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")


def parse_iso(value) -> datetime:
    if not value:
        return datetime(1970, 1, 1, tzinfo=timezone.utc)
    text = str(value).replace("Z", "+00:00")
    try:
        parsed = datetime.fromisoformat(text)
    except ValueError:
        return datetime(1970, 1, 1, tzinfo=timezone.utc)
    if parsed.tzinfo is None:
        parsed = parsed.replace(tzinfo=timezone.utc)
    return parsed


def state_dir() -> Path:
    root = Path(os.environ.get("XDG_STATE_HOME", Path.home() / ".local" / "state"))
    return root / "arzxsh"


def session_path() -> Path:
    return state_dir() / "supabase-session.json"


def sync_state_path() -> Path:
    return state_dir() / "sync-state.json"


def write_private_json(path: Path, data) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    try:
        os.chmod(path.parent, 0o700)
    except OSError:
        pass
    tmp = path.with_suffix(".tmp")
    tmp.write_text(json.dumps(data))
    try:
        os.chmod(tmp, 0o600)
    except OSError:
        pass
    tmp.replace(path)


def read_json(path: Path, fallback):
    try:
        data = json.loads(path.read_text())
        return data if isinstance(data, type(fallback)) else fallback
    except Exception:
        return fallback


def get_config() -> tuple[str, str] | None:
    url = os.environ.get("ARZXSH_SUPABASE_URL", "").strip().rstrip("/")
    key = os.environ.get("ARZXSH_SUPABASE_ANON_KEY", "").strip()
    if not url or not key:
        return None
    # Same rule as the backend (audit 2026-12-12): session tokens
    # go to this origin, so https anywhere, http loopback only.
    import urllib.parse

    try:
        parts = urllib.parse.urlsplit(url)
        host = (parts.hostname or "").lower()
        ok = bool(host) and not parts.username and not parts.password \
            and (parts.scheme == "https" or (
                parts.scheme == "http"
                and host in ("127.0.0.1", "localhost", "::1")))
    except ValueError:
        ok = False
    if not ok:
        return None
    return url, key


def require_config() -> tuple[str, str]:
    config = get_config()
    if config is None:
        raise SyncError(
            "Sync is not set up yet. Set ARZXSH_SUPABASE_URL and "
            "ARZXSH_SUPABASE_ANON_KEY first (see sync/SETUP.md).")
    return config


def load_session() -> dict | None:
    data = read_json(session_path(), {})
    if data.get("access_token") and data.get("refresh_token"):
        return data
    return None


def save_session(data: dict) -> None:
    write_private_json(session_path(), data)


def delete_session() -> bool:
    try:
        session_path().unlink()
        return True
    except OSError:
        return False


def track_key(track: dict) -> str | None:
    title = str(track.get("title") or "").strip()
    artist = str(track.get("artist") or "").strip()
    duration = track.get("duration_s")
    if not title or duration is None:
        return None
    raw = f"{title.lower()}|{artist.lower()}|{duration}"
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()


def clean_track(track: dict) -> dict:
    out = {}
    for key in ("id", "source", "title", "artist", "album", "duration_s", "artwork"):
        if key in track:
            out[key] = track[key]
    for key, value in track.items():
        if key not in out and key not in ("updated_at",):
            out[key] = value
    return out


def payload_hash(payload) -> str:
    raw = json.dumps(payload, sort_keys=True, default=str)
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()


def default_sync_state() -> dict:
    return {
        "version": 1,
        "cursors": {},
        "last_sync": None,
        "synced": {table: {} for table in TABLES + ("profiles",)},
        "tombstones": {"likes": [], "playlists": [], "playlist_tracks": [], "library_tracks": []},
        "library": {},
        "positions": {},
        "notes": [],
    }


def load_sync_state() -> dict:
    data = read_json(sync_state_path(), default_sync_state())
    base = default_sync_state()
    for key, value in base.items():
        if key not in data:
            data[key] = value
    for table in TABLES + ("profiles",):
        if table not in data["synced"] or not isinstance(data["synced"][table], dict):
            data["synced"][table] = {}
    for key in base["tombstones"]:
        if key not in data["tombstones"] or not isinstance(data["tombstones"][key], list):
            data["tombstones"][key] = []
    return data


def save_sync_state(state: dict) -> None:
    write_private_json(sync_state_path(), state)


class SupabaseClient:
    def __init__(self, base_url: str | None = None, anon_key: str | None = None, session: dict | None = None):
        if base_url is None or anon_key is None:
            url, key = require_config()
            base_url = base_url or url
            anon_key = anon_key or key
        self.base_url = base_url.rstrip("/")
        self.anon_key = anon_key
        self.session = session if session is not None else load_session()

    def require_session(self) -> dict:
        if not self.session:
            raise SyncError("Not signed in. Run: arzxsh sync signin")
        return self.session

    def user_id(self) -> str:
        session = self.require_session()
        uid = session.get("user_id")
        if not uid:
            raise SyncError("Not signed in. Run: arzxsh sync signin")
        return uid

    def raw_request(self, method: str, path: str, params: dict | None = None,
                    body=None, token: str | None = None, prefer: str | None = None):
        url = self.base_url + path
        if params:
            url += "?" + urllib.parse.urlencode(params)
        headers = {"apikey": self.anon_key, "Content-Type": "application/json"}
        if token:
            headers["Authorization"] = f"Bearer {token}"
        if prefer:
            headers["Prefer"] = prefer
        data = json.dumps(body).encode("utf-8") if body is not None else None
        req = urllib.request.Request(url, data=data, headers=headers, method=method)
        try:
            with urllib.request.urlopen(req, timeout=30) as resp:
                text = resp.read().decode("utf-8")
                return resp.status, (json.loads(text) if text else None)
        except urllib.error.HTTPError as exc:
            try:
                payload = json.loads(exc.read().decode("utf-8"))
            except Exception:
                payload = {}
            return exc.code, payload
        except urllib.error.URLError:
            raise SyncError("Network unavailable. Check your connection and try again.")
        except OSError:
            raise SyncError("Network unavailable. Check your connection and try again.")

    def request(self, method: str, path: str, params: dict | None = None,
                body=None, prefer: str | None = None):
        session = self.require_session()
        status, payload = self.raw_request(
            method, path, params=params, body=body,
            token=session.get("access_token"), prefer=prefer)
        if status == 401:
            self.refresh()
            session = self.require_session()
            status, payload = self.raw_request(
                method, path, params=params, body=body,
                token=session.get("access_token"), prefer=prefer)
        if status >= 400:
            raise SyncError(f"Sync request failed (server said {status}). Try again.")
        return payload

    def refresh(self) -> dict:
        session = self.require_session()
        status, payload = self.raw_request(
            "POST", "/auth/v1/token",
            params={"grant_type": "refresh_token"},
            body={"refresh_token": session.get("refresh_token")},
            token=self.anon_key)
        if status >= 400 or not isinstance(payload, dict) or not payload.get("access_token"):
            raise SyncError("Your session has expired. Run: arzxsh sync signin")
        updated = session_from_token_response(payload, session)
        self.session = updated
        save_session(updated)
        return updated

    def ensure_fresh(self) -> None:
        session = self.require_session()
        expires_at = session.get("expires_at") or 0
        if expires_at and expires_at - 60 <= datetime.now(timezone.utc).timestamp():
            self.refresh()

    def get_rows(self, table: str, cursor: str | None) -> list[dict]:
        uid = self.user_id()
        params = {"select": "*", "user_id": f"eq.{uid}", "order": "updated_at.asc"}
        if cursor:
            params["updated_at"] = f"gt.{cursor}"
        payload = self.request("GET", f"/rest/v1/{table}", params=params)
        return payload if isinstance(payload, list) else []

    def get_profile(self) -> dict | None:
        uid = self.user_id()
        params = {"select": "*", "user_id": f"eq.{uid}"}
        payload = self.request("GET", "/rest/v1/profiles", params=params)
        if isinstance(payload, list) and payload:
            return payload[0]
        return None

    def upsert(self, table: str, rows: list[dict]) -> None:
        if not rows:
            return
        self.request(
            "POST", f"/rest/v1/{table}",
            params={"on_conflict": ON_CONFLICT[table]},
            body=rows, prefer="resolution=merge-duplicates,return=minimal")


def session_from_token_response(payload: dict, previous: dict | None = None) -> dict:
    user = payload.get("user") or {}
    previous = previous or {}
    expires_in = payload.get("expires_in") or 3600
    return {
        "access_token": payload.get("access_token"),
        "refresh_token": payload.get("refresh_token") or previous.get("refresh_token"),
        "expires_at": datetime.now(timezone.utc).timestamp() + int(expires_in),
        "user_id": user.get("id") or previous.get("user_id"),
        "email": user.get("email") or previous.get("email"),
    }


def build_authorize_url(base_url: str, code_challenge: str) -> str:
    params = {
        "provider": "google",
        "redirect_to": REDIRECT,
        "code_challenge": code_challenge,
        "code_challenge_method": "s256",
    }
    return base_url.rstrip("/") + "/auth/v1/authorize?" + urllib.parse.urlencode(params)


def pkce_pair() -> tuple[str, str]:
    verifier = secrets.token_urlsafe(64)[:128]
    digest = hashlib.sha256(verifier.encode("utf-8")).digest()
    challenge = base64.urlsafe_b64encode(digest).decode("ascii").rstrip("=")
    return verifier, challenge


def exchange_code(client: SupabaseClient, code: str, verifier: str) -> dict:
    status, payload = client.raw_request(
        "POST", "/auth/v1/token",
        params={"grant_type": "pkce"},
        body={"auth_code": code, "code_verifier": verifier},
        token=client.anon_key)
    if status >= 400 or not isinstance(payload, dict) or not payload.get("access_token"):
        raise SyncError("Sign-in could not be completed. Try again.")
    session = session_from_token_response(payload)
    client.session = session
    save_session(session)
    return session


def capture_code_via_listener(timeout: float = 300.0, on_ready=None) -> str:
    captured: dict = {}

    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            parsed = urllib.parse.urlparse(self.path)
            query = urllib.parse.parse_qs(parsed.query)
            code = (query.get("code") or [None])[0]
            if parsed.path == "/callback" and code:
                captured["code"] = code
                body = b"Signed in to arzxsh. You can close this tab."
            else:
                body = b"Waiting for the arzxsh sign-in code."
            self.send_response(200)
            self.send_header("Content-Type", "text/plain; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def log_message(self, format, *args):
            pass

    server = HTTPServer(("127.0.0.1", 8765), Handler)
    server.timeout = timeout
    try:
        if on_ready is not None:
            on_ready()
        server.handle_request()
    finally:
        server.server_close()
    code = captured.get("code")
    if not code:
        raise SyncError("Sign-in timed out before the browser came back. Try again.")
    return code


def extract_code(text: str) -> str:
    text = text.strip()
    if text.startswith("http"):
        query = urllib.parse.parse_qs(urllib.parse.urlparse(text).query)
        code = (query.get("code") or [None])[0]
        if code:
            return code
    return text


def signin(open_browser=None, prompt=None, listener=None) -> dict:
    url, key = require_config()
    client = SupabaseClient(url, key, session=None)
    verifier, challenge = pkce_pair()
    authorize_url = build_authorize_url(url, challenge)
    opener = open_browser or webbrowser.open
    code = None
    try:
        if listener is not None:
            code = listener()
        else:
            code = capture_code_via_listener(on_ready=lambda: opener(authorize_url))
    except OSError:
        code = None
    if not code:
        print("Could not start the local sign-in listener.")
        print(f"Open this link, approve sign-in, then copy the code from the address bar:\n{authorize_url}")
        ask = prompt or input
        code = extract_code(ask("Paste the code here: "))
    if not code:
        raise SyncError("Sign-in was cancelled.")
    return exchange_code(client, code, verifier)


def signout() -> bool:
    return delete_session()


def ensure_playlist_ids(store: Store) -> bool:
    changed = False
    for playlist in store.data.get("playlists", []):
        pid = playlist.get("id")
        valid = False
        if isinstance(pid, str):
            try:
                uuid.UUID(pid)
                valid = True
            except ValueError:
                valid = False
        if not valid:
            playlist["id"] = str(uuid.uuid4())
            changed = True
    if changed:
        store.save()
    return changed


def find_playlist(store: Store, playlist_id: str) -> dict | None:
    for playlist in store.data.get("playlists", []):
        if playlist.get("id") == playlist_id:
            return playlist
    return None


def local_updated_at(state: dict, table: str, key: str) -> str:
    record = state["synced"].get(table, {}).get(key) or {}
    return record.get("updated_at") or EPOCH


def is_newer(remote_updated, local_updated) -> bool:
    return parse_iso(remote_updated) > parse_iso(local_updated)


class SyncEngine:
    def __init__(self, store: Store | None = None, client: SupabaseClient | None = None):
        self.store = store or Store()
        self.client = client or SupabaseClient()
        self.state = load_sync_state()

    def save_state(self) -> None:
        save_sync_state(self.state)

    def pull(self) -> dict:
        self.client.ensure_fresh()
        ensure_playlist_ids(self.store)
        applied = {table: 0 for table in TABLES}
        for table in TABLES:
            cursor = self.state["cursors"].get(table)
            rows = self.client.get_rows(table, cursor)
            newest = cursor
            for row in rows:
                if self.apply_row(table, row):
                    applied[table] += 1
                updated = row.get("updated_at")
                if updated and (newest is None or parse_iso(updated) > parse_iso(newest)):
                    newest = updated
            if newest:
                self.state["cursors"][table] = newest
        profile_applied = self.pull_profile()
        self.store.save()
        self.state["last_sync"] = now_iso()
        self.save_state()
        return {"pulled": applied, "profile": profile_applied}

    def pull_profile(self) -> bool:
        row = self.client.get_profile()
        if not row:
            return False
        local = self.state["synced"]["profiles"].get("profile") or {}
        if local and not is_newer(row.get("updated_at"), local.get("updated_at")):
            return False
        settings = row.get("settings") if isinstance(row.get("settings"), dict) else {}
        merged = {**self.store.data.get("settings", {}), **settings}
        if row.get("display_name"):
            merged["display_name"] = row["display_name"]
        self.store.data["settings"] = merged
        self.state["synced"]["profiles"]["profile"] = {
            "updated_at": row.get("updated_at") or now_iso(),
            "hash": payload_hash({"settings": merged, "display_name": row.get("display_name")}),
        }
        return True

    def apply_row(self, table: str, row: dict) -> bool:
        handler = {
            "playlists": self.apply_playlist,
            "playlist_tracks": self.apply_playlist_track,
            "likes": self.apply_like,
            "library_tracks": self.apply_library,
            "playback_positions": self.apply_position,
        }[table]
        return handler(row)

    def apply_playlist(self, row: dict) -> bool:
        pid = row.get("id")
        if not pid:
            return False
        local = find_playlist(self.store, pid)
        known = (local or {}).get("updated_at") or local_updated_at(self.state, "playlists", pid)
        if row.get("deleted_at"):
            if local is not None and not is_newer(row.get("updated_at"), known):
                return False
            if local is not None:
                self.store.data["playlists"] = [
                    p for p in self.store.data["playlists"] if p.get("id") != pid]
            self.state["synced"]["playlists"].pop(pid, None)
            self.state["synced"]["playlist_tracks"] = {
                k: v for k, v in self.state["synced"]["playlist_tracks"].items()
                if not k.startswith(pid + "|")}
            return True
        if local is not None and not is_newer(row.get("updated_at"), known):
            return False
        payload = {"name": row.get("name") or "Untitled", "pinned": bool(row.get("pinned")),
                   "sort_order": row.get("sort_order") or 0}
        if local is None:
            local = {"id": pid, "name": payload["name"], "tracks": []}
            sort_order = row.get("sort_order")
            playlists = self.store.data["playlists"]
            if isinstance(sort_order, int) and 0 <= sort_order <= len(playlists):
                playlists.insert(sort_order, local)
            else:
                playlists.append(local)
        local["name"] = payload["name"]
        local["updated_at"] = row.get("updated_at") or now_iso()
        if row.get("cover") is not None:
            local["cover"] = row["cover"]
        self.state["synced"]["playlists"][pid] = {
            "updated_at": local["updated_at"], "hash": payload_hash(payload), "payload": payload}
        return True

    def apply_playlist_track(self, row: dict) -> bool:
        pid = row.get("playlist_id")
        tid = row.get("track_id")
        if not pid or not tid:
            return False
        key = f"{pid}|{tid}"
        playlist = find_playlist(self.store, pid)
        known = local_updated_at(self.state, "playlist_tracks", key)
        if row.get("deleted_at"):
            if playlist is None or not is_newer(row.get("updated_at"), known):
                if playlist is None:
                    self.state["synced"]["playlist_tracks"].pop(key, None)
                    return True
                return False
            playlist["tracks"] = [t for t in playlist.get("tracks", []) if t.get("id") != tid]
            self.state["synced"]["playlist_tracks"].pop(key, None)
            return True
        if playlist is None:
            return False
        existing = next((t for t in playlist.get("tracks", []) if t.get("id") == tid), None)
        if existing is not None and not is_newer(row.get("updated_at"), known):
            return False
        track = clean_track(row.get("track") or {"id": tid})
        playlist["tracks"] = [t for t in playlist.get("tracks", []) if t.get("id") != tid]
        position = row.get("position")
        tracks = playlist["tracks"]
        if isinstance(position, int) and 0 <= position <= len(tracks):
            tracks.insert(position, track)
        else:
            tracks.append(track)
        payload = {"position": position or 0, "track": track}
        self.state["synced"]["playlist_tracks"][key] = {
            "updated_at": row.get("updated_at") or now_iso(),
            "hash": payload_hash(payload), "payload": payload}
        return True

    def apply_like(self, row: dict) -> bool:
        tid = row.get("track_id")
        if not tid:
            return False
        likes = self.store.data.get("likes", [])
        existing = next((t for t in likes if t.get("id") == tid), None)
        known = local_updated_at(self.state, "likes", tid)
        if row.get("deleted_at"):
            if existing is not None and not is_newer(row.get("updated_at"), known):
                return False
            if existing is not None:
                self.store.data["likes"] = [t for t in likes if t.get("id") != tid]
            self.state["synced"]["likes"].pop(tid, None)
            if tid in self.state["tombstones"]["likes"]:
                self.state["tombstones"]["likes"] = [
                    x for x in self.state["tombstones"]["likes"] if x != tid]
            return True
        if existing is not None and not is_newer(row.get("updated_at"), known):
            return False
        track = clean_track(row.get("track") or {"id": tid})
        self.store.data["likes"] = [track] + [t for t in likes if t.get("id") != tid]
        self.state["synced"]["likes"][tid] = {
            "updated_at": row.get("updated_at") or now_iso(),
            "hash": payload_hash(track), "payload": track}
        return True

    def apply_library(self, row: dict) -> bool:
        key = row.get("track_key")
        if not key:
            return False
        known = local_updated_at(self.state, "library_tracks", key)
        if row.get("deleted_at"):
            if key in self.state["library"] and not is_newer(row.get("updated_at"), known):
                return False
            self.state["library"].pop(key, None)
            self.state["synced"]["library_tracks"].pop(key, None)
            return True
        if key in self.state["library"] and not is_newer(row.get("updated_at"), known):
            return False
        track = clean_track(row.get("track") or {})
        self.state["library"][key] = track
        self.state["synced"]["library_tracks"][key] = {
            "updated_at": row.get("updated_at") or now_iso(),
            "hash": payload_hash(track), "payload": track}
        return True

    def apply_position(self, row: dict) -> bool:
        tid = row.get("track_id")
        if not tid:
            return False
        known = local_updated_at(self.state, "playback_positions", tid)
        if tid in self.state["positions"] and not is_newer(row.get("updated_at"), known):
            return False
        entry = {"position_s": row.get("position_s") or 0, "track": row.get("track")}
        self.state["positions"][tid] = entry
        self.state["synced"]["playback_positions"][tid] = {
            "updated_at": row.get("updated_at") or now_iso(),
            "hash": payload_hash(entry), "payload": entry}
        return True

    def scan_tombstones(self) -> None:
        like_ids = {t.get("id") for t in self.store.data.get("likes", [])}
        for tid in list(self.state["synced"]["likes"]):
            if tid not in like_ids and tid not in self.state["tombstones"]["likes"]:
                self.state["tombstones"]["likes"].append(tid)
        playlist_ids = {p.get("id") for p in self.store.data.get("playlists", [])}
        for pid in list(self.state["synced"]["playlists"]):
            if pid not in playlist_ids and pid not in self.state["tombstones"]["playlists"]:
                self.state["tombstones"]["playlists"].append(pid)
        current_tracks = set()
        for playlist in self.store.data.get("playlists", []):
            for track in playlist.get("tracks", []):
                current_tracks.add(f"{playlist.get('id')}|{track.get('id')}")
        for key in list(self.state["synced"]["playlist_tracks"]):
            if key not in current_tracks and key not in self.state["tombstones"]["playlist_tracks"]:
                pid = key.split("|", 1)[0]
                if pid in playlist_ids:
                    self.state["tombstones"]["playlist_tracks"].append(key)
        library = self.build_library()[0]
        for key in list(self.state["synced"]["library_tracks"]):
            if key not in library and key not in self.state["tombstones"]["library_tracks"]:
                self.state["tombstones"]["library_tracks"].append(key)

    def build_library(self) -> tuple[dict, int]:
        known: dict[str, dict] = {}
        sources: list[dict] = []
        sources.extend(self.store.data.get("likes", []))
        sources.extend(self.store.data.get("recent", []))
        for playlist in self.store.data.get("playlists", []):
            sources.extend(playlist.get("tracks", []))
        by_id: dict[str, dict] = {}
        for track in sources:
            if track.get("id"):
                by_id.setdefault(track["id"], track)
                key = track_key(track)
                if key:
                    known.setdefault(key, clean_track(track))
        skipped = 0
        downloads = self.store.data.get("downloads", {})
        wanted_ids = set(downloads.keys()) | set(downloads.values())
        for wanted in wanted_ids:
            track = by_id.get(wanted)
            if track is None:
                skipped += 1
                continue
            key = track_key(track)
            if not key:
                skipped += 1
                continue
            known.setdefault(key, clean_track(track))
        for key, track in self.state.get("library", {}).items():
            known.setdefault(key, track)
        return known, skipped

    def push(self) -> dict:
        self.client.ensure_fresh()
        ensure_playlist_ids(self.store)
        self.scan_tombstones()
        self.save_state()
        uid = self.client.user_id()
        stamp = now_iso()
        pushed: dict[str, int] = {}

        rows = []
        for track in self.store.data.get("likes", []):
            tid = track.get("id")
            if not tid:
                continue
            clean = clean_track(track)
            digest = payload_hash(clean)
            record = self.state["synced"]["likes"].get(tid)
            if record and record.get("hash") == digest:
                continue
            updated = stamp
            rows.append({"user_id": uid, "track_id": tid, "track": clean,
                         "created_at": updated, "updated_at": updated, "deleted_at": None})
            self.state["synced"]["likes"][tid] = {
                "updated_at": updated, "hash": digest, "payload": clean}
        tomb_rows = []
        for tid in self.state["tombstones"]["likes"]:
            record = self.state["synced"]["likes"].get(tid) or {}
            track = record.get("payload") or {"id": tid}
            tomb_rows.append({"user_id": uid, "track_id": tid, "track": track,
                              "created_at": stamp, "updated_at": stamp, "deleted_at": stamp})
        self.client.upsert("likes", rows + tomb_rows)
        pushed["likes"] = len(rows) + len(tomb_rows)
        for tid in self.state["tombstones"]["likes"]:
            self.state["synced"]["likes"].pop(tid, None)
        self.state["tombstones"]["likes"] = []

        playlist_rows = []
        for index, playlist in enumerate(self.store.data.get("playlists", [])):
            pid = playlist.get("id")
            payload = {"name": playlist.get("name") or "Untitled",
                       "pinned": bool(playlist.get("pinned")), "sort_order": index}
            digest = payload_hash(payload)
            record = self.state["synced"]["playlists"].get(pid)
            if record and record.get("hash") == digest:
                continue
            updated = stamp
            playlist["updated_at"] = updated
            playlist_rows.append({"id": pid, "user_id": uid, "name": payload["name"],
                                  "pinned": payload["pinned"], "cover": playlist.get("cover"),
                                  "sort_order": index, "created_at": updated,
                                  "updated_at": updated, "deleted_at": None})
            self.state["synced"]["playlists"][pid] = {
                "updated_at": updated, "hash": digest, "payload": payload}
        playlist_tombs = []
        for pid in self.state["tombstones"]["playlists"]:
            record = self.state["synced"]["playlists"].get(pid) or {}
            payload = record.get("payload") or {"name": "Untitled", "pinned": False, "sort_order": 0}
            playlist_tombs.append({"id": pid, "user_id": uid, "name": payload["name"],
                                   "pinned": payload["pinned"], "cover": None,
                                   "sort_order": payload["sort_order"], "created_at": stamp,
                                   "updated_at": stamp, "deleted_at": stamp})
        self.client.upsert("playlists", playlist_rows + playlist_tombs)
        pushed["playlists"] = len(playlist_rows) + len(playlist_tombs)
        for pid in self.state["tombstones"]["playlists"]:
            self.state["synced"]["playlists"].pop(pid, None)
        self.state["tombstones"]["playlists"] = []

        track_rows = []
        for playlist in self.store.data.get("playlists", []):
            pid = playlist.get("id")
            for position, track in enumerate(playlist.get("tracks", [])):
                tid = track.get("id")
                if not tid:
                    continue
                key = f"{pid}|{tid}"
                clean = clean_track(track)
                payload = {"position": position, "track": clean}
                digest = payload_hash(payload)
                record = self.state["synced"]["playlist_tracks"].get(key)
                if record and record.get("hash") == digest:
                    continue
                track_rows.append({"playlist_id": pid, "user_id": uid, "track_id": tid,
                                   "position": position, "track": clean,
                                   "updated_at": stamp, "deleted_at": None})
                self.state["synced"]["playlist_tracks"][key] = {
                    "updated_at": stamp, "hash": digest, "payload": payload}
        track_tombs = []
        for key in self.state["tombstones"]["playlist_tracks"]:
            pid, _, tid = key.partition("|")
            record = self.state["synced"]["playlist_tracks"].get(key) or {}
            payload = record.get("payload") or {"position": 0, "track": {"id": tid}}
            track_tombs.append({"playlist_id": pid, "user_id": uid, "track_id": tid,
                                "position": payload.get("position") or 0,
                                "track": payload.get("track") or {"id": tid},
                                "updated_at": stamp, "deleted_at": stamp})
        self.client.upsert("playlist_tracks", track_rows + track_tombs)
        pushed["playlist_tracks"] = len(track_rows) + len(track_tombs)
        for key in self.state["tombstones"]["playlist_tracks"]:
            self.state["synced"]["playlist_tracks"].pop(key, None)
        self.state["tombstones"]["playlist_tracks"] = []

        library, skipped = self.build_library()
        library_rows = []
        for key, track in library.items():
            digest = payload_hash(track)
            record = self.state["synced"]["library_tracks"].get(key)
            if record and record.get("hash") == digest:
                continue
            library_rows.append({"user_id": uid, "track_key": key, "track": track,
                                 "updated_at": stamp, "deleted_at": None})
            self.state["synced"]["library_tracks"][key] = {
                "updated_at": stamp, "hash": digest, "payload": track}
        library_tombs = []
        for key in self.state["tombstones"]["library_tracks"]:
            record = self.state["synced"]["library_tracks"].get(key) or {}
            track = record.get("payload") or {}
            library_tombs.append({"user_id": uid, "track_key": key, "track": track,
                                  "updated_at": stamp, "deleted_at": stamp})
        self.client.upsert("library_tracks", library_rows + library_tombs)
        pushed["library_tracks"] = len(library_rows) + len(library_tombs)
        for key in self.state["tombstones"]["library_tracks"]:
            self.state["synced"]["library_tracks"].pop(key, None)
        self.state["tombstones"]["library_tracks"] = []
        self.state["library"] = library

        pushed["playback_positions"] = 0

        profile_count = self.push_profile(uid, stamp)
        pushed["profiles"] = profile_count

        self.store.save()
        self.state["last_sync"] = now_iso()
        self.save_state()
        notes = []
        if skipped:
            notes.append(f"{skipped} downloaded track(s) had no metadata and were skipped.")
        notes.append("Playback positions are not stored by the CLI yet, so none were synced.")
        return {"pushed": pushed, "skipped_library": skipped, "notes": notes}

    def push_profile(self, uid: str, stamp: str) -> int:
        settings = dict(self.store.data.get("settings", {}))
        display_name = settings.get("display_name") or settings.get("name")
        digest = payload_hash({"settings": settings, "display_name": display_name})
        record = self.state["synced"]["profiles"].get("profile")
        if record and record.get("hash") == digest:
            return 0
        row = {"user_id": uid, "display_name": display_name,
               "settings": settings, "updated_at": stamp}
        self.client.upsert("profiles", [row])
        self.state["synced"]["profiles"]["profile"] = {"updated_at": stamp, "hash": digest}
        return 1

    def run(self) -> dict:
        pulled = self.pull()
        pushed = self.push()
        return {"pulled": pulled, "pushed": pushed}

    def pending_counts(self) -> dict:
        ensure_playlist_ids(self.store)
        self.scan_tombstones()
        counts = {
            "likes": len(self.state["tombstones"]["likes"]),
            "playlists": len(self.state["tombstones"]["playlists"]),
            "playlist_tracks": len(self.state["tombstones"]["playlist_tracks"]),
            "library_tracks": len(self.state["tombstones"]["library_tracks"]),
        }
        for track in self.store.data.get("likes", []):
            record = self.state["synced"]["likes"].get(track.get("id"))
            if not record or record.get("hash") != payload_hash(clean_track(track)):
                counts["likes"] += 1
        for index, playlist in enumerate(self.store.data.get("playlists", [])):
            payload = {"name": playlist.get("name") or "Untitled",
                       "pinned": bool(playlist.get("pinned")), "sort_order": index}
            record = self.state["synced"]["playlists"].get(playlist.get("id"))
            if not record or record.get("hash") != payload_hash(payload):
                counts["playlists"] += 1
            for position, track in enumerate(playlist.get("tracks", [])):
                key = f"{playlist.get('id')}|{track.get('id')}"
                payload_t = {"position": position, "track": clean_track(track)}
                record_t = self.state["synced"]["playlist_tracks"].get(key)
                if not record_t or record_t.get("hash") != payload_hash(payload_t):
                    counts["playlist_tracks"] += 1
        library, _ = self.build_library()
        for key, track in library.items():
            record = self.state["synced"]["library_tracks"].get(key)
            if not record or record.get("hash") != payload_hash(track):
                counts["library_tracks"] += 1
        return counts


def pull(store: Store | None = None, client: SupabaseClient | None = None) -> dict:
    return SyncEngine(store, client).pull()


def push(store: Store | None = None, client: SupabaseClient | None = None) -> dict:
    return SyncEngine(store, client).push()


def run(store: Store | None = None, client: SupabaseClient | None = None) -> dict:
    return SyncEngine(store, client).run()


def status() -> dict:
    config = get_config()
    session = load_session()
    state = load_sync_state()
    result = {
        "configured": config is not None,
        "signed_in": session is not None,
        "email": (session or {}).get("email"),
        "user_id": (session or {}).get("user_id"),
        "last_sync": state.get("last_sync"),
        "pending": None,
    }
    if session is not None:
        try:
            engine = SyncEngine()
            result["pending"] = engine.pending_counts()
            engine.save_state()
        except Exception:
            result["pending"] = None
    return result
