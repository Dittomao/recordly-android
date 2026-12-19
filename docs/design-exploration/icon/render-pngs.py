"""Render the master TapSwoop icon (1024) and derive density PNGs + Play 512.

Reads master-1024.png (Chrome headless screenshot of tapswoop-icon-1024.svg
at 1024px, see README.md), writes:
- tapswoop-icon-512.png            (Google Play listing icon)
- android mipmap densities        (mdpi..xxxhdpi, square + circle-masked round)
Run with the user Python that has Pillow:
  & "C:\\Users\\neeru\\AppData\\Local\\Python\\bin\\python.exe" render-pngs.py
"""
from pathlib import Path
from PIL import Image, ImageDraw

HERE = Path(__file__).parent
ROOT = HERE.parents[2]
RES = ROOT / "android" / "app" / "src" / "main" / "res"

master = Image.open(HERE / "master-1024.png").convert("RGBA")
assert master.size == (1024, 1024), master.size

master.save(HERE / "tapswoop-icon-1024.png")
master.resize((512, 512), Image.LANCZOS).save(HERE / "tapswoop-icon-512.png")

DENSITIES = {
    "mdpi": 48,
    "hdpi": 72,
    "xhdpi": 96,
    "xxhdpi": 144,
    "xxxhdpi": 192,
}
for name, px in DENSITIES.items():
    folder = RES / f"mipmap-{name}"
    folder.mkdir(parents=True, exist_ok=True)
    img = master.resize((px, px), Image.LANCZOS)
    img.save(folder / "ic_launcher.png")
    circ = Image.new("L", (px, px), 0)
    ImageDraw.Draw(circ).ellipse((0, 0, px - 1, px - 1), fill=255)
    rnd = img.copy()
    rnd.putalpha(circ)
    rnd.save(folder / "ic_launcher_round.png")
    print(name, px, "ok")
print("wrote Play 512 + densities")
