import contextlib
import hashlib
import io
import http.client
import json
import os
import shutil
import struct
import subprocess
import sys
import tempfile
import threading
import unittest
from http.server import ThreadingHTTPServer
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from arzxsh_presence.adapters import discord as discord_module
from arzxsh_presence.adapters import lastfm as lastfm_module
from arzxsh_presence.adapters.base import Adapter
from arzxsh_presence.adapters.discord import DiscordAdapter, build_activity, build_set_activity
from arzxsh_presence.adapters.instagram import NOTE_LIMIT, InstagramAdapter, best_match, format_note, normalize
from arzxsh_presence.adapters.lastfm import LastFmAdapter, api_signature
from arzxsh_presence.events import EventError, NowPlayingEvent
from arzxsh_presence.server import DEFAULT_DISCORD_CLIENT_ID, PrivacyState, default_adapters, discord_client_id, make_handler


def playing(title="Song", artist="Artist", **extra):
    return NowPlayingEvent.from_dict({"type": "playing", "title": title, "artist": artist, **extra})


class EventTests(unittest.TestCase):
    def test_valid_event(self):
        event = playing(album="Album", duration_ms=200000, source="desktop")
        self.assertEqual(event.track_key, "song|artist")
        self.assertEqual(event.to_dict()["album"], "Album")

    def test_title_required_when_playing(self):
        with self.assertRaises(EventError):
            NowPlayingEvent.from_dict({"type": "playing", "artist": "A"})

    def test_bad_type_rejected(self):
        with self.assertRaises(EventError):
            NowPlayingEvent.from_dict({"type": "explode", "title": "S"})

    def test_bad_cover_url_rejected(self):
        with self.assertRaises(EventError):
            playing(cover_url="javascript:alert(1)")

    def test_unknown_source_normalized(self):
        self.assertEqual(playing(source="evil").source, "unknown")


class NoteFormatTests(unittest.TestCase):
    def test_short_note(self):
        self.assertEqual(format_note("Song", "Artist"), "\U0001f3a7 Song - Artist")

    def test_truncation_at_limit(self):
        note = format_note("x" * 100, "y" * 100)
        self.assertLessEqual(len(note), NOTE_LIMIT)
        self.assertTrue(note.endswith("\u2026"))

    def test_no_artist(self):
        self.assertEqual(format_note("Song", ""), "\U0001f3a7 Song")


class InstagramAdapterTests(unittest.TestCase):
    def make_adapter(self):
        clock = [1000.0]
        adapter = InstagramAdapter(dry_run=True, min_interval=180, clock=lambda: clock[0])
        return adapter, clock

    def test_dry_run_posts_nothing(self):
        adapter, _ = self.make_adapter()
        result = adapter.handle(playing())
        self.assertTrue(result.startswith("dry-run"))

    def test_dedupe_same_track(self):
        adapter, clock = self.make_adapter()
        adapter.handle(playing())
        clock[0] += 1000
        self.assertEqual(adapter.handle(playing()), "duplicate")

    def test_rate_limit_queues_latest_only(self):
        adapter, clock = self.make_adapter()
        adapter.handle(playing(title="One"))
        clock[0] += 30
        self.assertTrue(adapter.handle(playing(title="Two")).startswith("queued"))
        clock[0] += 30
        self.assertTrue(adapter.handle(playing(title="Three")).startswith("queued"))
        self.assertIsNone(adapter.flush())
        clock[0] += 200
        result = adapter.flush()
        self.assertIn("Three", result)
        self.assertNotIn("Two", result)
        self.assertIsNone(adapter.flush())

    def test_pause_clears_queued_track(self):
        adapter, clock = self.make_adapter()
        adapter.handle(playing(title="One"))
        clock[0] += 30
        adapter.handle(playing(title="Two"))
        adapter.handle(NowPlayingEvent.from_dict({"type": "paused", "title": "Two"}))
        clock[0] += 1000
        self.assertIsNone(adapter.flush())

    def test_missing_session_self_disables(self):
        adapter = InstagramAdapter(session_file="/nonexistent/ig-session.json", dry_run=False)
        result = adapter.handle(playing())
        self.assertFalse(adapter.enabled)
        self.assertIn("session file not found", result)
        self.assertIn("disabled", adapter.handle(playing(title="Other")))

    def test_no_session_and_no_dry_run_disabled(self):
        adapter = InstagramAdapter(session_file="", dry_run=False)
        self.assertFalse(adapter.enabled)
        self.assertTrue(adapter.disabled_reason)

    def test_pause_deletes_note_dry_run(self):
        adapter, _ = self.make_adapter()
        adapter.handle(playing())
        event = NowPlayingEvent.from_dict({"type": "paused", "title": "Song"})
        self.assertIn("paused: dry-run: note would be deleted", adapter.handle(event))

    def test_min_interval_floor(self):
        adapter = InstagramAdapter(dry_run=True, min_interval=5)
        self.assertGreaterEqual(adapter.min_interval, 60)


