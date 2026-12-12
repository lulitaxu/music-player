"""arzxsh CLI entry point.

  arzxsh                     the TUI player
  arzxsh play <query...>     play the top search result now (mpv)
  arzxsh search <query...>   print search results
  arzxsh download <query...> download the top result for offline
  arzxsh sync <action>       account sync: signin|signout|push|pull|status|run

Everything talks to the ytmusic-backend on 127.0.0.1:8077. If it
is not running, it is started from the sibling ytmusic-backend
checkout (repo layout or the installed /usr/share/arzxsh layout)
and left running: it is the shared server for the web player too.
"""
from __future__ import annotations

import asyncio
import hashlib
import hmac
import os
import re
import secrets
import shutil
import subprocess
import sys
import time
from pathlib import Path

import httpx

from .paths import load_api_token, runtime_dir, token_file

BASE = "http://127.0.0.1:8077"

_CTRL_CHARS = re.compile(r"[\x00-\x1f\x7f-\x9f]")


def _display(value) -> str:
    """Make catalog metadata safe to print raw to a terminal
    (audit 2026-11-11): C0/C1 control characters — ESC sequences
    above all — are replaced so a hostile title cannot rewrite the
    user's terminal, spoof prompts, or set the window title."""
    return _CTRL_CHARS.sub(" ", str(value or ""))


def _backend_dir() -> Path | None:
    env = os.environ.get("ARZXSH_BACKEND_DIR")
    if env:
        return Path(env)
    here = Path(__file__).resolve()
    # repo layout: cli/arzxsh_cli/main.py -> ../../ytmusic-backend
    cand = here.parents[2] / "ytmusic-backend"
    if (cand / "app.py").exists():
        return cand
    # installed layout: /usr/share/arzxsh/ytmusic-backend
    cand = Path("/usr/share/arzxsh/ytmusic-backend")
    if (cand / "app.py").exists():
        return cand
    return None


def _health_probe() -> tuple[dict | None, bool]:
    """(health JSON, did anything answer). Identity matters
    (audit 2026-11-11): any local service can squat the fixed port
    and answer 200, so 'alive' means 'identifies as arzxsh-ytm',
    and a foreign responder is reported, never trusted. Identity
    is spoofable, so when a token is known the probe also carries
    a nonce and the responder must prove token knowledge by HMAC
    (audit 2026-12-12) — the token itself is never sent to an
    unverified responder."""
    nonce = secrets.token_urlsafe(24)
    try:
        r = httpx.get(f"{BASE}/health", timeout=2.0, trust_env=False,
                      headers={"X-Arzxsh-Nonce": nonce})
    except Exception:
        return None, False
    try:
        payload = r.json()
    except Exception:
        return None, True
    if isinstance(payload, dict):
        payload["_nonce"] = nonce
    return payload, True


def _identity_ok(payload) -> bool:
    return bool(payload and payload.get("app") == "arzxsh-ytm")


def _proof_ok(payload) -> bool:
    token = load_api_token()
    if not token:
        return True
    if not _identity_ok(payload):
        return False
    expected = hmac.new(token.encode(),
                        str(payload.get("_nonce") or "").encode(),
                        hashlib.sha256).hexdigest()
    return hmac.compare_digest(str(payload.get("proof") or ""), expected)


def backend_alive() -> bool:
    payload, _ = _health_probe()
    return _identity_ok(payload) and _proof_ok(payload)


def _write_api_token() -> str:
    """Generate the per-run backend token, store it 0600 in the
    shared token file (the backend client and linux/run.sh use the
    same location), and return it for the spawned process env."""
    token = secrets.token_urlsafe(32)
    tf = token_file()
    tf.parent.mkdir(parents=True, exist_ok=True)
    try:
        os.chmod(tf.parent, 0o700)
    except OSError:
        pass
    fd = os.open(tf, os.O_WRONLY | os.O_CREAT | os.O_TRUNC
                 | getattr(os, "O_NOFOLLOW", 0), 0o600)
    with os.fdopen(fd, "w") as fh:
        fh.write(token)
    return token


def _token_accepted() -> bool:
    """Does the running backend know the token our client will
    send? Proven by the /health HMAC (audit 2026-12-12), never by
    sending the token to a responder that has not proven itself:
    a port squatter faking the identity field used to receive
    the real token from this probe."""
    payload, answered = _health_probe()
    if not answered:
        return True
    return _proof_ok(payload)


