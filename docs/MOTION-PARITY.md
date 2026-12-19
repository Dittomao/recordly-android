# Windows reference → Android motion

Compare a fresh in-app export against the Windows camera measurements below
before changing the motion defaults. Check the editor separately: an MP4 can
contain exactly 60 frames per second even when playback skips camera poses.

`portfolio.mp4` is an 81.05 s Windows reference export: 1920×1080, H.264 Main,
60 fps constant frame rate, 37.64 Mb/s video. It is a finished composite, not
the original footage or project, so exact effect settings cannot be recovered
from it.

## What to match

- **Wide pose.** The source is a rounded, shadowed rectangle over wallpaper.
  At rest it spans about 86% of frame width. Preserve that composition in
  portrait rather than stretching a landscape layout.
- **Camera.** Frame tracking around 2.40 s and 77.76 s shows a move to roughly
  1.5×. The visible 10–90% travel takes about 0.4 s, then the camera settles into
  the hold. The move out decelerates back to the same wide composition. The
  reference also has cursor-led pans and page animations; those are not all
  camera moves.
- **Effects.** Fast camera travel softens edges briefly, with sharp text when
  the camera is still. Around 77.8–78.1 s this is visible before the page itself
  scrolls. Android uses the same renderer blur, at a restrained default of
  `0.20`, and replaces the Windows cursor with a 420 ms blue tap pulse. The pulse
  is attached to the source coordinates, not a fixed overlay on the export.

## Android timing

Start 250 ms before a spaced press. A new full visit lasts **2000 ms**, with
steady 1.5× framing (`depth: 2`). Sample the Focused spring over two 975 ms
ramps with only 50 ms exactly stationary in between. The slow approach and
departure account for most of the time above 1.45×. For fitted visits, remove
the initial dead time (12/20 ms in/out), sample at 0.92/0.93 of the natural
rate, then compress the tail to reach the endpoint exactly. A screen change
can shorten the visit to 1150 ms. A cut can shorten it further; reduce travel
for ramps shorter than 400 ms rather than accelerating again.

Keep 100 ms of space between generated blocks in a clip. When the outgoing
automatic block is under 1500 ms and the gap is at most 100 ms, use one
continuous envelope with a distance-dependent pan. At the 500 ms setting
allow **1000–1300 ms** including the long deceleration, shortened for rapid
presses. Aim for **98.6%** of the displacement at the next press and settle
under its ripple. When a third tap comes quickly, start turning while the
previous move is still settling. Keep each tail inside its destination block.
Otherwise return to wide. Repeats within 800 ms of release near the same focus
share a visit. Below 380 ms from release to the next distinct press, frame
the burst together. If its extent exceeds a 1.5× viewport, stay wide.
Allow at least 300 ms after the last release, reserving the full 975 ms return
after the last repeat when space permits. A press too late for a visit still
plays its own echo. An isolated target gets a contracting 150 ms outline;
the two waves start at contact and fade over 420 ms. Each ring stays at its
original source position. These durations are in edited timeline time, even
through a speed change. A continuous split preserves the effect, a cut or
gap stops it, and a repeated source range plays its own copy of each tap.

Fresh Android editors and reopened projects both use classic (fixed-focus)
mode. Preview and export sample the same fitted curve from timeline time.
Existing edits keep their bounds and depth. Touching, identical automatic
fragments left by Split play as one continuous move while remaining separately
editable. Manual zooms and ordinary desktop regions retain their own timing.
The previous forced zero-blur default migrates once; a later choice to
disable blur persists.

### Soft stops between taps (2026-12-16)

The older 60 Hz WhatsApp Clock example has a long, diminishing finish. On
the approaches and releases around 4.1, 5.0, 8.2, 9.3, 11.7 and 12.7 s,
90–99% of the measured scale change took **217–283 ms**. Use this as a
timing reference for deceleration, not as a literal pan path: several of
the horizontal moves in the clip are Clock changing pages. Rechecking the
five Windows approaches below gave 400–433 ms from 10–90% and about 350 ms
from 90–99% relative to each measured peak. Keep the isolated zoom spring.

For connected touch targets, sample a time-warped quintic by edited timestamp.
Speed peaks about 21% into the move. Velocity and acceleration both reach
zero at the ends. The 90–99% stretch occupies about 22% of the motion.
For A → B → C, sample the remaining A → B travel at the current time before
blending toward C. The fixed-focus camera uses that position directly so
playing, seeking into the turn and exporting with sparse input agree. This
also applies to reopened fitted auto-zooms without rewriting their times.

The five-key Clock replay (7 → 9 → 3 → 5 → 1) uses real taps spaced 1297,
1180, 909 and 789 ms apart. With the same recording and zoom blocks in the
packaged renderer in Chrome, the first horizontal move's 90–99% stretch
grew from 100 to 300 ms. Its largest step dropped from 1.48% to 1.30% of
frame width. All four pans were still easing at contact. Both exports
measured 400/417 ms for the initial approach and final release and ended
within 0.002× of wide. The silent comparison is
`dev/verification/TapSwoop-glide-comparison.mp4` (local, 60 fps).

Re-exporting the same four-key project as below on API 37 changed the 1 → 5
pan's 90–99% interval from **4 to 13 frames (67 to 217 ms)**. The largest
step fell from 1.25% to 1.03% of the normalized viewport. At the second tap
the pan had covered 98.76% of its displacement. Both isolated visits still
peaked at 1.501–1.502× with 400/400 and 400/417 ms travel. The 1,331-frame
MP4 retained 60 fps, all 1,031 AAC payloads and timestamps and a visible
screen across all 526 inspected frames. Tracking gaps at 0.6 and 1.1 s were
outside the zooms.

The emulator also generated all five blocks from the new Clock take's tap
file. In the full-depth section, 135 live preview samples agreed with the
five-key export to within 0.21 CSS px after aligning the translation offsets.
This measures position at the same timestamp, not playback cadence: the
emulator skipped frames, with a 660 ms stall on the first play and up to
128 ms between frames on replay. The Nord 5 received the APK in place;
both project files, recordings and tap sidecars matched their pre-update
SHA-256 hashes. Phone preview cadence has not been measured on this build.

### Full-travel measurement (2026-12-16)

Track features relative to the wide frame through the entire visit. Normalize
the accumulated scale by the measured peak **minus the wide scale**, then
time the crossings on the original 60 Hz grid. Thresholding small inter-frame
movements first discarded the slow tail and understated the Windows travel.
Windows intervals below stop at the last reliable frame before a page change;
do not assume missing correspondences mean a stationary camera.

- At 9.65, 36.45, 46.20, 51.05 and 55.55 s in `portfolio.mp4`, the middle 80%
  of travel took 24–26 frames in and 25–26 out. The camera spent 88–89 frames
  above 10% of travel, 37–38 above 90% and only **13–14 above 99%**. Peak
  steps were +2.35–2.37% and −1.84–1.86%; adjacent steps differed by at most
  0.62–0.71 percentage points per frame across the five samples.
- In the search-results sequence the camera starts moving at 9.68 s,
  peaks in speed around 9.78 s and is already slowing when the pointer
  changes from an arrow to a hand over the link around 9.91 s. At 36.45 s
  the approach to Projects begins while the pointer is still above the link.
  These are visible cues, not recoverable mouse-down timestamps. On a
  touchscreen the lead and contracting outline give the viewer that guidance
  without inventing a pointer path between taps.
- The previous Nord 5 export (saved 4:3 project, stable 24.005–25.575 s visit)
  measured 21 frames each way, 39 frames above 90%, **28 above 99%**, and
  +2.40%/−1.87% peak steps. The approach ended too early and looked parked.
  Keep the user's existing block boundaries and aspect ratio on reopen.