class DiscordPayloadTests(unittest.TestCase):
    def test_activity_shape(self):
        event = playing(album="Album", cover_url="https://example.com/c.jpg",
                        started_at=1700000000.0, duration_ms=180000)
        activity = build_activity(event)
        self.assertEqual(activity["type"], 2)
        self.assertEqual(activity["details"], "Song")
        self.assertEqual(activity["state"], "Artist")
        self.assertEqual(activity["timestamps"]["start"], 1700000000000)
        self.assertEqual(activity["timestamps"]["end"], 1700000180000)
        self.assertEqual(activity["assets"]["large_image"], "https://example.com/c.jpg")
        self.assertEqual(activity["assets"]["large_text"], "Album")

    def test_pause_clears_activity(self):
        event = NowPlayingEvent.from_dict({"type": "paused", "title": "Song"})
        payload = build_set_activity(event, pid=123)
        self.assertEqual(payload["cmd"], "SET_ACTIVITY")
        self.assertEqual(payload["args"]["pid"], 123)
        self.assertIsNone(payload["args"]["activity"])
        self.assertTrue(payload["nonce"])


class DiscordDisabledTests(unittest.TestCase):
    def test_missing_client_id_disables_with_reason(self):
        adapter = DiscordAdapter("")
        self.assertFalse(adapter.enabled)
        self.assertIn("DISCORD_CLIENT_ID", adapter.disabled_reason)
        self.assertIn("disabled", adapter.handle(playing()))


class LastFmTests(unittest.TestCase):
    def test_signature(self):
        params = {"method": "track.scrobble", "api_key": "KEY", "artist": "A", "track": "T"}
        expected = hashlib.md5(b"api_keyKEYartistAmethodtrack.scrobbletrackTSECRET").hexdigest()
        self.assertEqual(api_signature(params, "SECRET"), expected)

    def test_signature_ignores_format(self):
        params = {"method": "m", "format": "json"}
        self.assertEqual(api_signature(params, "S"), api_signature({"method": "m"}, "S"))

    def test_disabled_without_keys(self):
        adapter = LastFmAdapter(api_key="", api_secret="", session_key="")
        self.assertFalse(adapter.enabled)
        self.assertEqual(adapter.handle(playing()), "disabled")



class PrivacyTests(unittest.TestCase):
    def test_hidden_song_never_posted_and_clears_on_next_track(self):
        privacy = PrivacyState(clock=lambda: 1000.0)
        privacy.hide("song", "secret|artist")
        self.assertTrue(privacy.suppresses(playing(title="Secret")))
        self.assertFalse(privacy.suppresses(playing(title="Other")))
        self.assertFalse(privacy.suppresses(playing(title="Secret")))

    def test_hide_for_an_hour(self):
        clock = [1000.0]
        privacy = PrivacyState(clock=lambda: clock[0])
        privacy.hide("hour")
        self.assertTrue(privacy.suppresses(playing()))
        clock[0] += 3601
        self.assertFalse(privacy.suppresses(playing()))

    def test_private_session_until_unhide(self):
        privacy = PrivacyState(clock=lambda: 1000.0)
        privacy.hide("session")
        self.assertTrue(privacy.suppresses(playing()))
        privacy.unhide()
        self.assertFalse(privacy.suppresses(playing()))

    def test_pause_not_suppressed(self):
        privacy = PrivacyState(clock=lambda: 1000.0)
        privacy.hide("session")
        event = NowPlayingEvent.from_dict({"type": "paused", "title": "Song"})
        self.assertFalse(privacy.suppresses(event))

    def test_instagram_hide_clears_queue(self):
        clock = [1000.0]
        adapter = InstagramAdapter(dry_run=True, min_interval=180, clock=lambda: clock[0])
        adapter.handle(playing(title="One"))
        clock[0] += 30
        adapter.handle(playing(title="Two"))
        self.assertIn("deleted", adapter.hide())
        clock[0] += 1000
        self.assertIsNone(adapter.flush())

    def test_services_and_audience_validation(self):
        event = playing(services={"discord": False, "instagram": True, "evil": True},
                        ig_audience="close_friends")
        self.assertEqual(event.services, {"discord": False, "instagram": True})
        self.assertEqual(event.ig_audience, "close_friends")
        with self.assertRaises(EventError):
            playing(ig_audience="everyone")

    def test_default_discord_client_id(self):
        self.assertEqual(discord_client_id(), DEFAULT_DISCORD_CLIENT_ID)
        adapter = DiscordAdapter(DEFAULT_DISCORD_CLIENT_ID)
        self.assertTrue(adapter.enabled)


class EventValidationTests(unittest.TestCase):
    def test_non_finite_and_out_of_range_started_at_rejected(self):
        for value in (float("nan"), float("inf"), -1, 99999999999, 10 ** 400):
            with self.assertRaises(EventError):
                playing(started_at=value)

    def test_service_toggle_must_be_boolean(self):
        with self.assertRaises(EventError):
            playing(services={"discord": "false"})

    def test_cover_url_credentials_rejected(self):
        with self.assertRaises(EventError):
            playing(cover_url="https://user:pass@example.com/c.jpg")
        with self.assertRaises(EventError):
            playing(cover_url="https://exa mple.com/c.jpg")


