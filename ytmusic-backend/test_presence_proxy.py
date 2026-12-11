import os
import sys
from pathlib import Path

os.environ.setdefault("ARZXSH_API_TOKEN", "test-token")
sys.path.insert(0, str(Path(__file__).resolve().parent))

import app


def test_loopback_bridge_allowed():
    assert app._presence_target("http://127.0.0.1:8799/", "/health") == "http://127.0.0.1:8799/health"
    assert app._presence_target("http://localhost:8799", "/now-playing") == "http://localhost:8799/now-playing"
    assert app._presence_target("http://[::1]:8799", "/hide") == "http://[::1]:8799/hide"


def test_lan_bridge_allowed():
    assert app._presence_target("http://laptop.local:8799", "/health") == "http://laptop.local:8799/health"
    assert app._presence_target("http://192.168.1.20:8799", "/health") == "http://192.168.1.20:8799/health"


def test_public_bridge_rejected():
    assert app._presence_target("http://8.8.8.8:8799", "/health") is None
    assert app._presence_target("https://example.com", "/health") is None
    assert app._presence_target("http://169.254.169.254", "/health") is None


def test_bad_bridge_rejected():
    assert app._presence_target("ftp://127.0.0.1:8799", "/health") is None
    assert app._presence_target("http://user:pass@127.0.0.1:8799", "/health") is None
    assert app._presence_target("", "/health") is None
    assert app._presence_target("http://127.0.0.1:8799", "/admin") is None
    assert app._presence_target("http://127.0.0.1:99999", "/health") is None
