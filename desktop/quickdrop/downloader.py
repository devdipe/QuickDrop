from __future__ import annotations

import json
import os
import re
import shutil
import time
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass, field
from pathlib import Path
from typing import Callable
from urllib.parse import urlsplit

import requests

from . import APP_VERSION
from .logger import log, sanitize_url

ProgressCallback = Callable[[int, str], None]

USER_AGENT = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
    "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
)
REDDIT_UA = f"windows:com.antigravity.quickdrop:v{APP_VERSION} (by /u/quickdrop)"
YT_CONSENT_COOKIE = "CONSENT=YES+cb.20231215-08-p0.en+FX+999"

_DIRECT_EXTS = ("mp4", "webm", "mov", "mkv", "gif", "jpg", "jpeg", "png", "webp")
_MIME_TO_EXT = {
    "image/gif": "gif",
    "image/png": "png",
    "image/webp": "webp",
    "image/jpeg": "jpg",
    "image/jpg": "jpg",
    "video/mp4": "mp4",
    "video/webm": "webm",
    "video/quicktime": "mov",
}


@dataclass
class MediaItem:
    url: str
    ext: str
    headers: dict[str, str] = field(default_factory=dict)
    detect_ext: bool = False
    quality_label: str = ""


@dataclass
class DownloadResult:
    ok: bool
    count: int = 0
    first_file: str = ""
    quality_label: str = ""
    error: str = ""


_session = requests.Session()
_session.headers.update({"User-Agent": USER_AGENT})


def extract_first_url(text: str | None) -> str | None:
    if not text:
        return None
    m = re.search(r"https?://\S+", text)
    if not m:
        return None
    return m.group(0).rstrip(".,)]}>\"'")


def _find_ffmpeg() -> str | None:
    found = shutil.which("ffmpeg")
    if found:
        return found
    try:
        import imageio_ffmpeg

        exe = imageio_ffmpeg.get_ffmpeg_exe()
        if exe and Path(exe).exists():
            return exe
    except Exception:
        pass
    return None


def _retryable_status(code: int) -> bool:
    return code in (429, 500, 502, 503, 504)


def _fetch_text(url: str, headers: dict[str, str] | None = None, retries: int = 2, timeout: int = 20) -> str | None:
    safe = sanitize_url(url)
    hdrs = {"User-Agent": USER_AGENT}
    if headers:
        hdrs.update(headers)
    for attempt in range(1, max(1, retries) + 1):
        try:
            resp = _session.get(url, headers=hdrs, timeout=timeout, allow_redirects=True)
            if not resp.ok:
                log("HTTP", f"{safe} code={resp.status_code} try={attempt}/{retries}")
                if _retryable_status(resp.status_code) and attempt < retries:
                    time.sleep(0.45 * attempt)
                    continue
                return None
            if resp.text:
                return resp.text
        except requests.RequestException as exc:
            log("HTTP", f"{safe} io={type(exc).__name__} try={attempt}/{retries}")
            if attempt < retries:
                time.sleep(0.45 * attempt)
    return None


def _upgrade_x_image(url: str) -> str:
    if "pbs.twimg.com/media/" not in url.lower():
        return url
    if re.search(r"([?&])name=[^&]*", url):
        return re.sub(r"([?&])name=[^&]*", r"\1name=orig", url)
    sep = "&" if "?" in url else "?"
    return f"{url}{sep}name=orig"


def _guess_ext(url: str, default: str) -> str:
    path = url.split("?", 1)[0].split("#", 1)[0].lower()
    for ext in _DIRECT_EXTS:
        if path.endswith(f".{ext}"):
            return ext
    return default


def _follow_redirect(url: str) -> str:
    try:
        resp = _session.get(url, allow_redirects=True, timeout=15, stream=True)
        final_url = resp.url or url
        resp.close()
        return final_url
    except Exception:
        return url


def _is_x_url(lower: str) -> bool:
    return any(
        d in lower
        for d in ("x.com/", "twitter.com/", "fxtwitter.com/", "vxtwitter.com/", "fixupx.com/", "t.co/")
    )


def _is_yt_community_url(lower: str) -> bool:
    if "youtube.com/" not in lower:
        return False
    return "/post/" in lower or ("/community" in lower and "lb=" in lower)


