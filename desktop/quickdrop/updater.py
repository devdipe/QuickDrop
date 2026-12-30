from __future__ import annotations

from dataclasses import dataclass

import requests

from . import APP_VERSION, RELEASE_TAG_PREFIX, REPO
from .logger import log


@dataclass
class DesktopRelease:
    tag: str
    version: str
    html_url: str


def _parse_ver(ver: str) -> tuple[int, ...]:
    parts = []
    for chunk in ver.split("."):
        digits = "".join(ch for ch in chunk if ch.isdigit())
        parts.append(int(digits) if digits else 0)
    return tuple(parts)


def is_newer(remote: str, local: str) -> bool:
    r = _parse_ver(remote)
    l = _parse_ver(local)
    max_len = max(len(r), len(l))
    r += (0,) * (max_len - len(r))
    l += (0,) * (max_len - len(l))
    return r > l


def check_latest_windows_release() -> DesktopRelease | None:
    """Checks GitHub releases for windows-v* tags without colliding with Android's /releases/latest."""
    try:
        resp = requests.get(
            f"https://api.github.com/repos/{REPO}/releases?per_page=15",
            headers={
                "Accept": "application/vnd.github+json",
                "User-Agent": f"QuickDropDesktop/{APP_VERSION}",
            },
            timeout=15,
        )
        if not resp.ok:
            log("UPD", f"check_http={resp.status_code}")
            return None
        for rel in resp.json():
            tag = str(rel.get("tag_name") or "")
            if not tag.startswith(RELEASE_TAG_PREFIX):
                continue
            ver = tag[len(RELEASE_TAG_PREFIX):].strip()
            if ver and is_newer(ver, APP_VERSION):
                return DesktopRelease(
                    tag=tag,
                    version=ver,
                    html_url=str(rel.get("html_url") or f"https://github.com/{REPO}/releases/tag/{tag}"),
                )
            return None
    except Exception as exc:
        log("UPD", f"check_err={type(exc).__name__}")
    return None
