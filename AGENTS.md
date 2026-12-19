# Handoff for coding agents

Read this first. Then `android/README.md` (current state and evidence),
`docs/MOTION-PARITY.md` (the approved motion contract), and
`docs/COMMANDS.md` (commands). `PORTING-PLAN.md` is the long history;
sections 11–19 record what was built and why. Trust these files over
assumptions, and update them when behaviour changes.

For a queryable map of the whole project, start with
`graphify-out/AGENT-START-HERE.md` (or run `graphify query "<question>"`,
`graphify explain "<symbol>"`, and `graphify update .` after code changes).

## What this project is

TapSwoop is a hybrid port of [Recordly](https://recordly.app) to Android. The upstream
React/PixiJS/WebCodecs editor runs unchanged in a WebView. Kotlin replaces the
Electron host: capture, tap telemetry, project storage, a loopback media
server, and export.

The Android application IDs are `app.tapswoop.android` and
`app.tapswoop.android.debug`. Keep the Kotlin namespace, bridge contracts,
project formats and upstream attribution intact. Old APKs using the
`app.recordly.android` IDs remain separate installs.

Do not rewrite the editor in Compose. Do not fork `vite.config.ts`. Keep the
`window.electronAPI` names and signatures identical to upstream's preload so
upstream merges remain possible (`scripts/check-parity.mjs` enforces this).

## Fresh checkout

Upstream is a separate, ignored git repo. This repository only tracks the
renderer changes as `patches/recordly-android.patch`. A clone without the
steps below will not build.

```powershell
git clone https://github.com/Dittomao/recordly-android.git
cd recordly-android
git clone https://github.com/webadderallorg/Recordly.git recordly-upstream
git -C recordly-upstream checkout 20e9490fb3b1739cb777fa1dd56c43021114521b
git -C recordly-upstream apply ../patches/recordly-android.patch
Push-Location recordly-upstream; npm ci; Pop-Location
```

`npm ci` installs the Vite/Playwright toolchain the renderer build and the
verifiers need. It also runs upstream's postinstall (Electron binaries); that
download is expected on a first setup.

Check the patch landed:

```powershell
git -C recordly-upstream apply --check -R ../patches/recordly-android.patch
```

`.gitattributes` marks `patches/*.patch` as `-text` so a Windows checkout keeps
the LF bytes `git apply` needs. Keep it LF when regenerating; a CRLF patch fails
every hunk.

Toolchain: Android Studio's bundled JDK (21), Android SDK platform 35,
Node.js 20+ (the workspace used Node 24), and the
`Medium_Phone_API_37.0` AVD. Export needs Android System WebView 130+.
`android/local.properties` is ignored; `scripts/build-android.ps1` writes it
from `ANDROID_HOME` (or `%LOCALAPPDATA%\Android\Sdk`) when it is missing.

## Build

```powershell
node scripts/build-renderer.mjs
powershell.exe -ExecutionPolicy Bypass -File scripts/build-android.ps1 -Offline
adb install -r android/app/build/outputs/apk/debug/app-debug.apk
```

The APK build rebuilds a stale renderer and forces a repackage when assets are
newer than the APK. The debug package is `app.tapswoop.android.debug`.

## Gates — run before every commit

```powershell
node --test bridge/bridge.test.mjs bridge/android.test.mjs
node scripts/check-parity.mjs --strict
cd recordly-upstream
.\node_modules\.bin\vitest run src/components/video-editor/touchZoomPolicy.test.ts src/components/video-editor/timeline/zoomSuggestionUtils.test.ts src/components/video-editor/videoPlayback/sceneMotion.test.ts src/components/video-editor/videoPlayback/zoomRegionTiming.test.ts src/components/video-editor/videoPlayback/cameraMotionBlur.test.ts src/components/video-editor/videoPlayback/previewFrameTexture.test.ts src/lib/exporter/zoomDuration.test.ts
.\node_modules\.bin\tsc --noEmit
cd ..
git -C recordly-upstream apply --check -R ../patches/recordly-android.patch
```

Name the two bridge test files explicitly: `node --test bridge/` fails on
Node 24 with `MODULE_NOT_FOUND`.

## Emulator and device verifiers

The app must be installed and running. Each verifier brings the task forward.
`dev/adb.mjs` talks to the existing ADB server because `adb.exe` cannot
initialize its per-user directory on this managed Windows host; use it rather
than raw `adb` where a script already does. Verifiers default to
`emulator-5554`; set `RECORDLY_DEVICE` for another serial.

| Command | Proves |
|---|---|
| `node dev/verify-autozoom.mjs` | Four Clock taps and a swipe produce four fitted zoom regions, one per tap, 250 ms lead, 1.5× framing, a wide beat; no swipe region. `--rapid` and `--apps` add burst and cross-app checks. Refuses non-emulators. |
| `node dev/verify-motion-export.mjs` | Exports the open take through Publish → Save to device and checks H.264, 60 fps, and frame-interval jitter < 0.1 ms. |
| `node dev/verify-audio-export.mjs` | Generates a short test take, splits it and checks exported AAC on both sides of the edit and 240 portrait frames at 60 fps. `--uncut` skips the split; `--motion` adds two tap visits; `--delayed` verifies a microphone starting 315 ms after video. `--mute` forces offline mixing. Emulator-only unless `--phone` is passed; it writes test fixtures to the device. |
| `node dev/verify-predictive-back.mjs` | From an open project, capture a mid-gesture Home preview, cancel, then commit from the other edge. Emulator-only unless `--phone` is passed. |
| `node dev/verify-capture.mjs` | Microphone take through notification pause/resume/stop; A/V delta ≤ 250 ms, audio ≥ 115 kbps, editor handoff. |
| `node dev/verify-telemetry.mjs` | Real Settings taps reach the sidecar as click/mouseup pairs; reports live enabled/connected state. |
| `node dev/verify-editor.mjs` | Library listing, same-format append, wallpaper byte upload. |
| `node dev/verify-mixed-append.mjs` | Synthetic clips prove mixed-format video/audio, fitted tap locations, and the compatible fast path. |
| `node dev/verify-token.mjs` | Project media URLs persist without the loopback token and are re-authorized on load. |

`dev/webview.mjs state|eval|button|click` inspects the running WebView through
Playwright. `dev/verification/` receives artifacts and is intentionally ignored;
never commit its media.

## Hard rules

1. **Edit `bridge/bridge.js`, never the generated copy.** Then rerun
   `node scripts/build-renderer.mjs` (or `--skip-build`) so
   `android/app/src/main/assets/renderer/bridge-host/` matches. The parity
   gate byte-compares them.
2. **Renderer edits belong in `recordly-upstream/`.** Export them to
   `patches/recordly-android.patch` following `patches/README.md`, and keep the
   reverse check passing. Do not commit the upstream checkout.
3. **Unimplemented bridge methods fall back to the shim's neutral values.**
   Never answer with a guessed shape. Kotlin gaps are reported by parity, not
   failed; structural drift fails.
4. **Never commit generated or evidence files**: `android/app/src/main/assets/renderer/`,
   `dev/verification/`, `recordly-upstream/`, APKs, keystores.
5. **Do not change the approved motion without evidence.** Compare against the
   Windows reference and regenerate an export, then update
   `docs/MOTION-PARITY.md`.
6. **Licence.** The renderer is AGPL-3.0 (`LICENSE.md`). Any APK handed to
   another person carries the same obligations. The recorder includes vendored
   Sileo 0.1.6 under MIT; keep `sileo/LICENSE` and its attribution.
7. **The floating recorder is Sileo, not a drawing.** Keep the vendored Sileo
   source and its SVG goo filter/spring. The static pill may cover WebView
   startup only. Do not regress to the removed Canvas approximation.

## Approved motion contract (do not drift)

- 250 ms lead; 2000 ms default visit (975 ms in/out, 50 ms stationary).
  Match the full Windows travel, including slow settling, not just peak speed.
  Keep a 100 ms wide beat between spaced visits. Automatic visits cut short
  before their full 2000 ms default can glide into a neighbor across gaps up to
  100 ms with a distance-sensitive 1000–1300 ms pan when space allows. Ease
  through the tap
  (~98.6% framed on legacy paths; B3 connected pans below are still
  settling at contact) and carry the settling tail into quick turns.
  Leave at least 300 ms after the final release.
- Nearby rapid repeats can share a visit. Distinct targets get their own visit
  if both fit; a tap that cannot fit still keeps its pulse. On Android, the
  empty Zoom lane seeks; the **Add zoom** button creates manual blocks.
- Focused preset: 200 ms in / 285.7 ms out, sampled from the shared spring by
  timestamp in both preview and export.
- Steady 1.5× (`depth: 2`) touch framing across phone captures so center and
  edge targets keep clear context without jarring 1.25×/1.8× jumps.
- Compact blocks fit the ramps around a short hold (`fitTransitions: true`);
  existing zoom edits keep their boundaries. Fresh and reopened takes use
  classic fixed focus. Identical split fragments share a camera envelope.
- Connected pans use the **B3 Liquid Spring** (2026-12-19): critically
  damped (`ω₀ = 14.0 rad/s`, `ζ = 1.0`), `240 Hz` analytic spring sampled
  by timestamp, `60 ms` smootherstep target ramp, velocity-linked
  breathing dip `1.50× → ~1.42×` mid-pan. Gated on `zoomClassicMode &&
  fitTransitions && !manual` connected pairs; supersedes the warped
  quintic glide there. Details and proof: `docs/MOTION-PARITY.md`.
- Camera motion blur 0.20, only while moving; 150 ms outline before isolated
  contacts, blue `echo` tap pulse, 420 ms, `#2563EB`, `showCursor` false,
  idle hide off. Cues and pulses use edited timeline time and stop at cuts.
- Export: FHD (longest edge 1280 on the emulator, 1920 on a phone), Quality
  bitrate, 60 fps CFR.

The reference measurements and the verified outputs are in
`docs/MOTION-PARITY.md`.

## Architecture map

| Path | Role |
|---|---|
| `android/app/src/main/java/app/recordly/android/AppHost.kt` | Process-wide renderer install, media registry, loopback token and server |
| `.../MainActivity.kt` | Single WebView, insets, surfaces (`editor`, `hud-overlay`), file chooser, capture hooks |
| `.../NativeBridge.kt` | Native half of `window.electronAPI`; `dispatch`/`dispatchSync` are the seam |
| `.../SileoOverlay.kt` | Transparent WebView overlay for the vendored Sileo setup; selective pill/outside touch routing and capture handoff |
| `recordly-upstream/src/components/launch/RecorderSetup.tsx` | Sileo recorder surface, boot-pill handoff and `TapswoopRecorder` bridge |
| `recordly-upstream/src/components/launch/sileo/` | Vendored Sileo 0.1.6 (MIT, pinned `b70fd82`); keep its source and notice |
| `.../CaptureSession.kt` | Capture state machine, consent, stop/fallback, events |
| `.../ScreenCaptureService.kt` | MediaProjection → MediaCodec → per-segment MP4, mic, pause, join |
| `.../TouchTelemetry.kt` | Accessibility service (`:telemetry` process), click/focus recognition → session samples; short-lived node-ID bounds cache for source-less clicks |
| `.../TelemetryClient.kt` | Private provider bridge from capture/editor to `:telemetry`; live enabled/connected status |
| `.../RecordlyServer.kt` | Loopback HTTP: renderer assets, Range media, export channel |
| `.../ProjectStore.kt` | Project CRUD, trash/relink, look migration |
| `.../TouchPresentation.kt` | Android editor policy: touch cursor, motion blur, pulse, frame look |
| `.../ExportStreams.kt` | Byte-channel export, integrity checks, MediaStore publish |
| `bridge/bridge.js`, `bridge/android.js` | Shim that builds `electronAPI` before React; transport |
| `scripts/build-renderer.mjs` | Upstream UI build → Android assets + bridge copy |
| `scripts/check-parity.mjs` | Inventory ↔ shim ↔ Kotlin drift gate |
| `patches/recordly-android.patch` | Every renderer change, against the pinned commit |

## Verified state (2026-11-23, updated 2026-12-19)

- Bridge: 9/9 tests pass; strict parity clean; 127/234 inventory methods
  implemented in Kotlin, 107 on documented fallback.
- Upstream: 144 focused unit tests pass; `tsc --noEmit` clean (2026-12-18).
- Emulator: four-tap capture produced four regions; in-app export 576×1280,
  915 frames, constant 60 fps, peaks 1.50/1.25/1.50/1.50×.
- OnePlus Nord 5: in-app export 870×1920 H.264 High, 2,166 frames at constant
  60 fps; two measurable segments confirmed 1.8× and return to wide.
- **B3 Liquid Spring (2026-12-19):** real export
  `dev/verification/android-motion-parity.mp4` (576×1280, 1,104 frames,
  60/1 CFR, `0.000667 ms` max interval error) passes
  `measure-zoom.py --clock`: `zoom-1→2` peak `1.501×`, dip `1.419×`,
  `zoom-3/4` peaks `1.502×/1.501×`, all `400/400 ms`. Gates: bridge
  `20/20`, parity `--strict` (`127/234`), Vitest `150/150`, `tsc` clean.
  See `docs/MOTION-PARITY.md`.
- **TouchTelemetry B1–B9 / Bug X fixes verified; Shizuku dropped.**
  Tap recognition stays observe-only accessibility (plus the bounded
  source-less click cache); do not reintroduce Shizuku.

### Recording performance (2026-12-18)

- `node dev/profile-recording.mjs 15` passively samples CPU, PSS, thermal
  state and Settings frame deltas. Compare equivalent scrolls on the same
  device. The API 37 emulator uses software encoding; see `android/README.md`
  for the timer isolation and before/after results.
- Keep Sileo 0.1.6 (`recorder.html`) strictly for pre-recording setup; on
  capture start, `SileoOverlay.showRecordingHud` destroys that `WebView` and
  mounts the native `HalogenTimerView` (30 fps wave) in the system overlay
  window so no second Chromium renderer stays resident during a take.
- `MainActivity` calls `webView.onPause()` when backgrounded during capture
  and waives background renderer priority (`waivedWhenNotVisible = true`) so
  an 8 GB device does not hold an unwaived WebGL/video renderer above
  foreground apps (`CaptureSession.Hooks.wakeRenderer` resumes it if a
  non-overlay fallback HUD stop needs JS).
- `ScreenCaptureService` caps capture longest edge at `1920 px`
  (`MAX_CAPTURE_LONG_EDGE`), matching phone FHD export while normalizing
  `TouchTelemetry` against raw display bounds.
- `TouchTelemetry` keeps off-main-thread click-cache snapshots bounded
  (`1,500` nodes / `700 ms` / `240` entries / `64` children, `5` snapshots),
  resolves the topmost external app window behind Gboard/overlays, primes
  immediately on `PANE_CHANGES`, and debounces `contentOnly` updates
  (`300 / 1000 / 2000 ms`); idle heartbeat and subscription checks back off
  when no capture is active.
- Keep Chrome toolbar/popup lookups off the accessibility main thread and the
  snapshot worker; target the concrete window, require a confirmed menu list
  and real toolbar bounds, and never guess tap coordinates.

### Predictive Back and Android exports (2026-12-15)

- `MainActivity` forwards AndroidX Back event progress at most once per
  display frame. `bridge/android.js` resolves the target before animating;
  clicks and Escape run only on commit. The Home preview is inert and uses
  the existing Dashboard contents, with no project open/save on cancel.
  `setHomeAtRoot` lets Android take over the unobstructed Home gesture.
- Both Android MP4 pipelines must use local audio muxing. The desktop FFmpeg
  fallback rejected a real split export with `binary transport unavailable:
  muxExportedVideoAudioFromPath` after rendering the video. Retain the AAC
  passthrough path, offline mixing for edits, and full output cadence even
  when the same screen capture frame is held across several output frames.

### Android Back navigation check (2026-12-14)

- `bridge/android.js` owns the Back stack through
  `window.__recordlyDismissCutRoomOverlay`: mandatory onboarding steps Back
  one tour page (page 1 swallows it), open menus/listboxes close, the top
  `[data-cut-overlay]` or visible modal closes (Settings sheet, library
  drawer/search/selection/rename, cleanup/account/feedback/pricing dialogs,
  editor crop/aspect/export/inline tools/inline rename), then the editor's
  Home button opens Home, and only Home with nothing open returns false so
  Android exits. Rename Escape handlers stop propagation so cancelling a
  Home project/folder rename neither saves nor closes the Home sheet.
- `node dev/verify-cut-room-ui.mjs` now also exercises drawer, search,
  Settings, selection, cleanup and project-rename Back paths on Home;
  `node dev/verify-onboarding-ui.mjs` exercises Back paging through the tour.
- On the Nord 5 the native Back gesture in the editor opened Home, Back in
  editor and Home Settings closed the sheet and stayed put, Export closed,
  and Back on Home with nothing open left the app.

### Cut Room check (2026-11-22)

- `node dev/verify-cut-room-ui.mjs` covers the packaged Android renderer in
  Chrome at 360, 390 and 430 px.
- `node dev/verify-onboarding-ui.mjs` covers the first-run tour, required
  microphone and Tap focus setup, completion and replay, Back, dark mode and
  reduced motion. The tour was also observed on the API 37 emulator and the
  Nord 5; the emulator showed Android's real microphone prompt and the native
  HUD handoff after both required permissions were ready.
- The new debug package installed alongside the old one. Native recording
  consent, microphone pause/resume, editor handoff, and four-tap auto-zoom
  passed on API 37. Cut Room's local export published 576×1280 H.264 at a
  constant 60 fps in `Movies/TapSwoop/`.

### Editor preview check (2026-11-23)

- Playwright screenshots omit the WebView's WebGL layer, so preview evidence
  comes from `adb screencap`. The paused editor showed its first frame at
  0:00, playback showed the 4.1 s frame, and the filmstrip held four
  thumbnails on API 37.
- Pixi's `VideoSource` uploads black in this WebView. `PreviewFrameTexture`
  copies through a 2D canvas on Android; the copy is capped at 960 px while
  playing and full-resolution when paused. Refresh that canvas on every
  composed preview update (never gate on `requestVideoFrameCallback`, which
  arrives far below source rate for this off-screen video). The preview
  ticker is capped at 60 fps to match export and avoid 90/120 Hz GPU load.
- A cold WebView can report `HAVE_ENOUGH_DATA` at 0:00 without a presented
  frame. The transport seeks 1 ms into the first frame once, retrying while
  the initial seek settles.
- The same build exported 576×1280 H.264 at a constant 60 fps: 932 frames,
  0.0007 ms maximum frame-interval error.
- Filmstrip extraction waits 20 s per decode on Android and retries once, so
  a slow emulator decoder cannot leave a flat clip.

### Sileo recorder check (2026-11-26)

- The real Sileo 0.1.6 component runs in a transparent WebView overlay. Home and
  the setup share `CutRoomRecordButton`; the setup Record control gets the same
  reveal animation.
- The native host container is placed at the **top from its first frame**; there
  is no bottom-to-top travel. A static boot pill performs the only entrance, a
  top-anchored Dynamic Island pop, then hands off to the real Sileo pill at
  identical geometry. It arrives compact (at 360 dp, the `WebView` is fixed at
  expanded dimensions inside `MainActivity`'s root `OverlayRoot` with
  `Display over other apps` gated in `SileoOverlay.show()`, so opening never
  triggers Android WindowManager move animations, WebView height-resize `rAF`
  stalls, or untouchable overlay 0.8 alpha clamping). Selective touch dispatch
  forwards only taps on the compact pill bounds so taps beside it reach the app;
  tapping the whole 40 px pill expands the body on a critically damped 600 ms
  Sileo spring (`bounce: 0`, no overshoot or horizontal/settle-back wobble).
  The body fill is 100% opaque from the first pixel and `[data-sileo-content]`
  animates height with `overflow: hidden` in lockstep with `<motion.rect
  data-sileo-body>` so controls reveal cleanly inside the dark card without
  bleeding over Home; 20 s without pointer/keyboard activity folds it back,
  and an unexpanded pill auto-dismisses after 10 s with a reverse pop exit.
  Home's press starts the overlay during its reveal (refreshing the 10 s timer
  if already compact), but never expands it.
