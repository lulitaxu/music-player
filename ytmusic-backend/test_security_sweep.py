import hashlib
import hmac
import os
import sys
import types
from pathlib import Path

os.environ.setdefault("ARZXSH_API_TOKEN", "test-token")
sys.path.insert(0, str(Path(__file__).resolve().parent))

import app
import gemini
import sync
from fastapi import HTTPException


def test_presence_target_rejects_non_lan_private_space():
    for url in (
        "http://240.0.0.1:8799",
        "http://198.18.0.5:8799",
        "http://0.0.0.0:8799",
        "http://192.0.0.1:8799",
        "http://100.64.0.1:8799",
    ):
        assert app._presence_target(url, "/health") is None, url
    assert app._presence_target("http://10.0.0.5:8799", "/health")
    assert app._presence_target("http://172.16.0.5:8799", "/health")
    assert app._presence_target("http://[fd00::1]:8799", "/health")


def test_health_proof_is_hmac_of_nonce_under_token():
    req = types.SimpleNamespace(headers={"x-arzxsh-nonce": "abc123"})
    out = app.health(req)
    expected = hmac.new(b"test-token", b"abc123", hashlib.sha256).hexdigest()
    assert out["proof"] == expected
    bare = app.health(types.SimpleNamespace(headers={}))
    assert "proof" not in bare


def test_analyze_and_download_reject_non_video_ids():
    for bad in ("dQw4w9WgXcQ&list=PL123", "%(title)s", "a b", "x" * 30):
        try:
            app.analyze(source="ytmusic", id=bad)
            raise AssertionError(f"analyze accepted {bad!r}")
        except HTTPException as e:
            assert e.status_code in (400, 503)
        try:
            app.download(bad)
            raise AssertionError(f"download accepted {bad!r}")
        except HTTPException as e:
            assert e.status_code == 404


def test_gemini_model_url_http_is_loopback_only():
    evil = {"ARZXSH_GEMINI_MODEL_URL": "http://127.0.0.1.evil.example/x"}
    assert gemini.model_url(evil) == gemini.MODEL_URL
    plain = {"ARZXSH_GEMINI_MODEL_URL": "http://example.com/x"}
    assert gemini.model_url(plain) == gemini.MODEL_URL
    local = {"ARZXSH_GEMINI_MODEL_URL": "http://127.0.0.1:9999/x"}
    assert gemini.model_url(local) == "http://127.0.0.1:9999/x"
    proxy = {"ARZXSH_GEMINI_MODEL_URL": "https://proxy.example/x"}
    assert gemini.model_url(proxy) == "https://proxy.example/x"


def test_sync_config_refuses_cleartext_remote():
    assert not sync.Config("http://example.supabase.co", "anon").enabled
    assert sync.Config("https://example.supabase.co", "anon").enabled
    assert sync.Config("http://127.0.0.1:54321", "anon").enabled
    assert not sync.Config("http://user:pass@example.com", "anon").enabled


def test_art_proxy_rejects_non_catalog_hosts():
    for bad in (
        "https://evil.example/x.jpg",
        "http://i.ytimg.com/vi/abc/mqdefault.jpg",
        "https://i.ytimg.com.evil.example/x.jpg",
        "https://googleusercontent.com.evil.example/x.jpg",
        "https://127.0.0.1/x.jpg",
        "file:///etc/passwd",
    ):
        try:
            app.art_proxy(u=bad)
            raise AssertionError(f"art proxy accepted {bad!r}")
        except HTTPException as e:
            assert e.status_code == 400, bad


def test_art_proxy_serves_cached_catalog_image(monkeypatch=None):
    jpeg = b"\xff\xd8\xff" + b"x" * 64
    orig = app._fetch_art_bytes
    app._fetch_art_bytes = lambda url, max_bytes=0: (jpeg, "image/jpeg")
    try:
        url = "https://i.ytimg.com/vi/abc123/mqdefault.jpg"
        app._cache_pop(f"art:{url}")
        resp = app.art_proxy(u=url)
        assert resp.status_code == 200
        assert resp.media_type == "image/jpeg"
        assert resp.body == jpeg
        assert "max-age=86400" in resp.headers["cache-control"]
    finally:
        app._fetch_art_bytes = orig
        app._cache_pop("art:https://i.ytimg.com/vi/abc123/mqdefault.jpg")
