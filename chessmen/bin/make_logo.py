"""Temporary chess.men text logo for the lila fork.

Writes over the Lichess logo files (same file names, so no code paths change):
public/logo/*, public/favicon.ico, public/apple-touch-icon.png.
Font: Noto Sans (Apache 2.0), shipped with lila in public/font.
Usage: python chessmen/bin/make_logo.py .   (needs: pip install pillow fonttools brotli)
"""
import io
import sys
from pathlib import Path

from fontTools.pens.svgPathPen import SVGPathPen
from fontTools.pens.transformPen import TransformPen
from fontTools.ttLib import TTFont
from fontTools.varLib.instancer import instantiateVariableFont
from PIL import Image, ImageDraw, ImageFont

LILA = Path(sys.argv[1])
OUT = LILA / "public" / "logo"
GREEN = "#2f7d32"
DARK = "#161512"

# Bold static instance of Noto Sans
font = TTFont(LILA / "public" / "font" / "noto-sans-latin.woff2")
font = instantiateVariableFont(font, {"wght": 700})
font.flavor = None
ttf_bytes = io.BytesIO()
font.save(ttf_bytes)
glyphs = font.getGlyphSet()
cmap = font.getBestCmap()
upm = font["head"].unitsPerEm
ascent = font["hhea"].ascent


def text_path(text: str, size: float, x0: float, baseline: float, tracking: float = 0.0):
    """SVG path data for text, scaled to font size `size`, starting at (x0, baseline)."""
    scale = size / upm
    pen = SVGPathPen(glyphs)
    x = 0.0
    for ch in text:
        name = cmap[ord(ch)]
        # font units -> svg: flip y, scale, move to position
        tpen = TransformPen(pen, (scale, 0, 0, -scale, x0 + x * scale, baseline))
        glyphs[name].draw(tpen)
        x += glyphs[name].width + tracking * upm
    return pen.getCommands(), x * scale


def text_width(text: str, size: float, tracking: float = 0.0) -> float:
    return sum(glyphs[cmap[ord(c)]].width + tracking * upm for c in text) * size / upm


# ---------- square icon: "c.m" ----------
ICON_TEXT = "c.m"
ICON_TRACK = -0.04


def icon_svg(bg: str | None, fg: str, radius: int = 22) -> str:
    size = 100
    fs = 50
    w = text_width(ICON_TEXT, fs, ICON_TRACK)
    x0 = (size - w) / 2
    # x-height of lowercase letters ~0.536 em in Noto Sans: center them vertically
    baseline = size / 2 + fs * 0.536 / 2
    d, _ = text_path(ICON_TEXT, fs, x0, baseline, ICON_TRACK)
    rect = f'<rect width="100" height="100" rx="{radius}" fill="{bg}"/>' if bg else ""
    return (
        '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 100 100">'
        f'{rect}<path fill="{fg}" d="{d}"/></svg>\n'
    )


def icon_png(px: int, bg: str | None, fg: str, radius_ratio: float = 0.22) -> Image.Image:
    scale = 4  # draw big, shrink for smooth edges
    big = px * scale
    img = Image.new("RGBA", (big, big), (0, 0, 0, 0))
    draw = ImageDraw.Draw(img)
    if bg:
        draw.rounded_rectangle((0, 0, big - 1, big - 1), radius=int(big * radius_ratio), fill=bg)
    fs = int(big * 0.50)
    pil_font = ImageFont.truetype(io.BytesIO(ttf_bytes.getvalue()), fs)
    # draw letters one by one to apply the same tracking as the SVG
    w = text_width(ICON_TEXT, fs, ICON_TRACK)
    x = (big - w) / 2
    baseline = big / 2 + fs * 0.536 / 2
    for ch in ICON_TEXT:
        draw.text((x, baseline), ch, font=pil_font, fill=fg, anchor="ls")
        x += text_width(ch, fs, ICON_TRACK)
    return img.resize((px, px), Image.LANCZOS)


# ---------- wordmark tile: icon + "chess.men" ----------
def tile_png(w: int, h: int) -> Image.Image:
    img = Image.new("RGBA", (w, h), DARK)
    icon = icon_png(int(h * 0.42), GREEN, "white")
    img.alpha_composite(icon, ((w - icon.width) // 2, int(h * 0.14)))
    draw = ImageDraw.Draw(img)
    fs = int(h * 0.17)
    pil_font = ImageFont.truetype(io.BytesIO(ttf_bytes.getvalue()), fs)
    draw.text((w / 2, h * 0.80), "chess.men", font=pil_font, fill="white", anchor="ms")
    return img


def save_png(img: Image.Image, path: Path):
    img.save(path, optimize=True)
    print("wrote", path.relative_to(LILA))


def save_text(text: str, path: Path):
    path.write_text(text, encoding="utf-8", newline="\n")
    print("wrote", path.relative_to(LILA))


# SVGs
save_text(icon_svg(GREEN, "white"), OUT / "lichess-favicon.svg")
save_text(icon_svg("white", GREEN), OUT / "lichess-favicon-invert.svg")
save_text(icon_svg(None, "black"), OUT / "lichess.svg")  # mono: mask-icon, zen toggle, structured data
save_text(icon_svg(None, "white"), OUT / "lichess-white.svg")

# PNG favicons and app icons
for px in (32, 64, 128, 192, 256, 512, 1024):
    save_png(icon_png(px, GREEN, "white"), OUT / f"lichess-favicon-{px}.png")
save_png(icon_png(32, "white", GREEN), OUT / "lichess-favicon-32-invert.png")
save_png(icon_png(128, None, "black"), OUT / "lichess-mono-128.png")
save_png(tile_png(460, 340), OUT / "lichess-tile-wide.png")
save_png(icon_png(180, GREEN, "white", 0.0), LILA / "public" / "apple-touch-icon.png")

ico = icon_png(256, GREEN, "white")
ico.save(LILA / "public" / "favicon.ico", sizes=[(16, 16), (32, 32), (48, 48)])
print("wrote public/favicon.ico")