- On the API 37 emulator, tapping beside the compact pill opened Settings, an
  outside tap folded the setup and reached the app underneath, System Back and
  Cancel closed it, and frame-by-frame capture confirmed 0.03 px horizontal pill
  stability with crisp 100% fill opacity and clipped content reveal. The setup
  stayed over the editor (same foreground task) without dimming it; leaving
  TapSwoop dismisses it, and a fresh launch shows no leftover setup.
- Start → Android consent → notification Stop opened the 7.57 s take in the
  editor. Its raw 720×1600 MP4 has no overlay and no black cutout.
- Still open: persistent pause/stop during capture, TalkBack traversal of the
  overlay WebView, and some real-device checks.

### Verified state (2026-11-25)

- Sileo floating recording setup on API 37: New recording opens the Sileo
  overlay after **Display over other apps**; Start removes it before consent;
  the notification pauses/stops; stopping opens the editor with the take. A raw
  launcher take has no overlay and no black pill. A secure overlay during
  capture was proven to leave a black pill-shaped cutout in the raw MP4, so the
  overlay is setup-only until a device comparison proves clean secure-layer
  omission (or single-app capture is chosen).
- The HUD fallback still runs when the overlay appop is denied; `verify-capture`
  expects that state.

### Camera track check (2026-12-14)

