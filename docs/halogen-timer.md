# Halogen timer pill

`HalogenTimerView` recreates the reference video
(`sasha_birukoff_-_halogen-timer-3-square-seamless.mp4`): a near-black pill
with a 5×5 red dot matrix on the left (corners omitted) and a white `m:ss`
timer on the right, the dots lit by a travelling wave.

Source of truth for the numbers below: the video was sampled frame-by-frame
(30 fps, 180 frames) and every dot's on/off transitions, the pill geometry,
and the colours were measured from the pixels rather than eyeballed.

## Measured behaviour

| Property | Value |
|---|---|
| Loop period | 1200 ms, seamless |
| Dot fully lit | 533 ms per loop, with 100 ms smooth fades in and out |
| Fade-in start for dot `(col, row)` | `60 ms × (3·col − row) + 51 ms` into the loop — the lit band sweeps left→right, tipping slightly up, and wraps from the right edge back to the left |
| Unlit dots | lit red at ~34% alpha over the pill (not black) |
| Pill background / border | `#19171F` / `#535159` hairline |
| Lit dot | `#FF0B10` |
| Geometry (× pill height) | left pad 0.240 · dot pitch 0.122 · dot Ø 0.083 · matrix→text gap 0.297 · right pad 0.302 · text size 0.395 |
| Text | white, medium sans, tabular figures (`tnum`), centred in the zone right of the matrix; `m:ss`, switching to `h:mm:ss` at an hour |

The wave math lives in the pure-Kotlin `HalogenWave` object at the bottom of
`HalogenTimerView.kt` (no Android types), so it can be unit-tested on the JVM.

## Live recording HUD

The production timer is `HalogenDots` in the `recorder.html` WebView
(`recordly-upstream/src/components/launch/RecorderSetup.tsx`). It samples the
same wave at the reference's 36 steps per 1.2 s loop. All dots change on the
same boundaries: Web Animations plays the opacity tracks without a JavaScript
loop rewriting 21 SVG nodes at panel refresh rate. Only the timer text needs
a wakeup on each whole recording second. Pause freezes both; reduced motion
holds the dots still while elapsed time continues. This cadence applies only
to the indicator, independent of capture and export.

## Using the View (this app)

The app has no Compose, so the component is a framework-only custom `View` —
no new dependencies. It animates itself with a `Choreographer` loop while
attached, freezes on detach/pause, saves its state across rotation, honours
the system animator scale (reduced motion: dots stay static, the clock text
still counts), and exposes the time as its content description.

```kotlin
// Programmatic
val timer = HalogenTimerView(context).apply {
    layoutParams = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT,
        (56 * resources.displayMetrics.density).roundToInt(),
    )
}
timer.start()          // count up from the current value, wave running
timer.pause()          // freeze clock + wave
timer.resume()
timer.reset()          // back to 0:00 (wave keeps its phase)
timer.elapsedMs = 65_000L   // or drive it from your own clock; the wave
                            // keeps its own phase, so 1 Hz updates don't jump
```

```xml
<!-- XML (attrs are defined in res/values/attrs.xml) -->
<app.recordly.android.HalogenTimerView
    android:layout_width="wrap_content"
    android:layout_height="56dp"
    app:halogenElapsedMs="0"
    app:halogenRunning="false" />
```

Width wraps the content (padding + matrix + gap + measured text + padding),
so at the default height an `m:ss` pill matches the video's ~2.24:1 aspect.
Tabular figures keep the width steady while seconds change; it only grows
when the digit count does (9:59 → 10:00). Giving an exact width instead
centres the text in the remaining zone, like the fixed-size pill in the video.

### Example activity

`HalogenTimerExampleActivity` (+ `res/layout/activity_halogen_timer_example.xml`)
is a runnable example, not part of the editor flow. It shows a self-running
pill driven by Start/Pause/Reset buttons, a pill driven externally by a
simulated recording clock (`elapsedMs` pushed on a tick, with
pause/resume/stop), and the same component at 44dp/72dp with preset times:

```bash
adb shell am start -n app.tapswoop.android.debug/app.recordly.android.HalogenTimerExampleActivity
```