def _parse_fx_status(status: dict, depth: int) -> list[MediaItem]:
    items: list[MediaItem] = []
    media = status.get("media") or {}
    candidates = media.get("all") or []
    if not candidates:
        candidates = list(media.get("videos") or []) + list(media.get("photos") or [])

    for m in candidates:
        if not isinstance(m, dict):
            continue
        mtype = str(m.get("type") or "").lower()
        is_video = mtype in ("video", "gif")
        best_url = str(m.get("url") or "")
        w = int(m.get("width") or 0)
        h = int(m.get("height") or 0)

        if is_video:
            best_br = -1
            for f in m.get("formats") or []:
                if not isinstance(f, dict):
                    continue
                if str(f.get("container") or "").lower() == "mp4" and f.get("url"):
                    br = int(f.get("bitrate") or 0)
                    if br >= best_br:
                        best_br = br
                        best_url = str(f["url"])
        if not best_url:
            continue

        final_url = best_url if is_video else _upgrade_x_image(best_url)
        ext = "mp4" if is_video else _guess_ext(final_url, "jpg")
        q_label = f"{min(w, h)}p" if (is_video and w > 0 and h > 0) else ""
        items.append(MediaItem(final_url, ext, detect_ext=not is_video, quality_label=q_label))

    if items:
        return items

    if depth < 2:
        quote = status.get("quote")
        if isinstance(quote, dict):
            q_items = _parse_fx_status(quote, depth + 1)
            if q_items:
                return q_items

        facets = (status.get("raw_text") or {}).get("facets") or []
        seen = {str(status.get("id") or "")}
        for facet in facets:
            if not isinstance(facet, dict):
                continue
            cand = str(facet.get("replacement") or facet.get("expanded_url") or facet.get("original") or "")
            if "/status/" in cand:
                m = re.search(r"/status/(\d+)", cand)
                if m and m.group(1) not in seen:
                    seen.add(m.group(1))
                    nested = resolve_x(cand, depth + 1)
                    if nested:
                        return nested
            elif "redgifs.com/" in cand.lower():
                rg = resolve_redgifs(cand)
                if rg:
                    return rg
    return []


def _parse_vx_json(data: dict, depth: int) -> list[MediaItem]:
    items: list[MediaItem] = []
    for m in data.get("media_extended") or []:
        if not isinstance(m, dict):
            continue
        raw_url = str(m.get("url") or "")
        if not raw_url:
            continue
        mtype = str(m.get("type") or "").lower()
        is_video = mtype in ("video", "gif")
        final_url = raw_url if is_video else _upgrade_x_image(raw_url)
        ext = "mp4" if is_video else _guess_ext(final_url, "jpg")
        q_label = ""
        if is_video:
            dim = re.search(r"/(\d{2,4})x(\d{2,4})/", final_url)
            if dim:
                q_label = f"{min(int(dim.group(1)), int(dim.group(2)))}p"
            else:
                sz = m.get("size") or {}
                w, h = int(sz.get("width") or 0), int(sz.get("height") or 0)
                if w > 0 and h > 0:
                    q_label = f"{min(w, h)}p"
        items.append(MediaItem(final_url, ext, detect_ext=not is_video, quality_label=q_label))

    if items:
        return items

    for raw_url in data.get("mediaURLs") or []:
        if not isinstance(raw_url, str) or not raw_url:
            continue
        is_video = "video.twimg.com" in raw_url.lower() or raw_url.split("?", 1)[0].lower().endswith(".mp4")
        final_url = raw_url if is_video else _upgrade_x_image(raw_url)
        ext = "mp4" if is_video else _guess_ext(final_url, "jpg")
        items.append(MediaItem(final_url, ext, detect_ext=not is_video))

    if items:
        return items

    if depth < 2:
        qrt = data.get("qrt")
        if isinstance(qrt, dict):
            nested = _parse_vx_json(qrt, depth + 1)
            if nested:
                return nested
        qrt_url = data.get("qrtURL")
        if isinstance(qrt_url, str) and "/status/" in qrt_url:
            nested = resolve_x(qrt_url, depth + 1)
            if nested:
                return nested
    return []