- The Nord 5 recording held a partial launcher animation from 9.349922 to
  9.957000 s. Nearest-source-frame selection switched to the next screen at
  the midpoint of this gap. Android export now limits anticipation to half
  an output tick, adjusted for clip speed. Camera, tap and audio clocks keep
  advancing through the hold; missing screen content cannot be reconstructed.
  In a 3.08 s extract the first Chrome frame has PTS 1.457000 s. The API 37
  app exported 185 frames at 60 Hz and showed Chrome at 1.450000 s (frame 87,
  zero-based), **7 ms early** versus 290 ms early in the old phone export.
  The packaged renderer in Chrome also switched at 9.950 s in a 1920×1440
  reconstruction using the original 28 s recording and the saved zoom times.
  Of 43 source frame gaps over 100 ms, 11 overlapped the three visits.
- The reconstructed 4:3 export contained 1,683 frames at 60 fps. The same
  24.005–25.575 s visit now measured 383/400 ms in/out, 150 ms above 99%,
  1.500× peak and 0.997× return. This is a shorter saved block, not the new
  2000 ms default. All 1,213 AAC packets matched the source in both payload
  and presentation time, starting at 0.314896 s. Tap positions were inferred
  from the old export. This is not an on-device project re-export.

### Rendered Android comparison (2026-12-16)

The API 37 emulator reopened `20261216-020403-3820c7` and exported the
22.174 s Clock take, with its camera bubble, from **Export → Save to device**.
The MP4 contained 1,331 H.264 frames at 576×1280, 60/1 fps, with maximum
frame-interval error 0.00067 ms. Export previously advanced the microphone
by 94 ms in this recording and 315 ms in the Nord 5 take. With both tracks
using the container's time origin, the new Clock export matched the payload
and presentation timestamp of all 1,031 AAC packets (0.094104–22.067438 s).

- All four taps had a 250 ms lead. In the two isolated visits at 15.525 and
  17.893 s, optical tracking measured 400/400 and 400/417 ms in/out, 633 ms
  above 90%, and **250 ms above 99%** (previously 467 ms). Peak scale was
  1.501/1.502×; the final poses were 1.001/1.002×. Peak steps were +2.35–2.36%
  and −1.86%, with at most 0.67 percentage points of change per frame.
- The 1 → 5 glide stayed at 1.494–1.496× across the seam. Its largest step
  was 1.25% of the normalized viewport, against 24.92% total displacement.
  Frame crops showed the outline before contact, both waves expanding on the
  tapped key and no ring at +440 ms. No camera interval lost optical tracking.
- Sampling Pixi's live camera at its timeline clock gave a maximum 0.012×
  scale difference from the interpolated export on the sampled frames. The
  touch graphics remained batched without linking a shader on first contact.
  On the NVIDIA emulator backend, 144 poses fell inside the visits, and
  sampled ring centres at contact were within 3 px of the tracked keys.
  The emulator still skipped display updates (median gaps 39 ms on NVIDIA,
  90 and 132 ms on Intel); this does **not** verify real-phone playback cadence.

An earlier export passed the timestamp check while losing the screen layer
for 386 frames during motion. On Intel host graphics, the emulator's GLES
translator returned transparent pixels when Pixi attached an unallocated
stencil buffer. A minimal WebGL 1/2 probe reproduced it even without blur,
with and without multisampling. The Android Vite wrapper now allocates the
buffer before attachment in the Pixi 8.14 WebGL adaptor. The same recording
on the same graphics backend then retained the screen across all 526 frames
checked around the four taps. Run the optical check as well as `ffprobe`.

`verify-autozoom.mjs --rapid --apps` recorded 11 clicks and 11 releases in
the right places, and no click for the intervening swipe. The first three
keys (1, 1, 2, separated by 116 and 118 ms) shared one visit; the remaining
three keys, three Clock tabs, launcher shortcut and Chrome menu each had their
own. This checks the tested accessibility events, not arbitrary app surfaces.

### Tap focus service reliability (2026-12-16)

The Nord 5 Accessibility screen could show Tap focus as "Not working" after it
had been switched on. Android's logs showed the service in `mEnabledServices`
**and** `mCrashedServices`. A service that shares the WebView editor's process
is marked crashed when that process is killed under memory pressure or OEM
battery management, and Android then waits for the user to toggle it. The old
bridge checked only the Settings switch, so the app reported `trusted:true`
even while no events were arriving.

The service and a private `ContentProvider` now run in a separate `:telemetry`
process; the editor/capture process uses `TelemetryClient.kt` for session
boundaries, pause/resume, origin alignment and sidecar reads. `trusted` now
means **enabled and connected**. Home, the floating recorder, onboarding and
Settings poll and show the live state, with a **Turn on** or **Fix** action.
On API 37, killing the main process with `kill -9` left the telemetry process
bound with `Crashed services` empty; a relaunched activity reported
`trusted:true, enabled:true, connected:true`. Disabling the service made all
three false and logged `service disconnected: unbound`; re-enabling restored
them. A native two-tap Settings take produced two click/mouseup pairs in the
sidecar through the separate process. The packaged UI gates passed;
`tap-focus-ui-check.mjs` verified the off/active states in Chrome.

Two later Nord 5 takes (26.230 s and 29.118 s, December 16) showed Play
Store tab and account panel changes but saved `samples:[]` and zero zoom
blocks. The event log places the `o-kill(40)` swipe-away kills at 18:02:18
and 18:03:40, **after** the corresponding files and projects were saved.
The second take had a fresh accessibility connection. OxygenOS rebound the
service automatically at 18:04:22 while still listing it under crashed
services. A connected service alone is not evidence of recognized taps.

A third diagnostic Nord 5 take at 18:16 (`recording-20261216-181631.mp4`,
43.7 s) showed the service was receiving events. Its sidecar held five paired
clicks (Home dock launch, two Play Store tabs, the profile button and a
Settings row) and the project had five matching fitted zooms. The aggregate
debug counters were `external=443, selections=4, tabs=2, clicks=2, bounded=2,
windows=27, events=523`. Apps and Games visibly changed on screen but were
dropped: their `TYPE_VIEW_SELECTED` events arrived before the tab cell
reported `isSelected=true`, and the resolver required either the source or an
indexed child to be selected.

The resolver now refreshes a stale source node, accepts a valid indexed child
from a counted container, scans up to 12 children for one selected item, and
falls back to a visible clickable source. A node without `isSelected` is
accepted only inside a non-scrollable horizontal strip with a visible,
clickable or selected side-by-side peer of similar height and width.
ViewPager, scrollable ancestors, sliders, progress bars and initial launch
selections are still rejected.

Verification on API 37 and the Nord 5:

- A five-case selection fixture (two unselected cells, a counted container,
  a selected cell and a spoofed ViewPager) recognized the first four and
  rejected the ViewPager: `selections=5, tabs=4, eventTab=3, pairs=4`.
- `node dev/verify-telemetry.mjs` passed with two paired Settings taps and no
  warning. `--empty` saved an empty sidecar and showed the no-tap notice.
  `--interrupt` disabled and re-enabled Tap focus mid-take, preserved both
  earlier and later taps, and showed the disconnect warning. `--pause` paused
  3076 ms and recorded a 3493 ms click gap, excluding the paused span.
- `node dev/verify-autozoom.mjs --rapid --apps` passed with 11 clicks, 11
  releases, 9 fitted regions for the Clock/Chrome sequence and no swipe zoom.
- The final Nord 5 APK (SHA-256 `623b30e5123f52a5896beba55865b2e14f165062934d55d024c27c45a26b52bc`,
  94,302,372 bytes) installed in place at 18:39:44. A real Play Store take
  (`recording-20261216-184253.mp4`, 14.4 s) recorded the Home dock launch
  `(0.5, 0.9179)` and Apps `(0.3, 0.9394)`, Games `(0.1, 0.9394)` and Search
  `(0.5, 0.9394)`, all as click/mouseup pairs. Its debug counters were
  `external=265, selections=3, tabs=3, launch=1, events=280`, with no saved
  warning. The test recording was deleted after reading it. Existing project
  JSON and recordings stayed byte-identical; opening the app refreshed one
  generated meta file's thumbnail fields.

