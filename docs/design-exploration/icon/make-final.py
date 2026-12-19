"""Final tuning: swirl 8/10/12 deg at safe h=19, dot 9 vs 10. Picks specced winner."""
import math
from pathlib import Path

OUT = Path(__file__).parent
INK = "#0F172A"
WHITE = "#FFFFFF"
ACCENT = "#2F6BFF"
C = 54.0


def rot(p, deg):
    t = math.radians(deg)
    x, y = p[0] - C, p[1] - C
    return (C + x * math.cos(t) - y * math.sin(t),
            C + x * math.sin(t) + y * math.cos(t))


def fmt(p):
    return f"{p[0]:.2f} {p[1]:.2f}"


def mark(swirl: float, dr: float, color: str = WHITE, dot_color: str = ACCENT) -> str:
    h, arm, w = 19.0, 13.5, 8.5
    paths = []
    for (x, y) in [(C - h, C - h), (C + h, C - h), (C - h, C + h), (C + h, C + h)]:
        sx = 1 if x < C else -1
        sy = 1 if y < C else -1
        pts = [rot(p, swirl) for p in [(x + sx * arm, y), (x, y), (x, y + sy * arm)]]
        d = "M " + " L ".join(fmt(p) for p in pts)
        paths.append(
            f'<path d="{d}" fill="none" stroke="{color}" stroke-width="{w}" '
            'stroke-linecap="round" stroke-linejoin="round"/>')
    paths.append(f'<circle cx="54" cy="54" r="{dr}" fill="{dot_color}"/>')
    return "".join(paths)


def svg(body: str, bg: str = INK) -> str:
    return (f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 108 108" '
            f'width="108" height="108"><rect width="108" height="108" '
            f'fill="{bg}"/>{body}</svg>')


VARIANTS = {
    "s8-d10": mark(8, 10.0),
    "s10-d9": mark(10, 9.0),
    "s10-d10": mark(10, 10.0),
    "s12-d10": mark(12, 10.0),
}
for name, body in VARIANTS.items():
    (OUT / f"final-{name}.svg").write_text(svg(body), encoding="utf-8")

# Monochrome silhouette of the chosen geometry (all one colour, transparent bg),
# used for the themed icon layer and the in-app mask mark.
mono = mark(10, 10.0, color=WHITE, dot_color=WHITE)
(OUT / "tapswoop-mark-monochrome.svg").write_text(
    f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 108 108" '
    f'width="108" height="108">{mono}</svg>', encoding="utf-8")
# Master: full-bleed ink background + coloured mark.
(OUT / "tapswoop-icon-1024.svg").write_text(svg(mark(10, 10.0)), encoding="utf-8")
# Foreground-only master (transparent), for adaptive-icon source reference.
(OUT / "tapswoop-foreground.svg").write_text(
    f'<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 108 108" '
    f'width="108" height="108">{mark(10, 10.0)}</svg>', encoding="utf-8")

cards = []
for name, body in VARIANTS.items():
    full = svg(body).replace('width="108" height="108"', 'width="100%" height="100%"')
    cards.append(f"""
    <div class="card"><div class="big squircle">{full}</div>
      <div class="label">{name}</div>
      <div class="sizes"><div class="s48 squircle">{full}</div>
      <div class="s32 squircle">{full}</div>
      <div class="s48 circle">{full}</div></div></div>""")

board = f"""<!doctype html><meta charset="utf-8">
<style>
  body {{ margin:0; background:#17181c; color:#e8e9ec; font-family:Segoe UI,system-ui,sans-serif; padding:36px; }}
  h1 {{ font-size:22px; margin:0 0 4px; }} p.sub {{ margin:0 0 28px; color:#9aa0ab; font-size:13px; }}
  .grid {{ display:flex; gap:40px; flex-wrap:wrap; }}
  .card {{ display:flex; flex-direction:column; align-items:center; gap:14px; }}
  .squircle {{ border-radius:22.5%; overflow:hidden; }} .circle {{ border-radius:50%; overflow:hidden; }}
  .big {{ width:300px; height:300px; }} .sizes {{ display:flex; gap:12px; align-items:center; }}
  .s48 {{ width:48px; height:48px; }} .s32 {{ width:32px; height:32px; }}
  .label {{ font-size:14px; color:#c9ccd4; }}
</style>
<h1>Final tuning — h=19 (safe), ink {INK}</h1>
<p class="sub">Chosen: s10-d10 unless the small sizes say otherwise.</p>
<div class="grid">{''.join(cards)}</div>
"""
(OUT / "board3.html").write_text(board, encoding="utf-8")
print("done")
