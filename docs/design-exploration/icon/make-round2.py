"""Round 2: swirling focus brackets (B variants) + refined A + colourways."""
import math
from pathlib import Path

OUT = Path(__file__).parent
INK = "#0F172A"
BLUE = "#2563EB"
LIGHT = "#F2F4F8"
WHITE = "#FFFFFF"
ACCENT = "#2F6BFF"
C = 54.0


def polar(r: float, clock_deg: float) -> tuple[float, float]:
    t = math.radians(clock_deg)
    return (C + r * math.sin(t), C - r * math.cos(t))


def rot(p: tuple[float, float], deg: float) -> tuple[float, float]:
    """Rotate around centre; positive deg = clockwise on screen (y down)."""
    t = math.radians(deg)
    x, y = p[0] - C, p[1] - C
    return (C + x * math.cos(t) - y * math.sin(t),
            C + x * math.sin(t) + y * math.cos(t))


def fmt(p: tuple[float, float]) -> str:
    return f"{p[0]:.2f} {p[1]:.2f}"


def svg(body: str, bg: str) -> str:
    return (f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 108 108" '
            f'width="108" height="108"><rect width="108" height="108" '
            f'fill="{bg}"/>{body}</svg>')


def strokes(color: str, w: float) -> str:
    return (f'fill="none" stroke="{color}" stroke-width="{w}" '
            'stroke-linecap="round" stroke-linejoin="round"')


def dot(r: float, color: str) -> str:
    return f'<circle cx="54" cy="54" r="{r}" fill="{color}"/>'


def focus(swirl_deg: float, mark: str, dot_color: str, bg: str,
          h: float = 19.5, arm: float = 13.5, w: float = 8.5, dr: float = 9.5) -> str:
    paths = []
    for (x, y) in [(C - h, C - h), (C + h, C - h), (C - h, C + h), (C + h, C + h)]:
        sx = 1 if x < C else -1
        sy = 1 if y < C else -1
        pts = [rot(p, swirl_deg) for p in
               [(x + sx * arm, y), (x, y), (x, y + sy * arm)]]
        d = "M " + " L ".join(fmt(p) for p in pts)
        paths.append(f'<path d="{d}" {strokes(mark, w)}/>')
    return svg("".join(paths) + dot(dr, dot_color), bg)


def ripple(bg: str, mark: str, dot_color: str) -> str:
    r, w = 24.0, 10.5
    start, end = polar(r, 62), polar(r, 22)
    arc = (f'<path d="M {fmt(start)} A {r} {r} 0 1 1 {fmt(end)}" '
           f'{strokes(mark, w)}/>')
    return svg(arc + dot(10.0, dot_color), bg)


CONCEPTS = {
    "b1-focus-plain": focus(0, WHITE, ACCENT, INK),
    "b2-focus-swirl10": focus(10, WHITE, ACCENT, INK),
    "b3-focus-swirl18": focus(18, WHITE, ACCENT, INK),
    "a2-ripple-refined": ripple(INK, WHITE, ACCENT),
    "b2-on-blue": focus(10, WHITE, WHITE, BLUE),
    "b2-on-blue-inkdot": focus(10, WHITE, INK, BLUE),
    "b2-on-light": focus(10, INK, ACCENT, LIGHT),
}

for name, body in CONCEPTS.items():
    (OUT / f"{name}.svg").write_text(body, encoding="utf-8")
    print("wrote", name)

cards = []
for name, body in CONCEPTS.items():
    inner = body.replace('width="108" height="108"', 'width="100%" height="100%"')
    cards.append(f"""
    <div class="card">
      <div class="big squircle">{inner}</div>
      <div class="label">{name}</div>
      <div class="sizes">
        <div class="s48 squircle">{inner}</div>
        <div class="s32 squircle">{inner}</div>
        <div class="s24 squircle">{inner}</div>
        <div class="s48 circle">{inner}</div>
      </div>
    </div>""")

board = f"""<!doctype html>
<meta charset="utf-8">
<style>
  body {{ margin: 0; background: #17181c; color: #e8e9ec;
         font-family: Segoe UI, system-ui, sans-serif; padding: 36px; }}
  h1 {{ font-size: 22px; font-weight: 600; margin: 0 0 4px; }}
  p.sub {{ margin: 0 0 28px; color: #9aa0ab; font-size: 13px; }}
  .grid {{ display: flex; gap: 40px; flex-wrap: wrap; max-width: 1480px; }}
  .card {{ display: flex; flex-direction: column; align-items: center; gap: 14px; }}
  .squircle {{ border-radius: 22.5%; overflow: hidden; }}
  .circle {{ border-radius: 50%; overflow: hidden; }}
  .big {{ width: 300px; height: 300px; }}
  .sizes {{ display: flex; gap: 12px; align-items: center; }}
  .s48 {{ width: 48px; height: 48px; }}
  .s32 {{ width: 32px; height: 32px; }}
  .s24 {{ width: 24px; height: 24px; }}
  .label {{ font-size: 14px; color: #c9ccd4; }}
</style>
<h1>TapSwoop icon round 2 — swirling focus brackets</h1>
<p class="sub">b2/b3 rotate the whole bracket set clockwise (the swoop-in). Last in each row: 48dp circle mask.</p>
<div class="grid">{''.join(cards)}</div>
"""
(OUT / "board2.html").write_text(board, encoding="utf-8")
print("wrote board2.html")