### Preview frame delivery and touch alignment (2026-12-16)

The next Nord 5 take (`recording-20261216-184832.mp4`, project
`20261216-184836-47e7f7`, 22.264 s) contained six Play Store tab taps in its
sidecar at 10912, 12009, 16483, 17399, 18459 and 19502 ms, with normalized
centres 0.3, 0.5, 0.1, 0.7, 0.9 and 0.3 at `cy=0.9394`. All six zoom blocks
start exactly 250 ms before their click (10662, 11759, 16233, 17149, 18209,
19252 ms). The first tap maps to the Android launcher/Play Store input event
at 18:48:19.831 with the virtual display starting at 18:48:08.92; the raw
frames around each tap show the corresponding tab change. The video is VFR H.264
High L5.1 at 1080×2378, 10.4 Mb/s, 1,281 frames; ffprobe reports `r_frame_rate
90000/1` and `avg_frame_rate 5490000/95417` (57.58 fps).

The touch/zoom clock was aligned, but preview playback was not. On the Nord 5
before the fix, a 6.2 s playback sample decoded 275 frames, **dropped 131**,
uploaded only 115 canvas frames (~19 fps) and advanced just 5.33 s; it also
stalled over a second at Play. A standalone hidden playback of the same MP4
ran in real time with 0 drops, and fixed-cadence 60 Hz canvas copies dropped
0 frames. `PreviewFrameTexture` was holding each canvas upload until
`requestVideoFrameCallback` fired; on Android WebView that callback arrives
far below source rate for the off-screen 1 px preview video. The Android
preview ticker was also uncapped (`maxFPS=0`), rendering at the display's
90 Hz instead of the 60 fps export cadence.

`PreviewFrameTexture` now refreshes the Android canvas on every composed
preview update without waiting for `requestVideoFrameCallback`, and the
preview ticker is capped at 60 fps on every platform. On the final APK
(SHA-256 `c69adb6d591a1bbe294c3329cbbb67095ef0b21dfa570d8ebbf58ffcd236d229`,
93,632,650 bytes, installed 19:06:32):

- Playing from 0:00 through 6.65 s produced 0 dropped frames once the video
  clock started moving.
- Seeking to 9.7 s and playing through the entire zoom sequence (to 18.1 s)
  decoded 391→937 frames with no new drops (the 17 dropped count already
  present came from earlier pause/seek tests), 500 canvas copies averaged 1.28 ms
  (max 4.9 ms), and the media clock advanced 8.03 s over 8.03 s of wall time
  after startup.
- A controlled 6.5 s run advanced 6.082 s of media (including ~0.5 s startup
  before the decoded clock moves), decoded 369 frames with `dropDelta=0`,
  and made 366 copies averaging 1.39 ms (max 5.7 ms). Canvas copy gaps had a
  17.4 ms median and 25.8 ms p90, following the VFR source cadence.
- All 12 existing project and recording files matched their pre-install
  SHA-256 hashes after installation and playback tests.

### Source-less click recovery (2026-12-16)

In the Nord 5 take `recording-20261216-184832.mp4` the Play Store
profile icon opened its account panel at about 14.6 s, but the sidecar has no
tap there. The six bottom tabs were accounted for by selection events; the
profile click produced the only `TYPE_VIEW_CLICKED`, with a missing source
(`clicks=1, noClickSource=1`). The node lookup failed while the click immediately
replaced/rebuilt the accessibility tree, so the clicked bounds could not be
queried after the fact.

`TelemetryAccessibilityService` now keeps up to three in-memory snapshots of
visible clickable/long-clickable/checkable node bounds for the active external
window, keyed by accessibility source node ID. Snapshots refresh after content
or window changes settle (at least 180 ms quiet, capped at 850 ms spacing),
run off the accessibility main thread, contain no text or persistent IDs, and
clear on pause, stop or disconnect. A snapshot must predate the click by at
most 15 seconds and match its package, window and node. Pending work is scoped
to that recording segment, including the delayed lookup. Reconnecting or
resuming on a quiet screen primes a new snapshot even before the next event.
For `TYPE_VIEW_CLICKED` the service asks for the source with
no prefetch and then an uninterruptible query before the default; if the source
is still null, it reads the event's source node ID and looks up the pre-click
snapshot, retrying once after 100 ms if a snapshot is in flight. The click keeps
its original event timestamp. Bounds resolution also accepts a sole clickable
child of an oversized wrapper or a nearby clickable ancestor. No touch stream
is consumed.

On the Nord 5 after tapping the Search tab, six profile taps produced
`cacheMatch=6` with `cacheSnapshots=11`, confirming that received click node
IDs match the cached bounds. A forced source-less test build then recovered
all six taps from the snapshot (`cachedSource=6, clicks=6, bounded=6`) with
the same `[0.8888, 0.0857]` target. The source-first build (SHA-256
`a546c9b1af4b9d3030deaf5f6dc77fde8002ead48fa62dda842f3542faf53903`,
94,315,864 bytes) installed in place at 19:53:12; all 12 existing project and
recording files kept their pre-install hashes.

### Connected service with no event delivery (2026-12-16)

The Nord 5 recordings ending at **22:54:04 and 22:55:28** both saved
`{"version":1,"samples":[]}`. The second had `active=true connected=true
disconnects=0 pairs=0 signals={}`. Even Home and window changes were absent.
OxygenOS killed the first service process at 22:54:28 on swipe-away. Its
restart was still pending when the switch was toggled and Android bound a
new process at 22:54:49. The second recording started at 22:55:05. The
process stayed alive through saving and inspection.

Before updating the APK, a reproduction at 23:02 on the same connection
opened Play Store, switched tabs three times and opened the profile panel
twice. Both status reads reported connected; no events or samples arrived.
`dumpsys activity services` showed **two** system bindings for this component,
and `dumpsys accessibility` listed it as both bound and crashed. In our
debuggable process both the service and its framework callback wrapper had
connection ID `-1`, despite a connection still in the framework cache.
The public `getServiceInfo()` returned null. Android 16's
`AccessibilityServiceConnection.initializeService` can initialize one
binding and reset the losing one on the shared client. The wrapper then
drops events without an app `onUnbind` callback. This explains how a
boolean set by `onServiceConnected` stayed true while no events arrived.

The provider now checks the live click subscription on status, start and
stop. Only on API 36, every framework main-executor task is labeled with the
initialization runnable it is about to execute. That covers a second bind
delivered after another connection already finished. After 180 ms the
service checks the subscription and, if lost, retries that initialization
once while the switch is still on and the framework still lists this service
as bound. A real unbind or destroy cancels the check. Recovery must see an
actual callback before reporting ready. No event is replayed and no system
setting is changed. An intentionally disabled service remains optional. An
enabled but unusable one fails start before encoding, rather than saving
another unexpectedly empty take.

For this regression use known control bounds for consent and the whole
recording. **Do not run `uiautomator dump` to find controls**: it rebinds
accessibility and can make the original bug disappear before testing.
Earlier debugging on 23:20-23:22 already verified both the startup retry
and two Nord takes with six pairs each. The final build is SHA-256
`d7c48bcb31ea44bb82178de3ec32ab00e91f5fd6c260e5cf5c07313f9bcf5979`
(94,324,192 bytes), installed in place on both the Nord 5 and API 37
emulator. All eight existing Nord 5 project, recording and sidecar files
retained their hashes.

- **Startup race:** an intentional dump/rebind plus a queued reset on the
  debug client logged `service disconnected: unbound` at 23:40:02.952,
  `duplicate binding reset; retrying initialization` at 23:40:05.672, and
  `service connected` at 23:40:05.680. Status and the real floating setup
  then showed **Tap focus on / Service connected**, and one connection
  record remained. No event or system setting was changed.
