"""Desktop Admin Monitor launcher for Task Scheduling v2.1.

Can be run directly with `python admin/desktop_app.py` or packaged into
a standalone Windows `.exe` via PyInstaller.
"""

import threading
import time
import urllib.request
import webview


SERVER_URL = "http://127.0.0.1:8000/admin"


def _wait_for_server(url: str, timeout_s: float = 5.0) -> bool:
    deadline = time.time() + timeout_s
    while time.time() < deadline:
        try:
            with urllib.request.urlopen("http://127.0.0.1:8000/health", timeout=1.0):
                return True
        except Exception:
            time.sleep(0.3)
    return False


def main():
    _wait_for_server(SERVER_URL)
    webview.create_window(
        "Task Scheduling v2.1 — Admin Monitor",
        SERVER_URL,
        width=1180,
        height=760,
    )
    webview.start()


if __name__ == "__main__":
    main()