## Compose port

For Compose apps, the same component against the same measured constants.
This is a standalone copy/paste version — it is **not** compiled in this
repo, which deliberately has no Compose dependency.

```kotlin
@Composable
fun HalogenTimer(
    elapsedMs: Long,
    waveRunning: Boolean = true,
    modifier: Modifier = Modifier,
    height: Dp = 56.dp,
) {
    var waveMs by remember { mutableLongStateOf(0L) }
    LaunchedEffect(waveRunning) {
        if (!waveRunning) return@LaunchedEffect
        var lastFrameMs = 0L
        while (true) {
            withFrameMillis { frameMs ->
                if (lastFrameMs != 0L) waveMs += frameMs - lastFrameMs
                lastFrameMs = frameMs
            }
        }
    }

    Row(
        modifier = modifier
            .height(height)
            .clip(RoundedCornerShape(percent = 50))
            .background(Color(0xFF19171F))
            .border(1.dp, Color(0xFF535159), RoundedCornerShape(percent = 50))
            .padding(start = height * 0.240f, end = height * 0.302f),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Canvas(Modifier.size(height * 0.573f)) {
            val pitch = size.width * (0.122f / 0.573f)
            val dotRadius = size.width * (0.042f / 0.573f)
            for (row in 0 until 5) {
                for (col in 0 until 5) {
                    if ((row == 0 || row == 4) && (col == 0 || col == 4)) continue
                    val brightness = halogenBrightness(col, row, waveMs)
                    drawCircle(
                        color = Color(0xFFFF0B10).copy(
                            alpha = 0.34f + 0.66f * brightness,
                        ),
                        radius = dotRadius,
                        center = Offset(
                            dotRadius + col * pitch,
                            size.height / 2f + (row - 2) * pitch,
                        ),
                    )
                }
            }
        }
        Spacer(Modifier.width(height * 0.297f))
        Text(
            text = formatHalogenElapsed(elapsedMs),
            color = Color.White,
            fontSize = with(LocalDensity.current) { (height * 0.395f).toSp() },
            fontWeight = FontWeight.Medium,
            style = TextStyle(fontFeatureSettings = "\"tnum\" 1"),
        )
    }
}

private fun halogenBrightness(col: Int, row: Int, timeMs: Long): Float {
    val fadeStartMs = 60L * (3L * col - row) + 51L
    val phase = ((timeMs - fadeStartMs) % 1200L + 1200L) % 1200L
    fun smoothstep(t: Float): Float {
        val c = t.coerceIn(0f, 1f)
        return c * c * (3f - 2f * c)
    }
    return when {
        phase < 100L -> smoothstep(phase / 100f)
        phase < 533L -> 1f
        phase < 633L -> 1f - smoothstep((phase - 533L) / 100f)
        else -> 0f
    }
}

private fun formatHalogenElapsed(ms: Long): String {
    val totalSeconds = (ms.coerceAtLeast(0L)) / 1000L
    val seconds = totalSeconds % 60
    val minutes = (totalSeconds / 60) % 60
    val hours = totalSeconds / 3600
    return if (hours > 0) "%d:%02d:%02d".format(hours, minutes, seconds)
    else "%d:%02d".format(totalSeconds / 60, seconds)
}
```

For reduced motion in Compose, pass `waveRunning = false` based on
`LocalContext` animator-scale (or leave the last accumulated `waveMs`;
the effect above already freezes in place when `waveRunning` goes false).

## Verification

- Every dot's start frame over 5 loops was extracted from the video: all 21
  dots are periodic at exactly 36 frames (1.2 s), lit for 16 frames with
  ~3-frame fades, starting at `60 ms × (3·col − row) + 51 ms` within ±25 ms.
- The View was rendered on the API 37 emulator and measured from the
  screenshot: pill aspect 2.20 (video 2.24, difference is the `0:08` text
  width), dot grid 0.58·H tall (video 0.57·H), pitch 0.121·H (video 0.122·H),
  dot Ø 0.086·H (video 0.083·H).
- `:app:assembleDebug` passes with the component in the app source set.