- **Later reset:** resetting the live client after startup left the switch
  enabled and the service bound, but status changed to
  `enabled:true, connected:false`. The real floating setup reported
  **unresponsive** with **Fix**. Recording returned
  `Tap focus lost its connection. Tap Fix in the recorder before trying again.`
  with no active projection and no new files. An intentional rebind then
  restored the single live connection.
- **Nord 5 takes:** three consecutive takes on the final build (23:45:27,
  23:49:32 and 23:50:14) used screen coordinates throughout; the first
  was non-overlay and the other two opened the floating setup. Each saved
  the launcher, three Play Store tabs and two profile openings as six
  click/release pairs, with `tabs=3, selections=3, cacheMatch=2, clicks=2`
  in its debug counts, and each produced six 250 ms-lead zoom visits from
  the saved samples and measured MP4 lengths (20.319 s, 20.678 s and
  21.759 s). The two overlay takes reported **Service connected** before
  and after.
- **Emulator:** on the same final build, `verify-telemetry.mjs` passed in
  ordinary, `--empty`, `--interrupt` and `--pause` modes; the tab fixture
  saved four consecutive tab changes with no selection noise; and
  `verify-autozoom.mjs --rapid --apps --rebind` passed with 11 clicks,
  11 releases, 11 expected zoom checks and an intentional reconnect during
  the live Chrome take.
- **Other gates:** 9 bridge tests, 144 focused renderer tests, TypeScript,
  strict bridge parity, whitespace checks and the reverse renderer patch
  check passed.

One other take at 23:41:13 during this run saved only two of six taps: all
three tab selections had `noSelectionSource` and the first profile click had
`noClickSource` while the second profile click succeeded. Three subsequent
takes recovered all six. This is an Android provider gap during a transient
Play Store state, distinct from the dead connection above; taps whose
controls Android never exposes cannot be located without consuming input.

### Late reset during a take (2026-12-17)

The next user take on that build, `recording-20261217-002609.mp4` (18.76 s),
still saved zero taps. Its sidecar is empty, the project has no zoom
regions, and its debug counts were `pairs=0 signals={windows=1, external=3,
events=5}` — even though the video shows real Home swipes, a Recents visit,
the Play Store splash, three tab changes and two profile openings. Only
five callbacks reached the service while its session was active, and
Android's event log shows no bind, unbind, kill or freeze of the telemetry
process during the take. In other words, the connection passed the start
check and then stopped delivering, shortly afterwards, without `onUnbind`.
The one-shot startup check could not see a reset that arrived later.

The service now retains the framework initialization runnable for the life
of the binding and re-checks the live subscription every second. If it is
lost while the user still has Tap focus enabled and Android still lists
the service as bound, the watchdog replays that initialization (at most
once per loss, retrying after 3 s) and connected is only reported again
after a real callback arrives. A heartbeat on the service handler also
lets a second thread log the main thread's stack if event handling ever
stalls for over 2.5 s, instead of losing a take silently. Framework init
tasks that throw (dead server-side connection) are contained instead of
crashing the telemetry process.

On the watchdog build (SHA-256
`bb459bbd3ab645d04c5980ad28ac5ca7010aa6f2cdc778e69613057ff79b48cd`,
94,328,652 bytes, installed in place on both devices; all 12 existing
Nord 5 files intact):

- **Mid-take injection:** a stale client reset queued after the take had
  started logged `subscriptionLost=1`; status returned to
  `trusted:true, enabled:true, connected:true` inside the repair window,
  and the take saved all six taps (launcher, three tabs, two profile
  openings) with six matching 250 ms-lead zooms.
- **Idle:** the same late reset while idle was repaired by the watchdog
  and the floating setup showed **Tap focus on / Service connected**.
- **Ordinary takes:** a further overlay take on the phone and the emulator
  telemetry/auto-zoom suite passed on this build (see `android/README.md`).

### Profile-icon source-less clicks and the label stall (2026-12-17)

The next user take, `recording-20261217-004557.mp4`, saved six taps but
missed both Play Store profile-icon taps (account panel opens at about
13 s and 16 s). Its counters were `clicks=2, noClickSource=2,
clickPending=2, clickMissed=2, cacheSnapshots=1, mainStall=1`: both
profile `TYPE_VIEW_CLICKED` events arrived with no source (the panel
transition invalidates it), and only one bounds snapshot had succeeded
all take, so the cache retry had nothing to recover from.

The persisted stall stack (`cache/last-main-stall.txt`) showed the
service main thread blocked for over 2.5 s in
`resolveLaunchLabels()` → `loadLabel()` → `ApkAssets.nativeLoad()`,
loading every launcher app's resources on the first Home event of a
fresh telemetry process. That stalls event handling exactly when a
take starts on Home. Label resolution now runs once on a background
thread (preloaded at connect); the main thread only reads the cache,
and arriving labels refresh the visible Home icons if Home is current.

Snapshot builds are breadth-first (toolbar/tab controls are shallow,
so a deep loading subtree can no longer spend the whole budget before
reaching them), time-boxed at 800 ms, and keep their partial bounds on
timeout (`cachePartial`) instead of discarding everything. A first
attempt with concurrent 10,000-node builds flooded the target app with
node requests and stalled event handling (0 taps on the phone, 1 of 2
on the emulator) and was reverted to one conservative worker at
1,500 nodes. Source-less clicks now also re-ask for their own source
at +100 ms and +550 ms after the transition settles, and finally
search the live windows for the tapped node ID (the avatar usually
still exists in the underlying window behind its panel), within a
2 s budget on the cache worker.

Final build SHA-256
`30a5438af37214b08a4a2621c5f07d22be00bb84ad87d5f0faef586e74df3254`
(94,337,508 bytes) installed in place on both devices; all 14 existing
Nord 5 files intact (one project `.meta.json` hash differs only by
editor autosave while open). On the Nord 5: warm and cold
(force-stopped Play Store) overlay takes each saved 6/6 taps with six
matching zooms and no `mainStall`, and the mid-take reset injection
still recovered (`subscriptionLost=1`) with 6/6 taps.

### Tap focus during continuous content changes (2026-12-18)

The bounds cache is event-driven. A new window, recording segment, rebind,
activation or control-state change still primes it with the original
180 ms quiet / 650 ms spacing / 850 ms maximum wait. Ordinary content
changes in an already covered window now wait for 300 ms quiet, with
1,200 ms spacing and a 2,400 ms maximum wait for a continuously updating
feed. An incoming content event cannot downgrade a pending prime. This
works even when Android omits touch start/end, without subscribing to
additional input events.

Keep the breadth-first 1,500-node budget for deep toolbars and partially
loaded screens. Count queued nodes against it and check the segment and
deadline before each child fetch; the old check once per 32 visited nodes
could run well past the deadline on a wide tree. The final source-less
lookup also stops requesting children if its segment ends. Neither path
can interrupt a framework call already in progress.

In `recording-20261218-004806.mp4` on API 37, the menu opened on screen
but the last of 11 taps was missing. The stall trace showed the service
main thread waiting 3,161 ms in `getRootInActiveWindow()` during Chrome
startup. Root-only Chrome lookups now run off both the event thread and the
snapshot worker on a bounded two-worker pool. A pending lookup coalesces
events from the same window, carries the first event time through retries,
and is discarded on window change, pause or disconnect. Retests confirmed
that a cold toolbar query blocked for 3.8 s while the popup lookup still
needed to run, and that targeting the concrete window by id can reach a
popup while the active root still reports the covered toolbar. On API 33+
lookups do not prefetch descendants. A popup still needs both a confirmed
`app_menu_list` and real toolbar `menu_button` bounds. If a slow launch
exposes the menu list before the toolbar query returns, the confirmed menu
keeps its original tap time and may recover the real toolbar bounds only
from that same underlying window, within an 8 s bound; no coordinates are
synthesized. A toolbar result that lands just as the popup supersedes it is
kept for that overlapping window. `--apps --rapid` passed with all 11 taps,
nine fitted visits and one `overflow` activation with no main-thread stall;
`--apps --rebind` also passed. Under emulator load the fixture lets cold
Chrome settle and keeps the popup open for 3 s; this changes only the test
timing, not the app's motion or capture settings.

