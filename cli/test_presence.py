from __future__ import annotations

import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from arzxsh_cli import presence
from arzxsh_cli.presence import build_event, endpoint_for, post_presence


class FakeStore:
    def __init__(self, values):
        self.values = values

    def setting(self, key):
        return self.values.get(key)


class EndpointTests(unittest.TestCase):
    def test_default_and_root_paths(self):
        self.assertEqual(endpoint_for(""), "http://127.0.0.1:8799/now-playing")
        self.assertEqual(
            endpoint_for("http://laptop.local:8799/"),
            "http://laptop.local:8799/now-playing")

    def test_custom_path_kept_query_dropped(self):
        self.assertEqual(
            endpoint_for("https://example.com/hook?x=1#y"),
            "https://example.com/hook")

    def test_rejects_bad_schemes_and_credentials(self):
        self.assertIsNone(endpoint_for("javascript:alert(1)"))
        self.assertIsNone(endpoint_for("file:///etc/passwd"))
        self.assertIsNone(endpoint_for("http://user:pass@127.0.0.1:8799"))


class EventTests(unittest.TestCase):
    def test_build_event(self):
        event = build_event("playing", {
            "title": "Song", "artist": "Artist", "album": "Album",
            "artwork": "https://example.com/c.jpg", "duration_s": 180,
        })
        self.assertEqual(event["source"], "cli")
        self.assertEqual(event["duration_ms"], 180000)
        self.assertEqual(event["cover_url"], "https://example.com/c.jpg")

    def test_bad_artwork_dropped(self):
        event = build_event("playing", {"title": "S", "artwork": "javascript:x"})
        self.assertNotIn("cover_url", event)

    def test_disabled_is_noop(self):
        store = FakeStore({"presence_enabled": False})
        self.assertIsNone(post_presence(store, "playing", {"title": "S"}))


if __name__ == "__main__":
    unittest.main()


class PrivacyTests(unittest.TestCase):
    def store(self, **extra):
        values = {
            "presence_enabled": True,
            "presence_url": "http://127.0.0.1:9",
            "presence_token": "",
            "presence_discord": True,
            "presence_instagram": False,
            "presence_lastfm": True,
            "presence_audience": "close_friends",
            "presence_private": False,
        }
        values.update(extra)
        return FakeStore(values)

    def test_event_carries_services_and_audience(self):
        event = build_event("playing", {"title": "S"}, self.store())
        self.assertEqual(
            event["services"],
            {"discord": True, "instagram": False, "lastfm": True})
        self.assertEqual(event["ig_audience"], "close_friends")

    def test_hidden_song_suppressed_until_next_track(self):
        store = self.store()
        presence.hide_presence(store, "song", {"title": "Secret", "artist": "A"})
        self.assertTrue(presence._suppressed(store, {"title": "Secret", "artist": "A"}))
        self.assertFalse(presence._suppressed(store, {"title": "Other", "artist": "A"}))
        self.assertFalse(presence._suppressed(store, {"title": "Secret", "artist": "A"}))

    def test_private_session_suppresses(self):
        self.assertTrue(presence._suppressed(
            self.store(presence_private=True), {"title": "S", "artist": "A"}))


class BridgeStatusTests(unittest.TestCase):
    def test_unreachable_bridge_reports_not_running(self):
        store = FakeStore({
            "presence_url": "http://127.0.0.1:9",
            "presence_token": "",
        })
        self.assertFalse(presence.bridge_running(store))

    def test_bad_url_reports_not_running(self):
        store = FakeStore({"presence_url": "javascript:alert(1)"})
        self.assertFalse(presence.bridge_running(store))

    def test_bad_port_rejected(self):
        self.assertIsNone(endpoint_for("http://127.0.0.1:99999"))
        self.assertIsNone(endpoint_for("http://127.0.0.1:0"))


class OrderingTests(unittest.TestCase):
    def store(self):
        return FakeStore({
            "presence_enabled": True,
            "presence_url": "http://127.0.0.1:8799",
            "presence_token": "",
            "presence_private": False,
        })

    def capture(self):
        sent = []
        original = presence._send
        presence._send = lambda endpoint, token, body: sent.append((endpoint, body))
        self.addCleanup(setattr, presence, "_send", original)
        self.addCleanup(
            presence._state.update,
            {"hide_until": 0.0, "hidden_track_key": None, "hidden_track": None})
        return sent

    def flush(self):
        presence._executor.submit(lambda: None).result(timeout=5)

    def test_hide_arrives_after_earlier_playing(self):
        sent = self.capture()
        store = self.store()
        post_presence(store, "playing", {"title": "Secret", "artist": "A"})
        presence.hide_presence(store, "song", {"title": "Secret", "artist": "A"})
        self.flush()
        self.assertEqual(
            [endpoint.rsplit("/", 1)[1] for endpoint, _ in sent],
            ["now-playing", "hide"])

    def test_unhide_keeps_hour_and_song_hides(self):
        import time
        sent = self.capture()
        store = self.store()
        presence._state["hide_until"] = time.time() + 1800
        presence._state["hidden_track_key"] = "secret|a"
        presence._state["hidden_track"] = ("Secret", "A")
        presence.unhide_presence(store)
        self.flush()
        self.assertEqual(
            [endpoint.rsplit("/", 1)[1] for endpoint, _ in sent],
            ["unhide", "hide", "hide"])
        self.assertEqual(sent[1][1]["scope"], "hour")
        self.assertTrue(0 < sent[1][1]["duration_s"] <= 1800)
        self.assertEqual(sent[2][1]["scope"], "song")
        self.assertTrue(presence._suppressed(
            store, {"title": "Secret", "artist": "A"}))