def resolve_x(raw_url: str, depth: int = 0) -> list[MediaItem]:
    if depth > 2:
        return []
    target = _follow_redirect(raw_url) if "t.co/" in raw_url.lower() else raw_url
    m = re.search(
        r"https?://(?:www\.|mobile\.)?(?:x|twitter|fxtwitter|vxtwitter|fixupx)\.com/(?:i/web|([^/]+))/status/(\d+)",
        target,
        re.IGNORECASE,
    )
    if not m:
        return []
    user = m.group(1) or "i"
    tweet_id = m.group(2)
    ua = {"User-Agent": f"QuickDropDesktop/{APP_VERSION}"}

    def fetch_fx_v2() -> list[MediaItem]:
        txt = _fetch_text(f"https://api.fxtwitter.com/2/status/{tweet_id}", ua, retries=1)
        if not txt:
            return []
        try:
            root = json.loads(txt)
            status = root.get("status") or root.get("tweet")
            return _parse_fx_status(status, depth) if isinstance(status, dict) else []
        except Exception:
            return []

    def fetch_vx() -> list[MediaItem]:
        txt = _fetch_text(f"https://api.vxtwitter.com/{user}/status/{tweet_id}", ua, retries=1)
        if not txt:
            return []
        try:
            return _parse_vx_json(json.loads(txt), depth)
        except Exception:
            return []

    # Parallel lightweight metadata lookup: keep FxTwitter 4K/bitrate priority without waiting on 404s
    with ThreadPoolExecutor(max_workers=2) as pool:
        fx_fut = pool.submit(fetch_fx_v2)
        vx_fut = pool.submit(fetch_vx)
        fx_items = fx_fut.result()
        if fx_items:
            vx_fut.cancel()
            log("RESOLVE", f"x_fx_v2 ok count={len(fx_items)} id={tweet_id}")
            return fx_items
        vx_items = vx_fut.result()
        if vx_items:
            log("RESOLVE", f"x_vx ok count={len(vx_items)} id={tweet_id}")
            return vx_items

    # Fallbacks
    v1_txt = _fetch_text(f"https://api.fxtwitter.com/{user}/status/{tweet_id}", ua, retries=1)
    if v1_txt:
        try:
            root = json.loads(v1_txt)
            tweet = root.get("tweet") or root.get("status")
            if isinstance(tweet, dict):
                items = _parse_fx_status(tweet, depth)
                if items:
                    log("RESOLVE", f"x_fx_v1 ok count={len(items)} id={tweet_id}")
                    return items
        except Exception:
            pass

    if user.lower() != "i":
        vx_i_txt = _fetch_text(f"https://api.vxtwitter.com/i/status/{tweet_id}", ua, retries=1)
        if vx_i_txt:
            try:
                items = _parse_vx_json(json.loads(vx_i_txt), depth)
                if items:
                    log("RESOLVE", f"x_vx_i ok count={len(items)} id={tweet_id}")
                    return items
            except Exception:
                pass

    return []


def resolve_redgifs(raw_url: str) -> list[MediaItem]:
    m = re.search(r"redgifs\.com/(?:watch|ifr)/([A-Za-z0-9]+)", raw_url, re.IGNORECASE)
    if not m:
        return []
    gif_id = m.group(1).lower()
    try:
        auth = _session.get("https://api.redgifs.com/v2/auth/temporary", timeout=15)
        if not auth.ok:
            return []
        token = auth.json().get("token") or ""
        if not token:
            return []
        resp = _session.get(
            f"https://api.redgifs.com/v2/gifs/{gif_id}",
            headers={"Authorization": f"Bearer {token}", "User-Agent": USER_AGENT},
            timeout=15,
        )
        if not resp.ok:
            return []
        urls = (resp.json().get("gif") or {}).get("urls") or {}
        hd = urls.get("hd") or ""
        mp4 = hd or urls.get("sd") or ""
        if mp4:
            return [MediaItem(mp4, "mp4", quality_label="HD" if hd else "")]
    except Exception as exc:
        log("RESOLVE", f"redgifs_err={type(exc).__name__}")
    return []


