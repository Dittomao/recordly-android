# Renderer patches

The Android build runs the upstream Recordly renderer from
`recordly-upstream/`, which is an independent checkout pinned at:

- version `2.0.0-beta.1`
- commit `20e9490fb3b1739cb777fa1dd56c43021114521b` (2026-11-15)

`recordly-android.patch` contains every renderer change this port needs:

- Android Cut Room: local library, record/import buttons, full-width preview,
  labeled timeline, and bottom editing panels that replace the timeline without
  obscuring the preview; Look opens on frame controls with wallpapers in their
  own tab, and the frame settings use Bencho's MIT-licensed Wake slider in one
  column; touch scrubbing, full-stage crop, and Android Back handling for
  editor overlays; desktop keeps the upstream layout
- Sileo 0.1.6 recorder surface (MIT, pinned, vendored in
  `src/components/launch/sileo`): a separate `recorder.html` entry, the real
  SVG goo filter and spring, and one top-anchored boot-pill entrance that hands
  off to Sileo at identical geometry. The native window starts at the top and
  arrives compact; there is no bottom-to-top travel. Tap the pill to expand;
  20 s of inactivity folds it back. Home and the setup share
  `src/components/ui/CutRoomRecordButton.tsx`; Home starts the overlay on the
  press but never expands it. Android hosts the transparent window in
  `SileoOverlay.kt`; the setup gives way to the in-take HUD. Its Halogen
  dots use synchronized opacity keyframes at the 30 fps reference cadence,
  the clock updates on second boundaries, and setup status polling stops
  while the timer is shown.
- TapSwoop first-run tour with optional sign-in, deferred permission setup,
  live state, theme and reduced-motion support, and replay from Settings
- Touch timeline zoom, full-take navigation, merge and temporary markers,
  fixed inspector delete actions, manual focus gestures, Android motion
  controls, selectable MP4 resolution, frame rate and encoding, export stop
  confirmation, cancellation reset and retryable saves
- Camera preview preference and native sync, scrollable recorder options above
  the action row, and webcam drag, resize and pinch previews
- Android-only app display name, without changing desktop releases
- TapSwoop app mark (`public/app-icons/recordly-mark.svg`, favicon
  `public/app-icons/recordly-32.png`): the monochrome Swoop Orbit silhouette
  (tap dot, two ripple arcs and an orbital swoosh) replaces the upstream
  scalloped mark, matching the Android launcher icon (Ink on White). In-app
  the mark's background is removed and it follows the theme via
  `currentColor` (ink in light mode, white in dark mode)
  (see `docs/branding/APP-ICON.md`)
- Live Tap focus connection state in Home, the floating recorder, onboarding
  and Settings (reports `enabled`/`connected`, with one-tap Fix/Turn on)
- touch auto-zoom scheduling, consistent 1.5× framing, 2000 ms / 250 ms
  lead timing matched to the Windows reference, and fitted spring timing shared
  by playback and export; separate nearby-in-time taps on distinct targets
  when they fit, ease through contact and blend overlapping pan tails on
  quick turns between compact visits, draw independent touch echoes
  across continuous splits and use the empty Android Zoom lane for scrubbing
- Android sparse-frame export timing, held-texture reuse, live source dimensions
  for quick exports, microphone delay relative to video, local AAC passthrough
  across continuous splits and offline audio mixing with measured encoder delay
- Android-only Vite transform for Pixi 8.14: allocate stencil storage before
  attaching it so filtered screen layers remain visible on Intel emulators
- touch settings surface (no taskbar/updates/shortcuts/account on Android)
- no paid-tier Upgrade entry points anywhere (export menu and its caption
  gate, dashboard/editor headers, account plan card)
- support/feedback address is the maintainer's Gmail in the feedback
  dialog text (all locales), Contact links, and the Android mailto allowlist
- Android fresh launches land on Home: native passes
  `startupView=home` (recording handoffs pass `editor`), Kotlin's
  `getEditorStartupView` defers to the URL, and the initial-source
  loader opens the dashboard over the hydrated project on Android only
- every Android feedback attaches a redacted whole-session bug report
  (`tapswoop-bug-report-*.json` v2: deduped session warn/error/milestone
  ring since app start, persistent export diagnostics, native
  device/telemetry/capture section, GPU/heap, editor snapshot via the
  session-snapshot registry, last React crash) with a short body summary
  instead of a truncated diagnostics dump
- feedback dialog restyled as a themed bottom sheet on the existing
  settings-sheet motion system; on Android, sending hands the composed
  mail (Gmail-verified `mailto:?to=…&subject=…&body=…` URI form,
  attachments via `EXTRA_STREAM` + `ClipData` grants) to the user's mail
  app without claiming delivery — the draft is kept until the user
  actually sends. All Upgrade entry points removed (export menu and its
  caption gate, dashboard/editor headers, account plan card); the
  billing modal/provider stays dormant and unreachable
- Android WebView preview: decoded frames copied through a 2D canvas before
  Pixi upload (this WebView uploads black from `VideoSource`), first-frame
  refresh at 0:00, a capped playback copy with full-resolution paused frames,
  and a retrying filmstrip extraction
- consent-denial handling and the `canceled` result type
- the earlier thumbnail-capture fixes

The generated renderer bundle is not tracked. Apply the patch to a clean
upstream checkout, then build the bundle:

```sh
git -C recordly-upstream apply ../patches/recordly-android.patch
node scripts/build-renderer.mjs
```

`scripts/build-android.ps1` also builds the renderer automatically when the
bundle is missing or older than the renderer/bridge sources, and forces an asset
merge and repackage when the bundle is newer than the debug APK.

## Regenerating

After editing `recordly-upstream/`, regenerate from the repository root:

```sh
git -C recordly-upstream add -N .
git -C recordly-upstream diff --binary > patches/recordly-android.patch
git -C recordly-upstream reset
```

Use raw redirection (`cmd /c` on Windows) so the patch is UTF-8, not UTF-16,
and keep it LF. The repository marks `patches/*.patch` as `-text` so a Windows
checkout does not convert it to CRLF, which would make every hunk fail. Check
that it matches the working tree in reverse, and that it applies to a pristine
upstream checkout:

```sh
git -C recordly-upstream apply --check -R ../patches/recordly-android.patch
git -C <clean-upstream-at-pinned-commit> apply --check ../patches/recordly-android.patch
```