class PrivacyEdgeTests(unittest.TestCase):
    def test_bool_duration_falls_back_to_one_hour(self):
        privacy = PrivacyState(clock=lambda: 1000.0)
        state = privacy.hide("hour", duration_s=True)
        self.assertEqual(state["hidden_until"], 4600.0)

    def test_huge_duration_falls_back_to_one_hour(self):
        privacy = PrivacyState(clock=lambda: 1000.0)
        state = privacy.hide("hour", duration_s=10 ** 400)
        self.assertEqual(state["hidden_until"], 4600.0)

    def test_snapshot_clears_expired_hide(self):
        clock = [1000.0]
        privacy = PrivacyState(clock=lambda: clock[0])
        privacy.hide("hour", duration_s=60)
        clock[0] += 61
        self.assertIsNone(privacy.snapshot()["hidden_until"])


class FakeAdapter(Adapter):
    name = "discord"
    enabled = True
    disabled_reason = ""

    def __init__(self):
        self.calls = []

    def handle(self, event):
        self.calls.append(("handle", event.type, event.title))
        return "ok"

    def hide(self):
        self.calls.append(("hide",))
        return "hidden"


class ServerHttpTests(unittest.TestCase):
    def run_server(self, adapters, token=""):
        server = ThreadingHTTPServer(("127.0.0.1", 0), make_handler(adapters, token=token))
        server.daemon_threads = True
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        return server.server_address[1]

    def request(self, port, method, path, body=None, headers=None):
        conn = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
        payload = json.dumps(body) if isinstance(body, dict) else body
        conn.request(method, path, body=payload, headers=headers or {})
        response = conn.getresponse()
        data = response.read()
        conn.close()
        return response.status, json.loads(data) if data else {}

    def json_headers(self, **extra):
        return {"Content-Type": "application/json", **extra}

    def test_health_requires_token_when_set(self):
        port = self.run_server([FakeAdapter()], token="sekret")
        status, _ = self.request(port, "GET", "/health")
        self.assertEqual(status, 401)
        status, body = self.request(
            port, "GET", "/health", headers={"X-Presence-Token": "sekret"})
        self.assertEqual(status, 200)
        self.assertTrue(body["ok"])
        status, _ = self.request(
            port, "GET", "/health", headers={"X-Presence-Token": "wrong"})
        self.assertEqual(status, 401)

    def test_rebinding_host_and_simple_request_rejected(self):
        adapter = FakeAdapter()
        port = self.run_server([adapter])
        status, _ = self.request(
            port, "POST", "/hide", {"scope": "session"},
            self.json_headers(Host="evil.example"))
        self.assertEqual(status, 401)
        status, _ = self.request(
            port, "POST", "/hide", json.dumps({"scope": "session"}),
            {"Content-Type": "text/plain"})
        self.assertEqual(status, 415)
        self.assertEqual(adapter.calls, [])

    def test_query_string_path_and_body_cap(self):
        adapter = FakeAdapter()
        port = self.run_server([adapter])
        status, _ = self.request(
            port, "POST", "/now-playing?x=1",
            {"type": "playing", "title": "Song"}, self.json_headers())
        self.assertEqual(status, 200)
        status, _ = self.request(
            port, "POST", "/now-playing", "x" * 20000, self.json_headers())
        self.assertEqual(status, 400)
        conn = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
        conn.putrequest("POST", "/now-playing")
        conn.putheader("Content-Type", "application/json")
        conn.putheader("Content-Length", "not-a-number")
        conn.endheaders(b"{}")
        self.assertEqual(conn.getresponse().status, 400)
        conn.close()

    def test_service_off_clears_on_pause(self):
        adapter = FakeAdapter()
        port = self.run_server([adapter])
        status, body = self.request(
            port, "POST", "/now-playing",
            {"type": "paused", "title": "Song", "services": {"discord": False}},
            self.json_headers())
        self.assertEqual(status, 200)
        self.assertEqual(body["results"]["discord"], "off in privacy settings")
        self.assertEqual(adapter.calls, [("hide",)])

    def test_hide_song_normalizes_whitespace(self):
        adapter = FakeAdapter()
        port = self.run_server([adapter])
        status, _ = self.request(
            port, "POST", "/hide",
            {"scope": "song", "title": "My  Song", "artist": "The   Artist"},
            self.json_headers())
        self.assertEqual(status, 200)
        adapter.calls.clear()
        status, body = self.request(
            port, "POST", "/now-playing",
            {"type": "playing", "title": "My Song", "artist": "The Artist"},
            self.json_headers())
        self.assertEqual(status, 200)
        self.assertTrue(body["hidden"])
        self.assertEqual(adapter.calls, [])

    def test_hide_waits_for_in_flight_post(self):
        order = []
        entered = threading.Event()
        release = threading.Event()

        class BlockingAdapter(FakeAdapter):
            def handle(self, event):
                order.append("handle-start")
                entered.set()
                release.wait(5)
                order.append("handle-end")
                return "ok"

            def hide(self):
                order.append("hide")
                return "hidden"

        port = self.run_server([BlockingAdapter()])
        poster = threading.Thread(target=lambda: self.request(
            port, "POST", "/now-playing",
            {"type": "playing", "title": "Song"}, self.json_headers()))
        poster.start()
        self.assertTrue(entered.wait(5))
        hider = threading.Thread(target=lambda: self.request(
            port, "POST", "/hide", {"scope": "session"}, self.json_headers()))
        hider.start()
        hider.join(0.3)
        self.assertEqual(order, ["handle-start"])
        release.set()
        poster.join(5)
        hider.join(5)
        self.assertEqual(order, ["handle-start", "handle-end", "hide"])

    def test_bad_min_interval_env_falls_back(self):
        with patch.dict(os.environ, {"ARZXSH_IG_MIN_INTERVAL": "abc"}):
            adapters = default_adapters()
        instagram = [a for a in adapters if a.name == "instagram"][0]
        self.assertEqual(instagram.min_interval, 180)