def resolve_tiktok_tikwm(raw_url: str) -> list[MediaItem]:
    headers = {"User-Agent": USER_AGENT, "Accept": "application/json"}
    tt_headers = {"Referer": "https://www.tikwm.com/"}
    for attempt in range(1, 3):
        try:
            resp = _session.post(
                "https://www.tikwm.com/api/",
                data={"url": raw_url, "hd": "1"},
                headers=headers,
                timeout=20,
            )
            if not resp.ok:
                if _retryable_status(resp.status_code) and attempt == 1:
                    time.sleep(1.1)
                    continue
                return []
            root = resp.json()
            if root.get("code") != 0:
                if attempt == 1:
                    time.sleep(1.1)
                    continue
                return []
            data = root.get("data") or {}
            images = data.get("images") or []
            if images:
                items = []
                for u in images:
                    if not u:
                        continue
                    nu = f"https://www.tikwm.com{u}" if u.startswith("/") else u
                    items.append(MediaItem(nu, _guess_ext(nu, "jpg"), headers=tt_headers, detect_ext=True))
                if items:
                    return items

            def norm(v: str | None) -> str | None:
                if not v:
                    return None
                return f"https://www.tikwm.com{v}" if v.startswith("/") else v

            hd = norm(data.get("hdplay"))
            play = norm(data.get("play"))
            wm = norm(data.get("wmplay"))
            chosen = hd or play or wm
            if chosen:
                label = "HD" if hd else ("WM" if not play else "")
                return [MediaItem(chosen, "mp4", headers=tt_headers, quality_label=label)]
            return []
        except Exception:
            if attempt == 1:
                time.sleep(1.1)
    return []


def _upgrade_google_image(url: str) -> str:
    clean = url.split("?", 1)[0]
    if "yt3.ggpht.com" in clean or "yt3.googleusercontent.com" in clean:
        return re.sub(r"=[^/?#]+$", "=s0", clean)
    return url


def _best_thumb(img_obj: dict | None) -> str | None:
    thumbs = (img_obj or {}).get("thumbnails") or []
    best_url = None
    best_w = -1
    for t in thumbs:
        if not isinstance(t, dict):
            continue
        u = str(t.get("url") or "")
        w = int(t.get("width") or 0)
        if u and w >= best_w:
            best_w = w
            best_url = u
    return best_url


def resolve_yt_community(raw_url: str) -> tuple[list[MediaItem], str | None]:
    m = re.search(r"/post/([A-Za-z0-9_-]+)", raw_url) or re.search(r"[?&]lb=([A-Za-z0-9_-]+)", raw_url)
    fetch_url = f"https://www.youtube.com/post/{m.group(1)}" if m else raw_url.replace("m.youtube.com", "www.youtube.com")
    html = _fetch_text(
        fetch_url,
        headers={
            "User-Agent": USER_AGENT,
            "Accept-Language": "en-US,en;q=0.9",
            "Cookie": YT_CONSENT_COOKIE,
        },
        retries=2,
    )
    if not html:
        return [], None

    images: list[str] = []
    seen: set[str] = set()
    attached_video_id: str | None = None

    m_data = re.search(r"var ytInitialData = (\{.*?\});</script>", html, re.DOTALL)
    if m_data:
        try:
            root = json.loads(m_data.group(1))

            def walk(node: object) -> None:
                nonlocal attached_video_id
                if isinstance(node, dict):
                    bi = node.get("backstageImageRenderer")
                    if isinstance(bi, dict):
                        u = _best_thumb(bi.get("image"))
                        if u:
                            up = _upgrade_google_image(u)
                            if up not in seen:
                                seen.add(up)
                                images.append(up)
                    poll = node.get("pollRenderer")
                    if isinstance(poll, dict):
                        for ch in poll.get("choices") or []:
                            u = _best_thumb(ch.get("image") if isinstance(ch, dict) else None)
                            if u:
                                up = _upgrade_google_image(u)
                                if up not in seen:
                                    seen.add(up)
                                    images.append(up)
                    if attached_video_id is None:
                        bp = node.get("backstagePostRenderer")
                        if isinstance(bp, dict):
                            vid = ((bp.get("backstageAttachment") or {}).get("videoRenderer") or {}).get("videoId")
                            if isinstance(vid, str) and vid:
                                attached_video_id = vid
                    for v in node.values():
                        walk(v)
                elif isinstance(node, list):
                    for el in node:
                        walk(el)

            walk(root)
        except Exception:
            pass

    if images:
        return [MediaItem(u, "jpg", detect_ext=True) for u in images], None
    if attached_video_id:
        return [], f"https://www.youtube.com/watch?v={attached_video_id}"

    og_imgs = []
    for match in re.finditer(r'<meta[^>]+property=["\']og:image["\'][^>]+content=["\']([^"\']+)["\']', html, re.IGNORECASE):
        u = match.group(1).replace("&amp;", "&")
        if ("yt3.ggpht.com" in u or "yt3.googleusercontent.com" in u) and "=s200-c-k-" not in u and "-no-rj" not in u:
            up = _upgrade_google_image(u)
            if up not in og_imgs:
                og_imgs.append(up)
    if og_imgs:
        return [MediaItem(u, "jpg", detect_ext=True) for u in og_imgs], None
    return [], None


