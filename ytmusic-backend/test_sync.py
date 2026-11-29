import json
import os
import stat
import sys
import tempfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import sync


TRACK = {"id": "abc123", "source": "youtube", "title": "Song", "artist": "Artist", "album": "Album", "duration_s": 200, "artwork": None}
OLD = "2026-01-01T00:00:00+00:00"
NEW = "2026-02-01T00:00:00+00:00"
NEWER = "2026-03-01T00:00:00+00:00"


def like_row(track_id, updated_at, deleted_at=None, title="Song"):
    track = dict(TRACK)
    track["id"] = track_id
    track["title"] = title
    return {"user_id": "u1", "track_id": track_id, "track": track, "created_at": updated_at, "updated_at": updated_at, "deleted_at": deleted_at}


def test_lww_newer_local_wins():
    merged = sync.merge_records([like_row("a", NEW, title="Local")], [like_row("a", OLD, title="Remote")], sync.ROW_KEYS["likes"])
    assert merged["a"]["track"]["title"] == "Local"
    assert merged["a"]["updated_at"] == NEW


def test_lww_stale_push_ignored():
    merged = sync.merge_records([like_row("a", OLD, title="Stale")], [like_row("a", NEWER, title="Remote")], sync.ROW_KEYS["likes"])
    assert merged["a"]["track"]["title"] == "Remote"
    assert merged["a"]["updated_at"] == NEWER


def test_lww_tombstone_deletes():
    merged = sync.merge_records([], [like_row("a", NEW, deleted_at=NEW)], sync.ROW_KEYS["likes"])
    state = sync.state_from_rows({"likes": list(merged.values()), "playlists": [], "playlist_tracks": [], "library_tracks": [], "playback_positions": []}, None)
    assert state["likes"] == []
    merged2 = sync.merge_records([like_row("a", NEWER, deleted_at=NEWER)], [like_row("a", OLD)], sync.ROW_KEYS["likes"])
    assert merged2["a"]["deleted_at"] == NEWER
    state2 = sync.state_from_rows({"likes": list(merged2.values()), "playlists": [], "playlist_tracks": [], "library_tracks": [], "playback_positions": []}, None)
    assert state2["likes"] == []


def test_track_key_stable():
    a = sync.track_key({"title": "Song", "artist": "Artist", "duration_s": 200})
    b = sync.track_key({"title": "SONG", "artist": "artist", "duration_s": 200, "id": "loc_different"})
    c = sync.track_key({"title": "Song", "artist": "Artist", "duration_s": 201})
    assert a == b
    assert a != c
    assert len(a) == 64


def test_session_file_permissions():
    with tempfile.TemporaryDirectory() as tmp:
        store = sync.SessionStore(tmp)
        store.save({"access_token": "x", "refresh_token": "y", "user": {"id": "u1", "email": "a@b.c"}})
        mode = stat.S_IMODE(os.stat(store.path).st_mode)
        assert mode == 0o600, oct(mode)
        dir_mode = stat.S_IMODE(os.stat(tmp).st_mode)
        assert store.load()["user"]["email"] == "a@b.c"
        store.clear()
        assert not store.path.exists()


def test_disabled_status(monkeypatch=None):
    old_url = os.environ.pop("ARZXSH_SUPABASE_URL", None)
    old_key = os.environ.pop("ARZXSH_SUPABASE_ANON_KEY", None)
    try:
        result = sync.status()
        assert result["enabled"] is False
        assert result["signed_in"] is False
        config = sync.Config.from_env()
        assert config.enabled is False
        engine, client = sync.default_engine()
        try:
            engine.run_sync({"playlists": [], "likes": [], "settings": {}})
            raise AssertionError("run_sync should refuse when disabled")
        except sync.SyncError as exc:
            assert "not set up" in str(exc)
    finally:
        if old_url is not None:
            os.environ["ARZXSH_SUPABASE_URL"] = old_url
        if old_key is not None:
            os.environ["ARZXSH_SUPABASE_ANON_KEY"] = old_key


