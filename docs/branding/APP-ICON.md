# TapSwoop app logo — The Swoop Orbit

![The Swoop Orbit brand board](tapswoop-icon-preview.png)

**Status:** shipped for the Android launcher icon, the Google Play listing
icon, the web favicon, and the in-app TapSwoop mark. The launcher icon is the
supplied logo image exactly: the Ink mark centred on a white square. Inside
the app the mark is used with its background removed and follows the theme —
ink in light mode, white in dark mode. The earlier *Swoop Frame* study in
[`docs/design-exploration/icon/`](../design-exploration/icon/README.md) is kept
as an alternative exploration; it is not wired into the app.

## The idea

TapSwoop records a screen, notices where you tap, and **swoops the camera in**
on that point. The logo compresses that sentence into one monochrome gesture:

| Element | Form | Meaning |
|---|---|---|
| **Tap dot** | A solid circle at the centre | Where the finger lands — the focus the zoom follows. |
| **Ripple arcs** | Two concentric open arcs with flat radial ends, opening toward the lower right | The tap's wake spreading from the contact point. |
| **Swoop orbit** | A tilted orbital band that wraps the ripples, swells into a soft bulb at the bottom right, and tapers to open tips at the top and left | Auto-zoom and motion — the camera sweeping around the action. |

## Palette

| Token | Hex | Use |
|---|---|---|
| **White** | `#FFFFFF` | Launcher ground — the supplied logo's own ground; in-app surfaces stay the app theme's. |
| **Ink** | `#101828` | The mark on white (launcher foreground, Play icon, brand masters). |
| **Night** | `#0D111C` | Dark brand surfaces; the reverse (white) mark sits on it in-app via the theme's ink token. |

Contrast (WCAG 2.x relative luminance): Ink on White **17.75:1** (AAA),
White on Night **18.85:1** (AAA). There are no accent brand colours — the
logo is strictly reverse/monochrome. In-app, the mark is a `currentColor`
alpha mask, so it tracks Cut Room's `--cut-ink` (near-black in light mode,
near-white in dark mode) on every surface.

## Geometry

Source artwork: the supplied 2000 × 2000 logo (dark mark on white). The mark
occupies x 376–1636, y 393–1608 (1260 × 1215 px, 63.0% of the square width).
It was traced at a 630 px working width into smooth cubic Bézier paths and
validated against the source alpha: **IoU 0.9964**, mean boundary deviation
0.06 px, 95th-percentile 1 px (630-wide frame). The tap dot is an exact fitted
circle; the orbit and ripple arcs are traced Béziers (the swoosh alone is 144
cubic segments).

Measured on the 630-wide base frame (shared centre ≈ (309.8, 305.3)):

| Part | Measurement |
|---|---|
| Tap dot | Circle centre (309.76, 305.34), radius 77.65 |
| Inner ripple | Centreline radius ≈ 141.6, stroke ≈ 43, flat radial ends |
| Outer ripple | Centreline radius ≈ 226.9, stroke ≈ 43, flat radial ends |
| Swoop orbit | Closed tapered silhouette, base bounds x 3.05–626.90, y 2.86–604.12 |

On the Android 108 dp adaptive canvas the whole mark is scaled so its
farthest point is exactly **33.00 dp** from centre (inside the 66 dp safe
circle): mark bounds x 27.75–80.25, y 28.70–79.30 (**52.50 × 50.60 dp**), tap
dot centre (53.56, 54.16) radius 6.53 dp. For standalone icons the same mark
fills **63.2%** of the square width (647 px of 1024), matching the supplied
image's framing. Legacy launcher PNGs use a rounded-square mask (corner
radius 58/192 ≈ 30.2%) or a full circle on the white ground with transparent
corners.

## Files