### Earlier frame comparison (2026-12-15)

Analyzed all 4,863 frames of `portfolio.mp4` and 971 frames of the previous
384×848 WhatsApp Clock clip at 60 Hz. `dev/measure-zoom.py` tracks common
landmarks with optical flow and rejects inconsistent correspondences. Use
stable UI intervals; a page animation, scroll or scene change is not a
reliable measure of camera travel. The raw reference clips are not tracked.

- Isolated Windows approaches at 2.42, 9.68, 18.57, 51.08, 55.57, 63.33 and
  77.78 s covered 10–90% of the visible movement in 350–367 ms. Peak scale
  change was about 2.35–2.37% per frame. Five isolated visits starting near
  9.65, 36.45, 46.20, 51.05 and 55.55 s each spent 37 frames (~617 ms) above
  1.45× relative to their starting frame. The 350–367 ms figure describes
  only the visible run; use the full-travel comparison above for tuning.
- The older Clock reference frequently reached ~1.8×. Its visible approaches
  took about 117–283 ms. Typical peaks were 4.48–8.47% per frame. The especially
  fast move around 5.98 s measured ~13% in one frame (lower confidence in
  the blur; 119 of 270 tracked points agreed). Both references are 60 fps;
  cadence alone does not measure how far the camera jumps.
- In the intermediate Android build a 100 ms gap advanced the **target**
  by 69% on its first frame. A fresh editor still had cursor-follow smoothing
  enabled, obscuring this in the first export, while a reopened project
  applied the target directly. Check both fresh and reopened projects.
- **Verified Android export (API 37 emulator, 2026-12-15):** fresh four-key
  Clock capture exported through **Export → Save to device** at 576×1280 H.264,
  1,230 frames at 60/1 fps (0.00067 ms max frame-interval error) plus 950
  packets of 48 kHz 128 kbps AAC. `dev/measure-zoom.py` measured peaks of
  1.499–1.501×, 10–90% approaches of 333–350 ms (350 ms on both full 1570 ms
  visits), 633–650 ms above 1.45× on the full visits, largest frame-to-frame
  scale step 2.41–2.42%/frame, and clean 1.001× returns to wide. The extended
  `--rapid --apps` capture also verified all 11/11 taps (rapid double-tap,
  neighboring burst, swipe rejection, Clock tabs, Home → Chrome launch, and
  Chrome's overflow menu button).

## Recorder presentation (app chrome)

This is separate from the approved camera motion above. The floating setup is
the actual Sileo 0.1.6 component, not a native drawing: `SileoOverlay.kt` hosts
`recorder.html` in a transparent WebView, and the two SVG rectangles, Gaussian
blur/alpha-threshold filter, 600 ms spring with 0.25 bounce and header morph
come from the vendored MIT source (`src/components/launch/sileo`).

- **Entrance:** the overlay container is placed at the top from its first frame
  inside `MainActivity`'s root (`OverlayRoot`, gated on **Display over other
  apps**); there is **no bottom-to-top travel**. The page pre-paints one
  Sileo-shaped boot pill, which performs the only entrance: a 500 ms
  top-anchored pop (scale/translate/opacity) with a small spring overshoot.
  When it finishes, the real Sileo pill is revealed in the same frame at
  identical geometry and the boot is removed, so there is no second entrance.
  Arrival is **compact**: it does not auto-expand. While compact, `OverlayRoot`
  only delivers touches inside the pill bounds so taps beside it reach the app.
- **Expansion:** the `WebView` and `<svg>` filter viewport stay at fixed
  expanded dimensions from the first frame, avoiding WindowManager move
  animations, WebView height-resize `rAF` stalls, and untouchable-window 0.8
  alpha clamping; the pill/header never shifts horizontally. The recorder's
  Sileo spring is critically damped (`bounce: 0`): it expands from the pill to
  the measured body once and stops, with no overshoot or settle-back wobble.
  The body fill is opaque from the first pixel and `[data-sileo-content]` is
  height-clipped (`overflow: hidden`) on the same body spring, so controls reveal
  cleanly inside the dark surface as it opens. Content fades in over 160 ms
  (the upstream toast delay is shortened so the setup never shows an empty
  black card).
- **Idle fold / compact dismiss:** 20 s without pointer or keyboard activity folds
  an open body back to the compact pill; any interaction resets the timer. If
  the pill remains unexpanded for 10 s, it auto-dismisses with a 240 ms reverse
  boot-pop (`translateY(-7px) scale(0.9)` and fade); a repeated Home press
  refreshes the 10 s timer without expanding it.
- **Fold/dismiss:** a touch outside the expanded card folds the body cleanly
  while letting the tap pass through to the app underneath.
  System Back or Cancel closes after the exit animation; leaving TapSwoop
  dismisses the setup.
- **Early start:** Home starts the overlay on the press, while its own 320 ms
  Record reveal is running. The press never expands the pill; only the pill's
  tap does that.
- **Reduced motion:** `useReducedMotion` sets the SVG targets to zero and the
  boot pop to zero; the state change remains.
- **Capture boundary:** the setup is removed before the first captured frame.
  A visible secure overlay left a black pill in the API 37 raw MP4, and an
  ordinary overlay is recorded. Pause and Stop remain in the foreground
  notification; this presentation change does not alter capture, telemetry,
  auto-zoom or export timing.

## Historical output (November 2026)

The API 37 emulator recorded four Clock taps and one swipe. The four saved
zooms each had a 200 ms lead, and the two closely spaced pairs had exactly
100 ms between their blocks. No swipe zoom was generated.

The in-app MP4 export was 576×1280 H.264 Main, 15.25 s, with 915 frames at a
constant 60 fps. Tracking rendered frames gave peaks of 1.50×, 1.25×, 1.50×,
and 1.50×. The normal moves took about 0.32–0.33 s from 10–90% of travel; the
compact moves took 0.17–0.18 s and still returned to the wide pose. The
frame sheets show the brief blur during travel, sharp holds, and tap rings
landing on the keys.

Run `node dev/verify-autozoom.mjs` then `node dev/verify-motion-export.mjs`
with the default motion settings to regenerate
`dev/verification/android-motion-parity.mp4` and its report.
Inspect the video from about 8.3 s for the zoom sequence. The short protected
screen at the end is from the test bringing the HUD forward to stop capture.

Physical finger coordinates and non-clickable surfaces are not available from
Android's observe-only accessibility events; the touch target is the
clickable view's center.

### Cut Room regression check

On 2026-11-22 the TapSwoop debug APK repeated the API 37 emulator test. Four
taps produced four fitted regions at depths 1.50× / 1.25× / 1.50× / 1.50×,
all with 200 ms lead. The two closely spaced pairs retained their 100 ms
wide beat; the swipe produced no zoom. **Export → Save to device** produced
576×1280 H.264, 932 frames at constant 60 fps, with less than 0.001 ms frame
interval error. MediaStore confirmed the completed entry in `Movies/TapSwoop/`.
This checks the new UI and package against the existing motion contract;
it does not replace the frame-tracked reference above.

On 2026-11-23 the same project was exported again after adding the Android
preview canvas-copy path. The result was again 576×1280 H.264 with 932 frames
at a constant 60 fps (0.0007 ms maximum frame-interval error). The canvas copy
changes only how the WebView preview samples decoded frames; export timing and
the motion contract are unchanged.

### Tap targeting follow-up

Rechecked the attached Windows export around 77.8 s: the camera approaches
the target, holds, then returns to the same wide framing. A page scroll
overlaps the return, but does not by itself initiate another camera visit.
The Android follow-up changes only which taps get visits, not the spring,
adaptive depth, blur, pulse, or export defaults. The empty Zoom lane now
scrubs in Cut Room; a centered zoom is created only by the explicit
**Add zoom** action, not by touching an empty lane.

