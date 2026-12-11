import hashlib
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from arzxsh_presence.adapters.discord import DiscordAdapter, build_activity, build_set_activity
from arzxsh_presence.adapters.instagram import NOTE_LIMIT, InstagramAdapter, format_note
from arzxsh_presence.adapters.lastfm import LastFmAdapter, api_signature
from arzxsh_presence.events import EventError, NowPlayingEvent
from arzxsh_presence.server import DEFAULT_DISCORD_CLIENT_ID, PrivacyState, discord_client_id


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

    def test_pause_ignored(self):
        adapter, _ = self.make_adapter()
        event = NowPlayingEvent.from_dict({"type": "paused", "title": "Song"})
        self.assertEqual(adapter.handle(event), "ignored")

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


if __name__ == "__main__":
    unittest.main()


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
