"""Generate TapSwoop app-icon concepts as SVG (108dp Android canvas).

Geometry notes (centre 54,54; adaptive safe circle radius 33):
- A Ripple Swoop: tap dot + incomplete ring, gap centred north-east.
- B Focus: viewfinder brackets + tap dot.
- C Swoop Spiral: one stroke spiralling wide -> tap dot.
- D T Monogram: swooping T bar + stem + tap dot.

Run with the user Python that has Pillow (only stdlib is used here):
  python make-concepts.py
Then render each SVG in Chrome headless (see board render commands).
"""
import math
from pathlib import Path

OUT = Path(__file__).parent
INK = "#0F172A"
WHITE = "#FFFFFF"
ACCENT = "#2F6BFF"
C = 54.0


def polar(r: float, clock_deg: float) -> tuple[float, float]:
    """Clock angle: 0 = 12 o'clock, increasing clockwise (screen coords)."""
    t = math.radians(clock_deg)
    return (C + r * math.sin(t), C - r * math.cos(t))


def fmt(p: tuple[float, float]) -> str:
    return f"{p[0]:.2f} {p[1]:.2f}"


def svg_wrap(body: str, bg: str = INK) -> str:
    return (
        '<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 108 108" '
        'width="108" height="108">'
        f'<rect width="108" height="108" fill="{bg}"/>'
        f"{body}</svg>"
    )


def stroke_attrs(color: str, width: float) -> str:
    return (
        f'fill="none" stroke="{color}" stroke-width="{width}" '
        'stroke-linecap="round" stroke-linejoin="round"'
    )


def dot(r: float, color: str = ACCENT, cx: float = C, cy: float = C) -> str:
    return f'<circle cx="{cx}" cy="{cy}" r="{r}" fill="{color}"/>'


# --- A: Ripple Swoop -------------------------------------------------------
def concept_a() -> str:
    r, w = 24.5, 9.0
    start = polar(r, 74)   # north-east, right side of the gap
    end = polar(r, 16)     # north, left side of the gap
    arc = (
        f'<path d="M {fmt(start)} A {r} {r} 0 1 1 {fmt(end)}" '
        f'{stroke_attrs(WHITE, w)}/>'
    )
    return svg_wrap(arc + dot(10.0))


# --- B: Focus brackets + tap ----------------------------------------------
def concept_b() -> str:
    h, arm, w = 19.0, 13.0, 8.0
    corners = [(C - h, C - h), (C + h, C - h), (C - h, C + h), (C + h, C + h)]
    paths = []
    for (x, y) in corners:
        sx = 1 if x < C else -1
        sy = 1 if y < C else -1
        # two arms from the corner point, pointing toward centre along edges
        d = f"M {x + sx * arm:.2f} {y:.2f} L {x:.2f} {y:.2f} L {x:.2f} {y + sy * arm:.2f}"
        paths.append(f'<path d="{d}" {stroke_attrs(WHITE, w)}/>')
    return svg_wrap("".join(paths) + dot(9.0))


# --- C: Swoop spiral --------------------------------------------------------
def concept_c() -> str:
    turns, steps = 1.5, 72
    r0, r1, w = 27.0, 5.0, 9.0
    start_clock = -45.0  # north-west, the wide frame
    pts = []
    for i in range(steps + 1):
        t = i / steps
        r = r0 + (r1 - r0) * t
        clock = start_clock + turns * 360.0 * t
        pts.append(polar(r, clock))
    d = "M " + " L ".join(fmt(p) for p in pts)
    spiral = f'<path d="{d}" {stroke_attrs(WHITE, w)}/>'
    return svg_wrap(spiral + dot(10.5))


# --- D: Swooping T monogram -------------------------------------------------
def concept_d() -> str:
    bar = (
        '<path d="M 31.00 36.00 Q 54.00 49.00 77.00 36.00" '
        f'{stroke_attrs(WHITE, 9.0)}/>'
    )
    stem = (
        '<rect x="49.50" y="36.00" width="9.00" height="30.00" rx="4.50" '
        f'fill="{WHITE}"/>'
    )
    return svg_wrap(bar + stem + dot(7.5, cy=77.0))


CONCEPTS = {
    "a-ripple-swoop": concept_a,
    "b-focus-tap": concept_b,
    "c-swoop-spiral": concept_c,
    "d-t-monogram": concept_d,
}

for name, fn in CONCEPTS.items():
    (OUT / f"{name}.svg").write_text(fn(), encoding="utf-8")
    print("wrote", name)

# Board: each concept at 320px, then real sizes 48 / 32 / 24, squircle-masked.
cards = []
for name, fn in CONCEPTS.items():
    inner = fn().replace('width="108" height="108"', 'width="100%" height="100%"')
    card = f"""
    <div class="card">
      <div class="big squircle">{inner}</div>
      <div class="label">{name}</div>
      <div class="sizes">
        <div class="s48 squircle">{inner}</div>
        <div class="s32 squircle">{inner}</div>
        <div class="s24 squircle">{inner}</div>
        <div class="s48 circle">{inner}</div>
      </div>
    </div>"""
    cards.append(card)

board = f"""<!doctype html>
<meta charset="utf-8">
<style>
  body {{ margin: 0; background: #17181c; color: #e8e9ec;
         font-family: Segoe UI, system-ui, sans-serif; padding: 36px; }}
  h1 {{ font-size: 22px; font-weight: 600; margin: 0 0 4px; }}
  p.sub {{ margin: 0 0 28px; color: #9aa0ab; font-size: 13px; }}
  .grid {{ display: flex; gap: 40px; flex-wrap: wrap; }}
  .card {{ display: flex; flex-direction: column; align-items: center; gap: 14px; }}
  .squircle {{ border-radius: 22.5%; overflow: hidden; }}
  .circle {{ border-radius: 50%; overflow: hidden; }}
  .big {{ width: 320px; height: 320px; }}
  .sizes {{ display: flex; gap: 12px; align-items: center; }}
  .s48 {{ width: 48px; height: 48px; }}
  .s32 {{ width: 32px; height: 32px; }}
  .s24 {{ width: 24px; height: 24px; }}
  .label {{ font-size: 14px; color: #c9ccd4; letter-spacing: .02em; }}
</style>
<h1>TapSwoop icon concepts — 108dp canvas, ink {INK} / white / accent {ACCENT}</h1>
<p class="sub">Last in each row: 48dp in a circle mask (the tightest Android viewport).</p>
<div class="grid">{''.join(cards)}</div>
"""
(OUT / "board.html").write_text(board, encoding="utf-8")
print("wrote board.html")