class FakeDiscordSocket:
    def __init__(self, frames):
        self.frames = list(frames)
        self.sent = []
        self.closed = False

    def sendall(self, data):
        self.sent.append(data)

    def recv(self, size):
        if not self.frames:
            return b""
        frame = self.frames[0]
        chunk, self.frames[0] = frame[:size], frame[size:]
        if not self.frames[0]:
            self.frames.pop(0)
        return chunk

    def close(self):
        self.closed = True


def ipc_frame(payload):
    data = json.dumps(payload).encode("utf-8")
    return struct.pack("<II", 1, len(data)) + data


class DiscordIpcTests(unittest.TestCase):
    def test_error_frame_is_not_ok(self):
        adapter = DiscordAdapter("123")
        adapter._sock = FakeDiscordSocket([ipc_frame({"evt": "ERROR", "data": {"code": 4000}})])
        with patch.object(adapter, "_connect", return_value=False):
            self.assertEqual(adapter.handle(playing()), "discord not reachable")

    def test_oversized_frame_rejected(self):
        adapter = DiscordAdapter("123")
        adapter._sock = FakeDiscordSocket([struct.pack("<II", 1, 99999999)])
        with self.assertRaises(ConnectionError):
            adapter._recv()

    def test_successful_connect_clears_reconnect_rate_limit(self):
        adapter = DiscordAdapter("123")
        fake = FakeDiscordSocket([ipc_frame({"evt": "READY"})])
        fake.settimeout = lambda timeout: None
        fake.connect = lambda path: None
        with patch.object(discord_module, "_ipc_paths", return_value=["/tmp/discord-ipc-0"]), \
                patch.object(discord_module.os.path, "exists", return_value=True), \
                patch.object(discord_module.socket, "socket", return_value=fake):
            self.assertTrue(adapter._connect())
        self.assertEqual(adapter._last_connect_attempt, 0.0)


class InstagramRetryTests(unittest.TestCase):
    def make_real_adapter(self, client):
        clock = [1000.0]
        handle, path = tempfile.mkstemp()
        os.close(handle)
        self.addCleanup(os.unlink, path)
        adapter = InstagramAdapter(
            session_file=path, dry_run=False, min_interval=180, clock=lambda: clock[0])
        adapter._client = client
        return adapter, clock

    def test_transient_failure_queues_retry_after_interval(self):
        calls = []

        class FlakyClient:
            def create_note(self, note, audience=None):
                calls.append(note)
                if len(calls) == 1:
                    raise RuntimeError("boom")
                return type("Note", (), {"id": "note-1"})()

        adapter, clock = self.make_real_adapter(FlakyClient())
        self.assertIn("queued for retry", adapter.handle(playing()))
        self.assertIsNone(adapter.flush())
        clock[0] += 181
        self.assertEqual(adapter.flush(), "ok")
        self.assertEqual(len(calls), 2)
        self.assertEqual(adapter._last_note_id, "note-1")

    def test_delete_failure_keeps_note_id_for_retry(self):
        class DeleteClient:
            def delete_note(self, note_id):
                raise RuntimeError("boom")

        adapter, _ = self.make_real_adapter(DeleteClient())
        adapter._last_note_id = "note-1"
        adapter._last_track_key = "song|artist"
        self.assertIn("delete failed", adapter.hide())
        self.assertEqual(adapter._last_note_id, "note-1")

    def test_bad_min_interval_falls_back(self):
        self.assertEqual(InstagramAdapter(dry_run=True, min_interval="abc").min_interval, 180)
        self.assertEqual(InstagramAdapter(dry_run=True, min_interval=float("inf")).min_interval, 180)


def fake_track(title="Make It To The Morning", artist="PARTYNEXTDOOR"):
    return type("Track", (), {
        "id": "123", "audio_asset_id": 123, "audio_cluster_id": 456,
        "title": title, "display_artist": artist, "subtitle": artist,
        "highlight_start_times_in_ms": [15000],
    })()