- `node dev/verify-camera-track.mjs` passes on the API 37 emulator and the
  Nord 5: the setup preview is upright and proportional; the take writes a
  valid 1280×720 H.264 `<take>-webcam.mp4` with a −90° display matrix and a
  `-webcam.json` offset; the editor session carries `webcamPath` and mounts a
  decoded 720×1280 `<video>` with `data-webcam-ready="true"`, still present
  after the late recorder echo.
- `CAMERA_PAUSE=1` adds a pause/resume to the same verifier; the emulator
  joined two camera segments into one valid track and kept the −90° matrix
  (`MediaMuxer.setOrientationHint` on the join).
- Fixed en route: the preview no longer double-rotates (the camera HAL
  already orients the SurfaceTexture); the Camera2 session excludes the
  torn-down preview surface while a track is active (`Surface was
  abandoned`); the join waits for MediaRecorder's final `moov`; the bridge
  treats an explicit JSON-null `webcamPath` as absent and restores a real
  track after the recorder's camera-less echo.

## Reliability handoff (2026-12-18)

Read android/README.md for storage mirroring, native fallback stop recovery,
rotation mapping, scratch cleanup and export protection. The tour supports
deferred setup. Library deletion is permanent. Keep the progress card Back
confirmation and the hidden Android cursor switch. Live rotation and fallback
stop handoff still need dedicated device checks.

