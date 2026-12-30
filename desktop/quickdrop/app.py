from __future__ import annotations

import os
import queue
import subprocess
import sys
import threading
import tkinter as tk
from pathlib import Path
from tkinter import filedialog, messagebox
import webbrowser

import pystray

from . import APP_NAME, APP_VERSION
from .config import AppConfig, is_autostart_enabled, load_config, save_config, set_autostart
from .downloader import download_url, extract_first_url
from .hotkeys import GlobalHotkeyListener
from .icons import create_app_icon
from .logger import clear_logs, log, read_report, sanitize_url
from .updater import check_latest_windows_release
from .widget import FloatingWidget

MUTEX_HANDLE = None


def _acquire_single_instance() -> bool:
    global MUTEX_HANDLE
    if sys.platform != "win32":
        return True
    try:
        import ctypes

        kernel32 = ctypes.windll.kernel32
        MUTEX_HANDLE = kernel32.CreateMutexW(None, False, "Local\\QuickDropDesktopMutex")
        ERROR_ALREADY_EXISTS = 183
        if kernel32.GetLastError() == ERROR_ALREADY_EXISTS:
            return False
    except Exception:
        pass
    return True


def _enable_dpi_awareness() -> None:
    if sys.platform != "win32":
        return
    try:
        import ctypes

        ctypes.windll.shcore.SetProcessDpiAwareness(1)
    except Exception:
        try:
            import ctypes

            ctypes.windll.user32.SetProcessDPIAware()
        except Exception:
            pass


