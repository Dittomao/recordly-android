# TapSwoop for Android

This project hosts the upstream Recordly React renderer in an Android WebView.
Kotlin provides the `window.electronAPI` bridge, a local media server, screen
capture, project storage, and export. The Android-only Cut Room layout reuses
the upstream playback, timeline editing, and export logic.

TapSwoop uses `app.tapswoop.android` (debug: `app.tapswoop.android.debug`).
Old APKs under `app.recordly.android` are separate installs; they retain their
private data. Project formats and bridge contracts are unchanged. Existing
public exports are not moved. The Kotlin namespace stays `app.recordly.android`.
The Android renderer reads `app_name`; desktop builds keep the upstream name.

## Build

Requirements: Android Studio with its bundled JDK 21, Android SDK platform 35,
and Node.js 20 or newer. Set Gradle JDK to Android Studio's bundled JDK.
On first setup, run the APK build once without `-Offline` to download AndroidX
Media3 and the other Gradle dependencies.

```sh
node scripts/build-renderer.mjs
# On Windows, build the APK with:
powershell.exe -ExecutionPolicy Bypass -File scripts/build-android.ps1 -Offline
```

`node scripts/build-renderer.mjs --skip-build` copies an existing renderer
`dist/` into Android assets. `scripts/build-android.ps1` checks the generated
renderer and bridge assets first: if they are missing, or older than the
renderer/bridge sources, it runs the renderer build before Gradle. When the asset
tree is newer than the debug APK, it also drops the merged-asset and packaging
outputs, so Gradle cannot report the previous APK up-to-date. Always edit
`bridge/bridge.js`, then rerun the copy step; edits to the generated asset are
overwritten.

The renderer and media are served from `127.0.0.1` over HTTP. WebView needs
this secure loopback origin for WebCodecs, and media playback needs HTTP Range.
`bridge/android.js` defines the native transport before `bridge/bridge.js`
constructs `window.electronAPI`.

Export needs **Android System WebView 130 or newer** (`VideoEncoder` became
default-on there). `minSdk 29` is not enough on a device whose WebView was never
updated; feature-detect and send the user to the Play Store rather than
treating the API level as the gate.

## Implemented

### Reliability changes (2026-12-18)

- The Android bridge mirrors local storage mutations in app-private preferences
  and seeds missing keys before React starts on a new loopback port. Values over
  256 Ki characters or writes beyond 2 Mi characters total stay session-local.
- A running activity can claim a native fallback stop once. On rotation,
  capture resizes the existing virtual display and starts a new segment.
  When two encoders are available, the replacement starts before the old
  surface detaches. The new video drain starts before microphone setup.
  Pause and Stop collect each segment's audio and camera results in order.
  Devices with one available encoder switch sequentially.
  The orientation with the most recorded time determines the final canvas.
  Minority segments fit inside it with bars to preserve their aspect ratio.
  Tap coordinates use the same fit. Check mixed-orientation takes on the
  intended hardware before relying on continuous camera coverage.
- A foreground service, bounded wake lock and raised renderer priority protect
  active exports. Keep the app open. Back and the progress card ask before
  stopping during rendering. After publishing starts, Back waits for the save
  result. If saving fails, close the card and reopen Export to use Save Again
  without rendering twice. Starting a new export replaces the pending copy.
  The pending copy is available in the current editor session only. The
  session requests protection during rendering, optimization and save retries.
  The bridge forwards those changes in order, independently of card visibility.
  Android library deletion is permanent and requires confirmation.
- Idle capture cleanup checks scratch directories older than two hours.
  Library cleanup and throttled startup sweeps check unreferenced import
  scratch files and wallpapers older than an hour, skipping unreadable projects.

- Cut Room Home and Editor on Android. Home puts the approved Record and
  Import buttons above a Projects/Recordings library. The section tabs are a
  segmented pill with live counts. Projects to Recordings uses the same
  shared-surface spring as Library to Studio: one pill travels between the
  labels, both labels compress on press, and the new list settles with a
  200 ms opacity/translateY fade. Reduced motion changes tabs without travel.
  Search and filters move to the Library
  navigation sheet (the header ••• menu) so the tab strip, rows and bottom bar
  match the approved Home layout. Each project row shows its thumbnail and
  duration, name, a status pill (`Currently editing`, `Trimmed` or `Exported`),
  the date, and a display-only resolution/frame-rate/audio line. Status and
  media facts use the read-only project preview plus the native video metadata
  probe — never `loadProjectFile`, which would move the current-project pointer;
  unreadable projects simply omit the facts line. The bottom bar holds Library
  and Studio and stays docked at the bottom. Studio opens the editor surface
  (its empty state when no project is loaded). The switch is one shared-surface
  move: the active pill springs between Library and Studio, then the Home sheet
  lifts, blurs and dissolves for 380 ms while the editor settles in behind it
  for 520 ms. Reduced motion changes tabs without travel. Home uses a neutral
  gray surface; recording starts from Home's New recording control, not the bar.
  The header holds Library navigation, the account control and Settings.
  The Bencho Tips stack above the bottom bar (MIT, bencho.dev/licence)
  expands on hover or tap. Tapping outside folds the stack and still allows
  the tapped control to act. Dismissing an individual tip brings up the
  next one. Project names and metadata use compact spacing, with a 44 px
  options button beside them. The menu is 204 px wide on phones where it
  fits, with 44 px rows. Home Filters use a date range selector and a
  separate row for sort, selection and cleanup. On Android, ordinary
  thumbnail focus keeps a still image, and thumbnail frames use a simple
  inset edge without the SVG backdrop filter. This avoids starting a live
  preview or painting a filtered layer during touch interaction. Editor uses the upstream
  preview and timeline, with labeled tracks and a bottom rail for Trim, Zoom,
  Look, Audio and Clips. The same capture, editing and export commands sit
  behind the new controls.
- Editor chrome is gray/black in both themes, so the footage is the only
  colour: `#0A0A0A` ground, `#141414` sheet, `#0F0F0F` insets, `#2A2A2A` rules
  and `#F5F5F5` ink, with a white filled Export (light: `#F2F2F2` ground, white
  sheet, `#141414` ink). The stage stays black, the play control is a raised
  disc, the export progress and every timeline block are grayscale with a ring
  for selection, and status reds/greens, brand marks and the blue tap pulse
  keep their semantics.
- MediaProjection screen capture with foreground service, pause, resume, and
  stop, plus AAC microphone audio. An API 37 emulator recording was verified
  through notification pause, resume, stop, and editor handoff. The recorder
  now actually leaves the foreground on every take (`moveTaskToBack(false)`);
  the old non-root call was a no-op on a cold start and recorded the HUD.
- Accessibility touch telemetry is wired into capture and can supply cursor
  samples when the user enables the service in Android settings. The service
  and its private bridge run in a separate `:telemetry` process; the editor and
  capture process talk to them through `TelemetryClient.kt`. This keeps tap
  tracking alive when the WebView process is killed or busy, and exceptions
  raised by a vendor accessibility node are contained inside the service.
  For ordinary clicks, a short-lived in-memory map of clickable node bounds
  (keyed by source node ID, never persisted or containing text) recovers a
  click whose source node disappears during an immediate panel transition; it
  also resolves a unique clickable child of an oversized wrapper or a nearby
  clickable ancestor. Play Store bottom navigation and Chrome's overflow
  button have narrow fallbacks for controls that report selection or popup
  opening instead of a click. Selection events on tab cells are accepted even
  when the view's
  `selected` flag updates after the event; a peer strip and non-scrollable
  parent are still required, and ViewPager or scrollable-bar selection is
  rejected. On the tested OxygenOS Home, a direct launch can use the actual
  dock bounds of Play Store or Chrome when the launcher does not emit a click,
  including cold launches that display a splash screen. A Nord 5 take verified
  the dock launch, all three tested Play Store tabs (Apps, Games, Search), and
  the Chrome menu without adding a zoom for a swipe or Recents return. The
  service only inspects controls during active capture and does not record
  their text. `getAccessibilityPermissionStatus` reports `trusted` only when
  the system switch is on **and** the service is actually connected; `enabled`
  and `connected` are also exposed separately. Home, the floating recorder,
  onboarding and Settings show live Tap focus state and offer a one-tap action
  to turn it on or fix a disconnected service. The setup row reports the
  live Android click subscription. If the switch is on but the subscription
  is unusable, capture reports the problem before starting the encoder.
  Android does not promise to deliver usable taps from every app. A saved
  take warns when no taps were detected, when Tap focus
  disconnected during the take (including a mid-take disable/re-enable), when
  samples could not be read completely, or when the sidecar write failed.
- Taps are presented as a touch indicator, never a mouse cursor. A tap at
  `(cx, cy)` renders blue concentric rings and no cursor sprite, in preview and
  export alike.
- Auto-zoom starts a spaced visit 250 ms before the press and frames it at
  1.5× for up to 2000 ms before extending for repeats. A rush of nearby
  presses can share a frame; separate compact visits glide between targets
  over 1000–1300 ms when space permits. The camera slows into the next tap
  and finishes settling under its ripple. A quick turn carries the previous
  motion into the next pan. Widely separated targets in a burst
  stay wide. Every press has its own anchored ring, including overlapping repeats.
  Focused fields, keyboard opening and checkable controls can supply
  missing clicks. API 36+ checked-state events are recognized too.
  Swipes and notification/SystemUI controls produce no zoom, and a tap too
  late to fit cannot erase an earlier visit. Auto-apply does not depend on a
  visible preview canvas.
