from __future__ import annotations

import sys
import threading
from typing import Callable

from .logger import log

# Win32 constants
MOD_ALT = 0x0001
MOD_CONTROL = 0x0002
MOD_SHIFT = 0x0004
MOD_WIN = 0x0008
MOD_NOREPEAT = 0x4000
WM_HOTKEY = 0x0312
WM_QUIT = 0x0012
HOTKEY_ID = 1


class GlobalHotkeyListener:
    """Zero-hook, zero-admin Windows global hotkey via RegisterHotKey (Ctrl+Shift+D)."""

    def __init__(self, on_trigger: Callable[[], None], vk_code: int = ord("D"), modifiers: int = MOD_CONTROL | MOD_SHIFT):
        self._on_trigger = on_trigger
        self._vk_code = vk_code
        self._modifiers = modifiers
        self._thread: threading.Thread | None = None
        self._thread_id: int = 0
        self._stop_event = threading.Event()

    def start(self) -> None:
        if sys.platform != "win32":
            log("HOTKEY", "skipped_non_windows")
            return
        if self._thread and self._thread.is_alive():
            return
        self._stop_event.clear()
        self._thread = threading.Thread(target=self._loop, daemon=True, name="QuickDropHotkey")
        self._thread.start()

    def stop(self) -> None:
        self._stop_event.set()
        if sys.platform == "win32" and self._thread_id:
            try:
                import ctypes

                ctypes.windll.user32.PostThreadMessageW(self._thread_id, WM_QUIT, 0, 0)
            except Exception:
                pass

    def _loop(self) -> None:
        import ctypes
        from ctypes import wintypes

        user32 = ctypes.windll.user32
        kernel32 = ctypes.windll.kernel32
        self._thread_id = kernel32.GetCurrentThreadId()

        ok = user32.RegisterHotKey(None, HOTKEY_ID, self._modifiers | MOD_NOREPEAT, self._vk_code)
        if not ok:
            # Retry without MOD_NOREPEAT for older environments
            ok = user32.RegisterHotKey(None, HOTKEY_ID, self._modifiers, self._vk_code)
        log("HOTKEY", f"register_ctrl_shift_d ok={bool(ok)}")
        if not ok:
            return

        msg = wintypes.MSG()
        try:
            while not self._stop_event.is_set():
                res = user32.GetMessageW(ctypes.byref(msg), None, 0, 0)
                if res <= 0:
                    break
                if msg.message == WM_HOTKEY and msg.wParam == HOTKEY_ID:
                    try:
                        self._on_trigger()
                    except Exception as exc:
                        log("HOTKEY", f"callback_err={type(exc).__name__}")
        finally:
            user32.UnregisterHotKey(None, HOTKEY_ID)