def resolve_reddit_images_or_redgifs(raw_url: str) -> list[MediaItem]:
    """Handle Reddit galleries, images, GIFs, and Redgifs embeds; leave v.redd.it to yt-dlp when possible."""
    resolved = raw_url.split("?", 1)[0].rstrip("/")
    if "/s/" in resolved or "redd.it/" in resolved or "/comments/" not in resolved:
        resolved = _follow_redirect(raw_url).split("?", 1)[0].rstrip("/")

    json_base = resolved if resolved.endswith(".json") else f"{resolved}.json"
    candidates = [
        re.sub(r"https?://(?:www\.|m\.|new\.)?reddit\.com", "https://old.reddit.com", json_base) + "?raw_json=1",
        re.sub(r"https?://(?:old\.|m\.|new\.)?reddit\.com", "https://www.reddit.com", json_base) + "?raw_json=1",
    ]

    for cand in dict.fromkeys(candidates):
        txt = _fetch_text(cand, headers={"User-Agent": REDDIT_UA}, retries=2)
        if not txt or not txt.lstrip().startswith("["):
            continue
        try:
            arr = json.loads(txt)
            post = arr[0]["data"]["children"][0]["data"]
            target = (post.get("crosspost_parent_list") or [post])[0]

            # If it's a Reddit-hosted video with audio, let yt-dlp mux it cleanly
            secure_vid = (target.get("secure_media") or {}).get("reddit_video") or (target.get("media") or {}).get("reddit_video")
            if secure_vid:
                return []

            dest = str(target.get("url_overridden_by_dest") or target.get("url") or "").replace("&amp;", "&")
            if "redgifs.com/" in dest.lower():
                rg = resolve_redgifs(dest)
                if rg:
                    return rg

            media_meta = target.get("media_metadata")
            if isinstance(media_meta, dict) and media_meta:
                order = [
                    it.get("media_id")
                    for it in ((target.get("gallery_data") or {}).get("items") or [])
                    if isinstance(it, dict) and it.get("media_id")
                ] or list(media_meta.keys())
                items: list[MediaItem] = []
                for key in order:
                    s = ((media_meta.get(key) or {}).get("s") or {})
                    chosen = str(s.get("gif") or s.get("mp4") or s.get("u") or "").replace("&amp;", "&")
                    if chosen:
                        default_ext = "gif" if s.get("gif") else ("mp4" if s.get("mp4") else "jpg")
                        items.append(MediaItem(chosen, _guess_ext(chosen, default_ext), detect_ext=True))
                if items:
                    return items

            if dest and _guess_ext(dest, "") in _DIRECT_EXTS:
                return [MediaItem(dest, _guess_ext(dest, "jpg"), detect_ext=True)]
        except Exception:
            continue

    # vxreddit fallback for 403 / 18+ posts
    vx_url = re.sub(r"https?://(?:www\.|old\.|m\.|new\.)?reddit\.com", "https://vxreddit.com", raw_url)
    vx_html = _fetch_text(vx_url, headers={"User-Agent": "Discordbot/2.0"}, retries=1)
    if vx_html:
        rg_match = re.search(r"https?://(?:www\.|v3\.)?redgifs\.com/(?:watch|ifr)/[A-Za-z0-9]+", vx_html, re.IGNORECASE)
        if rg_match:
            rg = resolve_redgifs(rg_match.group(0))
            if rg:
                return rg
        i_matches = list(
            dict.fromkeys(
                re.findall(r"https?://i\.redd\.it/[A-Za-z0-9_.-]+\.(?:gif|mp4|jpg|jpeg|png|webp)", vx_html, re.IGNORECASE)
            )
        )
        if i_matches:
            return [MediaItem(u, _guess_ext(u, "jpg"), detect_ext=True) for u in i_matches]
    return []


