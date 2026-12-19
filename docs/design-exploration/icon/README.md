# TapSwoop app icon — Swoop Frame (earlier exploration)

> **Not the shipped mark.** Production now uses **The Swoop Orbit**
> ([`docs/branding/APP-ICON.md`](../../branding/APP-ICON.md)) for the Android
> launcher icon and the in-app mark. This folder is kept as the earlier
> **Swoop Frame** concept study; the "production copies" notes below describe
> that draft, not the current resources.

The launcher icon and in-app mark, replacing the upstream Recordly scalloped
flower (which said nothing about tapping, zooming, or recording, and turned
to mush at home-screen size). The Android app previously declared no
`android:icon` at all, so the launcher showed the platform default.

## The mark: "Swoop Frame"

![TapSwoop icon 512](tapswoop-icon-512.png)

Four focus brackets — the camera frame — rotated **10° clockwise** around a
solid blue dot. The tilt is the signature: the frame is caught mid-swoop,
closing in on the tap. Read it in one glance:

- **Brackets** = screen capture / camera framing a subject (record).
- **Clockwise tilt** = the camera swooping in (auto-zoom motion). The plain
  axis-aligned version tested as a generic camera-focus icon; 18° lost the
  frame entirely. 10° is the smallest tilt that reads as motion.
- **Blue dot** = the tap point, and the record point. `#2F6BFF` is a
  brightened form of the documented tap-pulse blue `#2563EB` so the dot
  holds up on the ink ground; on light backgrounds use `#2563EB` itself.

Rejected on the boards (`board.png`, `board2.png`, `board3.png`): a tap
ripple ring (reads as the letter C / a loading spinner), a swoop spiral
(reads as `@`), and a swooping-T monogram (reads as handlebars). Each was
drawn at the real 108dp canvas and judged at 48/32/24dp and in a circle
mask, not just at showcase size.

## Geometry (108dp adaptive canvas, safe circle r = 33dp)

- Bracket corners at half-size 19dp from centre, arms 13.5dp, stroke 8.5dp,
  round caps and joins; the whole bracket set rotated 10° clockwise.
  Corner peaks stay inside the r = 33dp safe circle, so no Android mask
  (circle, squircle, teardrop) clips the mark.
- Tap dot: radius 10dp at centre. It clears the nearest bracket stroke by
  ~6dp, so it stays a separate shape in the monochrome themed layer.
- Colours: ground `#0F172A` (ink navy), brackets `#FFFFFF`, dot `#2F6BFF`.
  Flat only — no gradients (the old mark's gradient vanished at small
  sizes and in themed icons).

## Files

| File | Role |
|---|---|
| `tapswoop-icon-1024.svg` / `.png`, `tapswoop-icon-512.png` | Master full-bleed artwork; the 512 is the Google Play listing icon |
| `tapswoop-foreground.svg` | Transparent-background mark (adaptive-icon foreground source) |
| `tapswoop-mark-monochrome.svg` | Single-colour silhouette (themed icon + in-app mask) |
| `make-concepts.py`, `make-round2.py`, `make-final.py` | Concept generators (stdlib only) |
| `render1024.html`, `render-pngs.py` | PNG rendering (Chrome headless + Pillow) |
| `board*.png` | Concept boards at real sizes |

Production copies: `android/app/src/main/res/drawable/ic_launcher_foreground.xml`
and `ic_launcher_monochrome.xml` (VectorDrawables), `mipmap-anydpi-v26/ic_launcher{,_round}.xml`
(adaptive icons with monochrome layers), `values/ic_launcher_colors.xml`,
legacy `mipmap-{m,h,xh,xxh,xxxh}dpi` PNGs, and `android:icon` /
`android:roundIcon` in `AndroidManifest.xml`. The in-app mask mark is
`recordly-upstream/public/app-icons/recordly-mark.svg`, exported into
`patches/recordly-android.patch` — regenerate PNGs after any geometry
change with the steps in `render-pngs.py`.
