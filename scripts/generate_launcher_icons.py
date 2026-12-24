"""Generate adaptive and legacy Android launcher icons from a supplied image."""
import argparse
from pathlib import Path
from PIL import Image, ImageDraw

BG_COLOR = (5, 11, 20, 255)  # #050B14

ADAPTIVE_DENSITIES = {
    "mdpi": 108,
    "hdpi": 162,
    "xhdpi": 216,
    "xxhdpi": 324,
    "xxxhdpi": 432,
}

LEGACY_DENSITIES = {
    "mdpi": 48,
    "hdpi": 72,
    "xhdpi": 96,
    "xxhdpi": 144,
    "xxxhdpi": 192,
}

ANYDPI_XML = """<?xml version="1.0" encoding="utf-8"?>
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@mipmap/ic_launcher_background" />
    <foreground android:drawable="@mipmap/ic_launcher_foreground" />
</adaptive-icon>
"""


def build_square_foreground(src_path: Path) -> Image.Image:
    im = Image.open(src_path).convert("RGBA")
    bbox = im.getbbox()
    if bbox is None:
        raise ValueError(f"Image has no non-transparent pixels: {src_path}")
    cropped = im.crop(bbox)
    side = max(cropped.width, cropped.height)
    square = Image.new("RGBA", (side, side), (0, 0, 0, 0))
    square.paste(cropped, ((side - cropped.width) // 2, (side - cropped.height) // 2), cropped)
    return square


def render_adaptive_foreground(square_art: Image.Image, canvas_px: int, safe_ratio: float = 0.66) -> Image.Image:
    canvas = Image.new("RGBA", (canvas_px, canvas_px), (0, 0, 0, 0))
    target_px = max(1, int(round(canvas_px * safe_ratio)))
    resized = square_art.resize((target_px, target_px), Image.Resampling.LANCZOS)
    offset = (canvas_px - target_px) // 2
    canvas.paste(resized, (offset, offset), resized)
    return canvas


def render_legacy_icon(square_art: Image.Image, size_px: int, round_mask: bool) -> Image.Image:
    base = Image.new("RGBA", (size_px, size_px), BG_COLOR)
    # 78% scale inside legacy icon gives balanced outer dark margin
    art_px = max(1, int(round(size_px * 0.78)))
    resized = square_art.resize((art_px, art_px), Image.Resampling.LANCZOS)
    offset = (size_px - art_px) // 2
    base.paste(resized, (offset, offset), resized)

    mask = Image.new("L", (size_px, size_px), 0)
    draw = ImageDraw.Draw(mask)
    if round_mask:
        draw.ellipse((0, 0, size_px - 1, size_px - 1), fill=255)
    else:
        radius = max(4, int(round(size_px * 0.22)))
        draw.rounded_rectangle((0, 0, size_px - 1, size_px - 1), radius=radius, fill=255)

    out = Image.new("RGBA", (size_px, size_px), (0, 0, 0, 0))
    out.paste(base, (0, 0), mask)
    return out


def write_module_icons(res_dir: Path, square_art: Image.Image) -> None:
    anydpi_dir = res_dir / "mipmap-anydpi-v26"
    anydpi_dir.mkdir(parents=True, exist_ok=True)
    (anydpi_dir / "ic_launcher.xml").write_text(ANYDPI_XML, encoding="utf-8")
    (anydpi_dir / "ic_launcher_round.xml").write_text(ANYDPI_XML, encoding="utf-8")

    for density, adaptive_px in ADAPTIVE_DENSITIES.items():
        legacy_px = LEGACY_DENSITIES[density]
        density_dir = res_dir / f"mipmap-{density}"
        density_dir.mkdir(parents=True, exist_ok=True)

        fg = render_adaptive_foreground(square_art, adaptive_px, safe_ratio=0.66)
        fg.save(density_dir / "ic_launcher_foreground.png", format="PNG")

        bg = Image.new("RGBA", (adaptive_px, adaptive_px), BG_COLOR)
        bg.save(density_dir / "ic_launcher_background.png", format="PNG")

        render_legacy_icon(square_art, legacy_px, round_mask=False).save(
            density_dir / "ic_launcher.png", format="PNG"
        )
        render_legacy_icon(square_art, legacy_px, round_mask=True).save(
            density_dir / "ic_launcher_round.png", format="PNG"
        )


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", required=True, type=Path, help="Input launcher artwork image")
    parser.add_argument(
        "--project-root",
        type=Path,
        default=Path(__file__).resolve().parent.parent,
        help="Repository root (defaults to the parent of scripts/)",
    )
    args = parser.parse_args()

    source_icon = args.source.expanduser().resolve()
    project_root = args.project_root.expanduser().resolve()
    if not source_icon.is_file():
        parser.error(f"source image does not exist or is not a file: {source_icon}")
    for module in ("app", "remote"):
        module_res = project_root / module / "src" / "main" / "res"
        if not module_res.is_dir():
            parser.error(f"Android resource directory not found: {module_res}")

    square_art = build_square_foreground(source_icon)
    for module in ("app", "remote"):
        res_dir = project_root / module / "src" / "main" / "res"
        write_module_icons(res_dir, square_art)
        print(f"Generated adaptive + legacy launcher icons in {res_dir}")


if __name__ == "__main__":
    main()
