from __future__ import annotations

import os
import re
import sys
import threading
from datetime import datetime
from pathlib import Path
from urllib.parse import urlsplit

MAX_LINES = 250
MAX_BYTES = 64 * 1024

_IPV4_RE = re.compile(r"\b(?:\d{1,3}\.){3}\d{1,3}\b")
_IPV6_RE = re.compile(r"\b[0-9a-fA-F]{1,4}(?::[0-9a-fA-F]{0,4}){2,7}\b")
_URL_QUERY_RE = re.compile(r"(https?://[^\s?#]+)[?#][^\s]*")
_SECRET_RE = re.compile(r"(?i)(token|sig|signature|key|auth|cookie|bearer|password)=[^\s&]+")

_lock = threading.Lock()


def app_data_dir() -> Path:
    if sys.platform == "win32":
        base = os.environ.get("APPDATA") or str(Path.home() / "AppData" / "Roaming")
    else:
        base = os.environ.get("XDG_CONFIG_HOME") or str(Path.home() / ".config")
    path = Path(base) / "QuickDrop"
    path.mkdir(parents=True, exist_ok=True)
    return path


def log_path() -> Path:
    return app_data_dir() / "quickdrop.log"


def sanitize_url(raw_url: str | None) -> str:
    if not raw_url:
        return "(empty)"
    try:
        parts = urlsplit(raw_url.strip())
        host = (parts.hostname or "").lower().removeprefix("www.")
        if not host:
            return "(url)"
        path = (parts.path or "")[:64]
        return sanitize(f"{host}{path}")
    except Exception:
        return "(url)"


def sanitize(raw: str) -> str:
    text = raw.replace("\r", " ").replace("\n", " ")
    text = _URL_QUERY_RE.sub(r"\1", text)
    text = _SECRET_RE.sub(r"\1=<redacted>", text)
    text = _IPV4_RE.sub("<ip>", text)
    text = _IPV6_RE.sub("<ip>", text)
    return text.strip()[:240]


def log(tag: str, message: str) -> None:
    ts = datetime.now().strftime("%H:%M:%S.%f")[:-3]
    line = f"{ts} [{tag.upper()[:10]}] {sanitize(message)}"
    with _lock:
        try:
            path = log_path()
            existing = path.read_text(encoding="utf-8", errors="replace").splitlines() if path.exists() else []
            updated = (existing + [line])[-MAX_LINES:]
            text = "\n".join(updated)
            if len(text.encode("utf-8")) > MAX_BYTES:
                text = text[-(MAX_BYTES // 2):]
            path.write_text(text, encoding="utf-8")
        except Exception:
            pass


def read_report(app_version: str) -> str:
    with _lock:
        try:
            path = log_path()
            body = path.read_text(encoding="utf-8", errors="replace") if path.exists() else ""
        except Exception:
            body = ""
    header = (
        f"QuickDrop Desktop Diagnostic Report\n"
        f"App: Windows v{app_version}\n"
        f"OS: {sys.platform}\n"
        f"Privacy: no IP, cookies, tokens, query params\n"
        f"---\n"
    )
    return header + (body.strip() or "(no events recorded yet)")


def clear_logs() -> None:
    with _lock:
        try:
            path = log_path()
            if path.exists():
                path.unlink()
        except Exception:
            pass
