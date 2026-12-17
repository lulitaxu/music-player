import json
import re
import requests

_ID = re.compile(r"^[A-Za-z0-9]{22}$")
_LINK = re.compile(r"open\.spotify\.com/(?:intl-[a-z]{2}/)?(?:embed/)?playlist/([A-Za-z0-9]{22})")
_URI = re.compile(r"spotify:playlist:([A-Za-z0-9]{22})")
_NEXT = re.compile(r'<script id="__NEXT_DATA__"[^>]*>(.*?)</script>', re.S)
MAX_TRACKS = 100
MAX_BYTES = 2_000_000

def playlist_id(source):
    source = (source or "").strip()
    if _ID.match(source):
        return source
    m = _LINK.search(source) or _URI.search(source)
    return m.group(1) if m else None

def parse_embed(html):
    m = _NEXT.search(html or "")
    if not m:
        raise ValueError("no playlist data")
    entity = json.loads(m.group(1))["props"]["pageProps"]["state"]["data"]["entity"]
    tracks = []
    for t in entity.get("trackList") or []:
        title = (t.get("title") or "").strip()
        artist = (t.get("subtitle") or "").replace("\u00a0", " ").strip()
        if title:
            tracks.append({"title": title, "artist": artist,
                           "duration": int((t.get("duration") or 0) / 1000)})
        if len(tracks) >= MAX_TRACKS:
            break
    cover = None
    sources = ((entity.get("coverArt") or {}).get("sources") or [])
    if sources:
        cover = sources[0].get("url")
    return {"title": entity.get("name") or entity.get("title") or "Imported playlist",
            "cover": cover, "tracks": tracks}

def fetch_playlist(source):
    pid = playlist_id(source)
    if not pid:
        raise ValueError("not a playlist link")
    r = requests.get(f"https://open.spotify.com/embed/playlist/{pid}",
                     headers={"User-Agent": "Mozilla/5.0"}, timeout=15, stream=True)
    r.raise_for_status()
    body = b""
    for chunk in r.iter_content(65536):
        body += chunk
        if len(body) > MAX_BYTES:
            raise ValueError("response too large")
    return parse_embed(body.decode("utf-8", "replace"))
