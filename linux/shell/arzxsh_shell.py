import datetime
import faulthandler
import hashlib
import hmac
import json
import os
import secrets
import socket
import traceback
import subprocess
import sys
import urllib.request
from pathlib import Path


def _log_path() -> Path:
    root = Path(os.environ.get("XDG_DATA_HOME",
                               Path.home() / ".local" / "share"))
    return root / "arzxsh" / "shell.log"


def log(msg: str) -> None:
    # First-line logging: shell.log must exist and show how far
    # startup got even when Gtk/WebKit import or activation
    # fails, hangs, or the process exits without a window.
    line = (f"{datetime.datetime.now().astimezone().isoformat()} "
            f"shell pid={os.getpid()} {msg}")
    print(line, file=sys.stderr, flush=True)
    try:
        path = _log_path()
        path.parent.mkdir(parents=True, exist_ok=True)
        try:
            os.chmod(path.parent, 0o700)
        except OSError:
            pass
        fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_APPEND
                     | getattr(os, "O_NOFOLLOW", 0), 0o600)
        try:
            os.fchmod(fd, 0o600)
        except OSError:
            pass
        with os.fdopen(fd, "a") as f:
            f.write(line + "\n")
    except OSError:
        pass


log("start argv=" + repr(sys.argv))
try:
    _fault_log = open(_log_path(), "a")
    faulthandler.enable(file=_fault_log)
    # If activation/window never happens, dump where we are
    # stuck instead of hanging silently forever.
    faulthandler.dump_traceback_later(25, repeat=False,
                                      file=_fault_log)
except OSError:
    _fault_log = None

os.environ.setdefault("WEBKIT_DISABLE_DMABUF_RENDERER", "1")
os.environ.setdefault("WEBKIT_DISABLE_COMPOSITING_MODE", "1")

import gi

gi.require_version("Gtk", "4.0")
gi.require_version("WebKit", "6.0")
from gi.repository import Gio, GLib, Gtk, WebKit

log("gtk/webkit imports ok")

APP_ID = "me.arafatarzu.arzxsh"
PORT = 8077
BASE = f"http://127.0.0.1:{PORT}"
SPLASH = (
    "<html><head><style>"
    "body{background:#0c0c0e;color:#f2f2f4;font-family:sans-serif;"
    "display:flex;flex-direction:column;align-items:center;"
    "justify-content:center;height:100vh;margin:0}"
    ".word{font-size:46px;font-weight:700;letter-spacing:-1.5px;"
    "animation:fade .6s ease both}"
    ".dot{color:#fc3c44}"
    ".eq{display:flex;gap:4px;align-items:flex-end;height:18px;"
    "margin-top:20px}"
    ".eq i{width:4px;border-radius:2px;background:#fc3c44;"
    "animation:eqb .9s ease-in-out infinite}"
    ".eq i:nth-child(2){animation-delay:.15s}"
    ".eq i:nth-child(3){animation-delay:.3s}"
    ".eq i:nth-child(4){animation-delay:.45s}"
    ".eq i:nth-child(5){animation-delay:.6s}"
    "@keyframes eqb{0%,100%{height:6px}50%{height:18px}}"
    "@keyframes fade{from{opacity:0;transform:translateY(8px)}"
    "to{opacity:1;transform:none}}"
    "</style></head><body>"
    "<div class='word'>arzxsh<span class='dot'>.</span></div>"
    "<div class='eq'><i></i><i></i><i></i><i></i><i></i></div>"
    "</body></html>"
)
FAILED = (
    "<html><body style='background:#0c0c0e;color:#e8e8ea;"
    "font-family:sans-serif;display:flex;align-items:center;"
    "justify-content:center;height:100vh;margin:0'>"
    "<p>The arzxsh player could not start. Please close and reopen it.</p>"
    "</body></html>"
)


def share_root() -> Path:
    env = os.environ.get("ARZXSH_SHARE_DIR")
    if env:
        return Path(env)
    app_share = Path("/app/share/arzxsh")
    if app_share.exists():
        return app_share
    return Path(__file__).resolve().parent.parent.parent


def backend_dir() -> Path:
    env = os.environ.get("ARZXSH_BACKEND_DIR")
    if env:
        return Path(env)
    return share_root() / "ytmusic-backend"


def user_css() -> str:
    root = Path(os.environ.get("XDG_CONFIG_HOME", Path.home() / ".config"))
    try:
        return (root / "arzxsh" / "user.css").read_text()
    except OSError:
        return ""


def data_dir() -> Path:
    root = Path(os.environ.get("XDG_DATA_HOME", Path.home() / ".local" / "share"))
    d = root / "arzxsh"
    d.mkdir(parents=True, exist_ok=True)
    try:
        os.chmod(d, 0o700)
    except OSError:
        pass
    return d


def healthy() -> bool:
    # Identity alone is spoofable by a local process squatting the
    # fixed port, and loading its page would hand it this origin's
    # localStorage (presence token included). When a token file
    # exists, the responder must prove it knows that token by
    # HMAC over a fresh nonce before the WebView loads it (audit
    # 2026-12-12). No token file yet (first run) falls back to
    # identity only; start_backend writes one immediately after.
    try:
        token = (data_dir() / "api-token").read_text().strip()
    except OSError:
        token = ""
    nonce = secrets.token_urlsafe(24)
    req = urllib.request.Request(
        BASE + "/health", headers={"X-Arzxsh-Nonce": nonce})
    try:
        with urllib.request.urlopen(req, timeout=1) as r:
            data = json.loads(r.read())
    except Exception:
        return False
    if data.get("app") != "arzxsh-ytm":
        return False
    if not token:
        return True
    expected = hmac.new(token.encode(), nonce.encode(),
                        hashlib.sha256).hexdigest()
    return hmac.compare_digest(str(data.get("proof") or ""), expected)