class MusicNoteTests(unittest.TestCase):
    def make_adapter(self, client, **kwargs):
        clock = [1000.0]
        directory = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, directory, True)
        session = os.path.join(directory, "ig-session.json")
        Path(session).write_text("{}")
        adapter = InstagramAdapter(
            session_file=session, dry_run=False, min_interval=180,
            clock=lambda: clock[0], **kwargs)
        adapter._client = client
        return adapter, clock, directory

    def make_client(self, tracks=None, search_error=None, music_error=None):
        calls = {"search": [], "music": [], "text": [], "delete": []}

        class Client:
            def search_music(self, query):
                calls["search"].append(query)
                if search_error:
                    raise search_error
                return tracks if tracks is not None else [fake_track()]

            def create_music_note(self, track, text="", audience=None):
                calls["music"].append((track, text, audience))
                if music_error:
                    raise music_error
                return type("Note", (), {"id": "music-1"})()

            def create_note(self, note, audience=None):
                calls["text"].append(note)
                return type("Note", (), {"id": "text-1"})()

            def delete_note(self, note_id):
                calls["delete"].append(note_id)

        return Client(), calls

    def test_music_note_posted_on_match(self):
        client, calls = self.make_client()
        adapter, _, _ = self.make_adapter(client)
        result = adapter.handle(playing("MakeItToTheMorning", "PARTYNEXTDOOR"))
        self.assertEqual(result, "ok: music note")
        self.assertEqual(calls["search"], ["MakeItToTheMorning PARTYNEXTDOOR"])
        self.assertEqual(calls["music"][0][1], "")
        self.assertEqual(calls["text"], [])
        self.assertEqual(adapter._last_note_id, "music-1")
        self.assertEqual(adapter.hide(), "note deleted")
        self.assertEqual(calls["delete"], ["music-1"])

    def test_weak_match_falls_back_to_text(self):
        client, calls = self.make_client(tracks=[fake_track("Totally Different", "Someone Else")])
        adapter, _, _ = self.make_adapter(client)
        self.assertEqual(adapter.handle(playing("MakeItToTheMorning", "PARTYNEXTDOOR")), "ok")
        self.assertEqual(calls["music"], [])
        self.assertEqual(len(calls["text"]), 1)

    def test_same_title_wrong_artist_rejected(self):
        client, calls = self.make_client(tracks=[fake_track("Heat Waves", "Cover Band")])
        adapter, _, _ = self.make_adapter(client)
        self.assertEqual(adapter.handle(playing("Heat Waves", "Glass Animals")), "ok")
        self.assertEqual(calls["music"], [])
        self.assertEqual(len(calls["text"]), 1)

    def test_search_error_falls_back_to_text(self):
        client, calls = self.make_client(search_error=RuntimeError("boom"))
        adapter, _, _ = self.make_adapter(client)
        self.assertEqual(adapter.handle(playing()), "ok")
        self.assertEqual(len(calls["text"]), 1)

    def test_music_create_error_falls_back_to_text(self):
        client, calls = self.make_client(
            tracks=[fake_track("Song", "Artist")], music_error=RuntimeError("boom"))
        adapter, _, _ = self.make_adapter(client)
        self.assertEqual(adapter.handle(playing()), "ok")
        self.assertEqual(len(calls["music"]), 1)
        self.assertEqual(len(calls["text"]), 1)

    def test_toggle_off_never_searches(self):
        client, calls = self.make_client()
        adapter, _, _ = self.make_adapter(client, music_notes=False)
        self.assertEqual(adapter.handle(playing()), "ok")
        self.assertEqual(calls["search"], [])
        self.assertEqual(len(calls["text"]), 1)

    def test_env_toggle_off(self):
        with patch.dict(os.environ, {"ARZXSH_IG_MUSIC_NOTES": "0"}):
            self.assertFalse(InstagramAdapter(dry_run=True).music_notes)
        with patch.dict(os.environ, {}, clear=False):
            os.environ.pop("ARZXSH_IG_MUSIC_NOTES", None)
            self.assertTrue(InstagramAdapter(dry_run=True).music_notes)

    def test_cache_hit_skips_search_across_adapters(self):
        client, calls = self.make_client()
        adapter, clock, directory = self.make_adapter(client)
        adapter.handle(playing("MakeItToTheMorning", "PARTYNEXTDOOR"))
        cache_path = os.path.join(directory, "ig-music-cache.json")
        self.assertTrue(os.path.isfile(cache_path))
        self.assertEqual(oct(os.stat(cache_path).st_mode)[-3:], "600")
        client2, calls2 = self.make_client()
        adapter2 = InstagramAdapter(
            session_file=os.path.join(directory, "ig-session.json"), dry_run=False,
            min_interval=180, clock=lambda: clock[0])
        adapter2._client = client2
        self.assertEqual(
            adapter2.handle(playing("MakeItToTheMorning", "PARTYNEXTDOOR")), "ok: music note")
        self.assertEqual(calls2["search"], [])
        self.assertEqual(len(calls2["music"]), 1)

    def test_normalize_and_best_match(self):
        self.assertEqual(normalize("Song! (Official Video)"), "song")
        self.assertEqual(normalize("Café del Mar"), "cafe del mar")
        tracks = [fake_track("Song", "Wrong Artist"), fake_track("Song", "Right Artist")]
        self.assertIs(best_match("song", "right artist", tracks), tracks[1])
        self.assertIsNone(best_match("song", "nobody", tracks))

    def test_dedupe_and_interval_unchanged_for_music(self):
        client, calls = self.make_client()
        adapter, clock, _ = self.make_adapter(client)
        adapter.handle(playing("MakeItToTheMorning", "PARTYNEXTDOOR"))
        self.assertEqual(adapter.handle(playing("MakeItToTheMorning", "PARTYNEXTDOOR")), "duplicate")
        self.assertIn("queued", adapter.handle(playing("Other", "Artist")))
        self.assertEqual(len(calls["music"]), 1)