On the rebuilt API 37 APK, four Clock taps again produced four fitted
visits, a 200 ms lead for each, and no extra visit for the swipe. The frame
sheet shows the return to wide between visits. The in-app export was
576×1280 H.264 with 1,054 frames at 60 fps CFR and less than 0.001 ms of
frame-interval error.

One saved Nord 5 example had an empty cursor sidecar and a manual
viewport-centered zoom. In that file the manual block and the absent tap
events are separate issues. A subsequent 15.94 s Play Store and Chrome take
also saved zero tap samples, this time with no zoom blocks.

On the same Nord 5, a controlled probe distinguished the event types:
Play Store's Games/Apps tabs emitted `TYPE_VIEW_SELECTED` with the selected
tab's bounds, and Chrome's three-dot button opened a separate popup exposing
`app_menu_list` but did not send `TYPE_VIEW_CLICKED`. Chrome's tab switcher
did send a normal click. The capture service now uses the selected bottom-tab
bounds and the actual Chrome toolbar button bounds for those two cases only.
A swipe, a generic selection, a page load and SystemUI events do not trigger
new fallbacks. The app does not record control text or intercept touch input.
Unreported taps from already-saved recordings cannot be reconstructed.

After installing that build, a 16.73 s Nord 5 take saved one press/release
pair for the Play Store profile button at 10.456 s. The editor saved one
fitted zoom starting at 10.256 s, and no extra zoom during the scroll.
That take did not switch tabs or open Chrome's menu, so it did not exercise
either fallback. API 37 regression: four Clock taps, four
fitted zooms, no swipe zoom; the 576×1280 H.264 export has 1,184 frames at
60 fps CFR and less than 0.001 ms of frame-interval error.

In a controlled, consented Nord 5 take, Play Store's **Games** and **Apps**
tabs and Chrome's overflow button each produced one press/release pair and
one fitted zoom, with a 200 ms lead. The Play Store swipe did not create a
zoom. This verifies those two semantic event paths on real hardware, not
arbitrary Chrome page gestures.

The 16.18 s portrait reference (`WhatsApp Video 2026-11-20 at 10.05.30 PM.mp4`)
shows the wide frame between Clock interactions and close holds on the
selected controls. The launcher probe on the Nord 5 observed the clickable
Play Store dock icon at its actual accessibility bounds, but tapping it did
not send a launcher click event. The service associates a direct launch from
the visible OxygenOS dock with the accessibility bounds of the known icon.
On a consented take this caught the Chrome dock tap, but missed a cold Play
Store launch. The swipe and Recents return produced no extra zooms.
All four saved zooms on that take started 200 ms before their detected press.

Separate cold-launch probes observed an initial splash `FrameLayout` for
both apps, then the matching activity 708 ms later for Play Store and
465 ms later for Chrome. The recorder now waits up to 1.5 s for that
confirmation, and uses the splash timestamp instead of the later activity
timestamp for cold starts. Other window transitions clear the candidate.
The time is an estimate, not a raw finger timestamp.

On the final debug APK, a consented Nord 5 take with both apps cold recorded
five press/release pairs: Play Store dock, Games, Apps, Chrome dock, and
Chrome overflow. All five produced fitted 1.8× edge-target zooms with 200 ms
lead and at least 100 ms wide between visits. The Play Store swipe, menu
dismissal, and Recents return produced no extra samples or zooms. The API 37
Clock tap/swipe check still passed on this APK.

The preceding launcher build passed the API 37 Clock tap/swipe check. The
export verifier timed out while saving, but the completed file on the device
was independently checked: 576×1280 H.264, 1,127 frames at constant 60 fps
with less than 0.001 ms frame-interval error.

### Physical phone: OnePlus Nord 5

The approved build exported 36.10 s at 870×1920 (portrait FHD), H.264 High,
with 2,166 frames at a constant 60 fps. The largest measured frame-interval
error was under 0.001 ms. Four taps produced four regions with the 200 ms
lead, and the swipe produced no extra region. In the two measurable Clock
segments, frame tracking confirmed the 1.8× edge zooms and the return to the
wide pose. The local export and frame-timing report are in `dev/verification/`.

**Capture follow-up:** The raw MP4 is missing the status bar throughout and
has black content at about 9.2–15.6 s and 34.4 s to the end, with the navigation
indicator still present. The raw capture shows both Clock and the launcher, so
single-app sharing does not explain this take. These are source-capture defects,
separate from the verified 60 fps export and zoom timing.

A 20.2 s follow-up Settings take reproduced the missing status bar in all 101
frames sampled at 5 fps. The middle of the take retained visible content;
the picture was black around the opening transition (0.2–2.4 s) and at the
end (18.8 s onward). The 14 s built-in recorder comparison kept status icons
on settled Settings screens and showed no fully black center in 70 frames
sampled at 5 fps. OxygenOS's built-in recorder is a privileged system app.

An explicit full-display MediaProjection request reproduced the same result:
all 108 sampled frames of the 21.6 s raw capture had a black status-bar strip.
The device logged a 1080×2378 mirror at scale 1.0 with no offset, and logged
applying secure flags to its mirror surface. Black sections around 8.2–9.4 s
and 20.4 s to the end line up with the system notification shade opening
mid-take and opening again to stop it. This rules out single-app selection
and an editor crop or export problem for those takes. It does not prove which
platform policy or recorder interaction caused each blank span, or that other
Play Store recorders fail. The experimental scope change was removed.

#### Next SystemUI capture check

**Same-phone comparison (2026-11-21):** On Android 16,
`CPH2707_16.0.5.1301(EX01)`, XRecorder 2.5.7 installed from Google Play
recorded the real status icons, notification shade, and Quick Settings in its
original 720×1584 H.264 MP4. It had no near-black top strip or central region
in 56 frames sampled at 5 fps. Two new Recordly raw MP4s (1080×2378) had a
near-black top strip in all 76 and 41 sampled frames, with a near-black
central region in 36 and 20 respectively. The top check uses the top 4.2%
of the frame; the central check excludes the top and bottom 15%. The
global Android screen-share-protection override was off when read; no
privacy settings were changed during analysis. This proves the UI is
recordable by at least one Play-installed app on this build, not why the
two recorders differ. The clips used different content and resolutions,
and the apps target different SDKs (Recordly 35, XRecorder 36).

**Native-only follow-up:** Bypassing the renderer's start flow reproduced the
failure with the countdown, microphone, and Recordly's own window protection
all off. The 8.65 s raw H.264 clip had a near-black top strip in all 43 frames
sampled at 5 fps. Its center turned black in the sampled interval from 4.6 s
through the video tail (20 frames), after the shade was opened about 4.1 s
after native start. That take ended before a fresh visible frame confirmed
recovery after closing the shade. The MP4 and timing report are local only
(`dev/verification/nord5-recordly-native-only.*`).

**Initial-surface probe:** A temporary debug build passed the encoder surface
directly to `createVirtualDisplay` rather than attaching it afterward, with
API target 35 and capture dimensions 1080×2378 unchanged. The 12.70 s
recording still had a near-black status strip in all 63 frames sampled at
5 fps and a near-black center in 23 frames, including a 4.0 s span during
the shade test. Display Settings was visible after dismissal, confirming
capture could recover when the screen changed. The prior APK was restored
and verified byte-for-byte. Artifacts are local only
(`dev/verification/nord5-recordly-initial-surface.*`).

**API 36 probe:** The diagnostic APK differed from the GitHub API 35 build
only in `targetSdkVersion`; the compiled code, resources, and renderer assets
matched. With native video-only capture at 1080×2378, the 11.16 s raw MP4 still
had a near-black top strip in all 56 frames sampled at 5 fps and a near-black
center in 22, including about 4 s around the shade opening. Raising the target
to 36 is not a fix on this build. The prior APK was restored and verified
byte-for-byte; the test did not change project code or Android privacy settings.
Local artifacts: `dev/verification/nord5-recordly-target36.*`.

