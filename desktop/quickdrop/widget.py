from __future__ import annotations

import tkinter as tk
from typing import Callable

from .config import AppConfig, save_config

CHROMA_BG = "#010203"
SURFACE_BG = "#202027"
SURFACE_HOVER = "#2C2C36"
BORDER_COLOR = "#52525F"
TEXT_PRIMARY = "#F4F4F5"
TEXT_MUTED = "#A1A1AA"
ACCENT_RING = "#E4E4E7"
RING_TRACK = "#3A3A46"
OK_COLOR = "#86EFAC"
ERR_COLOR = "#FCA5A5"

BUBBLE_SIZE = 50
TAB_W = 22
TAB_H = 56
PANEL_W = 128
GAP = 6
EDGE_SNAP = 28


class FloatingWidget:
    """Minimal frameless always-on-top dark obsidian bubble + edge-collapse arrow tab."""

    def __init__(
        self,
        root: tk.Tk,
        config: AppConfig,
        on_paste: Callable[[], None],
        on_pick_folder: Callable[[], None],
        on_open_folder: Callable[[], None],
        on_hide: Callable[[], None],
        on_copy_logs: Callable[[], None],
        on_quit: Callable[[], None],
    ) -> None:
        self.root = root
        self.config = config
        self.on_paste = on_paste
        self.on_pick_folder = on_pick_folder
        self.on_open_folder = on_open_folder
        self.on_hide = on_hide
        self.on_copy_logs = on_copy_logs
        self.on_quit = on_quit

        self.mode = "collapsed" if config.collapsed else "bubble"
        self.docked_right = config.docked_right
        self.progress_visible = False
        self.progress_pct = -1
        self.progress_text = ""
        self._is_error = False

        self.win = tk.Toplevel(root)
        self.win.overrideredirect(True)
        self.win.attributes("-topmost", True)
        self.win.configure(bg=CHROMA_BG)
        try:
            self.win.wm_attributes("-transparentcolor", CHROMA_BG)
        except tk.TclError:
            # Non-Windows fallback for local testing
            pass

        self.canvas = tk.Canvas(self.win, bg=CHROMA_BG, highlightthickness=0, bd=0, cursor="hand2")
        self.canvas.pack(fill="both", expand=True)

        self.menu = tk.Menu(self.win, tearoff=0, bg="#18181F", fg=TEXT_PRIMARY, activebackground="#2E2E3A", activeforeground="#FFFFFF")
        self.menu.add_command(label=f"Вставить и скачать ({config.hotkey})", command=self.on_paste)
        self.menu.add_separator()
        self.menu.add_command(label="Выбрать папку сохранения…", command=self.on_pick_folder)
        self.menu.add_command(label="Открыть папку загрузок", command=self.on_open_folder)
        self.menu.add_command(label="Скопировать логи", command=self.on_copy_logs)
        self.menu.add_separator()
        self.menu.add_command(label="Скрыть виджет в трей", command=self.on_hide)
        self.menu.add_command(label="Выход", command=self.on_quit)

        self._drag_start_rx = 0
        self._drag_start_ry = 0
        self._drag_start_wx = 0
        self._drag_start_wy = 0
        self._moved = False
        self._hit_boxes: list[tuple[int, int, int, int, Callable[[], None]]] = []

        sw = self.win.winfo_screenwidth()
        sh = self.win.winfo_screenheight()
        self.anchor_x = config.widget_x if config.widget_x >= 0 else max(0, sw - BUBBLE_SIZE - 16)
        self.anchor_y = config.widget_y if config.widget_y >= 0 else max(40, sh // 3)
        self._clamp_anchor()

        self.canvas.bind("<ButtonPress-1>", self._on_press)
        self.canvas.bind("<B1-Motion>", self._on_drag)
        self.canvas.bind("<ButtonRelease-1>", self._on_release)
        self.canvas.bind("<Button-3>", self._on_right_click)

        if config.show_widget:
            self._render()
            self.win.deiconify()
        else:
            self.win.withdraw()

    def show(self) -> None:
        self.config.show_widget = True
        save_config(self.config)
        self._clamp_anchor()
        self._render()
        self.win.deiconify()
        self.win.lift()
        self.win.attributes("-topmost", True)

    def hide(self) -> None:
        self.config.show_widget = False
        save_config(self.config)
        self.win.withdraw()

    def toggle(self) -> None:
        if self.win.state() == "withdrawn":
            self.show()
        else:
            self.hide()

    def set_progress(self, text: str, percent: int, visible: bool, is_error: bool = False) -> None:
        self.progress_visible = visible
        self.progress_text = text
        self.progress_pct = percent
        self._is_error = is_error
        if self.win.state() != "withdrawn":
            self._render()

    def _clamp_anchor(self) -> None:
        sw = max(200, self.win.winfo_screenwidth())
        sh = max(200, self.win.winfo_screenheight())
        self.anchor_x = max(0, min(self.anchor_x, sw - BUBBLE_SIZE))
        h = TAB_H if self.mode == "collapsed" else BUBBLE_SIZE
        self.anchor_y = max(24, min(self.anchor_y, sh - h - 56))

    def _persist(self) -> None:
        self.config.widget_x = int(self.anchor_x)
        self.config.widget_y = int(self.anchor_y)
        self.config.collapsed = self.mode == "collapsed"
        self.config.docked_right = self.docked_right
        save_config(self.config)

    def _draw_rounded_rect(self, x1: int, y1: int, x2: int, y2: int, r: int, **kwargs) -> None:
        pts = [
            x1 + r, y1,
            x2 - r, y1,
            x2, y1,
            x2, y1 + r,
            x2, y2 - r,
            x2, y2,
            x2 - r, y2,
            x1 + r, y2,
            x1, y2,
            x1, y2 - r,
            x1, y1 + r,
            x1, y1,
        ]
        self.canvas.create_polygon(pts, smooth=True, **kwargs)

    def _draw_bubble(self, ox: int, oy: int) -> None:
        s = BUBBLE_SIZE
        self.canvas.create_oval(
            ox + 2, oy + 2, ox + s - 2, oy + s - 2,
            fill=SURFACE_BG, outline=BORDER_COLOR, width=1.5,
        )
        if self.progress_visible:
            ring_color = ERR_COLOR if self._is_error else (OK_COLOR if self.progress_pct >= 100 else ACCENT_RING)
            self.canvas.create_oval(
                ox + 4, oy + 4, ox + s - 4, oy + s - 4,
                outline=RING_TRACK, width=2.5,
            )
            extent = -300 if self.progress_pct < 0 else -max(8, int(360 * min(100, self.progress_pct) / 100))
            self.canvas.create_arc(
                ox + 4, oy + 4, ox + s - 4, oy + s - 4,
                start=90, extent=extent, style="arc", outline=ring_color, width=2.8,
            )

        # Minimal download drop arrow icon
        cx = ox + s / 2
        self.canvas.create_line(cx, oy + 14, cx, oy + 30, fill=TEXT_PRIMARY, width=2.5, capstyle="round")
        self.canvas.create_line(cx - 7, oy + 24, cx, oy + 31, fill=TEXT_PRIMARY, width=2.5, capstyle="round")
        self.canvas.create_line(cx + 7, oy + 24, cx, oy + 31, fill=TEXT_PRIMARY, width=2.5, capstyle="round")
        self.canvas.create_line(cx - 8, oy + 35, cx + 8, oy + 35, fill=TEXT_PRIMARY, width=2.5, capstyle="round")

        if self.progress_visible and self.progress_text:
            bw = max(36, len(self.progress_text) * 7 + 12)
            bx1 = cx - bw / 2
            by1 = oy + s + 3
            self._draw_rounded_rect(int(bx1), int(by1), int(bx1 + bw), int(by1 + 17), 7, fill="#16161C", outline="#383846", width=1)
            self.canvas.create_text(cx, by1 + 8.5, text=self.progress_text, fill=TEXT_PRIMARY, font=("Segoe UI", 8, "bold"))

    def _draw_panel(self, ox: int, oy: int) -> None:
        h = 44
        py = oy + (BUBBLE_SIZE - h) // 2
        self._draw_rounded_rect(ox + 1, py, ox + PANEL_W - 1, py + h, 14, fill="#18181F", outline="#3E3E4D", width=1.2)

        # Three clean icon slots: Paste | Folder | Hide
        slot_w = PANEL_W // 3
        # Paste button
        cx1, cy = ox + slot_w * 0.5, py + h / 2
        self.canvas.create_text(cx1, cy - 1, text="⬇", fill=TEXT_PRIMARY, font=("Segoe UI Symbol", 13, "bold"))
        self._hit_boxes.append((ox, py, ox + slot_w, py + h, self._action_paste))

        # Folder button
        cx2 = ox + slot_w * 1.5
        self.canvas.create_line(ox + slot_w, py + 10, ox + slot_w, py + h - 10, fill="#2F2F3B", width=1)
        self.canvas.create_text(cx2, cy - 1, text="📁", fill=TEXT_PRIMARY, font=("Segoe UI Emoji", 11))
        self._hit_boxes.append((ox + slot_w, py, ox + slot_w * 2, py + h, self._action_folder))

        # Hide button
        cx3 = ox + slot_w * 2.5
        self.canvas.create_line(ox + slot_w * 2, py + 10, ox + slot_w * 2, py + h - 10, fill="#2F2F3B", width=1)
        self.canvas.create_text(cx3, cy - 1, text="—", fill=TEXT_MUTED, font=("Segoe UI", 11, "bold"))
        self._hit_boxes.append((ox + slot_w * 2, py, ox + PANEL_W, py + h, self.on_hide))

    def _render(self) -> None:
        self.canvas.delete("all")
        self._hit_boxes.clear()
        self._clamp_anchor()
        sw = self.win.winfo_screenwidth()

        badge_h = 22 if (self.progress_visible and self.mode != "collapsed") else 0

        if self.mode == "collapsed":
            badge_w = (max(36, len(self.progress_text) * 7 + 12) + 6) if (self.progress_visible and self.progress_text) else 0
            total_w = TAB_W + badge_w
            total_h = TAB_H
            wx = (sw - total_w) if self.docked_right else 0
            wy = self.anchor_y
            self.win.geometry(f"{total_w}x{total_h}+{wx}+{wy}")

            tx = badge_w if self.docked_right else 0
            # Sleek edge pill tab
            r_x1 = tx + 1 if self.docked_right else tx - 6
            r_x2 = tx + TAB_W + 6 if self.docked_right else tx + TAB_W - 1
            self._draw_rounded_rect(r_x1, 2, r_x2, TAB_H - 2, 10, fill="#1E1E26", outline="#4E4E5E", width=1.2)
            chev = "‹" if self.docked_right else "›"
            self.canvas.create_text(tx + TAB_W / 2, TAB_H / 2 - 2, text=chev, fill=TEXT_PRIMARY, font=("Segoe UI", 16))

            if badge_w > 0:
                bx1 = 2 if self.docked_right else TAB_W + 4
                bw = badge_w - 6
                by1 = (TAB_H - 18) // 2
                self._draw_rounded_rect(bx1, by1, bx1 + bw, by1 + 18, 7, fill="#16161C", outline="#383846", width=1)
                self.canvas.create_text(bx1 + bw / 2, by1 + 9, text=self.progress_text, fill=TEXT_PRIMARY, font=("Segoe UI", 8, "bold"))
            return

        if self.mode == "bubble":
            total_w = BUBBLE_SIZE
            total_h = BUBBLE_SIZE + badge_h
            self.win.geometry(f"{total_w}x{total_h}+{self.anchor_x}+{self.anchor_y}")
            self._draw_bubble(0, 0)
            return

        # Expanded panel mode
        open_left = (self.anchor_x + BUBBLE_SIZE / 2) >= sw / 2
        total_w = PANEL_W + GAP + BUBBLE_SIZE
        total_h = BUBBLE_SIZE + badge_h
        if open_left:
            wx = max(0, self.anchor_x - PANEL_W - GAP)
            self.win.geometry(f"{total_w}x{total_h}+{wx}+{self.anchor_y}")
            self._draw_panel(0, 0)
            self._draw_bubble(PANEL_W + GAP, 0)
        else:
            wx = min(self.anchor_x, max(0, sw - total_w))
            self.win.geometry(f"{total_w}x{total_h}+{wx}+{self.anchor_y}")
            self._draw_bubble(0, 0)
            self._draw_panel(BUBBLE_SIZE + GAP, 0)

    def _action_paste(self) -> None:
        self.mode = "bubble"
        self._persist()
        self._render()
        self.on_paste()

    def _action_folder(self) -> None:
        self.mode = "bubble"
        self._persist()
        self._render()
        self.on_pick_folder()

    def _on_press(self, event: tk.Event) -> None:
        self._drag_start_rx = event.x_root
        self._drag_start_ry = event.y_root
        self._drag_start_wx = self.anchor_x
        self._drag_start_wy = self.anchor_y
        self._moved = False

    def _on_drag(self, event: tk.Event) -> None:
        dx = event.x_root - self._drag_start_rx
        dy = event.y_root - self._drag_start_ry
        if not self._moved and (abs(dx) > 6 or abs(dy) > 6):
            self._moved = True
            if self.mode == "panel":
                self.mode = "bubble"
                self._render()
        if not self._moved:
            return

        if self.mode == "collapsed":
            pulled = (dx < -28) if self.docked_right else (dx > 28)
            if pulled:
                self.mode = "bubble"
                self.anchor_x = event.x_root - BUBBLE_SIZE // 2
                self.anchor_y = event.y_root - BUBBLE_SIZE // 2
            else:
                self.anchor_y = self._drag_start_wy + dy
        else:
            self.anchor_x = self._drag_start_wx + dx
            self.anchor_y = self._drag_start_wy + dy
        self._render()

    def _on_release(self, event: tk.Event) -> None:
        sw = self.win.winfo_screenwidth()
        if not self._moved:
            if self.mode == "panel":
                for x1, y1, x2, y2, cb in self._hit_boxes:
                    if x1 <= event.x <= x2 and y1 <= event.y <= y2:
                        cb()
                        return
                self.mode = "bubble"
            elif self.mode == "bubble":
                self.mode = "panel"
            else:
                self.anchor_x = (sw - BUBBLE_SIZE - 14) if self.docked_right else 14
                self.mode = "bubble"
            self._persist()
            self._render()
            return

        # Snap to edge as compact arrow tab when dragged near screen border
        if self.mode != "collapsed":
            if self.anchor_x <= EDGE_SNAP:
                self.docked_right = False
                self.mode = "collapsed"
            elif self.anchor_x + BUBBLE_SIZE >= sw - EDGE_SNAP:
                self.docked_right = True
                self.mode = "collapsed"
        self._persist()
        self._render()

    def _on_right_click(self, event: tk.Event) -> None:
        try:
            self.menu.tk_popup(event.x_root, event.y_root)
        finally:
            self.menu.grab_release()