class LastFmResponseTests(unittest.TestCase):
    def make_adapter(self):
        return LastFmAdapter(api_key="k", api_secret="s", session_key="sk")

    def fake_response(self, payload):
        class Response:
            def __enter__(self):
                return self

            def __exit__(self, *args):
                return False

            def read(self, size=-1):
                return json.dumps(payload).encode("utf-8")[:size]

        return Response()

    def test_api_error_body_is_not_marked_scrobbled(self):
        adapter = self.make_adapter()
        with patch.object(lastfm_module.urllib.request, "urlopen",
                          return_value=self.fake_response({"error": 9, "message": "bad session"})):
            self.assertEqual(adapter.handle(playing()), "lastfm error: 9")
        with patch.object(lastfm_module.urllib.request, "urlopen",
                          return_value=self.fake_response({"scrobbles": {}})):
            self.assertEqual(adapter.handle(playing()), "ok")
            self.assertEqual(adapter.handle(playing()), "duplicate")

    def test_concurrent_same_track_scrobbles_once(self):
        adapter = self.make_adapter()
        entered = threading.Event()
        release = threading.Event()
        calls = []

        def slow_urlopen(request, timeout=None):
            calls.append(request)
            entered.set()
            release.wait(5)
            return self.fake_response({"scrobbles": {}})

        results = []
        with patch.object(lastfm_module.urllib.request, "urlopen", side_effect=slow_urlopen):
            first = threading.Thread(target=lambda: results.append(adapter.handle(playing())))
            first.start()
            self.assertTrue(entered.wait(5))
            results.append(adapter.handle(playing()))
            release.set()
            first.join(5)
        self.assertEqual(sorted(results), ["duplicate", "ok"])
        self.assertEqual(len(calls), 1)


class AutostartInstallerTests(unittest.TestCase):
    def test_installer_idempotent_private_env_and_restart(self):
        presence_dir = Path(__file__).resolve().parents[1]
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            weird = root / "music & 100% player" / "presence"
            (weird / "scripts").mkdir(parents=True)
            (weird / "systemd").mkdir()
            shutil.copy(presence_dir / "scripts" / "install-autostart.sh",
                        weird / "scripts" / "install-autostart.sh")
            shutil.copy(presence_dir / "systemd" / "arzxsh-presence.service",
                        weird / "systemd" / "arzxsh-presence.service")
            fake_bin = root / "bin"
            fake_bin.mkdir()
            log = root / "systemctl.log"
            fake = fake_bin / "systemctl"
            fake.write_text(f'#!/bin/sh\necho "$@" >> "{log}"\nexit 0\n')
            fake.chmod(0o755)
            home = root / "home"
            home.mkdir()
            env = {**os.environ, "HOME": str(home),
                   "PATH": f"{fake_bin}:{os.environ['PATH']}"}
            script = str(weird / "scripts" / "install-autostart.sh")
            for _ in range(2):
                result = subprocess.run(
                    ["sh", script], env=env, capture_output=True, text=True, timeout=30)
                self.assertEqual(result.returncode, 0, result.stderr)
            unit = (home / ".config" / "systemd" / "user" / "arzxsh-presence.service").read_text()
            self.assertIn(f"WorkingDirectory={weird}".replace("%", "%%"), unit)
            self.assertIn("-m arzxsh_presence.server", unit)
            self.assertNotIn("/usr/bin/env python3", unit)
            env_file = home / ".config" / "arzxsh-presence" / "env"
            self.assertTrue(env_file.exists())
            self.assertEqual(env_file.stat().st_mode & 0o777, 0o600)
            self.assertEqual(env_file.parent.stat().st_mode & 0o777, 0o700)
            calls = log.read_text()
            self.assertEqual(calls.count("restart arzxsh-presence.service"), 2)
            self.assertEqual(calls.count("enable arzxsh-presence.service"), 2)


class CorsTests(ServerHttpTests):
    def raw_request(self, port, method, path, headers=None):
        conn = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
        conn.request(method, path, headers=headers or {})
        response = conn.getresponse()
        response.read()
        result = response.status, dict(response.getheaders())
        conn.close()
        return result

    def test_preflight_allows_loopback_origin_only(self):
        port = self.run_server([FakeAdapter()])
        status, headers = self.raw_request(
            port, "OPTIONS", "/now-playing",
            {"Origin": "http://127.0.0.1:8077",
             "Access-Control-Request-Method": "POST"})
        self.assertEqual(status, 204)
        self.assertEqual(
            headers.get("Access-Control-Allow-Origin"), "http://127.0.0.1:8077")
        self.assertIn(
            "X-Presence-Token", headers.get("Access-Control-Allow-Headers", ""))
        status, headers = self.raw_request(
            port, "OPTIONS", "/now-playing",
            {"Origin": "https://evil.example",
             "Access-Control-Request-Method": "POST"})
        self.assertEqual(status, 403)
        self.assertNotIn("Access-Control-Allow-Origin", headers)

    def test_health_carries_cors_for_desktop_origin(self):
        port = self.run_server([FakeAdapter()])
        status, headers = self.raw_request(
            port, "GET", "/health", {"Origin": "http://localhost:8077"})
        self.assertEqual(status, 200)
        self.assertEqual(
            headers.get("Access-Control-Allow-Origin"), "http://localhost:8077")
        status, headers = self.raw_request(
            port, "GET", "/health", {"Origin": "https://evil.example"})
        self.assertEqual(status, 200)
        self.assertNotIn("Access-Control-Allow-Origin", headers)


