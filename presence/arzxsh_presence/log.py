from __future__ import annotations

import sys
import threading
import time

_lock = threading.Lock()


def log(message):
    stamp = time.strftime("%H:%M:%S")
    with _lock:
        print(f"[{stamp}] {message}", flush=True)


def log_error(message):
    stamp = time.strftime("%H:%M:%S")
    with _lock:
        print(f"[{stamp}] {message}", file=sys.stderr, flush=True)
