from __future__ import annotations

import json
import os
import sys
import tempfile
import threading
import urllib.parse
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from arzxsh_cli import sync
from arzxsh_cli.store import Store

UID = "11111111-1111-1111-1111-111111111111"
PK = {
    "profiles": ("user_id",),
    "playlists": ("id",),
    "playlist_tracks": ("playlist_id", "track_id"),
    "likes": ("user_id", "track_id"),
    "library_tracks": ("user_id", "track_key"),
    "playback_positions": ("user_id", "track_id"),
}


def parse_ts(value):
    if not value:
        return datetime(1970, 1, 1, tzinfo=timezone.utc)
    return datetime.fromisoformat(str(value).replace("Z", "+00:00"))


class FakeSupabase:
    def __init__(self):
        self.rows = {table: {} for table in PK}
        self.requests = []
        outer = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, format, *args):
                pass

            def reply(self, status, payload):
                body = b"" if payload is None else json.dumps(payload).encode()
                self.send_response(status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                self.wfile.write(body)

            def do_GET(self):
                parsed = urllib.parse.urlparse(self.path)
                query = urllib.parse.parse_qs(parsed.query)
                if self.headers.get("Authorization") != "Bearer good-token":
                    self.reply(401, {"message": "bad token"})
                    return
                table = parsed.path.rsplit("/", 1)[-1]
                outer.requests.append(("GET", table, dict(query)))
                rows = list(outer.rows.get(table, {}).values())
                cursor = (query.get("updated_at") or [None])[0]
                if cursor and cursor.startswith("gt."):
                    floor = parse_ts(cursor[3:])
                    rows = [r for r in rows if parse_ts(r.get("updated_at")) > floor]
                rows.sort(key=lambda r: parse_ts(r.get("updated_at")))
                self.reply(200, rows)

            def do_POST(self):
                parsed = urllib.parse.urlparse(self.path)
                query = urllib.parse.parse_qs(parsed.query)
                length = int(self.headers.get("Content-Length") or 0)
                body = json.loads(self.rfile.read(length) or b"null")
                if parsed.path == "/auth/v1/token":
                    grant = (query.get("grant_type") or [""])[0]
                    outer.requests.append(("TOKEN", grant, body))
                    self.reply(200, {
                        "access_token": "good-token",
                        "refresh_token": "refresh-2",
                        "expires_in": 3600,
                        "user": {"id": UID, "email": "arzu@example.com"},
                    })
                    return
                table = parsed.path.rsplit("/", 1)[-1]
                outer.requests.append(("POST", table, body))
                store = outer.rows.setdefault(table, {})
                for row in body or []:
                    key = tuple(row.get(field) for field in PK[table])
                    old = store.get(key)
                    if old is not None and parse_ts(row.get("updated_at")) <= parse_ts(old.get("updated_at")):
                        continue
                    store[key] = row
                self.reply(201, None)

        self.server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.port = self.server.server_address[1]
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)

    @property
    def url(self):
        return f"http://127.0.0.1:{self.port}"

    def start(self):
        self.thread.start()
        return self

    def stop(self):
        self.server.shutdown()
        self.server.server_close()

    def seed(self, table, row):
        key = tuple(row.get(field) for field in PK[table])
        self.rows[table][key] = row

    def posts(self, table):
        return [body for kind, name, body in self.requests if kind == "POST" and name == table]