class QuickDropApp:
    def __init__(self) -> None:
        _enable_dpi_awareness()
        self.config: AppConfig = load_config()
        self.root = tk.Tk()
        self.root.withdraw()
        self.root.title(f"{APP_NAME} v{APP_VERSION}")

        self.task_queue: queue.Queue[str | None] = queue.Queue()
        self._pending_count = 0
        self._batch_total = 0
        self._batch_done = 0
        self._batch_failed = 0
        self._count_lock = threading.Lock()
        self._stopping = False
        self._latest_release_url: str | None = None
        self._hide_after_id: str | None = None

        self.widget = FloatingWidget(
            root=self.root,
            config=self.config,
            on_paste=self.paste_and_download,
            on_pick_folder=self.pick_folder,
            on_open_folder=self.open_folder,
            on_hide=lambda: self.widget.hide(),
            on_copy_logs=self.copy_logs,
            on_quit=self.quit_app,
        )

        self.tray_icon = pystray.Icon(
            "QuickDrop",
            create_app_icon(64),
            f"{APP_NAME} v{APP_VERSION} ({self.config.hotkey})",
            menu=self._build_tray_menu(),
        )

        self.hotkey = GlobalHotkeyListener(on_trigger=lambda: self.root.after(0, self.paste_and_download))
        self.worker = threading.Thread(target=self._queue_worker, daemon=True, name="QuickDropWorker")

    def _build_tray_menu(self) -> pystray.Menu:
        return pystray.Menu(
            pystray.MenuItem(f"Вставить и скачать ({self.config.hotkey})", lambda _i, _m: self.root.after(0, self.paste_and_download), default=True),
            pystray.MenuItem(
                "Показывать мини-виджет",
                lambda _i, _m: self.root.after(0, self.widget.toggle),
                checked=lambda _item: self.config.show_widget,
            ),
            pystray.Menu.SEPARATOR,
            pystray.MenuItem("Выбрать папку сохранения…", lambda _i, _m: self.root.after(0, self.pick_folder)),
            pystray.MenuItem("Открыть папку загрузок", lambda _i, _m: self.root.after(0, self.open_folder)),
            pystray.Menu.SEPARATOR,
            pystray.MenuItem(
                "Автозапуск с Windows",
                lambda _i, _m: self.root.after(0, self.toggle_autostart),
                checked=lambda _item: is_autostart_enabled(),
            ),
            pystray.MenuItem("Скопировать логи", lambda _i, _m: self.root.after(0, self.copy_logs)),
            pystray.MenuItem("Очистить логи", lambda _i, _m: clear_logs()),
            pystray.MenuItem("Проверить обновления", lambda _i, _m: self.root.after(0, lambda: self.check_updates(silent=False))),
            pystray.Menu.SEPARATOR,
            pystray.MenuItem("Выход", lambda _i, _m: self.root.after(0, self.quit_app)),
        )

    def _notify(self, title: str, message: str) -> None:
        try:
            self.tray_icon.notify(message, title)
        except Exception:
            pass

    def _set_tooltip(self, text: str) -> None:
        try:
            self.tray_icon.title = text[:127]
        except Exception:
            pass

    def _read_clipboard(self) -> str:
        try:
            return str(self.root.clipboard_get() or "").strip()
        except Exception:
            return ""

    def paste_and_download(self) -> None:
        raw = self._read_clipboard()
        url = extract_first_url(raw)
        if not url:
            log("CLIP", f"no_url len={len(raw)}")
            self._notify(APP_NAME, "В буфере обмена нет ссылки")
            return

        log("CLIP", f"url_ok {sanitize_url(url)}")
        with self._count_lock:
            self._pending_count += 1
            self._batch_total += 1
            pending = self._pending_count

        self.task_queue.put(url)
        if self._hide_after_id:
            try:
                self.root.after_cancel(self._hide_after_id)
            except Exception:
                pass
            self._hide_after_id = None

        if pending > 1:
            self._notify(APP_NAME, f"Добавлено в очередь (#{pending})")
        else:
            self.widget.set_progress("…", -1, visible=True)
            self._set_tooltip(f"{APP_NAME} · В очереди…")

    def _queue_worker(self) -> None:
        while not self._stopping:
            url = self.task_queue.get()
            if url is None:
                break

            with self._count_lock:
                remaining_after = max(0, self._pending_count - 1)

            def on_progress(pct: int, status: str) -> None:
                with self._count_lock:
                    rem = max(0, self._pending_count - 1)
                pct_str = "…" if pct < 0 else f"{pct}%"
                badge = f"{pct_str}·{rem}" if rem > 0 else pct_str
                tip_suffix = f" · очередь: {rem}" if rem > 0 else ""
                tip = f"{APP_NAME} · {pct_str} · {status}{tip_suffix}"
                self.root.after(0, lambda b=badge, p=pct, t=tip: (self.widget.set_progress(b, p, True), self._set_tooltip(t)))

            on_progress(-1, "Поиск медиа…")
            save_dir = self.config.effective_save_dir()
            res = download_url(
                url,
                save_dir=save_dir,
                max_youtube_height=self.config.max_youtube_height,
                on_progress=on_progress,
            )

            with self._count_lock:
                self._pending_count = max(0, self._pending_count - 1)
                left = self._pending_count
                if res.ok:
                    self._batch_done += 1
                else:
                    self._batch_failed += 1
                total = self._batch_total
                done = self._batch_done
                failed = self._batch_failed
                if left == 0:
                    self._batch_total = 0
                    self._batch_done = 0
                    self._batch_failed = 0

            if res.ok:
                q_suffix = f" ({res.quality_label})" if res.quality_label else ""
                msg = f"Сохранено: {res.first_file}{q_suffix}" if res.count == 1 else f"Сохранено файлов: {res.count}{q_suffix}"
            else:
                msg = res.error or "Ошибка скачивания"

            if left == 0:
                summary = (
                    f"Очередь завершена: {done}/{total}" + (f" (ошибок: {failed})" if failed else "")
                    if total > 1
                    else msg
                )
                all_failed = failed == total and total > 0
                self.root.after(0, lambda s=summary, af=all_failed: self._finish_batch(s, af))
            else:
                self._notify(APP_NAME, msg)

    def _finish_batch(self, summary: str, all_failed: bool) -> None:
        self._set_tooltip(f"{APP_NAME} v{APP_VERSION} ({self.config.hotkey})")
        self._notify(APP_NAME, summary)
        self.widget.set_progress("!" if all_failed else "100%", 0 if all_failed else 100, visible=True, is_error=all_failed)
        self._hide_after_id = self.root.after(1800, self._hide_progress_if_idle)

    def _hide_progress_if_idle(self) -> None:
        with self._count_lock:
            idle = self._pending_count == 0
        if idle:
            self.widget.set_progress("", 0, visible=False)

    def pick_folder(self) -> None:
        initial = str(self.config.effective_save_dir())
        chosen = filedialog.askdirectory(initialdir=initial, title="QuickDrop — папка для сохранения")
        if chosen:
            self.config.save_dir = chosen
            save_config(self.config)
            log("CFG", f"save_dir_changed={Path(chosen).name}")
            self._notify(APP_NAME, f"Папка сохранения: {Path(chosen).name}")

    def open_folder(self) -> None:
        target = self.config.effective_save_dir()
        try:
            if sys.platform == "win32":
                os.startfile(str(target))  # type: ignore[attr-defined]
            elif sys.platform == "darwin":
                subprocess.Popen(["open", str(target)])
            else:
                subprocess.Popen(["xdg-open", str(target)])
        except Exception as exc:
            log("ERR", f"open_folder={type(exc).__name__}")

    def toggle_autostart(self) -> None:
        target = not is_autostart_enabled()
        ok = set_autostart(target)
        if ok:
            self.config.autostart = target
            save_config(self.config)
            self._notify(APP_NAME, "Автозапуск включён" if target else "Автозапуск выключен")
        else:
            self._notify(APP_NAME, "Не удалось изменить автозапуск")

    def copy_logs(self) -> None:
        try:
            report = read_report(APP_VERSION)
            self.root.clipboard_clear()
            self.root.clipboard_append(report)
            self.root.update()
            self._notify(APP_NAME, "Безопасные логи скопированы в буфер")
        except Exception:
            self._notify(APP_NAME, "Не удалось скопировать логи")

    def check_updates(self, silent: bool = True) -> None:
        def run() -> None:
            rel = check_latest_windows_release()
            if rel:
                self._latest_release_url = rel.html_url
                self._notify(APP_NAME, f"Доступно обновление для Windows: {rel.tag}")
                if not silent:
                    self.root.after(0, lambda: self._prompt_update(rel.tag, rel.html_url))
            elif not silent:
                self._notify(APP_NAME, f"Установлена последняя версия (v{APP_VERSION})")

        threading.Thread(target=run, daemon=True, name="QuickDropUpdate").start()

    def _prompt_update(self, tag: str, url: str) -> None:
        if messagebox.askyesno(APP_NAME, f"Доступна новая версия {tag}.\nОткрыть страницу загрузки?"):
            webbrowser.open(url)

    def quit_app(self) -> None:
        if self._stopping:
            return
        self._stopping = True
        log("SVC", "quit")
        self.hotkey.stop()
        self.task_queue.put(None)
        try:
            self.tray_icon.stop()
        except Exception:
            pass
        try:
            self.root.quit()
            self.root.destroy()
        except Exception:
            pass

    def run(self) -> None:
        log("SVC", f"QuickDrop Desktop v{APP_VERSION} started")
        self.worker.start()
        self.hotkey.start()
        threading.Thread(target=self.tray_icon.run, daemon=True, name="QuickDropTray").start()
        self.root.after(6000, lambda: self.check_updates(silent=True))
        self.root.mainloop()


def main() -> None:
    if not _acquire_single_instance():
        return
    app = QuickDropApp()
    app.run()
