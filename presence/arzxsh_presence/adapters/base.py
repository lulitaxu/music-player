from __future__ import annotations


class Adapter:
    name = "base"
    enabled = False
    disabled_reason = ""

    def handle(self, event):
        raise NotImplementedError

    def flush(self):
        return None

    def hide(self):
        return "hidden"

    def close(self):
        pass