class Env:
    def __enter__(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.fake = FakeSupabase().start()
        self.saved = {k: os.environ.get(k) for k in
                      ("XDG_STATE_HOME", "ARZXSH_SUPABASE_URL", "ARZXSH_SUPABASE_ANON_KEY")}
        os.environ["XDG_STATE_HOME"] = self.tmp.name
        os.environ["ARZXSH_SUPABASE_URL"] = self.fake.url
        os.environ["ARZXSH_SUPABASE_ANON_KEY"] = "anon-test"
        sync.save_session({
            "access_token": "good-token",
            "refresh_token": "refresh-1",
            "expires_at": datetime.now(timezone.utc).timestamp() + 3600,
            "user_id": UID,
            "email": "arzu@example.com",
        })
        return self

    def __exit__(self, *exc):
        self.fake.stop()
        for key, value in self.saved.items():
            if value is None:
                os.environ.pop(key, None)
            else:
                os.environ[key] = value
        self.tmp.cleanup()
        return False


def make_track(tid="vid1", title="Song One", artist="Artist", duration=200):
    return {"id": tid, "source": "youtube", "title": title, "artist": artist,
            "album": "Alb", "duration_s": duration, "artwork": None}


def test_pull_merge():
    with Env() as env:
        pid = "22222222-2222-2222-2222-222222222222"
        track = make_track()
        env.fake.seed("likes", {"user_id": UID, "track_id": "vid1", "track": track,
                                "created_at": "2026-01-01T00:00:00Z",
                                "updated_at": "2026-01-01T00:00:00Z", "deleted_at": None})
        env.fake.seed("playlists", {"id": pid, "user_id": UID, "name": "Pulled Mix",
                                    "pinned": False, "cover": None, "sort_order": 0,
                                    "created_at": "2026-01-01T00:00:00Z",
                                    "updated_at": "2026-01-01T00:00:00Z", "deleted_at": None})
        env.fake.seed("playlist_tracks", {"playlist_id": pid, "user_id": UID, "track_id": "vid1",
                                          "position": 0, "track": track,
                                          "updated_at": "2026-01-01T00:00:01Z", "deleted_at": None})
        env.fake.seed("profiles", {"user_id": UID, "display_name": "Arzu",
                                   "settings": {"accent": "pink"},
                                   "updated_at": "2026-01-01T00:00:00Z"})
        store = Store()
        engine = sync.SyncEngine(store)
        result = engine.pull()
        assert result["pulled"]["likes"] == 1, result
        assert [t["id"] for t in store.data["likes"]] == ["vid1"]
        assert len(store.data["playlists"]) == 1
        playlist = store.data["playlists"][0]
        assert playlist["id"] == pid
        assert playlist["name"] == "Pulled Mix"
        assert [t["id"] for t in playlist["tracks"]] == ["vid1"]
        assert store.data["settings"]["accent"] == "pink"
        assert store.data["settings"]["display_name"] == "Arzu"
        reloaded = Store()
        assert reloaded.data["playlists"][0]["id"] == pid


def test_push_payload_shape():
    with Env() as env:
        store = Store()
        track = make_track()
        other = make_track("vid2", "Song Two", "Artist", 180)
        store.data["likes"] = [track]
        store.data["playlists"] = [{"name": "Local Mix", "tracks": [track, other]}]
        store.data["downloads"] = {"vid1": "local1"}
        store.save()
        engine = sync.SyncEngine(store)
        result = engine.push()
        assert result["pushed"]["likes"] == 1, result
        likes_posts = env.fake.posts("likes")
        assert likes_posts, env.fake.requests
        row = likes_posts[0][0]
        assert row["user_id"] == UID
        assert row["track_id"] == "vid1"
        assert row["track"]["title"] == "Song One"
        assert row["deleted_at"] is None
        assert row["updated_at"]
        playlist_row = env.fake.posts("playlists")[0][0]
        pid = store.data["playlists"][0]["id"]
        assert playlist_row["id"] == pid
        assert playlist_row["name"] == "Local Mix"
        track_rows = env.fake.posts("playlist_tracks")[0]
        assert [(r["track_id"], r["position"]) for r in track_rows] == [("vid1", 0), ("vid2", 1)]
        assert all(r["playlist_id"] == pid for r in track_rows)
        library_rows = env.fake.posts("library_tracks")[0]
        keys = {r["track_key"] for r in library_rows}
        assert sync.track_key(track) in keys
        assert all(r["user_id"] == UID for r in library_rows)
        profile_row = env.fake.posts("profiles")[0][0]
        assert profile_row["user_id"] == UID
        assert profile_row["settings"]["accent"] == store.data["settings"]["accent"]
        reloaded = Store()
        assert reloaded.data["playlists"][0]["id"] == pid
        second = sync.SyncEngine(Store()).push()
        assert second["pushed"]["likes"] == 0, second


def test_tombstone_propagation():
    with Env() as env:
        store = Store()
        track = make_track()
        store.toggle_like(track)
        engine = sync.SyncEngine(store)
        engine.push()
        assert env.fake.posts("likes")
        store2 = Store()
        store2.toggle_like(track)
        assert store2.data["likes"] == []
        engine2 = sync.SyncEngine(store2)
        engine2.push()
        tomb = [r for rows in env.fake.posts("likes") for r in rows if r.get("deleted_at")]
        assert tomb and tomb[-1]["track_id"] == "vid1", env.fake.posts("likes")
        state = sync.load_sync_state()
        assert state["tombstones"]["likes"] == []
        store3 = Store()
        store3.toggle_like(track)
        future = "2999-01-01T00:00:00Z"
        env.fake.seed("likes", {"user_id": UID, "track_id": "vid1", "track": track,
                                "created_at": future, "updated_at": future,
                                "deleted_at": future})
        engine3 = sync.SyncEngine(store3)
        engine3.pull()
        assert Store().data["likes"] == []


def test_lww_stale_does_not_overwrite():
    with Env() as env:
        store = Store()
        track = make_track(title="Fresh Title")
        store.data["likes"] = [track]
        store.save()
        engine = sync.SyncEngine(store)
        engine.push()
        stale = make_track(title="Stale Title")
        env.fake.seed("likes", {"user_id": UID, "track_id": "vid1", "track": stale,
                                "created_at": "2000-01-01T00:00:00Z",
                                "updated_at": "2000-01-01T00:00:00Z", "deleted_at": None})
        engine2 = sync.SyncEngine(Store())
        engine2.pull()
        likes = Store().data["likes"]
        assert likes and likes[0]["title"] == "Fresh Title", likes


def test_refresh_on_401():
    with Env() as env:
        session = sync.load_session()
        session["access_token"] = "stale-token"
        sync.save_session(session)
        store = Store()
        engine = sync.SyncEngine(store)
        engine.pull()
        updated = sync.load_session()
        assert updated["access_token"] == "good-token"
        assert updated["refresh_token"] == "refresh-2"
        grants = [body for kind, name, body in env.fake.requests if kind == "TOKEN"]
        assert grants and grants[0].get("refresh_token") == "refresh-1"


def test_run_pull_then_push():
    with Env() as env:
        track = make_track()
        env.fake.seed("likes", {"user_id": UID, "track_id": "vid1", "track": track,
                                "created_at": "2026-01-01T00:00:00Z",
                                "updated_at": "2026-01-01T00:00:00Z", "deleted_at": None})
        store = Store()
        engine = sync.SyncEngine(store)
        result = engine.run()
        assert Store().data["likes"][0]["id"] == "vid1"
        state = sync.load_sync_state()
        assert state["last_sync"]
        assert state["cursors"].get("likes")


if __name__ == "__main__":
    failures = 0
    for name, fn in sorted(dict(globals()).items()):
        if name.startswith("test_") and callable(fn):
            try:
                fn()
                print(f"PASS {name}")
            except Exception as exc:
                failures += 1
                print(f"FAIL {name}: {type(exc).__name__}: {exc}")
    print(f"{failures} failure(s)")
    raise SystemExit(1 if failures else 0)