| Asset | Role |
|---|---|
| [`play-store-icon-512.png`](play-store-icon-512.png) | Google Play listing icon — 512 × 512, 32-bit RGBA PNG, sRGB, full square (full-bleed white), no rounded corners or shadow baked in. Rendered from the supplied logo image itself. |
| [`tapswoop-app-icon-1024.png`](tapswoop-app-icon-1024.png) | 1024 × 1024 RGBA master raster, likewise rendered from the supplied image. |
| [`source/tapswoop-app-icon.svg`](source/tapswoop-app-icon.svg) | Canonical 1024 × 1024 vector master (white ground, Ink mark at 63.2% framing). |
| [`source/tapswoop-mark.svg`](source/tapswoop-mark.svg) | Ink mark on transparent (1024 framing) for compositing on light grounds. |
| [`source/tapswoop-mark-reverse.svg`](source/tapswoop-mark-reverse.svg) | White reverse mark on transparent for dark grounds. |
| [`source/ic_launcher_foreground.svg`](source/ic_launcher_foreground.svg) | 108 dp adaptive foreground layer (Ink mark inside the 33 dp safe circle). |
| [`source/ic_launcher_background.svg`](source/ic_launcher_background.svg) | 108 dp background layer preview (solid White). |
| [`source/ic_launcher_monochrome.svg`](source/ic_launcher_monochrome.svg) | 108 dp single-colour mask for Android 13+ themed icons and UI glyph use. |
| [`tapswoop-icon-preview.png`](tapswoop-icon-preview.png) | 1800 × 1136 brand board: anatomy, masks, scale, palette, contrast. |

### Android resources

| Resource | Role |
|---|---|
| `android/app/src/main/res/drawable/ic_launcher_foreground.xml` | VectorDrawable of the 108 dp foreground (same cubic path data as the source SVG). |
| `android/app/src/main/res/drawable/ic_launcher_monochrome.xml` | VectorDrawable monochrome layer (identical silhouette, white alpha). |
| `android/app/src/main/res/mipmap-anydpi-v26/ic_launcher.xml` + `ic_launcher_round.xml` | Adaptive icon wiring: white background colour, Ink foreground and `<monochrome>`. |
| `android/app/src/main/res/values/ic_launcher_colors.xml` | `ic_launcher_background = #FFFFFF`. |
| `android/app/src/main/res/mipmap-{m,h,xh,xxh,xxxh}dpi/ic_launcher{,_round}.png` | Legacy fallback PNGs at 48 / 72 / 96 / 144 / 192 px (rounded-square and circle masks, transparent corners). |
| `android/app/src/main/AndroidManifest.xml` | `android:icon="@mipmap/ic_launcher"` and `android:roundIcon="@mipmap/ic_launcher_round"`. |

### In-app mark

`recordly-upstream/public/app-icons/recordly-mark.svg` is the same mark with
its background removed: a tightly framed white alpha mask (background-free)
consumed by `RecordlyMark` through CSS `mask-image`, so it paints in
`currentColor` — Cut Room's ink token (near-black in light mode, near-white
in dark mode). It is also masked by the `index.html` boot loader and
`EditorLoadingSkeleton`. The web favicon
`recordly-upstream/public/app-icons/recordly-32.png` is the 32 px white-ground
rounded-square icon. The renderer patch (`patches/recordly-android.patch`)
carries these upstream changes. After editing the upstream files, rebuild the
renderer (`node scripts/build-renderer.mjs`) and regenerate the patch with the
commands in [`patches/README.md`](../../patches/README.md).

## Maintenance notes

- **Single source of truth:** the supplied logo image. The canonical geometry
  is the cubic Bézier silhouette shared by `source/ic_launcher_foreground.svg`,
  both Android VectorDrawables, `source/tapswoop-app-icon.svg`, and the
  tightened `recordly-mark.svg`. Adaptive layers are scaled on the 108 unit
  grid so the farthest point is exactly 33 dp from centre; standalone icons
  use the 63.2% square window.
- **Themed icons:** `ic_launcher_monochrome.xml` carries the whole mark as one
  white silhouette; Android tints it with the wallpaper colour. Keep the tap
  dot and the ripple/orbit gaps open — they are the only contrast the mark has
  after tinting.
- **Do not** add a rounded-corner clip, drop shadow, inner border or gradient
  to the adaptive layers: the launcher owns masking and shadows. The Play
  Store PNG must likewise stay a full square (Google Play applies its own
  ~30% corner radius).
- **If the artwork changes:** re-trace it, re-render `play-store-icon-512.png`
  and `tapswoop-app-icon-1024.png` from the new image, regenerate the brand
  board, the five legacy mipmap pairs, and mirror the path data into the
  VectorDrawables and `recordly-mark.svg`; then rebuild the renderer and APK.

## References used during design

- Supplied artwork: the TapSwoop Swoop Orbit logo (2000 × 2000, Ink on White) and the reverse/monochrome board.
- Android Developers — [Adaptive icons](https://developer.android.com/develop/ui/views/launch/icon_design_adaptive) (108 dp layers, 72 dp viewport, 66 dp safe circle, `<monochrome>`).
- Android Developers — [Google Play icon design specifications](https://developer.android.com/distribute/google-play/resources/icon-design-specifications) (512 × 512, 32-bit PNG, sRGB, full square).
