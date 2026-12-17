"""Async client for the arzxsh ytmusic-backend (same server the
Linux web player uses). The CLI is a front-end only: catalog,
stream resolution, local library and downloads all live in the
backend, so every client stays in sync."""
from __future__ import annotations

import hashlib
import hmac
import secrets
from urllib.parse import quote, urlsplit

import httpx

from .paths import load_api_token

BASE = "http://127.0.0.1:8077"


def _q(value) -> str:
    """Quote a record id for use as a single URL path segment
    (audit 2026-11-11): a '/', '..', '?' or '#' in an id must never
    rewrite which localhost endpoint a request hits."""
    return quote(str(value), safe="")


class Backend:
    def __init__(self, base: str = BASE):
        self.base = base.rstrip("/")
        # trust_env=False: the backend is localhost-only; it must
        # never be routed through an HTTP(S) proxy from the env.
        # The per-run token (when the launcher configured one) rides
        # on every call as a default header.
        self._token = load_api_token()
        headers = {"X-Arzxsh-Token": self._token} if self._token else None
        self._client = httpx.AsyncClient(base_url=self.base, timeout=30.0,
                                         trust_env=False, headers=headers)
        # Artwork lives on catalog CDNs, not the backend. A client
        # with NO default headers fetches it (audit 2026-12-12):
        # httpx merges default headers into absolute-URL requests
        # too, so the per-run token was being sent to every
        # artwork host in track metadata.
        self._art_client = httpx.AsyncClient(timeout=20.0, trust_env=False)

    async def close(self):
        await self._client.aclose()
        await self._art_client.aclose()

    async def _get(self, path: str, **params):
        r = await self._client.get(path, params=params or None)
        r.raise_for_status()
        return r.json()

    async def health(self) -> bool:
        """True only if the responder identifies as the arzxsh
        backend (audit 2026-11-11) and, when this client knows
        the per-run token, proves it knows it too (audit
        2026-12-12): identity alone is spoofable by a local
        process squatting the fixed port, and the probe itself
        must never carry the token to an unverified responder."""
        try:
            nonce = secrets.token_urlsafe(24)
            r = await self._art_client.get(
                f"{self.base}/health", timeout=3.0,
                headers={"X-Arzxsh-Nonce": nonce})
            if r.status_code != 200:
                return False
            data = r.json()
            if data.get("app") != "arzxsh-ytm":
                return False
            if not self._token:
                return True
            expected = hmac.new(self._token.encode(), nonce.encode(),
                                hashlib.sha256).hexdigest()
            return hmac.compare_digest(str(data.get("proof") or ""), expected)
        except Exception:
            return False

    async def charts(self) -> dict:
        return await self._get("/charts")

    async def search(self, q: str, filter: str = "songs", limit: int = 25) -> dict:
        return await self._get("/search", q=q, filter=filter, limit=limit)

    async def artist(self, channel_id: str) -> dict:
        return await self._get(f"/artist/{_q(channel_id)}")

    async def album(self, browse_id: str) -> dict:
        return await self._get(f"/album/{_q(browse_id)}")

    async def radio(self, video_id: str) -> list[dict]:
        data = await self._get("/radio", video_id=video_id)
        return data.get("results", [])

    async def playlist(self, playlist_id: str) -> dict:
        return await self._get(f"/playlist/{_q(playlist_id)}")

    async def import_playlist(self, url: str) -> dict:
        return await self._get("/import/playlist", url=url)

    async def song(self, video_id: str) -> dict:
        return await self._get(f"/song/{_q(video_id)}")

    async def backend_lyrics(self, video_id: str) -> dict:
        return await self._get(f"/lyrics/{_q(video_id)}")

    async def analysis(self, keys: list[str]) -> dict:
        return await self._get("/analysis", keys=",".join(keys))

    async def analyze(self, track: dict) -> dict:
        r = await self._client.post(
            "/analyze",
            params={"source": track.get("source") or "ytmusic", "id": track["id"]},
            timeout=300.0,
        )
        r.raise_for_status()
        return r.json()

    async def delete_local(self, track_id: str) -> dict:
        r = await self._client.delete(f"/local/file/{_q(track_id)}")
        r.raise_for_status()
        return r.json()

    async def local_list(self, fresh: bool = False) -> dict:
        return await self._get("/local", fresh=1 if fresh else 0)

    async def download(self, track: dict) -> dict:
        r = await self._client.post(
            f"/download/{_q(track['id'])}",
            params={"title": track.get("title", ""), "artist": track.get("artist", "")},
            timeout=300.0,
        )
        r.raise_for_status()
        return r.json()

    def stream_url(self, track: dict) -> str:
        """What mpv should play for this track."""
        if track.get("source") == "local":
            return f"{self.base}/local/file/{_q(track['id'])}"
        return f"{self.base}/audio/{_q(track['id'])}"

    def artwork_url(self, track_or_artist: dict) -> str | None:
        art = track_or_artist.get("artwork")
        if not art:
            return None
        if art.startswith(("https://", "http://")):
            return art
        if art.startswith("/"):
            return f"{self.base}{art}"  # local art is a backend path
        return None

    async def fetch_bytes(self, url: str, max_bytes: int = 10 * 1024 * 1024) -> bytes:
        """Fetch artwork bytes with a hard size cap and an image
        content-type check (audit 2026-11-11): the URL comes from
        catalog metadata, so the response is untrusted — stream it,
        abort past the cap, and refuse non-image payloads before
        anything reaches the Pillow decoder."""
        parts = urlsplit(url)
        if parts.scheme not in ("http", "https") or not parts.hostname:
            raise ValueError("artwork URL is not http(s)")
        # Only the backend itself may receive the token header;
        # every other host gets the header-free client.
        base = urlsplit(self.base)
        client = self._client if (
            parts.hostname == base.hostname and parts.port == base.port
        ) else self._art_client
        async with client.stream("GET", url, timeout=20.0) as r:
            r.raise_for_status()
            ctype = r.headers.get("content-type", "").split(";")[0].strip().lower()
            if ctype and not (ctype.startswith("image/")
                              or ctype == "application/octet-stream"):
                raise ValueError(f"artwork response is not an image: {ctype}")
            chunks: list[bytes] = []
            total = 0
            async for chunk in r.aiter_bytes():
                total += len(chunk)
                if total > max_bytes:
                    raise ValueError("artwork response exceeds size cap")
                chunks.append(chunk)
            return b"".join(chunks)
