import os
import sys
import threading
import time
from pathlib import Path

os.environ.setdefault("ARZXSH_API_TOKEN", "test-token")
sys.path.insert(0, str(Path(__file__).resolve().parent))

import app


def test_cached_single_flight_under_concurrency():
    calls = []
    entered = threading.Event()
    release = threading.Event()

    def resolve():
        calls.append(1)
        entered.set()
        release.wait(5)
        return {"url": "https://example.invalid/audio"}

    results = []
    threads = [
        threading.Thread(
            target=lambda: results.append(app.cached("stream:test-single", 60, resolve)))
        for _ in range(8)
    ]
    for thread in threads:
        thread.start()
    assert entered.wait(5)
    time.sleep(0.2)
    release.set()
    for thread in threads:
        thread.join(5)
    assert len(calls) == 1
    assert len(results) == 8
    assert all(result["url"].endswith("/audio") for result in results)
    app._cache_pop("stream:test-single")


def test_audio_rate_bucket_separate_from_expensive():
    app._rate_state.clear()
    app._rate_counts.clear()
    for _ in range(app._RATE_LIMIT):
        assert app._rate_ok()
    assert not app._rate_ok()
    assert app._rate_ok("audio", app._AUDIO_RATE_LIMIT)
    app._rate_state.clear()
    app._rate_counts.clear()