**Resolution and source probes:** Matching XRecorder's 720×1584 file
dimensions did not help: the status strip was near-black in all 64 sampled
frames, and the center was near-black in 23 frames. A separate full-display
1080×2378 session read Android's public `ImageReader` surface directly. Its
top strip had peak RGB 0 in all 21 samples. Its center also had peak RGB 0
in seven samples during or just after the shade opening, then recovered on
Display Settings. This probe had no encoder, muxer, or renderer in the pixel
path, so the blank areas already exist in what Android delivers to Recordly's
projection. That does not identify the policy or routing difference versus
XRecorder. No source video or audio was saved by the pixel probe. The prior
APK was restored byte-for-byte and the fresh main-profile install retained.
Artifacts: `dev/verification/nord5-recordly-resolution.*` and
`dev/verification/nord5-recordly-source-pixels.*`.

**Public-API comparison:** The XRecorder 2.5.6.1 APKM (package
`videoeditor.videorecorder.screenrecorder`, target SDK 36) contains a public
`MediaProjectionConfig` path. In `classes4.dex`, `lj5.k(MediaProjectionManager)`
requests `MediaProjectionConfig.createConfigForDefaultDisplay()` and passes it
to the API-34 `MediaProjectionManager.createScreenCaptureIntent(config)` when
the config key `AllowRecordSingleAppLocal` is not 1 (its default is 0);
otherwise it falls back to the no-arg single-app/entire-screen chooser.
`gj5.a()` and `hj5.a()` are the small wrappers. The default therefore selects
default-display capture. This is public API, not a hidden-API or privileged
path. The prior GitHub baseline used the no-arg user-choice intent. The local
build now requests the default display on API 34+ with the no-arg intent as
a fallback. This avoids accidental single-app sharing, but an earlier
explicit full-display prototype already reproduced the Nord 5 failure. Do
not treat the consent change alone as a SystemUI fix.

All five direct `MediaProjection.createVirtualDisplay` call sites found in
the supplied base APK's four DEX files pass `VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR`
(`16`), the same flag Recordly requests. There are multiple paths: two request
a density argument of `1`, while others use a stored density; one supplies
an `ImageReader` surface. Static inspection does not tell us which branch
the installed 2.5.7 build used in the successful Nord 5 recording, or how
OxygenOS handled that session. The supplied APK was not installed or run.

**Live XRecorder 2.5.7 observation (2026-11-22):** Android reported a standard
`TYPE_SCREEN_CAPTURE` projection and a 720×1584 virtual display named
`Capturing Display`, with reported density `1 dpi`. A separate Recordly
probe changed only the virtual-display density from its already-failing
720×1584 configuration and verified that Android applied `1 dpi`. The raw
13.45 s MP4 still had a near-black top strip in all 67 sampled frames and a
near-black center in 21 (about 4.2 s around the shade). Android logged
`Setting secure flags on mirrorRoot surface` for Recordly again. That does
not, on its own, say which layer was withheld or why. Matching XRecorder's
dimensions and density did not fix Recordly. The exact prior APK was restored;
the probe did not change the phone's display or privacy settings.
Local artifacts: `dev/verification/nord5-xrecorder-live-display.json` and
`dev/verification/nord5-recordly-density-1.*`.

**Standalone reproduction (2026-11-22):** The [probe](../dev/systemui-repro/)
used a separate package, a `MediaRecorder` surface, and no renderer,
overlays, audio, or telemetry. Its 18.09 s raw 1080×2378 H.264 MP4 again had
a near-black status strip in all 90 samples at 5 fps and a near-black
center in 37. Home and Display Settings were visible at other points.
`ContentRecorder` logged the same mirror-root marker. The failure can
therefore be reproduced without Recordly's capture code. Local-only evidence:
`dev/verification/nord5-standalone-probe.*`.

**Firmware root cause (2026-11-22):** Read-only inspection of the exact
phone's shipped framework ties the runtime marker to the OxygenOS
`ScreenProtectionController`. The log is emitted only when that controller
requires protection for the virtual display owner. Its default exceptions
are keyed by app package and signing certificate. The exact installed
Play XRecorder 2.5.7 signer was verified and matches its built-in entry;
Recordly and the standalone probe are absent from the default list and
both logged the protected branch. Public `MediaProjection` setup does not
confer that exception; neither does distribution through Google Play by
itself. This supports an OEM compatibility request, not spoofing an app
or disabling protection. The user submitted the updated
[OnePlus report](ONEPLUS-SYSTEMUI-REPRO.md) via OnePlus India support.
A vendor response is pending.

**Independent recorder check (2026-11-22):** Google Play's ADV Screen
Recorder 4.22.1 (target SDK 37) reproduced the issue on the same Nord 5
firmware. Its original 17.97 s, 720×1280 H.264 stream showed Home without
the normal status icons, then recovered to Home after the shade test.
At 5 fps, 42 of 90 samples had a near-black center, all in the 1.8–10.2 s
interval. In that session OxygenOS logged `needScreenShareProtection`
with ADV's package and `should protected`, immediately followed by the
secure mirror-root marker. ADV is absent from the built-in initializer.
AZ Screen Recorder and DU Recorder appear there, but neither one's installed
signer or capture behavior was tested. This shows that Play installation
and a current target SDK did not remove the restriction for ADV, not that
every other recorder behaves the same. Local-only evidence:
`dev/verification/nord5-adv-original.mp4`, `nord5-adv-contact.png`, and
`nord5-adv-result.json` in the same directory.

A production fix passes only if Recordly's raw MP4 shows the real status
icons and the notification panel opening, visible, and dismissing on-device,
with privacy settings, normal output quality, and the approved motion unchanged.

For a take that needs SystemUI today, verify the built-in recorder's clip shows
the desired UI before importing it. It will not have Recordly tap telemetry;
zooms must be placed manually. Trimming, freezing or cropping does not restore
SystemUI and is not a capture fix.

### Multi-app telemetry and reference timing parity check (2026-11-27)

Compared the Windows reference (`portfolio.mp4`, whose isolated navigation
clicks complete in 1.2–1.4 s at ~1.5× framing) against live Android captures.
Prior Android defaults held every spaced visit for 2000 ms with 200 ms lead
and varied depths (`1.25×` / `1.5×` / `1.8×`), while `TYPE_VIEW_SELECTED` was
restricted to Play Store bottom tabs and Home launcher fallback only handled
OxygenOS `com.android.launcher`.

Updated behavior verified on `Medium_Phone_API_37.0`:
- **System-wide tabs & launcher launches (`TouchTelemetry.kt`):** generalized
  `TYPE_VIEW_SELECTED` horizontal navigation tab recognition across apps
  (rejecting initial activity open noise, ViewPagers, and vertical lists),
  added generic Home/dock launcher icon matching across installed launchers
  (including Pixel Launcher when it omits `TYPE_VIEW_CLICKED`), back-dated
  Chrome overflow popup arrival to align with the button press, and filtered
  off-screen slide bounds and oversized background containers.
- **Timing and consistent framing (`touchZoomPolicy.ts` / `zoomSuggestionUtils.ts`):**
  1300 ms touch visit duration, 250 ms lead, 300 ms post-release hold, and
  steady 1.5× (`depth: 2`) framing so edges retain neighboring UI context and
  the camera zooms out promptly as transitions finish.
- **Clock auto-zoom + 60 fps export (`verify-autozoom.mjs`, `verify-motion-export.mjs`):**
  4 taps produced 4 fitted 1.5× visits (`1131 ms` / `1300 ms` / `1134 ms` /
  `1300 ms`) with 250 ms lead, 100 ms wide beats, and 0 swipe zooms. Export:
  576×1280 H.264, `1076` frames at 60/1 fps (`0.00067 ms` max frame-interval
  error), verified visually in 10 fps frame sheets.