def _kill_stale_backends() -> None:
    """SIGTERM the uvicorn processes serving this app on our port,
    matched by full command line. A foreign service that merely
    squats the port never matches and is never killed; that case
    stays a refusal below."""
    import signal
    me = os.getpid()
    for entry in Path("/proc").glob("[0-9]*"):
        try:
            pid = int(entry.name)
            if pid == me:
                continue
            raw = (entry / "cmdline").read_bytes()
            args = [p.decode("utf-8", "replace") for p in raw.split(b"\0") if p]
        except Exception:
            continue
        if ("app:app" in args and "8077" in args
                and any("uvicorn" in a for a in args)):
            try:
                os.kill(pid, signal.SIGTERM)
            except OSError:
                pass
    for _ in range(20):
        _, answered = _health_probe()
        if not answered:
            return
        time.sleep(0.25)


def ensure_backend() -> bool:
    payload, _ = _health_probe()
    if _identity_ok(payload):
        if _proof_ok(payload):
            return True
        # Identifies as our backend but rejects our token: an
        # earlier launch rewrote the shared token file after this
        # backend had already started under the previous token
        # (its replacement could not take the port, so the old
        # process kept serving). /health stays green while every
        # data screen fails. Restart it so the token it demands
        # and the token the client sends are from the same run.
        print("arzxsh: the running backend is from an earlier launch "
              "and rejects the current token; restarting it…",
              file=sys.stderr)
        _kill_stale_backends()
        if backend_alive():
            print("arzxsh: could not stop the earlier backend on "
                  "127.0.0.1:8077; stop it manually "
                  "(fuser -k 8077/tcp) and relaunch.", file=sys.stderr)
            return False
    _, answered = _health_probe()
    if answered:
        print("arzxsh: something that is not the arzxsh backend is already "
              "answering on 127.0.0.1:8077; refusing to trust it. Stop that "
              "service first.", file=sys.stderr)
        return False
    backend = _backend_dir()
    if backend is None:
        print("arzxsh: backend not found (set ARZXSH_BACKEND_DIR).", file=sys.stderr)
        return False
    # The venv lives in the user data dir, not next to the backend
    # sources: an installed backend lives in read-only /usr/share.
    # The sources themselves are only read (state lives elsewhere).
    data_dir = Path(os.environ.get("XDG_DATA_HOME", Path.home() / ".local" / "share")) / "arzxsh"
    venv = data_dir / "backend-venv"
    uvicorn = venv / "bin" / "uvicorn"
    if not uvicorn.exists():
        print("arzxsh: first run, creating the backend environment…")
        venv.parent.mkdir(parents=True, exist_ok=True)
        subprocess.run([sys.executable, "-m", "venv", str(venv)], check=True)
        # Pinned installs only (audit 2026-11-11): the backend's
        # requirements.txt carries exact versions; bare package
        # names here would float to whatever PyPI serves that day.
        subprocess.run([str(venv / "bin" / "pip"), "install", "-q",
                        "-r", str(backend / "requirements.txt")], check=True)
    log = Path(tempfile_log())
    token = _write_api_token()
    env = {**os.environ, "ARZXSH_API_TOKEN": token}
    with open(log, "ab") as fh:
        subprocess.Popen(
            [str(uvicorn), "app:app", "--app-dir", str(backend),
             "--host", "127.0.0.1", "--port", "8077"],
            stdout=fh, stderr=fh, start_new_session=True, env=env)
    for _ in range(60):
        if backend_alive():
            return True
        time.sleep(0.5)
    print(f"arzxsh: backend did not come up; see {log}", file=sys.stderr)
    return False


def tempfile_log() -> str:
    # Inside the per-user 0700 runtime dir (audit 2026-11-11), not a
    # fixed symlink-followable name in the shared temp dir.
    return str(runtime_dir() / "arzxsh-backend.log")


async def _search_first(query: str) -> dict | None:
    from .backend import Backend
    be = Backend()
    try:
        data = await be.search(query, "songs", 10)
        results = data.get("results", [])
        return results[0] if results else None
    finally:
        await be.close()


async def _search_all(query: str) -> list[dict]:
    from .backend import Backend
    be = Backend()
    try:
        data = await be.search(query, "songs", 15)
        return data.get("results", [])
    finally:
        await be.close()


def cmd_search(query: str) -> int:
    results = asyncio.run(_search_all(query))
    if not results:
        print("No results.")
        return 1
    for i, t in enumerate(results, 1):
        dur = t.get("duration_s") or 0
        print(f"{i:>2}. {_display(t.get('title',''))} — {_display(t.get('artist',''))} "
              f"({dur // 60}:{dur % 60:02d})")
    return 0