- Spaced taps return to the wide frame between visits. Identical automatic
  fragments at a split share a continuous camera move. Short blocks fit the
  shared spring to the available time instead of running competing ramps. Touch
  rings guide the eye for 150 ms before an isolated press, then fade in
  420 ms. Light blur follows fast camera movement. Preview samples the media
  clock at up to 60 fps and updates the editor playhead at about 30 Hz.
  Android export keeps sparse screen changes within half an output tick of
  their source presentation time, even across long holds. See
  [Motion parity](../docs/MOTION-PARITY.md) for the Windows measurements.
- The recording HUD bar fits phone widths: the desktop-width idle bar used to
  overflow to the left and clip the Record button (449 px bar on a 411 px
  viewport, Record at x = -24). The Android host adapter caps the bar and makes
  it scroll, keeping Record visible.
- Floating recording setup: **New recording** opens the actual **Sileo 0.1.6**
  component (vendored MIT, pinned commit) in a small transparent WebView
  overlay once **Display over other apps** is granted. It is not a native
  drawing of Sileo: the SVG goo filter, 600 ms spring, header morph and content
  fade are upstream. The container is placed at the top from its first
  frame inside `MainActivity`'s root (`OverlayRoot`, still gated by **Display
  over other apps**); it never flies in from the bottom. A static
  Sileo-shaped pill performs the **only** entrance, a top-anchored Dynamic
  Island pop, then hands off to the real Sileo pill in the same frame at
  identical geometry. It arrives **compact**: tapping the 40 px pill opens the
  body on the recorder's critically damped Sileo spring (`bounce: 0`, so it
  expands once and stops with no horizontal or vertical wobble). The setup
  WebView fills the inset-padded activity host with 12 dp top and bottom
  margins. Its height follows window changes independently of the spring.
  On short screens, the options scroll above **New recording** and **Cancel**.
  The packaged recorder check exercises both actions at 336×420 and 374×280
  with the camera, live preview and Tap focus warning visible. The Nord 5
  still needs a check with the native camera bubble over the setup.
  The SVG filter box stays at expanded size and `[data-sileo-content]` is height-clipped
  (`overflow: hidden`) on the same body spring so controls reveal strictly
  inside the opaque `#181818` card. 20 s without pointer or keyboard activity
  folds it back, and an unexpanded pill auto-dismisses after 10 s with a
  reverse pop exit (refreshed without expanding if Home's **New recording**
  is tapped again). While compact, `OverlayRoot` forwards only touches within the
  pill bounds so taps beside it reach the app; while expanded, touches outside
  the card fold it without consuming the app's tap. System **Back** or
  **Cancel** dismisses it. The setup exists only after Home's **New recording**
  is pressed; leaving TapSwoop dismisses it, so a fresh launch never shows a
  leftover setup. The setup uses the same **Record** control as Home, with
  **Mic**, **Camera** (off by default) and **Screen**. Home's press starts the overlay while its own reveal
  is still running, but the press itself never expands the pill.
  Start removes the setup before Android's screen-sharing consent. The foreground notification owns **Pause** and
  **Stop**; a stopped take opens in the editor natively. Without overlay
  permission the existing HUD is used, with a short explanation.
  With **Camera** on, the setup shows a draggable preview. Its centre persists.
  **Keep camera visible while recording** defaults to off. Turning it on keeps
  the live preview over other apps and omits the separate editable track.
  Full-display capture includes visible overlays. Single-app sharing or an
  app that suppresses overlays may omit the camera from the video. Keep the
  option off for a separately adjustable camera track. The setup refreshes
  all switches after permission results and preference changes. The preview SurfaceTexture arrives already
  display-oriented from the camera HAL, so the client only undoes the
  TextureView stretch, cover-crops to the shaped bubble and applies the
  selfie mirror; adding the sensor rotation on top put faces on their side on
  both the API 37 emulator and the Nord 5. By default the camera records to a separate
  sibling track, `<take>-webcam.mp4`, segment-for-segment with the screen
  capture. The recorder requests sensor-aligned frames when rotate-and-crop
  can be disabled. The MP4 hint describes the clockwise turn for the
  unmirrored track. For a portrait Nord 5 with a 270° front sensor, the
  hint is 270° (ffprobe reports +90°). The pause/resume join preserves the
  hint for matching segments, and the editor fills the bubble with a
  proportional crop. Older takes retain their stored orientation metadata.
  A fresh Nord 5 take on 2026-12-18 produced an 18.87 s H.264 camera track
  with a +90-degree display matrix in ffprobe. The editor decoded that track
  at 720x1280 and reported the overlay ready with proportional cropping.
  The bubble window hides before the first camera segment configures, and
  Camera2 excludes the torn-down preview surface while the track is active. Without
  that ordering Camera2 threw `Surface was abandoned` and the take had no
  camera file. The join also waits for MediaRecorder's final `moov` atom
  before copying, since `stop()` can return a few milliseconds early. A
  `<stem>-webcam.json` sidecar carries the sync offset and the bubble's
  shape/position/size into the recording session, where the editor seeds its
  webcam overlay defaults from them. The setup's Mic and Camera rows use the
  same Liquid toggle as the settings sheet. In the editor the overlay is
  fully adjustable: drag it on the preview to move, corner-drag (44px touch
  target) or pinch with two fingers to resize, and use **Look → Webcam** for
  shape (**Circle**, **Square**, **Rectangle**, **Triangle**), position
  presets, mirror, crop and frame.
  Preview and export composite the track with the shared shape path, so a
  shape chosen in the editor is what lands in the exported video.
  The overlay WebView's page exposes real buttons and labels, but TalkBack
  traversal of that page has not been validated on a device.
- The portrait editor gives the preview the full width above the timeline.
  Decoded frames are copied through a 2D canvas before Pixi upload on Android
  (this WebView returns black for a Pixi `VideoSource`); playback copies are
  capped at 960 px, and paused frames return to full resolution. Each composed
  preview update refreshes that canvas directly; it must not wait on
  `requestVideoFrameCallback`, which arrives far below source rate for the
  off-screen WebView video and causes stale touch/camera overlays and dropped
  decoder frames. The preview ticker is capped at 60 fps to match export.
  The preview refreshes its first frame after a cold start, and filmstrip
  extraction retries once on a slow decoder.
  Editing panels temporarily replace the timeline and its action strip. The
  preview and playback controls stay visible and usable without a dimming layer.
  Close, Android Back, or a different tool returns to the timeline or switches
  panels; the timeline stays mounted so its scroll position is preserved.
  Look opens on Frame. The frame settings use the Bencho Wake slider in one
  column: Padding and Corner radius first, then Shadow and Blur. Each row
  shows its current value; the bars rise with drag speed and settle back.
  Wallpapers have their own Background tab. The Frame, Background and Webcam tabs fit at 360 px
  and wider, and the panel fades at the bottom when more settings are below.
  Tapping the empty Zoom lane scrubs; **Zoom → Add zoom** creates a manual block.
  Dragging the playhead or ruler seeks with a finger. The playhead preserves
  where it was grabbed, tracks once per display frame (even over a cut), and
  commits the release position. The track area remains available for vertical
  scrolling and clip gestures. **Split here** is disabled at clip boundaries.
  Crop uses the full editing area and retains usable controls at short heights.
  Back, rename, an **App settings** gear, and Export share a single 44 px
  editor header; the gear opens the app Settings sheet (General first) from
  the editor, distinct from the Zoom/Trim tool's inline Settings panel. The
  compact Export label leaves room for the project name while keeping its
  touch target, and the title truncates as one line at 360 px.
  Aspect ratio and Crop sit at the start of the preview toolbar.
  The magnifier zooms the timeline around the playhead. The navigation slider
  seeks across the entire take while magnified. Minus zooms back out. Trims
  preserve the visible span where possible. Selecting a clip and opening
  Settings allows merging with compatible neighbors and placing a temporary
  marker. Adding at the same time selects the existing marker. Drag it to move
  it or tap Remove marker. Zoom stays available during selection. Switching
  tools clears the selection. The slider follows a requested seek while the
  video decoder catches up.
  Select a zoom or audio block to reach its delete button in the inspector
  header. In Manual mode, pause and drag the preview to set focus. The webcam
  and annotation controls have their own gestures. Existing captions remain
  editable. Android omits automatic caption generation and desktop motion
  presets. Automatically adding zooms to new takes remains a user setting.
  Dragging and resizing the webcam uses local transforms during each gesture.
  The editor saves the layout on release. MP4 defaults to HD on the emulator
  or FHD on a phone at 60 fps with Quality encoding. Choose HD or FHD,
  24/30/60 fps, and Fast/Balanced/Quality in Export. Choices live in editor
  preferences. GIF controls remain separate. The button stays busy until
  the export settles. Back requests confirmation while rendering and waits
  during publication. On API 37, the split four-second
  fixture exported 240 H.264 frames at 576 × 1280 and 60 fps with AAC audio.
  Back opened the stop confirmation, a second Back dismissed it, and Back
  after completion dismissed the card while leaving the editor open.
  Android Back walks the active flow instead of leaving: it dismisses an open
  menu or dialog, closes the current crop, aspect, rename or export overlay,
  inline tool panel or Settings sheet, or cancels a Home rename/search/
  selection first; from the editor it opens Home, and only Home with nothing
  open falls through to the system. A completed export offers **Open export**.
  On Android 14+ with predictive gestures, the editor reveals an inert Home
  using the library already in memory. Only release invokes the normal Home
  action (pause, save, refresh). Sheets, menus and inline tools follow Back
  progress, and the tour previews the preceding page. Unobstructed Home
  releases the callback so Android can render its own task transition.
  The ruler keeps its labels below the playhead timestamp and omits the
  desktop hover guide. Zoom blocks show a complete icon or depth only when
  they fit. The phone's aspect picker fits the standard presets without
  initial scrolling and preserves the shapes' proportions. Export places
  its only destination in a compact row without altering the export defaults.
  The native status and navigation bars match the app theme while their insets
  keep controls in the safe area. This is app chrome, not a change to how
  Android captures System UI. The header drops desktop-only chrome.