## Touch editor handoff (2026-12-18)

- Cut Room renders TouchTimelineControls in the tool row. Preserve ruler
  scrubbing, timeline magnification through trims and the native motion
  contract. Use existing clip merge and region deletion commands.
- PlaybackView owns manual focus hit testing. Child controls handle their own
  pointers. TouchPresentation supplies MP4 defaults only for preferences.
  Keep the selectable MP4 settings, progress and save recovery UI and Settings → Recording → Take the tour.
- The export session owns foreground protection through `setExportInProgress`.
  The card's active flag is for Back navigation. Keep Save Again available
  after dismissal and test with `node dev/verify-cut-room-ui.mjs --save-recovery`.
- Run both packaged UI verifiers in docs/COMMANDS.md after renderer changes.
  Refresh Graphify with `graphify update .` and check changed symbols via MCP.

## Open work and known limits

- **The in-take HUD is visible in full-display recordings.** During the
  take, `SileoOverlay` destroys the setup `WebView` and mounts the native
  `HalogenTimerView` inside a compact system overlay window (40dp pill, 30 fps
  Halogen dot-wave timer, draggable with persisted `hudCenterX/Y`) plus a
  separate small panel window for Pause/Stop/Hide, so opening controls never
  resizes or moves the pill. The HUD does not use `FLAG_SECURE`: both the
  API 37 emulator and the Nord 5 paint secure overlay windows as a window-sized
  black patch inside MediaProjection recordings, so the flag is dropped and the
  take shows the real pill/panel exactly as it floats. Single-app capture in
  the Android consent dropdown yields a counter-free take on any device, and
  the foreground notification remains the fallback for the take.
  Front-camera capture records a separate `<take>-webcam.mp4` track plus a
  `-webcam.json` placement/sync sidecar by default (see `android/README.md`).
  Keeping the camera visible while recording uses the overlay instead and
  skips the separate track. The setup WebView follows its inset-padded host,
  with scrollable options and a fixed action row. The preview arrives display-oriented from the HAL,
  so the client only applies square-pixel cover-crop and the selfie mirror.
  The raw landscape track carries the MP4 orientation hint (90 on the Nord
  5's 270 sensor in portrait), which the pause/resume join re-applies. The
  Camera2 session excludes the preview surface while a track is active and
  the join waits for MediaRecorder's final `moov`. Verified on the API 37
  emulator and Nord 5: 1280×720 H.264 rotation −90, editor bubble 720×1280
  ready, pause/resume joined track upright.
- **Recording-load evidence is emulator-measured; a Nord 5 take is pending.**
  The final build `a34c1947` is installed on both devices. The four preserved
  Nord 5 project, recording and sidecar files still match their SHA-256
  baseline after installation, with no active projection. Real-phone CPU,
  jank and Play Store tap verification still need a recording approved on
  the phone; do not automate its consent dialog.
- **Recordly misses the status bar and notification shade on the tested Nord
  5 build.** Explicit full-display consent reproduced it in the raw MP4.
  The Play-installed XRecorder captured both on the same phone, verified in
  its original MP4. The shipped OxygenOS screen-share controller verifies
  both app identity and signing certificate against vendor exceptions.
  XRecorder's installed signer matches its default entry; Recordly and the
  standalone test took the protected branch. Requesting the full display
  does not change this decision. No public API remedy has been verified;
  the OnePlus compatibility report was submitted and a response is pending. See the
  [capture investigation](docs/MOTION-PARITY.md#next-systemui-capture-check);
  preserve system privacy protections and approved motion.
- Touch focus is the clicked view's clipped on-screen centre (rejecting
  oversized background containers and off-screen slide artifacts). Non-clickable
  surfaces produce no zoom. `TYPE_VIEW_SELECTED` catches horizontal
  navigation tabs and segmented bars across apps (filtering out initial launch
  selections, ViewPagers, and lists), Chrome's overflow popup aligns with the
  three-dot toolbar button without waiting for popup settle, and Home/dock
  launches across installed launchers fall back to observed icon bounds when
  the launcher consumes its click. Observe-only accessibility is deliberate;
  `setMotionEventSources` would consume input from the recorded app.
- Tap focus readiness must check the live click subscription. On Android 16
  a duplicate binding can reset the client without `onUnbind`, including
  well after startup. The startup retry must respect the system switch and
  require a callback after recovery, and the retained initialization is
  rechecked every second for the life of the binding so a mid-take reset is
  repaired instead of silently losing the take. To reproduce a silent
  connection, avoid `uiautomator dump` even during consent: it can rebind
  the service and mask the failure.
- Imported clips have no Recordly telemetry, so zooms must be added manually.
- Compatible clip appends copy samples. Mixed formats use Media3 at the base
  clip's display size; unsupported hardware codecs or sizes return an error.
- The build forces development flags (`vite.android.config.mjs`); replace them
  with a local permission gate before release.
- Model downloads, cloud, and auto-updates are intentionally absent.
- Emulator ANRs during verification coincided with host memory pressure.

## Evidence

Artifacts are written to `dev/verification/` and are not tracked:
`autozoom-report.json`, `p0-final.mp4`, `p1-reliability.json`,
`oneplus-nord-5-motion-fhd60.mp4`, and `android-motion-parity.mp4`, plus the
source and export checks in `docs/MOTION-PARITY.md`. Regenerate rather than
commit them.

## Project knowledge outside the repo

OpenChamber notes, todos, and plans are stored by the app, not in this
repository. The one open item recorded there is the Nord 5 SystemUI capture
limitation described above; everything else lives in the docs listed at the
top.
