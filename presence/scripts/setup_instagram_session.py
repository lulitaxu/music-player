from __future__ import annotations

import getpass
import os
import sys
from pathlib import Path


def _is_two_factor(exc):
    try:
        from instagrapi.exceptions import TwoFactorRequired

        if isinstance(exc, TwoFactorRequired):
            return True
    except Exception:
        pass
    return type(exc).__name__ == "TwoFactorRequired"


def _is_challenge(exc):
    name = type(exc).__name__.lower()
    return "challenge" in name or "checkpoint" in name


def login_with_2fa(client, username, password, prompt=input):
    try:
        client.login(username, password)
        return None
    except Exception as exc:
        if _is_challenge(exc):
            return "challenge"
        if not _is_two_factor(exc):
            raise
    code = prompt("Two-factor code from your authenticator app or SMS: ").strip()
    if not code:
        return "no-code"
    try:
        client.login(username, password, verification_code=code)
    except Exception as exc:
        if _is_challenge(exc):
            return "challenge"
        raise
    finally:
        code = ""
    return None


def main():
    print("arzxsh-presence Instagram session setup")
    print("Run this on your own machine only. Your password is read with")
    print("hidden input, used once to log in, and never stored. Only the")
    print("session file is saved, and it is a full login to the account:")
    print("keep it private, never commit it, never share it.")
    print("Automating Instagram violates its Terms of Service and the")
    print("account can be restricted or banned. Do not use a main account")
    print("you cannot afford to lose.")
    try:
        from instagrapi import Client
    except ImportError:
        print("instagrapi is not installed. Run: pip install instagrapi", file=sys.stderr)
        return 1
    default_path = Path.home() / ".config" / "arzxsh-presence" / "ig-session.json"
    raw_path = input(f"Session file path [{default_path}]: ").strip()
    path = Path(raw_path).expanduser() if raw_path else default_path
    username = input("Instagram username: ").strip()
    if not username:
        print("Username is required.", file=sys.stderr)
        return 1
    password = getpass.getpass("Instagram password (hidden, never stored): ")
    if not password:
        print("Password is required.", file=sys.stderr)
        return 1
    client = Client()
    try:
        result = login_with_2fa(client, username, password)
    except Exception as exc:
        print(f"Login failed: {type(exc).__name__}. Nothing was saved.", file=sys.stderr)
        return 1
    finally:
        password = ""
    if result == "challenge":
        print("Instagram wants a security check on this login.", file=sys.stderr)
        print("Open the Instagram app, approve the login or finish the", file=sys.stderr)
        print("checkpoint there, then run this script again.", file=sys.stderr)
        print("Nothing was saved.", file=sys.stderr)
        return 1
    if result == "no-code":
        print("Two-factor code is required. Nothing was saved.", file=sys.stderr)
        return 1
    parent_existed = path.parent.exists()
    path.parent.mkdir(parents=True, exist_ok=True)
    if not parent_existed:
        try:
            os.chmod(path.parent, 0o700)
        except OSError:
            pass
    try:
        fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        os.close(fd)
        os.chmod(path, 0o600)
        client.dump_settings(str(path))
        os.chmod(path, 0o600)
    except Exception as exc:
        print(f"Session could not be saved: {type(exc).__name__}.", file=sys.stderr)
        return 1
    print(f"Session saved to {path} (chmod 600).")
    print("Start the bridge in dry-run first:")
    print(f"  ARZXSH_IG_SESSION_FILE={path} python3 -m arzxsh_presence.server")
    print("Only when dry-run output looks right, enable real Notes:")
    print(f"  ARZXSH_IG_SESSION_FILE={path} ARZXSH_IG_DRY_RUN=0 python3 -m arzxsh_presence.server")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