- Settings opens over the current library or editor without replacing it.
  The library drawer and Settings use short transform/opacity transitions
  without background blur. Reduced motion removes translation; Android Back
  walks one step back through Home and editor surfaces (menus, popovers,
  Settings/drawer/cleanup/account dialogs, search, selection, inline rename,
  inline crop/tools, Export, the editor's Home button) before exiting the app.
  Inline rename cancels without saving and stops Escape from closing the Home
  sheet behind it. The Settings
  sheet now follows Home's neutral gray system: a #1c1c1c sheet, #1d1d1d
  category rail, #3a3a3a rules, uppercase micro-section labels, equal-width
  General/Recording/Motion/Dev tabs and teal only on the active tab and the
  selected appearance card. Every settings switch is the vendored Bencho
  Liquid toggle (MIT, bencho.dev/licence): the thumb follows a drag, stretches
  while moving and crosses over at the midpoint; the parent's accepted value
  settles it. Every settings slider is the existing Bencho Wake slider (the
  Dev camera and cursor tuning rows). Both honour reduced motion, and the
  toggle keeps a 44 px target while the visible track stays 30 px.
- First-run onboarding replaces the desktop account/sign-in tour on Android.
  Five pages cover recording, Tap focus, Cut Room, Google sign-in and setup.
  **Continue without signing in** bypasses Google. **Finish setup later**
  opens the library without granting permissions. The normal Explore and Start
  actions require microphone access, live Tap focus and the screen-sharing
  acknowledgment. Replay remembers the acknowledgment. Android still
  requests screen-sharing consent for each take. Recordings
  still stay on the phone until export/share — creating an account does not
  upload them. It stores completion in app settings, uses the same light and
  dark Cut Room palette, and can be replayed from
  **Settings → Recording → Take the tour**.
- Firebase (Android only): the native side owns auth and analytics because
  the renderer's loopback origin changes per launch. Kotlin initializes
  Firebase manually from public client identifiers in
  `android/local.properties` (`tapswoop.firebaseApiKey`,
  `tapswoop.firebaseApplicationId`, `tapswoop.firebaseProjectId`,
  `tapswoop.googleWebClientId` — no `google-services.json`, no secrets in the
  repo; the Google OAuth secret stays in the Firebase console). Blank values
  keep Firebase inert. The bridge gains five Android-only methods
  (`getFirebaseConfig`, `getAuthUser`, `googleSignIn`, `authSignOut`,
  `logAnalyticsEvent`, allowlisted in `scripts/check-parity.mjs`). Desktop
  keeps the upstream Supabase auth untouched. Firebase Analytics automatic
  events (first_open, session_start) plus renderer events (`app_opened`,
  `onboarding_step/completed`, `signin_completed`, `feature_used`) supply
  DAU/retention and per-feature usage in GA4; events carry coarse buckets
  only, never file names or content.
- Phone-first dashboard. The 192 px navigation column became a drawer opened
  from the header, leaving the project card the full viewport width.
- Settings persistence; cursor telemetry sidecar read/write.
- Project save, load, list, rename, trash, preview, and thumbnail cache.
  Project and metadata writes are atomic; thumbnail caching checks revision.
  Android extracts a source frame when WebView cannot compose a thumbnail.
  `loadProjectFile(path)` returns a project document, and trash can remove the
  source recordings a deleted project owned while keeping sources referenced by
  surviving projects or listed as protected.
- Library cleanup: deletion review counts owned and preserved sources, and
  duplicate detection hashes file contents. Android checks saved projects and
  the loaded Studio source before deleting a recording and its sidecars.
  Recordings kept in use appear in an informational notice. Project deletion
  waits for pending saves. If the deleted project is open in Studio, its edit
  stays available there and can only be saved as a new project explicitly.
  Studio autosave and returning Home cannot recreate it in the library.
  `chooseRecordingsDirectory` reports "canceled" because Android recordings
  stay in app-private storage.
- Reconnecting a project whose recording is missing (`relinkProjectRecording`):
  SAF picker, metadata probe, edit-length validation, atomic path update, then
  the loaded project is returned to the editor.
- Missing-permission flow emits `onRecordingPermissionsRequested` so the
  renderer shows its permission banner; runtime prompts still happen when a
  take starts.
- Android document picker for supported video and audio files. Selected files
  are copied into app storage. Project import works when its source video is
  already in Recordly's app storage.
- Recording library listing (`listRecordings`) for the editor's Clips panel.
- Appending a recording to the open timeline (`importRecording`): compatible
  clips use a lossless MP4 sample copy. For mixed formats, AndroidX Media3
  encodes a new H.264/AAC source on-device at the first clip's frame size.
  Other aspect ratios are centered without stretching or cropping. Clip audio
  and tap telemetry follow the join, and the source files are unchanged.
- Video wallpapers chosen through the page's own `<input type="file">`
  (`WebChromeClient.onShowFileChooser` → `importWallpaperVideo`). The `File`
  is uploaded over the export byte channel and stored under
  `media/imported-wallpapers/`.
- Raw byte export stream, `readLocalFile` byte hydration, and saving an export
  to `Movies/TapSwoop` (or `Pictures/TapSwoop` for GIFs) via MediaStore.
  A gallery save failure keeps the rendered temp so **Save Again** can retry
  without encoding a second time.
- Project previews enumerate every media reference in the document (video,
  webcam, audio, video wallpaper), so library cleanup does not treat a project
  as having no dependencies.

### Android MP4 export

The Android renderer uses WebCodecs for video and the local MP4 muxer for
audio. Unedited AAC can pass through, including a split that leaves every
sample in place. Audio edits, cuts, gaps and speed changes use the offline
timeline mixer and AAC encoder. Desktop FFmpeg IPC is unavailable in this
host. An expected audio track with zero encoded packets fails before publication.
Use the container start as the shared origin: the embedded mic can start
later than the screen. Preserve that delay on AAC passthrough and place the
decoded track at its source offset **before** mapping edits and speed changes.
When mixing edits, a short in-memory WebCodecs round trip measures whole
packets of encoder delay once per format. Discard only confirmed priming
packets, keep the decoder configuration and drain the tail. This probe
never plays sound or uses the recording. Android reads the source dimensions
from video metadata at export time, even before the first Pixi frame is ready.
For variable-rate captures, repeat frames reuse the uploaded screen texture.
Only an effect-free scene with a static background can reuse a finished frame;
each output timestamp still goes through the encoder. Android limits the
encoder backlog to 24 frames and samples intermediate rendering progress at
most every 100 ms. Export diagnostics include the audio processing time.

## Open work

- Floating controls **during** capture destroy the Sileo setup `WebView` and
  mount the native `HalogenTimerView` inside the compact system overlay window
  (40dp pill height, 1px `#535159` outline, `#19171F` capsule, 30 fps Halogen
  dot wave and pause-aware `m:ss` timer; zero Chromium renderer or JS heap
  resident during the take). Tapping it opens a **separate controls panel
  window** (Pause/Resume, Stop, Hide) anchored below/above the pill and clamped
  to the display, which fades and scales in inside its fixed-size window — the
  pill's window is untouched, so opening controls cannot move or wiggle it. The
  pill is draggable: `OverlayRoot` treats it as a drag handle and applies at
  most one window move per animation frame; its position persists as display
  fractions (`hudCenterX/Y`) across takes and app restarts, and dragging
  dismisses an open panel. The HUD windows deliberately do **not** use
  `FLAG_SECURE`: both the API 37 emulator and the tested Nord 5 paint secure
  overlay windows as a window-sized black patch inside MediaProjection
  recordings, which looked like a hole punched through the captured content.
  Without the flag the take shows the counter exactly as it floats (the real
  pill/panel over the content). A counter-free take is available by choosing
  the single app in the Android consent dropdown. **Hide** dismisses the HUD
  for a take (the notification remains as fallback).
- Camera capture is verified on the API 37 emulator and the Nord 5: a valid
  1280×720 H.264 `<take>-webcam.mp4` with rotation −90, the `-webcam.json`
  offset, and a decoded 720×1280 bubble in the editor (including after the
  late recorder echo). A pause/resume take joins two camera parts into one
  track and preserves the display matrix. Exported-video compositing of the
  camera track uses the upstream renderer path; an export check of a camera
  take on the phone is still open.
- Real-device checks of the Sileo setup, the centre-to-top entrance, outside
  tap, permission flow, notification handoff, microphone level and capture
  synchronization.
- TalkBack traversal of the overlay WebView. The page uses real buttons and
  labels; only the WebView node was observed in UIAutomator so far.
- Sensitive screens that hide non-system overlays (Settings is one) hide the
  setup while they are in front. A heads-up notification can cover it briefly.
  This is Android overlay policy, not a capture or renderer failure.
- Real-device preview smoothness after the canvas-copy fix; the API 37
  emulator is decoder-bound on a 576×1280 60 fps source even though paused
  frames are full resolution.
- Mixed-format append can be slower than sample copy and requires device
  support for decoding both sources and encoding the project's frame size.
- Replace the Android build's forced development flags with a local recorder
  permission gate before release.
- Emulator ANRs seen during verification coincided with host memory pressure
  (the system process itself stopped responding); reproduce with host headroom
  before treating one as an app bug.
- The dashboard card's folder assignment is in the card's options menu on
  touch, so there is no hover-only control to hunt for.
- Real-device validation of touch telemetry accuracy; model downloads, cloud,
  and auto-updates.

### Google Play submission

- The app currently targets API 35. As of November 2026,
  [new phone apps must target API 36 or higher](https://support.google.com/googleplay/android-developer/answer/11926878).
  Recheck the requirement at submission and test capture on a release build.
- Keep the per-session Android screen-capture consent. Declare the
  [`mediaProjection` and `microphone` foreground-service use](https://support.google.com/googleplay/android-developer/answer/13392821)
  in Play Console.
- Tap-based auto-zoom uses `AccessibilityService`, not an accessibility tool
  for disability support. If shipped, it needs a
  [Play declaration, listing disclosure, prominent in-app disclosure and affirmative consent](https://support.google.com/googleplay/android-developer/answer/10964491).
  The tour now offers **Finish setup later**. Review the disclosure
  and consent flow before submission.
- Play distribution does not grant additional capture privileges. Do not
  advertise status-bar or notification-shade support until validated on devices
  with privacy settings unchanged. See the [Nord 5 comparison procedure](../docs/MOTION-PARITY.md#next-systemui-capture-check).

## Verification

### Recording load (2026-12-18)

In an API 37 emulator take, freezing only the floating timer's presentation
while capture continued reduced main-app + WebView CPU on a static Settings
screen from 199% to 13% of one logical core. The recorder WebView was still
animating even though Settings suppressed the overlay in the recording. The
production HUD now uses synchronized opacity tracks at the Halogen reference
cadence (36 steps per 1.2 s), updates the clock once per second and stops
setup permission polls during a take. The editor remains available for the
notification stop handler. Tap focus also coalesces repeat content changes
in covered windows and bounds child queries during snapshots and recovery
([details](../docs/MOTION-PARITY.md#tap-focus-during-continuous-content-changes-2026-12-18)).

A matched adjacent before/after pair after an emulator reboot
(`0f12a4ac` → `a34c1947`, 720×1600, Tap focus on, microphone off, debugger
detached for sampling): combined app, WebView and telemetry CPU dropped
from 84.2% to 30.4% of one core over six still seconds, and from 97.0% to
49.7% over 12 alternating 535 ms Settings swipes. Settings reported 163/343
versus 135/386 janky frames, p95 65 versus 34 ms, and 38 versus 7 slow UI
thread frames. Whole-take bounds snapshots fell from 19 to 16 with both
subsequent row taps matched in the cache both times. An earlier pair before
the tap-cache changes (`0f12a4ac` → `709448de`) measured 192.5% → 103.6%
idle and 156.2% → 104.7% scrolling; host load changes absolute emulator
numbers. The emulator uses software AVC; these observations do not establish
Nord 5 performance. See
[recording load](../docs/COMMANDS.md#recording-load-emulator-or-phone)
for the passive device check.

The final integration build `a34c1947` adds the coalesced background tap
cache, bounded child queries and Chrome cold-start probe fixes. On the same
emulator it passed the recorder renderer checks, both Settings taps with
pause/resume telemetry, real-overlay wave/freeze and Pause/Resume/Stop with
editor handoff, and `--apps --rapid` (all 11 taps, nine fitted visits, no
main-thread stall). After a host-load Settings ANR, a reboot cleared the
emulator before the final paired timing run and a repeat of the real-overlay
HUD handoff check. The same APK is installed on the Nord 5; its four
preserved project, recording and sidecar files still match the SHA-256
baseline and no projection is active. A phone before/after lag measurement
still needs a take approved on the phone.

### Camera motion and filter visibility (2026-12-16)

The [rendered Clock comparison](../docs/MOTION-PARITY.md#rendered-android-comparison-2026-12-16)
covers the four-key take with webcam and microphone. The 1,331-frame export
passed the 60 fps timestamp and visual travel checks. An Intel emulator GLES
issue made the recorded layer transparent whenever a blur filter was active.
`vite.android.config.mjs` changes Pixi's stencil setup order at build time:
allocate storage before attaching it. Recheck this when updating Pixi.
The physical Nord 5 measurements in this repository predate this build.

### Tap focus reliability (2026-12-16)

On the Nord 5, Android's Accessibility page showed Tap focus as "Not working"
after it had been turned on. `dumpsys accessibility` and the system log showed
the service in `mEnabledServices` but also in `mCrashedServices`: the service
was bound in the WebView editor's process, and when that process was killed or
distressed, Android marked the service crashed and waited for the user to
toggle it. The bridge only checked the Settings switch, so the app kept saying
Tap focus was on. This is a known behavior of OEM battery management on
OnePlus/ColorOS Android 16, not just this app.

The accessibility service and a private `ContentProvider` now live in the
separate `:telemetry` process. Capture sends its session clock, pause/resume,
screen size, origin alignment and sample reads through that provider. A bad
node event cannot crash the service. On the API 37 emulator:

- `app.tapswoop.android.debug:telemetry` (~140 MB virtual / lightweight RSS) and
  the WebView process ran separately; `kill -9` of the WebView process left the
  service bound and `Crashed services` empty. A fresh activity reconnected with
  `trusted:true, enabled:true, connected:true`.
- Disabling the service in settings changed the bridge result to
  `trusted:false, enabled:false, connected:false`, logged `service disconnected:
  unbound`; re-enabling logged `service connected` and returned true again.
- A native take with two real Settings taps (`Network & internet`, then
  `Display & touch`) produced two click/mouseup pairs in its sidecar. The
  center coordinates were 0.5, 0.3034 and 0.5, 0.8796; both full-width rows
  had normalized height 0.0906. The dump helper unbinds and rebinds the
  emulator's accessibility services during its temporary UiAutomation session;
  the telemetry process kept the session state through those rebinds.
- `node dev/verification/tap-focus-ui-check.mjs` verified the Home warning and
  RecorderSetup row in Chrome, including the live switch from off to active.
  The packaged onboarding, Cut Room and recorder UI gates still pass at 360,
  390 and 430 px.

The switch, connection and capture results are distinct. An enabled but
disconnected service gets **Fix**. On the Nord 5 the 18:01 and 18:03 tests
both saved empty tap files before OxygenOS killed the app and its tracking
process on swipe-away. The later `Crashed services` entry alone cannot
explain those misses. Android rebound the service at 18:04:22. A diagnostic
take at 18:16 showed the event stream was reaching the service, but two Play
Store tabs were dropped because their `isSelected` flags had not updated when
the selection event was read. The revised resolver accepted all three Play
Store tabs on API 37 fixtures and on a real Nord 5 take at 18:42; the dock
launch, Apps, Games and Search all produced paired clicks with no warning.
`verify-telemetry.mjs --empty`, `--interrupt` and `--pause` cover the save
notices and clock recovery.

A later Nord 5 take (`20261216-184836-47e7f7`) showed the Play Store profile
panel opening at about 14.6 s with no corresponding tap sample. Its counters
had `clicks=1, noClickSource=1`: the click arrived while the panel transition
had invalidated the source node. The service now keeps up to three
pre-transition snapshots of clickable bounds keyed by node ID (in memory,
during active capture only) and recovers a source-less click from the event's
node ID. On the phone, six profile taps matched the cache (`cacheMatch=6`);
a forced source-less build recovered all six (`cachedSource=6, clicks=6`)
with the expected `(0.8888, 0.0857)` bounds. That APK was `a546c9b1…2faf53903`.

The 22:54 and 22:55 Nord 5 takes exposed a separate failure: both tap files
were empty and the last take had **zero accessibility callbacks** despite a
bound service. After a process restart and a Settings toggle, two Android
16 bindings could share one client. A late reset from one invalidated the
other without `onUnbind`. The recorder now checks `getServiceInfo()` for a
live click subscription, including at the start of each take. On Android 16
it labels every framework main-executor initialization task, checks again
after binding settles, and retries the initialization once if the user still
has this service enabled and Android still lists it as bound. After that
retry it waits for an actual callback before reporting connected. Final APK
`d7c48bcb…9bcf5979` (94,324,192 bytes) preserved all eight existing Nord 5
files; it passed startup/late reset checks, three consecutive real six-tap
takes with six matching zooms, and all emulator telemetry and auto-zoom
verifiers. See `docs/MOTION-PARITY.md` for the reproduction and verification.

The next user take (00:26) still saved no taps: it passed the start check,
then received only five callbacks in 18.76 s with no bind/unbind or kill in
Android's event log — a reset arriving after startup. The service now
retains the initialization runnable and a watchdog re-checks the live
subscription every second for the life of the binding, replaying it only
while Tap focus is still enabled and listed as bound, and reports connected
again only after a real callback. A heartbeat also logs the main thread's
stack if event handling stalls over 2.5 s instead of failing silently.
Watchdog APK `bb459bbd…79b48cd` (94,328,652 bytes) is installed in place on
the Nord 5 and emulator with all 12 existing phone files intact. A reset
injected **during** a live Nord take logged `subscriptionLost=1`, recovered
to trusted inside the repair window, and still saved all six taps with six
matching zooms; the same reset while idle was repaired before the next take.

The following user take saved six taps but missed both Play Store profile
taps: the clicks arrived source-less during the panel transition and only
one bounds snapshot had succeeded (`cacheSnapshots=1, mainStall=1`). The
saved stall stack showed launcher-label loading (`loadLabel` for every
app) blocking the service main thread on the first Home event of a fresh
process. Labels now load once on a background thread, preloaded at
connect. Snapshot builds are breadth-first, time-boxed at 800 ms, and
keep partial bounds on timeout; a broader concurrent builder was tried,
flooded the target app with node requests, and was reverted. Source-less
clicks re-ask for their source at +100/+550 ms and finally search the live
windows for the tapped node ID behind its panel. Final APK
`30a5438a…df3254` (94,337,508 bytes) passed warm and cold Play Store takes
6/6 with no stall, the mid-take reset injection 6/6, and preserved all 14
existing phone files. See `docs/MOTION-PARITY.md`.

On API 37, `node dev/verify-audio-export.mjs --motion --delayed` preserved all
172 source AAC packets and their timestamps through a split (first packet
315 ms). Adding `--mute` forced a mix and silenced the second clip. The
encoder introduced 2,048 samples of delay at 48 kHz; compensating restored
the tone onset from 379.125 ms to **336.5 ms**, matching the source. Both
exports had 240 frames at 60 fps, 576×1280. Immediately after reopening, the
old exporter had used the 1280×720 placeholder despite 360×800 metadata.

The floating HUD on the same emulator stayed at (298, 132), 236×128 px
while its separate panel opened. Pause, resume, stop and editor handoff
completed. A separate camera take retained its upright 720×1280 bubble and
−90° track rotation across pause/resume.

The Cut Room debug APK was built and installed on the API 37 emulator. APK
metadata reports `TapSwoop` and `app.tapswoop.android.debug`. On the new package,
the microphone verifier passed fresh capture consent, notification pause/resume
and stop, and editor handoff. The resulting MP4's audio and video tracks ended
5 ms apart; AAC averaged about 119 kb/s. This checks track-end skew, not
physical-device microphone sync.

The old and new debug packages were installed side by side. Home's
**New recording** opened the native recording HUD, and the HUD's **Home**
returned to Cut Room. The four-tap auto-zoom take exported through the new
**Export → Save to device** control and appeared in `Movies/TapSwoop/`.
Home's **Import** reopened that MP4 through the Android document picker and
loaded the preview from a byte-identical copy in app storage.
See [Motion parity](../docs/MOTION-PARITY.md#cut-room-regression-check).

`node dev/verify-cut-room-ui.mjs` exercises the packaged renderer at 360, 390,
and 430 px with fixture media and a test bridge for library data and pickers.
`node dev/verification/settings-revamp.mjs` adds the Settings surface checks:
the dark sheet is #262626 with a #1d1d1d rail and #0d5a5e active tab, four
equal tabs, six 178 px Wake sliders, a Liquid-toggle drag crossing false to
true, keyboard activation, and a reduced-motion toggle with no track
transition. The capture and export verifiers below exercise the actual Android host.
`node dev/verify-onboarding-ui.mjs` covers the TapSwoop tour at the same
widths: all five pages (including the Google account step's unconfigured
fallback), required microphone, Tap focus and screen-sharing
gating, the disabled Explore/Start actions, no Skip or Escape dismissal,
completion, one-time persistence, Settings replay, Back, dark mode and reduced
motion.

On the API 37 emulator the real APK opened the tour after install. Android Back
on page 1 left the tour open; on later pages it moved one page back. The
microphone row opened Android's real prompt; allowing it changed the row to
**Allowed**. Enabling the accessibility service changed Tap focus to **On**.
**Start recording** and **Explore library** remained disabled until the
screen-sharing row was confirmed; then Start handed off to the native recording
HUD. The Nord 5 also showed the tour on install; it
is left on page 1 with completion reset, so the next launch presents it. The
font scale 1.3 layout was checked on the emulator and restored to 1.0.

### Editor preview and filmstrip (2026-11-23)

Playwright screenshots omit the WebView's WebGL layer; preview evidence must
come from `adb screencap`. On the API 37 emulator the paused editor showed the
first frame at 0:00, the frame at 4.1 s after playback, and four filmstrip
thumbnails. That build exported the open project as 576×1280 H.264 at a
constant 60 fps (932 frames, 0.0007 ms maximum frame-interval error).

Three Android-specific behaviours were fixed:

- Pixi's `VideoSource` uploads black frames in this WebView. The preview now
  copies each decoded frame through a 2D canvas before creating the texture.
  The copy is capped at 960 px on the long edge while frames advance, and
  returns to the full source resolution when paused.
- A cold WebView can report `HAVE_ENOUGH_DATA` at t=0 without presenting a
  frame, which left the preview transparent until the first Play. The
  transport seeks 1 ms inside the first frame once (`loadeddata`/`canplay`,
  with retries while the initial seek settles).
- Filmstrip extraction waits up to 20 s per decode and retries once before the
  clip falls back to its color; the earlier 8 s timeout could leave a flat
  clip on the emulator.

`previewFrameTexture.test.ts` covers the Android canvas path, stable texture
reuse, per-update frame refresh without `requestVideoFrameCallback`, and the
playback cap with full-resolution paused frames.

On the Nord 5, the latest `20261216-184836-47e7f7` project had six Play Store
tab taps and six fitted zoom blocks, each starting exactly 250 ms before its
tap. The sidecar and video clock were aligned; preview playback was not.
Before the fix, `requestVideoFrameCallback` gated canvas uploads and a 6.2 s
sample dropped 131 of 275 decoded frames while copying only ~19 frames/s. The
same MP4 played smoothly in a standalone hidden video. After the fix the
preview updated from the canvas on every composed frame (about 1.3 ms per
copy), ran through the full zoom sequence with zero new dropped frames and
matched real time after startup. Existing project and recording files stayed
byte-identical across the in-place install and tests. The final APK
(SHA-256 `c69adb6d…cd236d229`) is installed on the Nord 5.

`node --test bridge/bridge.test.mjs bridge/android.test.mjs` runs 9 tests:
export byte transport, whole-buffer saves, upload abort, wallpaper upload,
local file hydration, and microphone discovery. The renderer build and debug
APK build pass in this workspace.

`node dev/verify-editor.mjs` drives the running debug app through the same
flows: it asserts the recording library is non-empty, concatenates two
same-format recordings and checks the joined duration, and uploads a `File`
through the wallpaper channel. `node dev/verify-token.mjs` proves project media
URLs persist without the loopback token and are re-authorized on load.
`node dev/verify-capture.mjs` records a microphone take through the notification
pause/resume/stop path and checks the editor opens it. `node dev/verify-telemetry.mjs`
enables the accessibility service, records a take while tapping real Settings
rows, and asserts the sidecar contains normalized click/mouseup pairs.
`node dev/verify-capture.mjs --interrupt` checks a system-revoked take opens in
the editor and the Record button stays on-screen for a fresh, separate take.
`node dev/verify-export-save.mjs` verifies retry after an induced save failure:
the rendered bytes survive, and the retry produces one visible gallery copy.
`node dev/verify-mixed-append.mjs` passed on the API 37 emulator: landscape
640×360 appended to portrait 360×640 without cropping, two same-size H.264
clips with different profiles joined, and audio after a silent clip was
preserved. The mixed cases joined at 2,000 ms; the compatible path reproduced
all input frame hashes. The test also checks the shifted tap coordinates and
that input files remain byte-for-byte unchanged.
`node dev/verify-autozoom.mjs` records four Clock keypad taps and one swipe,
then asserts four fitted zoom regions matching the tap targets, a 200 ms lead,
adaptive depth, a wide beat between regions, and no region for the swipe.
`node dev/webview.mjs eval dev/check-codecs.js` reports WebCodecs encoder
support for the installed WebView.

`dev/verification/` holds the verification artifacts. The touch policy also
has unit coverage:
`cd recordly-upstream && ./node_modules/.bin/vitest run src/components/video-editor/touchZoomPolicy.test.ts`.
`cd recordly-upstream && ./node_modules/.bin/tsc --noEmit` is clean. A denied
MediaProjection dialog now resolves `canceled:true`, stops without a browser
fallback, and a retry reopens the dialog (probed on the API 37 emulator).

### Library, relink, and events (2026-11-19)

A feature pass against the renderer's real call sites found four flows that
were failing on fallback values, plus two events that could never arrive:

- `loadProjectFile` was not dispatched. It now loads an explicit path (used by
  the token verifier and by callers that already resolved one) or the current
  project.
- Library cleanup called `reviewProjectDeletion`, `findDuplicateRecordingSources`
  and `trashProjectFiles({includeSources:true})`. The first two now answer with
  real counts/content hashes, and project trash deletes sources only when no
  surviving project or protected path references them. Source deletion removes
  the video and every sidecar suffix in `discardFiles.ts`.
- `trashRecordingSources` now deletes a selected raw recording plus sidecars,
  refuses paths outside the recordings directory, and keeps protected paths.
- `chooseRecordingsDirectory` answers `canceled:true`; Android has no folder to
  pick and the settings row no longer raises an error.
- `relinkProjectRecording` was unimplemented. It now opens the SAF picker,
  probes the replacement, rejects one shorter than the project's clips require,
  updates `videoPath` atomically, and returns the loaded project.
- `showRecordingPermissions` emits `onRecordingPermissionsRequested` so the
  renderer's permission banner appears.
- The countdown and session events were emitted with IPC names
  (`countdown-tick`, `recording-session-changed`) while the shim subscribes by
  API name (`onCountdownTick`, `onRecordingSessionChanged`); `emit` drops
  unsubscribed channels, so both were dead. They now use the API names and were
  observed end-to-end (`3,2,1,0` ticks and a session payload).

Verified on the API 37 emulator with scratch projects and recordings: review
counted 2 owned sources and 0 preserved, trashing one project deleted its source
while keeping a protected source, content-hash duplicate detection grouped
identical copies and shrank after a delete, relinking a missing 5 s project
succeeded, a 60 s project rejected a 13 s replacement, and the permission event
fired. Scratch artifacts were removed afterwards.

Still deliberately on fallback: auth/cloud/announcement methods (offline
sideload), `storeMicrophoneSidecar` (native capture embeds microphone audio in
the MP4), and unused desktop helpers.

### Floating frame and touch zoom (2026-11-20)

The Windows reference keeps the captured window inset on a wallpaper and zooms
the whole composition around interactions. Android had the wallpaper setting but
padding and corner radius were zero, so exports filled the frame and the effect
was missing.

New takes now start with a floating-frame composition:

- wallpaper `/wallpapers/sonoma-dark.jpg`
- linked padding `35` — 7% per side, so the captured screen occupies ~86% of
  the frame width. That is the measured width of the Windows reference
  (`analysis/bounds_keyframes.json`: 132..1787 of 1920).
- corner radius `3%` with `shadowIntensity: 0.6`, background blur off

The values live in the editor-preferences seed and in a one-time migration
(`recordly.android.touchFrameMigrated.v3`) for existing installs. A renderer save
sets the migration marker, so later user look changes are not overwritten.

Existing projects are migrated the first time they are opened: a project with
uniform padding 0 or 20, or the v2 default 75 when its `touchFrameMigratedV2`
marker is present, gets the look in memory (a custom wallpaper is kept), and
saving it writes both the look and the `touchFrameMigratedV3` meta flag. A
different padding or corner radius is treated as a user choice and preserved;
after the migration, a user's saved look wins, including an intentional
full-frame choice.

Touch auto-zoom is tuned to the reference's motion and to the way touch input
actually arrives:

- **Lead 200 ms.** Desktop blocks are centred on the click, so the camera is
  fully zoomed ~800 ms before the click while the pointer travels. Touch has no
  pointer, so the zoom now starts with the tap. Measured regions start exactly
  200 ms before their tap (`autozoom-report.json` → `checks[].leadMs`).
- **Adaptive depth.** The focus clamp at 1.25× can only centre the middle 20% of
  the screen, so edge taps used to be pulled toward the centre. Depth 1/2/3
  (1.25×/1.5×/1.8×) is chosen as the shallowest crop that keeps the target
  within a tenth of the frame. Central taps stay gentle; top and bottom rows
  still zoom. An extreme edge row cannot be centred without a ~9× zoom or
  uncovering the stage, so its rendered offset is capped at ~0.22 frame.
- the **Focused** preset exactly: **200 ms in / 285.7 ms out**, with the standard
  Recordly spring
- classic framing and disconnected regions stay enabled

Verified by exporting at 576×1280 60 fps: the screen sits at ~86% width on the
wallpaper, zooms in on a tap over ~400 ms, holds, and returns over ~350 ms.
Evidence: `dev/verification/p0-final.mp4`, `p0-8.1.png` (wide),
`p0-8.5.png` (tap zoom), `p0-16.9.png` (1.5× tap), and
`autozoom-report.json` (lead/depth/focus checks). Padding A/B against the
reference: `p0-padding-ab.png` — reference (86%), old 75 (70%), new 35 (86%).

### Capture and export reliability (2026-11-20)

A reliability pass on the paths that made takes inconsistent:

- **Stale stops.** Starting a take clears `lastOutput`/`recoverable`, so a stop
  after a failed or denied start answers "No screen recording is active"
  instead of handing back the previous file. A second stop after a finished
  take still returns the same path (idempotent).
- **Microphone failures.** A cleanup/EOS failure no longer disables the mic for
  the rest of the take. `hasSamples` validates the AAC track with MediaExtractor,
  so a segment with valid samples is kept even if `muxer.release` logged a
  problem. The unavailable toast fires at most once per take.
- **A/V tail.** The microphone now runs through the video drain instead of
  stopping at the EOS request, and the join drops audio past the final video
  frame. The 263 ms end gap that failed the gate is gone: the latest paused
  take is **-16 ms** (audio 16 ms longer), a 5.3 s take 4.8 ms, and a 172 s take
  0.7 ms. `verify-capture` asserts `|delta| <= 250 ms` and >= 115 kbps audio.
- **Segment drain.** The per-segment deadline is 10 s (was 5 s). A segment that
  still misses it leaves the scratch directory in place for diagnosis instead
  of being deleted silently; the finished segments are still joined.
- **Export integrity.** `finalize` compares the file length to the close-time
  high-water mark (canonical paths), rejects empty/truncated output, and
  restricts `outputPath` to `media/exports`. Caption sidecars use the filename
  stem, and `export-temp` files older than 24 h are swept on install.
- **Telemetry fallback.** A video without a sidecar returns no samples unless a
  take is in progress, so an old or imported video can no longer inherit the
  last take's taps.
- **Foreground service.** If `startForeground` fails, the take aborts instead of
  continuing without the notification that is the only stop control.
- **Consent watchdog.** Detaching the activity releases the consent latch, so a
  destroyed activity can no longer park the single finalizer thread for the
  10-minute timeout (which also delayed a projection-revoked stop).
- **Media index.** `MediaRegistry.saveIndex` writes through `AtomicFile`, so a
  crash or partial write cannot leave a truncated link index that the next
  launch discards wholesale.

Probed on the API 37 emulator: double stop returns the same path; stop after a
denied consent returns "No screen recording is active"; an imported wallpaper
returns 0 samples after a take with 2 taps; an outside-exports target is
rejected; a 100-byte stream truncated to 10 bytes is rejected; and a normal
18.25 s export still finalizes (4.08 Mbps, 128 kbps audio). Evidence:
`dev/verification/p1-reliability.json`, `p1-export.mp4`.

### Windows-recording parity (2026-11-19)

The reference `portfolio.mp4` recorded/exported by Recordly on Windows measures:
1920×1080, H.264 Main, **60 fps CFR**, **37.6 Mbps**, stereo AAC 317 kbps,
81.05 s, with a rendered cursor and a wallpaper/browser composition. The bitrate
matches Recordly's own quality formula exactly (`1920 × 1080 × 60 × 0.3 bit` =
37.3 Mbps), which identifies the export recipe as **Original resolution +
Quality + 60 fps**.

Android now defaults to that recipe:

- **Export defaults** — `advancedExportSettings: true`,
  `exportEncodingMode: "quality"`, `mp4FrameRate: 60`, resolution FHD
  (`864×1920` at the phone's portrait aspect). Emulators report only 720p-class
  WebCodecs H.264, so they default to HD (`576×1280`) instead of failing at FHD.
- **Final-frame duration** — MediaMuxer repeats the previous sample interval for
  the last video frame. After a static stretch that held the last frame for
  ~0.86 s, the container was ~0.9–1.3 s longer than the audio, and the editor
  treated the tail as extra video with no sound. The join now writes one short
  duplicate of the last encoded sample at the next frame interval, bounding the
  tail to ~33 ms. Verified: a new pause/resume take has video 14.363 s and audio
  14.227 s (**136 ms**, previously 1.3 s), and the first post-fix take was
  3 ms apart.
- **Microphone quality** — AAC capture raised from 96 to **128 kbps**
  (`verify-capture` now asserts ≥115 kbps and A/V delta ≤250 ms).
- **Consent denial** — a dismissed MediaProjection dialog previously fell
  through to browser capture and produced a second, misleading WebView error.
  A denial now resolves `{success:false, canceled:true}`; touch hosts stop
  cleanly and a retry opens a fresh dialog. Other native failures surface their
  real message instead of being treated as a cancellation.
- **Entire-screen selection** — the Android 14+ consent dialog defaults to
  "Share one app". The recorder needs **Share entire screen → Share screen** for
  tap coordinates and the full demo to line up; the HUD's source row reports
  "Screen 1 (Primary)". The system dialog cannot be preselected by the app.

Honest parity limits: Android captures the microphone, not system audio, and
the microphone is mono, so Windows' stereo 317 kbps mix cannot be reproduced;
raw capture is VFR (frames on screen change) while export is 60 fps CFR; and the
emulator's H.264 encoder caps output at 720p-class. Real phones are expected to
use the FHD/Quality/60 default. Android renders touch rings rather than a mouse
cursor by design.

Evidence: `dev/verification/win-portfolio/` (reference frames),
`dev/verification/fresh-export-hd60.mp4` (576×1280 60 fps, Main, 128 kbps,
video/audio within 34 ms), `dev/verification/capture-result.json` (`avSync`).

### Mobile shell (2026-11-19)

The editor was a desktop three-column layout. At 411 px the top row measured
[64 px rail][320 px inspector][19 px preview], so the video was invisible and
the settings card covered the screen. The dashboard had the same problem: a
192 px navigation column left a 207 px card, wrapping "Your projects" and
squeezing every project card.

The app is now portrait-first:

- **Editor** — the inspector is a slide-over drawer (width `min(320px, 100vw -
  5rem)`) opened from the tool rail, with a header close button and a tappable
  backdrop. It starts closed, so the preview keeps the full width beside the
  64 px rail. At 411 px the preview canvas is 251×557 (was 0×0).
- **Timeline** — touch uses a 28 px axis, 48 px clip row and 28 px zoom lane,
  shrinking the panel from 188 px to 121 px so the preview gains the space.
- **Header** — the left group gets `minmax(0, 1fr)` instead of 7 px, decorative
  separators are removed, and the project name wraps to two lines. Upgrade,
  Feedback and account controls that only make sense on desktop are hidden.
- **Dashboard** — the library navigation is a drawer opened from a header
  button; the project card spans the viewport (395 px at 411 px width).
- **Dialogs** — the Publish sheet, the editor Settings dialog, and the
  dashboard Settings page all fit 411 px with internal scrolling; no desktop
  width assumptions remain in their layout.
- **System bars** — the activity remains edge-to-edge, but `MainActivity` pads
  its root view with the status/navigation/cutout/IME insets, so the header is
  no longer under the clock and the timeline clears the gesture bar.
- **Orientation** — `MainActivity` is locked to portrait, matching the layout
  that was tuned and verified.

Verified on the API 37 emulator at 411×914: the preview renders and plays, the
inspector opens from every rail icon and closes via X or backdrop, the dashboard
shows full-width project cards with thumbnails, both drawers open and close, and
the export/settings dialogs fit. Evidence:
`dev/verification/mobile-editor-final2.png`, `mobile-editor-playing2.png`,
`mobile-drawer-open-2.png`, `mobile-dashboard-3.png`,
`mobile-dashboard-nav.png`, `mobile-dashboard-settings-2.png`,
`mobile-export-dialog.png`, `mobile-settings-dialog.png`.

Remaining polish: real-device validation is pending.

### Mobile settings (2026-11-20)

The editor and dashboard settings now hide desktop-only surfaces on touch:

- `ApplicationSettings` (taskbar/Dock, launch at login) is not rendered.
- Updates, Shortcuts, and Account categories are removed from the tab list.
- The Storage folder pickers are hidden; Android keeps recordings/projects in
  app-private storage and the library is the entry point.
- General keeps Appearance and Language; Recording and Motion keep their
  controls.

Verified on the API 37 emulator at 411 px: the dialog tabs are General,
Recording, Motion, Dev (debug only); General shows Appearance and Language only,
with no taskbar, updates, shortcut, account or folder rows. Evidence:
`dev/verification/settings-mobile2.png`.

### Project cards on touch (2026-11-20)

Project cards no longer render the hover-only "Add folder" pill on touch.
Folder assignment moved into the card's ••• menu as a checkable list, and the
folder chips still remove an assignment with a tap. `tsc` and the renderer build
pass; the emulator click-through was blocked by host memory pressure (see
Verification limits).

### Auto-zoom on touch (2026-11-19)

Auto-zoom is the app's key feature, and several desktop assumptions broke it on
a phone:

- **Taps merged.** Clicks within 2.5 s became one zoom region, so a demo that
  tapped every second or two zoomed once and never zoomed out between taps.
- **Auto-apply was skipped.** The hook required `ui.isPreviewReady`; at 411 px
  the editor preview collapses to a 0-width canvas, so the flag never flipped.
  A latching ref then treated the take as already handled. This is why some
  takes had no auto zooms until the button was pressed manually.
- **Framing followed the cursor.** Auto regions used cursor-follow framing, so
  scroll positions (which the accessibility sampler emitted as `move` samples)
  could pan the camera during a zoom.
- **Connected zooms** kept the camera between nearby taps instead of returning
  wide.
- **System UI taps zoomed.** The notification's Stop/Pause taps were recorded
  as interactions and produced a zoom at the end of every take.

The touch policy now is:

- **Telemetry is tap-only.** `TYPE_VIEW_SCROLLED` produces no samples, and events
  from SystemUI, permission controllers, and Recordly's own package are ignored.
  The recording still shows the swipe; it just does not drive zoom.
- **One region per tap.** `touchZoomPolicy.ts` passes `mergeGapMs: 800`,
  `padMs: 450` and a 360 ms trailing reserve to both auto-apply and the
  "Apply auto zooms" action. Taps under 800 ms apart (typing, double taps) still
  merge; every other tap gets a 2 s region with room to zoom in and out.
- **Tap-anchored framing.** `connectZooms=false`, `zoomClassicMode=true` and
  `zoomMotionBlur=0` are part of `TouchPresentation`, so the camera stays on the
  tapped view, returns wide between taps, and text stays crisp.
- **Auto-apply runs without a preview.** On a touch host the ready gate needs
  only the media duration and an initialized clip; the skip no longer latches.

A separate capture fix came out of this work: `moveTaskToBack(true)` is a no-op
when Recordly is the root of its task, which is the normal cold-start case, so
the recorder stayed on screen and recorded itself. It now calls
`moveTaskToBack(false)`.

Verified on the API 37 emulator with three Settings taps (~5 s apart) and one
swipe: the recording produced exactly three regions, each 2 s and covering its
tap; the swipe and the notification Stop tap produced none. A separate
telemetry project re-generated a depth-1 region through the UI, confirming the
touch depth. Evidence: `dev/verification/autozoom-report.json`,
`pad75-3.5.png`, `pad75-5.0.png`, `pad75-6.5.png`, `pad75-in-sheet.png`,
`pad75-out-sheet.png`, `pad75-zoom.mp4`. Regression:
`node dev/verify-autozoom.mjs` and four unit tests in
`recordly-upstream/src/components/video-editor/touchZoomPolicy.test.ts`.

The preview is visible by default now, so zooms can be judged live; opening the
settings drawer covers it until the drawer is closed.

### Touch presentation (2026-11-19)

Taps used to inherit Recordly's cursor rendering: the editor and exporter drew
the selected cursor artwork at every tap position, so a mouse arrow appeared in
the final video even though no pointer was ever used. Android telemetry comes
from accessibility click events, so the correct visual is a touch indicator.

Upstream already separates the two drawings: `showCursor` gates the sprite, and
`cursorClickEffect` draws at the press position regardless. `TouchPresentation`
therefore stores:

- `showCursor: false` — no arrow, in preview or export.
- `cursorClickEffect: "echo"` with `#2563EB` — blue concentric rings at the tap.
  A white or gray pulse disappears on a light notification card, so this is a
  platform policy rather than a preserved desktop choice; any stored effect is
  normalised to `echo` on load/save.
- `cursorIdleHide.enabled: false` — idle-hide fades an unattended cursor, and
  with tap-only samples its opacity is 0 at the instant of each tap, so the
  pulse would fade in after the finger.

The policy is applied wherever settings enter Kotlin: project `editor` objects
on `save`, `load` and `preview`, and the `recordly.editor.preferences` app
setting on `getAppSetting` / `setAppSetting` (with a seeded value on first run).
That covers restored projects, projects imported from desktop, new takes and
renderer reloads without patching upstream `src/`.

Verified on the API 37 emulator with a real accessibility-driven take: two
Settings taps were written to the sidecar, the project exported to 1280x720,
and a frame 150 ms after the first tap shows the blue rings centered on the
tapped Pause control. A frame with no nearby tap shows no indicator, and the
source recording contains no pointer. Evidence: `dev/verification/touch-export.mp4`,
`dev/verification/touch-frame-tap.png`, `dev/verification/touch-frame-no-tap.png`.

Android now hides the desktop cursor switch.

### Export (2026-11-18)

A 65.8-second 1080x2400 project exported to a 1920x1080 30 fps H.264 MP4
(14.07 MB) through the in-WebView WebCodecs path and the HTTP byte channel.
The emulator has no hardware H.264 encoder, so the export used the software
encoder and took about six minutes. The first save failed with
"Failed to save video": the renderer sends `outputPath: null`, and
`JSONObject.optString` turns JSON null into the string `"null"`, which was
then treated as a relative path and rejected as outside app storage. Fixed in
`ExportStreams.finalize`; the same file then finalized to
`files/media/exports/` and appeared in MediaStore as
`Movies/Recordly/probe-export.mp4` (duration 65833 ms).

The full UI path was then exercised on the 2:14.9 project at HD
(1280x720/30 fps): the exported MP4 is 134.9 s, 4047 frames, 8.59 MB, and
MediaStore lists `Movies/Recordly/20261117-100111-f54c0f.recordly.mp4` with
duration 134900 ms. It took about 9.5 minutes on the emulator's software
encoder.

A separate 15.3-second take with microphone audio exported to 1280x720/30 fps
H.264 plus a 48 kHz mono AAC track (711 packets), 1.30 MB. Both streams decode.
The emulator's microphone is effectively silent (-78 dB mean), so real-device
level and sync checks remain.

### Appending a recording (2026-11-18)

`importRecording` concatenated `recording-20261117-100013.mp4` (65.805 s) and
`recording-20261117-015359.mp4` (69.063 s) into one 134.868-second,
1080x2400, 258-frame MP4 in 776 ms. A keyframe sits exactly at 65.805 s, and
`ffmpeg -f null -` decodes the whole file (the same VFR timestamp warnings
appear on the source captures). The editor's Clips panel added it to the
timeline (`Video added to timeline`, duration 2:14.9), the project saved the
new source, and it reopened at 2:14.9 after a force-stop and relaunch.

The same operation with a microphone recording (15.326 s, AAC 48 kHz mono)
appended at 134.868 s produced a 150.194-second file with the AAC track
starting at 134.883 s (711 packets); both streams decode. Appending a second
file that has no audio, or one that does, is therefore supported; only
mismatched resolutions or codec configurations are refused.

The Clips panel was empty before this work: `Regex.matches` requires the whole
string, so the library's `\.mp4$` pattern matched nothing. The media patterns
now start with `.*`.

### Video wallpapers (2026-11-18)

Tapping the Scene panel's "Add wallpaper" opened the system document picker
(`onShowFileChooser`); choosing a 777,386-byte MP4 uploaded the `File` over the
export byte channel, stored it under `media/imported-wallpapers/`, served it
back at a loopback URL that plays (2400x1080, 13.9 s), applied it as the
project wallpaper, and saved that absolute path into the project JSON.

### Capture and library (2026-11-17)

On the API 37 `Medium_Phone_API_37.0` emulator, recording from the HUD and
stopping through the foreground notification produced a 1080x2400 H.264 MP4
(`recording-verification-20261117-100013.mp4`). `ffprobe` found 86 video
samples over 65.8 seconds; `ffmpeg` decoded the file, and the editor reopened
without a video-load error. A decoded frame at 30 seconds shows the emulator
home screen. This run exercised an automatic pause and resume
when the capture UI returned to the home screen. Microphone capture, cursor
telemetry, and export were not part of this run.

A second API 37 emulator recording exercised microphone capture across two
pauses. The saved 15.3-second MP4 has H.264 video and 48 kHz mono AAC audio;
both streams decode, and the editor loaded it. The emulator's audio level was
very low, so a real-device microphone check remains. The project library
generated and displayed a cached PNG from the recording. Android's document
picker copied a 6-second MP4 from Downloads into app storage, and the editor
loaded it at 640x360 with no media error. Importing a project file whose source
video was already in app storage created a separate project ID, and its
15.3-second recording opened in the editor.

For WebView diagnostics, use `chrome://inspect` with a connected device.
Android logs: `adb logcat -s Recordly RecordlyWeb RecordlyServer NativeBridge`.

### Feedback mail handoff (2026-12-17)

Android feedback goes to the maintainer's Gmail
(`neerubhavidittomao@gmail.com`) through the device's own mail app; the
desktop Supabase path is untouched. `NativeBridge.sendFeedbackEmail`
builds an `ACTION_SENDTO` intent with a `mailto:` URI whose query carries
`to`/`subject`/`body` (`mailto:?to=…&subject=…&body=…`), keeps the picker
to mail apps, and attaches user files from `cache/feedback/` as
`EXTRA_STREAM` with `ClipData` read grants (verified readable back
before handing off — without ClipData the grant dies at the chooser hop
and Gmail reports "failed to attach").

Two Gmail quirks shaped this form, both verified in Gmail compose on the
Nord 5 (`b4ba93a8`): extras-only SENDTO drops Subject/Body, and a path
form (`mailto:addr?subject=…`) drops or mangles the recipient chip. The
`?to=` query form is the only tested variant that shows the correct To
chip, Subject, Body, and attachment chip at once.

Mail apps do not reliably report send vs. discard back — Gmail returns
`RESULT_CANCELED` even after a successful send (confirmed: the test
email reached Sent while TapSwoop was told "canceled"). Completion
therefore only means "handed off": the dialog closes with a toast
("Finish sending in your mail app — your draft is kept here until you
do."), never claims delivery, and the draft (text + attachments) stays
in TapSwoop until the user clears it. Backing out of compose or
cancelling the chooser loses nothing.

Every Android feedback also attaches a bug report by default
(`tapswoop-bug-report-<yyyymmdd-hhmmss>.json`, report v2, built by
`collectFeedbackBundle()`):

- **Session log** since diagnostic capture installed at app start
  (`main.tsx`; warn/error console lines, window errors/rejections,
  explicit milestones — auth, editor source load/unload, capture
  start/stop with outcomes — visibility/online/navigation breadcrumbs;
  300-entry ring, consecutive repeats collapsed to `×N`, byte-capped at
  290 KB dropping oldest).
- **Export diagnostics**, now persistent on Android
  (`appendExportDiagnostic`/`getExportDiagnostics` implemented in
  Kotlin, `files/export-diagnostics.log`, last 60 entries), so they
  survive restarts instead of living only in renderer memory.
- **Native section** (`getBugReportNativeSection`, Android-only):
  device/app facts (model, Android/WebView versions), live tap-telemetry
  state (enabled/connected/active/disconnects) plus the last take's
  aggregate signal counters (`last-tap-counts.txt`, written on every
  stop), capture lifecycle (`CaptureSession` event ring + last-take
  size/duration, persisted in `cache/capture-diagnostics.json` across
  restarts; also served by `getLastNativeCaptureDiagnostics`),
  permission states, storage headroom, and process runtime/memory.
- **Renderer facts**: GPU renderer/vendor (WebGL probe), JS heap, a
  content-free live-view snapshot (dialog/canvas/video counts,
  dimensions, form-control count), registered feature snapshots
  (`sessionSnapshot.ts`; the editor registers clip/zoom/cursor-sample
  counts, duration, preview readiness — never names or paths), and the
  last React crash persisted by `AppErrorBoundary`.

Everything passes the existing redactor (native/snapshot strings are
sanitized recursively) — no emails, tokens, URLs, local paths, project
names, or DOM text. The email body carries only a short summary
pointing at the attachment (the user can still remove it in their mail
app before sending). This replaced the earlier behaviour of dumping up
to 20,000 characters of diagnostics into the body. Gmail's SENDTO
compose reliably reads only a single `EXTRA_STREAM` Uri — list forms
(Serializable or Parcelable) attach nothing, verified on device — so
when user files ride along with the bug report, Kotlin packs everything
into one `tapswoop-attachments-<stamp>.zip` (original safe names kept
inside) and attaches that single file.

Verified live on the Nord 5 and emulator with build
`6ee2de14…32b07ff`: with-attachment send (To/Subject/Body/diagnostics/
attachment all present in Gmail compose; marked test email accepted and
queued in Gmail Outbox), text-only compose, chooser-cancel and
compose-discard paths (draft preserved, no false "sent"), and the
feedback dialog/Contact showing only the maintainer's Gmail. The
receiving address was later changed to `neerubhavidittomao@gmail.com`
and the bug-report attachment added; both re-verified on device. The
v2 report (build `50956c0a…20c0c63`) was verified by generating a real
report from an open editor project on the Nord 5, pulling the attached
file, and inspecting it: persisted export probe and capture events
survived a force-stop, and the editor/GPU/native sections carried the
values above.

### Startup destination (2026-12-17)

A fresh launch lands on Home (the dashboard inside the editor surface),
not in the most recent project. `MainActivity` states the intent per
surface load via `startupView`: `home` for the cold launch, `editor`
for recording handoffs (surface navigation, overlay-take reload, and
the orphan-adopt cold load). Kotlin's `getEditorStartupView` returns
empty so the URL param decides. On a `home` load the renderer still
hydrates the current project/session behind the dashboard
(`useInitialEditorSource`, Android-only gate), so the "Currently
editing" card tap reveals the loaded editor — the same shape as
desktop's open-dashboard choice. Verified on the emulator: cold launch
→ Home, tapping a project → editor; a recorded take reloads with
`startupView=editor` and opens the new recording in the editor.