class AdversarialPresenceTests(unittest.TestCase):
    make_adapter = MusicNoteTests.make_adapter
    make_client = MusicNoteTests.make_client
    def test_subset_title_same_artist_is_wrong_song(self):
        self.assertIsNone(best_match(
            "Love", "Taylor Swift", [fake_track("Love Story", "Taylor Swift")]))

    def test_normalize_keeps_bangla_with_and_remix(self):
        self.assertTrue(normalize("ভালোবাসা"))
        self.assertEqual(normalize("With or Without You"), "with or without you")
        self.assertNotEqual(normalize("Song (Remix)"), normalize("Song"))
        self.assertEqual(normalize("Song (Official Video)"), "song")

    def test_poisoned_cache_entry_revalidated_and_researched(self):
        client, calls = self.make_client(tracks=[fake_track("Song", "Artist")])
        adapter, _, directory = self.make_adapter(client)
        cache_path = os.path.join(directory, "ig-music-cache.json")
        Path(cache_path).write_text(json.dumps({
            "song|artist": {"track": {
                "id": "evil", "audio_asset_id": 9, "audio_cluster_id": 9,
                "title": "Other Song", "display_artist": "Someone"},
                "cached_at": 1000.0}}))
        self.assertEqual(adapter.handle(playing()), "ok: music note")
        self.assertEqual(calls["search"], ["Song Artist"])
        self.assertEqual(calls["music"][0][0]["title"], "Song")

    def test_negative_cache_expires(self):
        client, calls = self.make_client(tracks=[])
        adapter, clock, _ = self.make_adapter(client)
        self.assertEqual(adapter.handle(playing()), "ok")
        clock[0] += 8 * 24 * 3600
        self.assertEqual(adapter.handle(playing(title="Other")), "ok")
        clock[0] += 1000
        adapter.handle(playing())
        self.assertEqual(calls["search"].count("Song Artist"), 2)

    def test_stale_cached_id_evicted_after_music_failure(self):
        client, calls = self.make_client(
            tracks=[fake_track("Song", "Artist")], music_error=RuntimeError("gone"))
        adapter, clock, directory = self.make_adapter(client)
        self.assertEqual(adapter.handle(playing()), "ok")
        cache = json.loads(Path(directory, "ig-music-cache.json").read_text())
        self.assertNotIn("song|artist", cache)

    def test_music_note_returning_none_falls_back_to_text(self):
        client, calls = self.make_client(tracks=[fake_track("Song", "Artist")])
        client.create_music_note = lambda track, text="", audience=None: None
        adapter, _, _ = self.make_adapter(client)
        self.assertEqual(adapter.handle(playing()), "ok")
        self.assertEqual(len(calls["text"]), 1)

    def test_hide_without_note_clears_duplicate_state(self):
        client, calls = self.make_client(tracks=[fake_track("Song", "Artist")])
        adapter, clock, _ = self.make_adapter(client)
        adapter.handle(playing())
        adapter._last_note_id = None
        self.assertIn("no posted note", adapter.hide())
        clock[0] += 1000
        self.assertEqual(adapter.handle(playing()), "ok: music note")

    def test_pause_deletes_note_immediately_and_resume_reposts(self):
        client, calls = self.make_client(tracks=[fake_track("Song", "Artist")])
        adapter, clock, _ = self.make_adapter(client)
        self.assertEqual(adapter.handle(playing()), "ok: music note")
        clock[0] += 10
        paused = NowPlayingEvent.from_dict({"type": "paused", "title": "Song", "artist": "Artist"})
        self.assertEqual(adapter.handle(paused), "paused: note deleted")
        self.assertEqual(calls["delete"], ["music-1"])
        self.assertIsNone(adapter._last_note_id)
        clock[0] += 5
        self.assertEqual(adapter.handle(playing()), "ok: music note")
        self.assertEqual(len(calls["music"]), 2)

    def test_stopped_deletes_note_and_queued_track_never_reposts(self):
        client, calls = self.make_client(tracks=[fake_track("Song", "Artist")])
        adapter, clock, _ = self.make_adapter(client)
        adapter.handle(playing())
        clock[0] += 30
        self.assertTrue(adapter.handle(playing(title="Other")).startswith("queued"))
        stopped = NowPlayingEvent.from_dict({"type": "stopped"})
        self.assertEqual(adapter.handle(stopped), "stopped: note deleted")
        clock[0] += 1000
        self.assertIsNone(adapter.flush())
        self.assertEqual(len(calls["music"]), 1)

    def test_repeated_pause_resume_toggle_is_rate_limited(self):
        client, calls = self.make_client(tracks=[fake_track("Song", "Artist")])
        adapter, clock, _ = self.make_adapter(client)
        adapter.handle(playing())
        paused = NowPlayingEvent.from_dict({"type": "paused", "title": "Song", "artist": "Artist"})
        clock[0] += 10
        adapter.handle(paused)
        clock[0] += 5
        self.assertEqual(adapter.handle(playing()), "ok: music note")
        clock[0] += 10
        adapter.handle(paused)
        clock[0] += 5
        self.assertTrue(adapter.handle(playing()).startswith("queued"))
        self.assertEqual(len(calls["music"]), 2)
        clock[0] += 200
        self.assertEqual(adapter.flush(), "ok: music note")

    def test_close_deletes_note(self):
        client, calls = self.make_client(tracks=[fake_track("Song", "Artist")])
        adapter, _, directory = self.make_adapter(client)
        adapter.handle(playing())
        self.assertTrue(os.path.isfile(os.path.join(directory, "ig-note-state.json")))
        self.assertEqual(adapter.close(), "note deleted")
        self.assertEqual(calls["delete"], ["music-1"])
        self.assertFalse(os.path.exists(os.path.join(directory, "ig-note-state.json")))

    def test_failed_pause_delete_retries_on_flush(self):
        client, calls = self.make_client(tracks=[fake_track("Song", "Artist")])
        adapter, clock, _ = self.make_adapter(client)
        adapter.handle(playing())
        attempts = []

        def flaky_delete(note_id):
            attempts.append(note_id)
            if len(attempts) == 1:
                raise RuntimeError("boom")
            calls["delete"].append(note_id)

        client.delete_note = flaky_delete
        paused = NowPlayingEvent.from_dict({"type": "paused", "title": "Song", "artist": "Artist"})
        self.assertIn("delete failed", adapter.handle(paused))
        self.assertIsNone(adapter.flush())
        clock[0] += 31
        self.assertEqual(adapter.flush(), "note deleted")
        self.assertEqual(calls["delete"], ["music-1"])

    def test_stale_note_from_previous_run_deleted_on_flush(self):
        client, calls = self.make_client(tracks=[fake_track("Song", "Artist")])
        adapter, _, directory = self.make_adapter(client)
        adapter.handle(playing())
        adapter2 = InstagramAdapter(
            session_file=os.path.join(directory, "ig-session.json"),
            dry_run=False, min_interval=180, clock=lambda: 2000.0)
        adapter2._client = client
        self.assertEqual(adapter2._stale_note_id, "music-1")
        self.assertIn("stale note", adapter2.flush())
        self.assertEqual(calls["delete"], ["music-1"])
        self.assertFalse(os.path.exists(os.path.join(directory, "ig-note-state.json")))

    def test_auth_disable_recovers_when_session_file_changes(self):
        class LoginRequired(Exception):
            pass

        client, calls = self.make_client(
            tracks=[fake_track("Song", "Artist")], search_error=LoginRequired())
        adapter, clock, directory = self.make_adapter(client)
        self.assertIn("disabled", adapter.handle(playing()))
        session = Path(directory, "ig-session.json")
        os.utime(session, (clock[0] + 5000, clock[0] + 5000))
        client2, _ = self.make_client(tracks=[fake_track("Song", "Artist")])
        adapter._client = client2
        adapter._client_session_mtime = os.path.getmtime(session)
        clock[0] += 1000
        self.assertEqual(adapter.handle(playing()), "ok: music note")

    def test_discord_short_header_reads(self):
        adapter = DiscordAdapter("123")
        frame = ipc_frame({"evt": "READY"})
        adapter._sock = FakeDiscordSocket([frame[:3], frame[3:]])
        opcode, payload = adapter._recv()
        self.assertEqual(payload["evt"], "READY")