- **Multi-app real capture + export (`multiapp-report.json`):** 7/7 taps
  captured (Pixel Launcher Chrome dock, Chrome three-dot menu, Chrome tab
  switcher, Clock `Alarms`/`Timers`/`Stopwatch` tabs, Settings `Data Saver`
  row after an ignored scroll swipe); all 7 produced 1300 ms fitted 1.5× visits
  at exact target coordinates and exported cleanly at 576×1280 H.264, `1372`
  frames, 60/1 fps (`0.00067 ms` max interval error).

### Android feedback mail behaviour (2026-12-17)

Not motion, recorded here because it shares the verified-state history:
Android feedback composes in the user's mail app
(`ACTION_SENDTO`, `mailto:?to=neerubhavidittomao@gmail.com&subject=…&body=…`,
attachments via `ClipData` grants; a redacted whole-session bug-report
JSON is attached by default). Gmail returns `RESULT_CANCELED` even
after a successful send (verified on device), so the bridge reports only
"handed off" at chooser launch; the dialog closes with guidance, keeps
the draft, and never claims delivery. The approved camera motion,
framing, timing, and export cadence above are unchanged by this work.

### Nord 5 tap consistency and shortened-visit glide fix (2026-12-19)

Two real OnePlus Nord 5 Play Store takes (`recording-20261219-012949.mp4`,
`22.09 s`; `recording-20261218-223511.mp4`, `31.87 s`) showed missed taps on
sheets, search rows, overflow menus and action buttons after rich pages or
Gboard opened, plus jarring `100 ms` wide bounces between normal-cadence taps:

- **Tap recognition (`TouchTelemetry.kt`):**
  - Restored off-main-thread click-bounds snapshot budgets cut in `b88fa33`
    (`450 → 1,500` nodes, `180 → 700 ms`, `120 → 240` entries, `32 → 64`
    children, `contentOnly` debounce `450/2500/6000 → 300/1000/2000 ms`), and
    retained `5` snapshots (up from `3`) so popups do not evict the underlying
    screen.
  - `buildClickSnapshot` now uses `resolveExternalAppRoot`, falling back from
    `rootInActiveWindow` to the topmost external `TYPE_APPLICATION` window so
    Play Store rows remain cached while Gboard is visible.
  - Added `PANE_CHANGES` (`PANE_APPEARED` / `PANE_DISAPPEARED` / `PANE_TITLE`)
    to the non-`contentOnly` mask so in-app sheets and Compose routes prime the
    cache immediately instead of waiting for the content debounce.
  - Extended clickable-ancestor walk in `boundsOf` (`2 → 4` levels) and let
    `findNodeBoundsById` accept an exact event `nodeId` match even when
    `isClickable` is false (still requiring `isVisibleToUser` and
    non-oversized bounds).
- **Zoom glide (`touchZoomPolicy.ts`):**
  - Both Nord 5 takes contained `1533–1620 ms` outgoing blocks separated from
    the next visit by exactly `100 ms` (`zoom-2 → 3` in `012949`; `zoom-8 → 9`
    and `zoom-10 → 11` in `223511`). Raising `TOUCH_PAN_BELOW_MS` from `1500`
    to `TOUCH_DEFAULT_DURATION_MS` (`2000`) glides across the `100 ms` seam
    whenever the next tap cut the visit short, while keeping full `2000 ms`
    visits and wider gaps returning to wide.
- **Blur & curve verification against Windows `portfolio.mp4`:**
  - `portfolio.mp4` (`9.5–11.4 s`): peak `1.496×`, `10–90%` `433/433 ms`,
    `>=90%` `617 ms`, `>=99%` `217 ms`, steps `+2.36% / -1.84%`, max step
    change `0.71%/frame`, Laplacian sharpness drop `~79–90%` in / `~77–87%` out.
  - Fresh API 37 Clock export (`dev/verification/android-motion-parity.mp4`,
    `576×1280`, `1,060` frames, `60/1` fps, `0.00067 ms` max interval error):
    - `zoom-1 → zoom-2`: peak `1.504×`, `417/417 ms` in/out, pan displacement
      `25.80%`, largest step `1.08%`, `90–99%` `233 ms`, `98.72%` at contact,
      end `1.004×`.
    - `zoom-3`: peak `1.501×`, `400/400 ms` in/out, `>=90%` `633 ms`, `>=99%`
      `250 ms`, steps `+2.37% / -1.86%`, max step change `0.68%/frame`, end
      `1.001×`.
    - `zoom-4`: peak `1.500×`, `400/417 ms` in/out, `>=90%` `633 ms`, `>=99%`
      `250 ms`, steps `+2.36% / -1.86%`, max step change `0.62%/frame`, end
      `1.000×`.
    - `zoom-3` Laplacian sharpness drop at `zoomMotionBlur = 0.20`: `84%` in
      (`280.7 → 44.9`), `83%` out (`280.7 → 48.2`), returning fully sharp
      (`279.9–295.3`) — matching `portfolio.mp4` closely, so `0.20` is kept.
  - Nord 5 real-device re-check pending reconnect (`b4ba93a8` disconnected
    during APK verification); `cache/last-tap-counts.txt` on the debug build
    will confirm exact Play Store counters on the next take.

### B3 Liquid Spring connected pans (2026-12-19)

Connected touch pans now use the B3 Liquid Spring instead of the warped
quintic glide above. The user reviewed synced 60 fps side-by-side renders
in `dev/verification/motion-experiments/` and approved B3: the spring
carries velocity through the turn and is still settling under the echo
at contact (~78–88% framed in unit tests), where the quintic parked
≥97% framed and read as mechanical. `measure-zoom.py --clock` now checks
the B3 behaviour (glide floor `1.40×`, contact `75–90%`) instead of the
pre-B3 park.

- **Contract:** critically damped analytic spring, `ω₀ = 14.0 rad/s`,
  `ζ = 1.0`, precomputed at `240 Hz` and sampled by timestamp in preview
  and export. Targets ramp with a `60 ms` smootherstep. A velocity-linked
  breathing dip (max `0.08`, slope `0.16`, speed reference `0.85`, centered
  Gaussian `σ = 50 ms`) briefly eases framing mid-pan — `1.50× → ~1.42×` —
  then settles back. Gated on `zoomClassicMode && fitTransitions &&
  !manual` connected pairs only; isolated/manual/focused motion is
  unchanged. Directional camera blur is unchanged (velocity-scaled,
  default `0.20`).
- **Real Android export proof** (`dev/verification/android-motion-parity.mp4`,
  `uv run … python dev/measure-zoom.py … --clock`, exit 0): H.264
  `576×1280`, `1,104` frames, `60/1` CFR,
  `maxFrameIntervalErrorMs = 0.000667 ms`, `11,160,712` B.
  - `zoom-1 → zoom-2`: peak `1.501×`, breathing dip min **`1.419×`** at
    `9.283 s` (simulation `1.420×`), `400/400 ms` in/out, end `1.003×`;
    pan `24.63%`, `90–99%` `167 ms`, `80.21%` at contact (spring still
    settling, as designed).
  - `zoom-3`: peak `1.502×`, `400/400 ms`, `>=90%` `650 ms`,
    `>=99%` `233 ms`, steps `+2.36%/−1.86%`, end `1.001×`.
  - `zoom-4`: peak `1.501×`, `400/400 ms`, `>=90%` `633 ms`,
    `>=99%` `250 ms`, steps `+2.36%/−1.86%`, end `1.000×`.
  - `0` pure-black border rows/columns; crisp `#2563EB` echo ring.
- **Gates:** bridge `20/20`, parity `--strict` OK (`127/234`), Vitest
  7 files `150/150`, `tsc --noEmit` clean;
  `patches/recordly-android.patch` `1,787,939` B / `0` CR / reverse
  `git apply --check -R` clean.