def cmd_play(query: str) -> int:
    track = asyncio.run(_search_first(query))
    if not track:
        print("No results.")
        return 1
    if not shutil.which("mpv"):
        print("mpv is not installed (pacman -S mpv).", file=sys.stderr)
        return 1
    from urllib.parse import quote
    url = f"{BASE}/audio/{quote(str(track['id']), safe='')}"
    title = _display(track.get('title', ''))
    print(f"▶ {title} — {_display(track.get('artist',''))}  (Ctrl+C to stop)")
    try:
        subprocess.run(["mpv", "--no-video", f"--title={title}", url])
    except KeyboardInterrupt:
        pass
    return 0


def cmd_download(query: str) -> int:
    from .backend import Backend
    from .store import Store

    async def run() -> tuple[dict, dict]:
        track = await _search_first(query)
        if not track:
            raise LookupError("no results")
        be = Backend()
        try:
            data = await be.download(track)
        finally:
            await be.close()
        Store().mark_downloaded(track["id"], data["track"]["id"])
        return data, track

    try:
        data, track = asyncio.run(run())
    except LookupError:
        print("No results.")
        return 1
    except Exception as e:
        print(f"Download failed: {e}", file=sys.stderr)
        return 1
    print(("Already saved: " if data.get("already") else "Saved for offline: ")
          + f"{_display(track.get('title',''))} — {_display(track.get('artist',''))}")
    return 0


def cmd_sync(args: list[str]) -> int:
    from . import sync as sync_mod

    if not args or args[0] not in ("signin", "signout", "push", "pull", "status", "run"):
        print("usage: arzxsh sync signin|signout|push|pull|status|run", file=sys.stderr)
        return 2
    action = args[0]
    try:
        if action == "signin":
            if sync_mod.get_config() is None:
                print("Sync is not set up yet. Set ARZXSH_SUPABASE_URL and "
                      "ARZXSH_SUPABASE_ANON_KEY first (see sync/SETUP.md).",
                      file=sys.stderr)
                return 1
            session = sync_mod.signin()
            print(f"Signed in as {session.get('email') or 'your Google account'}.")
            return 0
        if action == "signout":
            sync_mod.signout()
            print("Signed out. Your local music data was kept.")
            return 0
        if action == "status":
            info = sync_mod.status()
            if not info["configured"]:
                print("Sync: not set up (ARZXSH_SUPABASE_URL / ARZXSH_SUPABASE_ANON_KEY unset).")
                return 0
            if not info["signed_in"]:
                print("Sync: signed out. Run: arzxsh sync signin")
                return 0
            print(f"Sync: signed in as {info.get('email') or info.get('user_id')}")
            print(f"Last sync: {info.get('last_sync') or 'never'}")
            pending = info.get("pending") or {}
            total = sum(pending.values()) if pending else 0
            print(f"Pending changes: {total}")
            for table, count in pending.items():
                if count:
                    print(f"  {table}: {count}")
            return 0
        engine_result = None
        if action == "pull":
            engine_result = sync_mod.pull()
            counts = engine_result.get("pulled", {})
            print(f"Pulled: {sum(counts.values())} change(s) applied.")
        elif action == "push":
            engine_result = sync_mod.push()
            counts = engine_result.get("pushed", {})
            print(f"Pushed: {sum(counts.values())} change(s).")
            for note in engine_result.get("notes", []):
                print(note)
        elif action == "run":
            engine_result = sync_mod.run()
            pulled = engine_result["pulled"].get("pulled", {})
            pushed = engine_result["pushed"].get("pushed", {})
            print(f"Sync done. Pulled {sum(pulled.values())}, pushed {sum(pushed.values())}.")
            for note in engine_result["pushed"].get("notes", []):
                print(note)
        return 0
    except sync_mod.SyncError as exc:
        print(str(exc), file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        print("Cancelled.", file=sys.stderr)
        return 1


def main(argv: list[str] | None = None) -> int:
    argv = list(sys.argv[1:] if argv is None else argv)
    if argv and argv[0] == "sync":
        return cmd_sync(argv[1:])
    if argv and argv[0] in ("play", "search", "download"):
        if len(argv) < 2:
            print(f"usage: arzxsh {argv[0]} <query>", file=sys.stderr)
            return 2
        if not ensure_backend():
            return 1
        query = " ".join(argv[1:])
        return {"play": cmd_play, "search": cmd_search,
                "download": cmd_download}[argv[0]](query)
    if argv and argv[0] in ("-h", "--help", "help"):
        print(__doc__)
        return 0
    if not ensure_backend():
        return 1
    from .app import run_tui
    run_tui()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
