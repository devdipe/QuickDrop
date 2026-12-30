from __future__ import annotations

import json
import sys
import threading
from dataclasses import asdict, dataclass
from pathlib import Path

from .logger import app_data_dir, log

_lock = threading.RLock()


def default_download_dir() -> str:
    downloads = Path.home() / "Downloads" / "QuickDrop"
    try:
        downloads.mkdir(parents=True, exist_ok=True)
    except Exception:
        return str(Path.home() / "Downloads")
    return str(downloads)


@dataclass
class AppConfig:
    save_dir: str = ""
    show_widget: bool = True
    widget_x: int = -1
    widget_y: int = -1
    collapsed: bool = False
    docked_right: bool = True
    hotkey: str = "Ctrl+Shift+D"
    max_youtube_height: int = 1080
    autostart: bool = False

    def effective_save_dir(self) -> Path:
        candidate = Path(self.save_dir) if self.save_dir else Path(default_download_dir())
        try:
            candidate.mkdir(parents=True, exist_ok=True)
            return candidate
        except Exception:
            fallback = Path(default_download_dir())
            fallback.mkdir(parents=True, exist_ok=True)
            return fallback


def config_path() -> Path:
    return app_data_dir() / "config.json"


def load_config() -> AppConfig:
    with _lock:
        path = config_path()
        if not path.exists():
            cfg = AppConfig(save_dir=default_download_dir())
            save_config(cfg)
            return cfg
        try:
            raw = json.loads(path.read_text(encoding="utf-8"))
            known = {k: raw[k] for k in AppConfig.__dataclass_fields__ if k in raw}
            cfg = AppConfig(**known)
            if not cfg.save_dir:
                cfg.save_dir = default_download_dir()
            return cfg
        except Exception as exc:
            log("CFG", f"load_failed err={type(exc).__name__}")
            return AppConfig(save_dir=default_download_dir())


def save_config(cfg: AppConfig) -> None:
    with _lock:
        try:
            path = config_path()
            tmp = path.with_suffix(".tmp")
            tmp.write_text(json.dumps(asdict(cfg), ensure_ascii=False, indent=2), encoding="utf-8")
            tmp.replace(path)
        except Exception as exc:
            log("CFG", f"save_failed err={type(exc).__name__}")


def _run_key_path() -> str:
    return r"Software\Microsoft\Windows\CurrentVersion\Run"


def _executable_command() -> str:
    if getattr(sys, "frozen", False):
        return f'"{sys.executable}"'
    main_py = Path(__file__).resolve().parent.parent / "main.py"
    return f'"{sys.executable}" "{main_py}"'


def is_autostart_enabled() -> bool:
    if sys.platform != "win32":
        return False
    try:
        import winreg

        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, _run_key_path(), 0, winreg.KEY_READ) as key:
            winreg.QueryValueEx(key, "QuickDrop")
            return True
    except Exception:
        return False


def set_autostart(enabled: bool) -> bool:
    if sys.platform != "win32":
        return False
    try:
        import winreg

        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, _run_key_path(), 0, winreg.KEY_SET_VALUE) as key:
            if enabled:
                winreg.SetValueEx(key, "QuickDrop", 0, winreg.REG_SZ, _executable_command())
            else:
                try:
                    winreg.DeleteValue(key, "QuickDrop")
                except FileNotFoundError:
                    pass
        log("CFG", f"autostart={enabled}")
        return True
    except Exception as exc:
        log("CFG", f"autostart_err={type(exc).__name__}")
        return False