def pick_port() -> int:
    # A stale backend from a crashed shell can hold 8077 with a
    # token this launch cannot prove; healthy() then fails and a
    # fresh uvicorn dies on bind, leaving no usable window.
    # Fall back to a free ephemeral port instead of dying.
    global PORT, BASE
    for candidate in (8077, 0):
        sock = socket.socket()
        try:
            sock.bind(("127.0.0.1", candidate))
            PORT = sock.getsockname()[1]
            BASE = f"http://127.0.0.1:{PORT}"
            return PORT
        except OSError:
            continue
        finally:
            sock.close()
    return PORT


class App(Gtk.Application):
    def __init__(self):
        # NON_UNIQUE on purpose: with single-instance, one hung
        # or hidden primary process swallows every later launch
        # (activate forwarded, second process exits 0 silently,
        # no window, no log) and the app looks dead until the
        # primary is killed. Each launch now owns its window;
        # a healthy existing backend is reused via healthy(),
        # and pick_port() avoids bind clashes otherwise.
        super().__init__(application_id=APP_ID,
                         flags=Gio.ApplicationFlags.NON_UNIQUE)
        self.backend_proc = None
        self.view = None
        self.win = None
        self.polls = 0

    def start_backend(self):
        token = secrets.token_hex(16)
        token_path = data_dir() / "api-token"
        fd = os.open(token_path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC
                     | getattr(os, "O_NOFOLLOW", 0), 0o600)
        with os.fdopen(fd, "w") as f:
            f.write(token)
        env = dict(os.environ, ARZXSH_API_TOKEN=token)
        log = None
        try:
            log_fd = os.open(data_dir() / "backend.log",
                             os.O_WRONLY | os.O_CREAT | os.O_TRUNC
                             | getattr(os, "O_NOFOLLOW", 0), 0o600)
            log = os.fdopen(log_fd, "wb")
        except OSError:
            log = None
        try:
            self.backend_proc = subprocess.Popen(
                [sys.executable, "-m", "uvicorn", "app:app",
                 "--app-dir", str(backend_dir()),
                 "--host", "127.0.0.1", "--port", str(PORT),
                 "--no-access-log"],
                env=env,
                stdout=log if log is not None else subprocess.DEVNULL,
                stderr=subprocess.STDOUT)
        finally:
            if log is not None:
                log.close()

    def poll_backend(self):
        if healthy():
            self.view.load_uri(BASE + "/")
            return GLib.SOURCE_REMOVE
        if self.backend_proc is not None and self.backend_proc.poll() is not None:
            self.view.load_html(FAILED)
            return GLib.SOURCE_REMOVE
        self.polls += 1
        if self.polls > 90:
            self.view.load_html(FAILED)
            return GLib.SOURCE_REMOVE
        return GLib.SOURCE_CONTINUE

    def do_activate(self):
        log("activate")
        if self.win is not None:
            self.win.present()
            return
        win = Gtk.ApplicationWindow(application=self)
        self.win = win
        win.connect("close-request", self._on_close)
        win.set_title("arzxsh")
        win.set_default_size(1120, 720)
        win.set_size_request(860, 540)
        context = WebKit.WebContext.get_default()
        context.set_cache_model(WebKit.CacheModel.DOCUMENT_VIEWER)
        self.view = WebKit.WebView(web_context=context)
        css = user_css()
        if css.strip():
            script = WebKit.UserScript(
                "window.__arzxshUserCss = " + json.dumps(css) + ";",
                WebKit.UserContentInjectedFrames.TOP_FRAME,
                WebKit.UserScriptInjectionTime.START, None, None)
            self.view.get_user_content_manager().add_script(script)
        settings = self.view.get_settings()
        settings.set_property("media-playback-requires-user-gesture", False)
        # ON_DEMAND, not ALWAYS: forcing compositing on weak or
        # broken GL (4GB laptops) made scrolling crawl; WebKit
        # still accelerates where it actually helps. WebKitGTK 6
        # (GNOME 50 runtime) removed ON_DEMAND, leaving only
        # ALWAYS/NEVER, so fall back to the runtime default
        # instead of crashing before the window ever appears.
        policy = getattr(WebKit.HardwareAccelerationPolicy,
                         "ON_DEMAND", None)
        if policy is not None:
            settings.set_property("hardware-acceleration-policy", policy)
        else:
            log("ON_DEMAND acceleration policy unavailable, "
                "leaving WebKit default")
        settings.set_property("enable-page-cache", False)
        self.view.load_html(SPLASH)
        win.set_child(self.view)
        win.present()
        log("window presented")
        faulthandler.cancel_dump_traceback_later()
        if healthy():
            log(f"reusing healthy backend at {BASE}")
            self.view.load_uri(BASE + "/")
            return
        pick_port()
        log(f"starting backend on port {PORT}")
        self.start_backend()
        log(f"backend pid={self.backend_proc.pid}")
        GLib.timeout_add(400, self.poll_backend)

    def _on_close(self, _win):
        log("close-request, quitting")
        self.win = None
        self.quit()
        return False

    def do_shutdown(self):
        log("shutdown")
        if self.backend_proc is not None:
            self.backend_proc.terminate()
            try:
                self.backend_proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                self.backend_proc.kill()
        Gtk.Application.do_shutdown(self)


if __name__ == "__main__":
    try:
        code = App().run(sys.argv)
        log(f"run returned code={code}")
        sys.exit(code)
    except Exception:
        traceback.print_exc()
        try:
            with open(data_dir() / "shell.log", "a") as f:
                traceback.print_exc(file=f)
        except OSError:
            pass
        sys.exit(1)