class FakeTransport:
    def __init__(self):
        self.tables = {table: [] for table in sync.TABLES}
        self.tables["profiles"] = []
        self.pushed = []

    def __call__(self, method, url, headers, params, body):
        if "/auth/v1/token" in url:
            return 200, {"access_token": "tok", "refresh_token": "ref", "expires_in": 3600, "user": {"id": "u1", "email": "a@b.c"}}
        table = url.rsplit("/rest/v1/", 1)[1]
        if method == "GET":
            rows = list(self.tables[table])
            if params and params.get("updated_at"):
                cursor = params["updated_at"][3:]
                rows = [r for r in rows if r.get("updated_at", "") > cursor]
            return 200, rows
        if method == "POST":
            self.pushed.append((table, body))
            for row in body or []:
                key_fn = sync.ROW_KEYS.get(table)
                if table == "profiles":
                    self.tables[table] = [row]
                    continue
                key = key_fn(row)
                existing = {key_fn(r): r for r in self.tables[table]}
                old = existing.get(key)
                if old is None or sync.parse_ts(row.get("updated_at")) > sync.parse_ts(old.get("updated_at")):
                    existing[key] = row
                self.tables[table] = list(existing.values())
            return 201, None
        return 405, None


def make_engine(tmp, transport):
    sessions = sync.SessionStore(tmp)
    sessions.save({"access_token": "tok", "refresh_token": "ref", "expires_at": 9999999999, "user": {"id": "u1", "email": "a@b.c"}})
    config = sync.Config("https://example.supabase.co", "anon")
    client = sync.SupabaseClient(config, sessions, transport=transport)
    return sync.SyncEngine(client, sync.MirrorStore(tmp))


def test_run_sync_roundtrip_and_remote_win():
    with tempfile.TemporaryDirectory() as tmp:
        transport = FakeTransport()
        engine = make_engine(tmp, transport)
        state = {"playlists": [{"id": "pl_local1", "name": "Mine", "tracks": [TRACK]}], "likes": [TRACK], "settings": {"name": "Arzu", "theme": "midnight"}, "pinned": []}
        merged, stamp = engine.run_sync(state, library_tracks=[])
        assert len(merged["playlists"]) == 1
        pid = merged["playlists"][0]["id"]
        assert len(pid) == 36 and pid.count("-") == 4
        assert merged["playlists"][0]["tracks"][0]["id"] == "abc123"
        assert merged["likes"][0]["id"] == "abc123"
        assert merged["settings"]["name"] == "Arzu"
        assert transport.tables["likes"]
        transport.tables["likes"] = [like_row("abc123", "2999-01-01T00:00:00+00:00", deleted_at="2999-01-01T00:00:00+00:00")]
        mirror = sync.MirrorStore(tmp).load()
        mirror["cursors"] = {}
        sync.MirrorStore(tmp).save(mirror)
        merged2, _ = engine.run_sync(merged, library_tracks=[])
        assert merged2["likes"] == []


def test_pkce_url_and_state_guard():
    with tempfile.TemporaryDirectory() as tmp:
        transport = FakeTransport()
        config = sync.Config("https://example.supabase.co", "anon")
        client = sync.SupabaseClient(config, sync.SessionStore(tmp), transport=transport)
        url = client.start_auth()
        assert url.startswith("https://example.supabase.co/auth/v1/authorize?")
        assert "provider=google" in url
        assert "code_challenge_method=s256" in url
        try:
            client.finish_auth("code", "wrong-state")
            raise AssertionError("bad state should fail")
        except sync.SyncError:
            pass
        state = client._pkce["state"]
        client.finish_auth("code", state)
        assert client.signed_in()
        assert client.email() == "a@b.c"
        mode = stat.S_IMODE(os.stat(sync.SessionStore(tmp).path).st_mode)
        assert mode == 0o600


if __name__ == "__main__":
    failures = 0
    for name, fn in sorted(list(globals().items())):
        if name.startswith("test_") and callable(fn):
            try:
                fn()
                print(f"PASS {name}")
            except Exception as exc:
                failures += 1
                print(f"FAIL {name}: {exc.__class__.__name__}: {exc}")
    sys.exit(1 if failures else 0)
