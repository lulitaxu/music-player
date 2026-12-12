import asyncio
import hashlib
import hmac
import os
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
os.environ["ARZXSH_API_TOKEN"] = "test-token"

import httpx

from arzxsh_cli.backend import Backend


class TokenLeakTests(unittest.TestCase):
    def test_artwork_fetch_sends_no_token_to_external_host(self):
        seen = {}

        def handler(request):
            seen["token"] = request.headers.get("x-arzxsh-token")
            return httpx.Response(
                200, content=b"\x89PNG", headers={"content-type": "image/png"})

        async def run():
            backend = Backend()
            backend._art_client = httpx.AsyncClient(
                transport=httpx.MockTransport(handler))
            try:
                data = await backend.fetch_bytes(
                    "https://artwork.example.invalid/x.png")
                assert data == b"\x89PNG"
            finally:
                await backend.close()

        asyncio.run(run())
        self.assertIsNone(seen["token"])

    def test_health_requires_proof_and_never_sends_token(self):
        seen = {}

        def handler(request):
            seen["token"] = request.headers.get("x-arzxsh-token")
            nonce = request.headers.get("x-arzxsh-nonce", "")
            proof = hmac.new(b"test-token", nonce.encode(),
                             hashlib.sha256).hexdigest()
            return httpx.Response(
                200, json={"app": "arzxsh-ytm", "proof": proof})

        def squatter(request):
            return httpx.Response(200, json={"app": "arzxsh-ytm"})

        async def run(handler_fn):
            backend = Backend()
            backend._art_client = httpx.AsyncClient(
                transport=httpx.MockTransport(handler_fn))
            try:
                return await backend.health()
            finally:
                await backend.close()

        self.assertTrue(asyncio.run(run(handler)))
        self.assertIsNone(seen["token"])
        self.assertFalse(asyncio.run(run(squatter)))


if __name__ == "__main__":
    unittest.main()