def _save_items(items: list[MediaItem], save_dir: Path, on_progress: ProgressCallback) -> DownloadResult:
    stamp = int(time.time() * 1000)
    saved_count = 0
    first_name = ""
    first_quality = ""
    last_err = ""
    total = len(items)

    for idx, item in enumerate(items):
        suffix = "" if total == 1 else f"_{idx + 1}"
        label = "" if total == 1 else f" ({idx + 1}/{total})"
        part_path: Path | None = None
        for attempt in range(1, 4):
            try:
                on_progress((idx * 100) // total if total > 1 else 0, f"Скачивание…{label}")
                hdrs = {"User-Agent": USER_AGENT}
                hdrs.update(item.headers)
                with _session.get(item.url, headers=hdrs, stream=True, timeout=(20, 90), allow_redirects=True) as resp:
                    if not resp.ok:
                        if _retryable_status(resp.status_code) and attempt < 3:
                            time.sleep(0.5 * attempt)
                            continue
                        raise RuntimeError(f"HTTP {resp.status_code}")

                    ctype = (resp.headers.get("Content-Type") or "").split(";", 1)[0].strip().lower()
                    ext = _MIME_TO_EXT.get(ctype, item.ext) if item.detect_ext else item.ext
                    final_name = f"quickdrop_{stamp}{suffix}.{ext}"
                    final_path = save_dir / final_name
                    part_path = save_dir / f"{final_name}.part"
                    total_bytes = int(resp.headers.get("Content-Length") or 0)
                    read_bytes = 0
                    last_notify = 0.0

                    with part_path.open("wb") as out:
                        for chunk in resp.iter_content(chunk_size=32 * 1024):
                            if not chunk:
                                continue
                            out.write(chunk)
                            read_bytes += len(chunk)
                            if total_bytes > 0:
                                now = time.monotonic()
                                item_pct = min(100, int(read_bytes * 100 / total_bytes))
                                if now - last_notify >= 0.12 or item_pct == 100:
                                    last_notify = now
                                    overall = min(100, int((idx * 100 + item_pct) / total))
                                    on_progress(overall, f"Скачивание…{label}")

                    if part_path.stat().st_size == 0:
                        part_path.unlink(missing_ok=True)
                        raise RuntimeError("Пустой файл")
                    part_path.replace(final_path)
                    if not first_name:
                        first_name = final_name
                        first_quality = item.quality_label
                    saved_count += 1
                    break
            except Exception as exc:
                if part_path and part_path.exists():
                    try:
                        part_path.unlink()
                    except Exception:
                        pass
                last_err = str(exc) or type(exc).__name__
                if attempt < 3:
                    time.sleep(0.5 * attempt)

    if saved_count > 0:
        on_progress(100, "Готово")
        return DownloadResult(ok=True, count=saved_count, first_file=first_name, quality_label=first_quality)
    return DownloadResult(ok=False, error=f"Не удалось скачать: {last_err or 'ошибка сети'}")


def _download_with_ytdlp(
    url: str,
    save_dir: Path,
    max_height: int,
    on_progress: ProgressCallback,
) -> DownloadResult:
    try:
        import yt_dlp
    except ImportError:
        return DownloadResult(ok=False, error="yt-dlp не установлен")

    ffmpeg_exe = _find_ffmpeg()
    stamp = int(time.time() * 1000)
    last_filename: dict[str, str] = {}

    def hook(d: dict) -> None:
        status = d.get("status")
        if status == "downloading":
            total = d.get("total_bytes") or d.get("total_bytes_estimate") or 0
            done = d.get("downloaded_bytes") or 0
            pct = int(done * 100 / total) if total > 0 else -1
            on_progress(min(99, pct) if pct >= 0 else -1, "Скачивание видео…")
        elif status == "finished":
            fn = d.get("filename") or ""
            if fn:
                last_filename["path"] = fn
            on_progress(95, "Обработка…")

    if ffmpeg_exe:
        fmt = (
            f"bestvideo[height<={max_height}][vcodec^=avc1][ext=mp4]+bestaudio[ext=m4a]/"
            f"bestvideo[height<={max_height}][ext=mp4]+bestaudio[ext=m4a]/"
            f"bestvideo[height<={max_height}]+bestaudio/"
            f"best[height<={max_height}]/best"
        )
    else:
        fmt = f"best[height<={max_height}][ext=mp4]/best[ext=mp4]/best"

    ydl_opts: dict = {
        "outtmpl": str(save_dir / f"quickdrop_{stamp}_%(id)s.%(ext)s"),
        "format": fmt,
        "merge_output_format": "mp4" if ffmpeg_exe else None,
        "noplaylist": True,
        "quiet": True,
        "no_warnings": True,
        "noprogress": True,
        "progress_hooks": [hook],
        "retries": 3,
        "fragment_retries": 3,
        "socket_timeout": 25,
    }
    if ffmpeg_exe:
        ydl_opts["ffmpeg_location"] = ffmpeg_exe
    else:
        ydl_opts.pop("merge_output_format", None)

    try:
        with yt_dlp.YoutubeDL(ydl_opts) as ydl:
            info = ydl.extract_info(url, download=True)
            if not info:
                return DownloadResult(ok=False, error="Медиа не найдено")
            h = int(info.get("height") or 0)
            w = int(info.get("width") or 0)
            q_label = f"{min(w, h)}p" if (w > 0 and h > 0) else (f"{h}p" if h > 0 else "")
            final_name = ""
            if info.get("requested_downloads"):
                fp = info["requested_downloads"][0].get("filepath")
                if fp:
                    final_name = Path(fp).name
            if not final_name and last_filename.get("path"):
                final_name = Path(last_filename["path"]).name
            on_progress(100, "Готово")
            log("YTDLP", f"ok q={q_label or '-'} file={final_name}")
            return DownloadResult(ok=True, count=1, first_file=final_name or "video.mp4", quality_label=q_label)
    except Exception as exc:
        err = str(exc).replace("\n", " ")[:180]
        log("YTDLP", f"err={err}")
        return DownloadResult(ok=False, error=f"Ошибка загрузки: {err}")


def download_url(
    raw_url: str,
    save_dir: Path,
    max_youtube_height: int = 1080,
    on_progress: ProgressCallback | None = None,
) -> DownloadResult:
    cb: ProgressCallback = on_progress or (lambda _p, _s: None)
    url = raw_url.strip()
    lower = url.lower()
    save_dir.mkdir(parents=True, exist_ok=True)
    start = time.monotonic()

    log("QUEUE", f"start url={sanitize_url(url)}")
    cb(-1, "Поиск медиа…")

    try:
        # 1. Direct file link
        clean_path = urlsplit(lower).path
        direct_ext = next((e for e in _DIRECT_EXTS if clean_path.endswith(f".{e}")), None)
        if direct_ext:
            res = _save_items([MediaItem(url, direct_ext, detect_ext=True)], save_dir, cb)
            log("QUEUE", f"done direct ok={res.ok} {int((time.monotonic()-start)*1000)}ms")
            return res

        # 2. Redgifs direct
        if "redgifs.com/" in lower:
            items = resolve_redgifs(url)
            if items:
                return _save_items(items, save_dir, cb)

        # 3. X / Twitter (parallel FxTwitter v2 + VxTwitter)
        if _is_x_url(lower):
            items = resolve_x(url)
            if items:
                res = _save_items(items, save_dir, cb)
                log("QUEUE", f"done x ok={res.ok} q={res.quality_label or '-'} {int((time.monotonic()-start)*1000)}ms")
                return res
            # Fall through to yt-dlp as last resort

        # 4. TikTok (TikWM HD + slideshows, then yt-dlp fallback)
        if "tiktok.com/" in lower:
            items = resolve_tiktok_tikwm(url)
            if items:
                res = _save_items(items, save_dir, cb)
                log("QUEUE", f"done tiktok ok={res.ok} q={res.quality_label or '-'} {int((time.monotonic()-start)*1000)}ms")
                return res

        # 5. Reddit galleries/images/redgifs (leave videos with audio to yt-dlp!)
        if "reddit.com/" in lower or "redd.it/" in lower:
            items = resolve_reddit_images_or_redgifs(url)
            if items:
                res = _save_items(items, save_dir, cb)
                log("QUEUE", f"done reddit ok={res.ok} {int((time.monotonic()-start)*1000)}ms")
                return res

        # 6. YouTube Community posts (full =s0 originals)
        if _is_yt_community_url(lower):
            items, attached_vid = resolve_yt_community(url)
            if items:
                res = _save_items(items, save_dir, cb)
                log("QUEUE", f"done yt_comm ok={res.ok} {int((time.monotonic()-start)*1000)}ms")
                return res
            if attached_vid:
                url = attached_vid

        # 7. Universal fallback (YouTube 1080p/4K + Shorts + Reddit videos + 1000+ sites)
        res = _download_with_ytdlp(url, save_dir, max_youtube_height, cb)
        log("QUEUE", f"done ytdlp ok={res.ok} q={res.quality_label or '-'} {int((time.monotonic()-start)*1000)}ms")
        return res
    except Exception as exc:
        log("ERR", f"unexpected err={type(exc).__name__}")
        return DownloadResult(ok=False, error=str(exc) or "Неизвестная ошибка")
