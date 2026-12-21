import os
import sys
import tempfile
from pathlib import Path

_TMP = tempfile.mkdtemp(prefix="arzxsh-test-")
os.environ.setdefault("ARZXSH_API_TOKEN", "test-token")
os.environ.setdefault("XDG_DATA_HOME", _TMP)
os.environ.setdefault("ARZXSH_MUSIC_DIR", str(Path(_TMP) / "Music"))
sys.path.insert(0, str(Path(__file__).resolve().parent))

import app as backend  # noqa: E402


def test_local_secret_persists_across_loads():
    first = backend._load_local_secret()
    second = backend._load_local_secret()
    assert first == second and len(first) >= 32
    secret_file = (Path(os.environ["XDG_DATA_HOME"]) / "arzxsh"
                   / "local-id-secret")
    assert secret_file.is_file()
    assert oct(secret_file.stat().st_mode)[-3:] == "600"


def test_sidecar_lyrics_read_and_written():
    audio = Path(_TMP) / "Artist - Song.m4a"
    audio.write_bytes(b"not really audio")
    assert backend._sidecar_lyrics(audio) is None
    backend._write_sidecar_lyrics(audio, "[00:01.00] hello offline")
    assert backend._sidecar_lyrics(audio) == "[00:01.00] hello offline"
    track = backend._local_track(audio)
    assert track["has_lyrics"] is True


def test_lyrics_cache_roundtrip_and_id_validation():
    vid = "dQw4w9WgXcQ"
    backend._lyrics_cache_write(vid, {
        "lyrics": "plain line",
        "synced": [{"t": 1.0, "text": "plain line"}]})
    hit = backend._lyrics_cache_read(vid)
    assert hit["lyrics"] == "plain line"
    assert hit["synced"][0]["text"] == "plain line"
    assert backend._lyrics_cache_read("../../etc/passwd") is None
    backend._lyrics_cache_write("../escape", {"lyrics": "x"})
    assert not (Path(_TMP) / "escape.json").exists()


def test_local_lyrics_endpoint_serves_sidecar():
    music = Path(os.environ["ARZXSH_MUSIC_DIR"])
    music.mkdir(parents=True, exist_ok=True)
    audio = music / "Local - Tune.mp3"
    audio.write_bytes(b"fake mp3 bytes")
    backend._write_sidecar_lyrics(audio, "[00:02.00] local line")
    backend._scan_local()
    result = backend.local_lyrics(backend._local_id(audio))
    assert result["lyrics"] == "local line"
    assert result["synced"][0]["t"] == 2.0