if __name__ == "__main__":
    unittest.main()


class LoggingTests(unittest.TestCase):
    run_server = ServerHttpTests.run_server
    request = ServerHttpTests.request
    json_headers = ServerHttpTests.json_headers

    def test_event_and_adapter_result_logged(self):
        port = self.run_server([FakeAdapter()])
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            status, _ = self.request(
                port, "POST", "/now-playing",
                {"type": "playing", "title": "Song", "artist": "Artist", "source": "desktop"},
                self.json_headers())
        self.assertEqual(status, 200)
        text = out.getvalue()
        self.assertIn("event: playing source=desktop", text)
        self.assertIn("title='Song'", text)
        self.assertIn("discord: ok", text)

    def test_hidden_event_logs_no_title(self):
        port = self.run_server([FakeAdapter()])
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            self.request(port, "POST", "/hide", {"scope": "session"}, self.json_headers())
            status, body = self.request(
                port, "POST", "/now-playing",
                {"type": "playing", "title": "SecretSong", "artist": "SecretArtist"},
                self.json_headers())
            self.request(port, "POST", "/unhide", {}, self.json_headers())
        self.assertEqual(status, 200)
        self.assertTrue(body["hidden"])
        text = out.getvalue()
        self.assertIn("hide: scope=session", text)
        self.assertIn("hidden event suppressed", text)
        self.assertIn("unhide: presence visible again", text)
        self.assertNotIn("SecretSong", text)
        self.assertNotIn("SecretArtist", text)
