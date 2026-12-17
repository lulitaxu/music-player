import json

import playlist_import as pi


def test_playlist_id():
    pid = "37i9dQZF1DXcBWIGoYBM5M"
    assert pi.playlist_id(f"https://open.spotify.com/playlist/{pid}?si=x") == pid
    assert pi.playlist_id(f"spotify:playlist:{pid}") == pid
    assert pi.playlist_id(f"https://evil.example/playlist/{pid}") is None
    assert pi.playlist_id("junk") is None


def test_parse_embed_caps_and_cleans():
    entity = {
        "name": "Mix",
        "coverArt": {"sources": [{"url": "https://i.scdn.co/x"}]},
        "trackList": [
            {"title": f"T{i}", "subtitle": "A,\u00a0B", "duration": 61000}
            for i in range(150)
        ],
    }
    html = '<script id="__NEXT_DATA__" type="application/json">' + json.dumps(
        {"props": {"pageProps": {"state": {"data": {"entity": entity}}}}}
    ) + "</script>"
    out = pi.parse_embed(html)
    assert out["title"] == "Mix"
    assert len(out["tracks"]) == 100
    assert out["tracks"][0] == {"title": "T0", "artist": "A, B", "duration": 61}
