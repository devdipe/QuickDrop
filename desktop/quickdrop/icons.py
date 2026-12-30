from __future__ import annotations

from pathlib import Path
from PIL import Image, ImageDraw


def create_app_icon(size: int = 256) -> Image.Image:
    """Minimal dark graphite rounded circle with crisp download drop arrow."""
    img = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    draw = ImageDraw.Draw(img)

    pad = int(size * 0.06)
    border_w = max(2, int(size * 0.035))
    draw.ellipse(
        [pad, pad, size - pad, size - pad],
        fill=(32, 32, 38, 255),
        outline=(113, 113, 122, 255),
        width=border_w,
    )

    cx = size / 2
    stroke = max(3, int(size * 0.085))
    color = (244, 244, 245, 255)

    # Vertical shaft
    y_top = size * 0.27
    y_tip = size * 0.62
    draw.line([(cx, y_top), (cx, y_tip)], fill=color, width=stroke)
    # Arrow head
    wing = size * 0.17
    y_wing = size * 0.48
    draw.line([(cx - wing, y_wing), (cx, y_tip)], fill=color, width=stroke)
    draw.line([(cx + wing, y_wing), (cx, y_tip)], fill=color, width=stroke)
    # Rounded tip cap
    r = stroke / 2
    draw.ellipse([cx - r, y_tip - r, cx + r, y_tip + r], fill=color)
    draw.ellipse([cx - r, y_top - r, cx + r, y_top + r], fill=color)

    # Tray bar
    bar_y = size * 0.72
    bar_half = size * 0.22
    draw.line([(cx - bar_half, bar_y), (cx + bar_half, bar_y)], fill=color, width=stroke)
    draw.ellipse([cx - bar_half - r, bar_y - r, cx - bar_half + r, bar_y + r], fill=color)
    draw.ellipse([cx + bar_half - r, bar_y - r, cx + bar_half + r, bar_y + r], fill=color)
    return img


def save_ico(target_path: str | Path) -> Path:
    path = Path(target_path)
    path.parent.mkdir(parents=True, exist_ok=True)
    icon = create_app_icon(256)
    icon.save(path, format="ICO", sizes=[(16, 16), (32, 32), (48, 48), (64, 64), (128, 128), (256, 256)])
    return path
