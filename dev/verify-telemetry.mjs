/**
 * Proves tap telemetry reaches a saved recording's sidecar.
 *
 *   node dev/verify-telemetry.mjs
 *   node dev/verify-telemetry.mjs --empty      # save without external taps and check the warning
 *   node dev/verify-telemetry.mjs --interrupt  # disable Tap focus mid-take, re-enable, and check the warning
 *   node dev/verify-telemetry.mjs --pause      # pause/resume the take and verify the telemetry clock skips the gap
 *
 * Enables the app's observe-only AccessibilityService, records a take, taps
 * real Settings rows while the screen is being recorded, stops the take, and
 * asserts the sidecar contains click/mouseup pairs with normalized positions.
 * Emulator only: it launches and taps system UI.
 */
import assert from "node:assert/strict";
import { mkdir, writeFile } from "node:fs/promises";
import { createRequire } from "node:module";
import { appProcessId, shell, execOut, forward } from "./adb.mjs";

const packageName = "app.tapswoop.android.debug";
const serviceName = `${packageName}/app.recordly.android.TelemetryAccessibilityService`;
const empty = process.argv.includes("--empty");
const interrupt = process.argv.includes("--interrupt");
const pauseMode = process.argv.includes("--pause");
assert.equal(
	[empty, interrupt, pauseMode].filter(Boolean).length <= 1,
	true,
	"Choose at most one of --empty, --interrupt, --pause",
);
let settingsTaps = null;
assert.match(process.env.RECORDLY_DEVICE || "emulator-5554", /^emulator-/, "Use a test emulator");
const { chromium } = createRequire(import.meta.url)("../recordly-upstream/node_modules/playwright");
const outputDir = new URL("./verification/", import.meta.url);
await mkdir(outputDir, { recursive: true });
const delay = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
const decode = (text) =>
	text
		.replaceAll("&quot;", '"')
		.replaceAll("&amp;", "&")
		.replaceAll("&lt;", "<")
		.replaceAll("&gt;", ">")
		.replaceAll("&apos;", "'");

async function androidNodes() {
	await shell(["uiautomator", "dump", "/sdcard/recordly-window.xml"]);
	const xml = (await execOut(["cat", "/sdcard/recordly-window.xml"])).toString();
	return [...xml.matchAll(/<node\b([^>]*)>/g)].map((match) =>
		Object.fromEntries(
			[...match[1].matchAll(/([\w:-]+)="([^"]*)"/g)].map((attribute) => [
				attribute[1],
				decode(attribute[2]),
			]),
		),
	);
}

async function tapNode(node) {
	const bounds = node.bounds.match(/\d+/g).map(Number);
	const result = await shell([
		"input",
		"tap",
		String(Math.round((bounds[0] + bounds[2]) / 2)),
		String(Math.round((bounds[1] + bounds[3]) / 2)),
	]);
	assert.equal(result.code, 0, result.stderr);
}

async function tapText(text) {
	const nodes = await androidNodes();
	const node = nodes.find((candidate) => candidate.text === text || candidate["content-desc"] === text);
	assert.ok(
		node,
		`Android control not found: ${text}; visible: ${nodes.map((candidate) => candidate.text).filter(Boolean)}`,
	);
	// UiAutomator registers its temporary UiAutomation service on API 37,
	// which briefly rebinds accessibility services. Let Tap focus reconnect
	// before sending the real tap.
	await delay(1_400);
	await tapNode(node);
}

async function enabledServices() {
	const existing = (await shell(["settings", "get", "secure", "enabled_accessibility_services"])).stdout.trim();
	return new Set(existing.split(":").filter((entry) => entry && entry !== "null"));
}

async function enableTelemetry() {
	const set = await enabledServices();
	set.add(serviceName);
	await shell(["settings", "put", "secure", "enabled_accessibility_services", [...set].join(":")]);
	await shell(["settings", "put", "secure", "accessibility_enabled", "1"]);
}

async function disableTelemetry() {
	const set = await enabledServices();
	set.delete(serviceName);
	await shell(["settings", "put", "secure", "enabled_accessibility_services", [...set].join(":")]);
}

async function bridgeStatus() {
	return page.evaluate(() => window.electronAPI.getAccessibilityPermissionStatus());
}

async function waitForBridgeStatus(expected, timeout = 10_000) {
	const deadline = Date.now() + timeout;
	let status;
	while (Date.now() < deadline) {
		status = await bridgeStatus();
		if (expected(status)) return status;
		await delay(250);
	}
	assert.fail(`Tap focus status never satisfied ${expected}: ${JSON.stringify(status)}`);
}

/**
 * Locate Settings rows before capture. `uiautomator dump` registers a temporary
 * accessibility service on API 37, which unbinds and rebinds Tap focus; doing
 * it inside a take would look like a real interruption. Taps during capture use
 * the saved screen points instead.
 */
async function prepareSettingsControls() {
	await shell(["cmd", "statusbar", "collapse"]);
	await delay(500);
	await shell(["am", "start", "-a", "android.settings.SETTINGS"]);
	await delay(2_500);
	await shell(["input", "swipe", "540", "600", "540", "2000", "400"]);
	await delay(1_000);
	const nodes = await androidNodes();
	settingsTaps = {};
	for (const label of ["Network & internet", "Display & touch"]) {
		const node = nodes.find((candidate) => candidate.text === label);
		assert.ok(node, `Settings row not found before capture: ${label}`);
		const bounds = node.bounds.match(/\d+/g).map(Number);
		settingsTaps[label] = [
			Math.round((bounds[0] + bounds[2]) / 2),
			Math.round((bounds[1] + bounds[3]) / 2),
		];
	}
	await shell(["am", "start", "-n", `${packageName}/app.recordly.android.MainActivity`]);
	await delay(1_000);
	await waitForBridgeStatus((status) => status.trusted && status.connected);
}

async function tapStored(label) {
	const [x, y] = settingsTaps[label];
	const result = await shell(["input", "tap", String(x), String(y)]);
	assert.equal(result.code, 0, result.stderr);
}

async function stopTake() {
	const result = await page.evaluate(() => window.electronAPI.stopNativeScreenRecording());
	assert.ok(result.success, JSON.stringify(result));
	const log = await waitForLog(/recording written: (.+\.mp4) \(/, 30_000);
	completed = true;
	return { log, sourcePath: log.match(/recording written: (.+\.mp4) \(/)[1] };
}

async function savedNotification() {
	await delay(1_000);
	const notifications = (await shell(["dumpsys", "notification", "--noredact"])).stdout;
	const record = notifications.split("NotificationRecord(").find(
		(entry) => entry.includes(`pkg=${packageName} `) && entry.includes("id=21062 "),
	);
	assert.ok(record, "Missing saved-recording notification");
	return record;
}

async function captureLog() {
	return (
		await shell([
			"logcat",
			"-d",
			"-v",
			"time",
			"-s",
			"CaptureSession",
			"ScreenCapture",
			"TelemetryAccessibilityService",
			"Telemetry",
		])
	).stdout;
}

async function waitForLog(pattern, timeout = 20_000) {
	const deadline = Date.now() + timeout;
	while (Date.now() < deadline) {
		const log = await captureLog();
		if (pattern.test(log)) return log;
		await delay(500);
	}
	throw new Error(`Capture did not reach ${pattern}\n${await captureLog()}`);
}

await enableTelemetry();
await delay(1_500);
const pid = await appProcessId(packageName);
assert.ok(pid, "Start Recordly on the emulator first");
await forward(9222, `localabstract:webview_devtools_remote_${pid}`);
const browser = await chromium.connectOverCDP("http://127.0.0.1:9222", { timeout: 10_000 });
let completed = false;
let page = null;
try {
	// A previous take can leave the task backgrounded; a hidden page cannot be
	// clicked. Bring the existing task to the front without recreating it.
	await shell(["am", "start", "-n", `${packageName}/app.recordly.android.MainActivity`]);
	await delay(1_000);
	page = browser
		.contexts()
		.flatMap((context) => context.pages())
		.find((candidate) => candidate.url().startsWith("http://127.0.0.1:"));
	assert.ok(page, "Recordly renderer not found");
	const sizeText = (await shell(["wm", "size"])).stdout;
	const size = sizeText.match(/Override size:\s*(\d+)x(\d+)/) ?? sizeText.match(/(\d+)x(\d+)/);
	assert.ok(size, sizeText);
	const logicalWidth = Number(size[1]);
	const logicalHeight = Number(size[2]);
	await page.waitForTimeout(500);
	const status = await bridgeStatus();
	assert.equal(status.trusted, true, "the telemetry accessibility service is not enabled");
	assert.equal(status.enabled, true, "the Tap focus switch should be on");
	assert.equal(status.connected, true, "the Tap focus service should be connected in its own process");
	if (!empty) await prepareSettingsControls();

	await shell(["logcat", "-c"]);
	// Start through the native capture bridge from the current renderer surface.
	// Starting via the recorder UI depends on Sileo/floating permission state;
	// this verifier only needs a real take with accessibility events.
	await page.evaluate(() => {
		void window.electronAPI.startNativeScreenRecording({}, { capturesMicrophone: false }).catch(() => {});
	});
	await delay(1_200);
	const consent = await androidNodes();
	const share = consent.find((node) => node.text === "Share screen");
	const entire = consent.find((node) => node.text === "Share entire screen");
	if (share && entire) await tapNode(share);
	else if (entire) {
		await tapNode(entire);
		await delay(650);
		await shell([
			"input", "tap",
			String(Math.round(logicalWidth * 0.733)),
			String(Math.round(logicalHeight * 0.71)),
		]);
	} else {
		await shell([
			"input", "tap",
			String(Math.round(logicalWidth * 0.733)),
			String(Math.round(logicalHeight * 0.71)),
		]);
	}
	await waitForLog(/capture started/, 20_000);
	await delay(2_000);

	if (empty) {
		const { sourcePath: path } = await stopTake();
		const saved = JSON.parse(await execOut(["run-as", packageName, "cat", `${path}.cursor.json`]));
		assert.deepEqual(saved.samples, [], "A take with no taps must not inherit another take's samples");
		assert.match(await savedNotification(), /No taps detected/, "Missing no-tap notice on the saved recording");
		console.log("Empty take saved with a no-tap notice");
	} else if (interrupt) {
		await verifyInterruption();
	} else if (pauseMode) {
		await verifyPauseResume();
	} else {
		await verifySettingsTaps();
	}
} finally {
	if (!completed && /capture started/.test(await captureLog())) {
		// A failed verification must not leave the emulator recording indefinitely.
		await page?.evaluate(() => window.electronAPI.stopNativeScreenRecording()).catch(() => {});
		await delay(2_000);
		if (!/recording written:/.test(await captureLog())) {
			await shell([
				"am",
				"startservice",
				"-n",
				`${packageName}/app.recordly.android.ScreenCaptureService`,
				"-a",
				"app.recordly.android.action.STOP_CAPTURE",
			]);
		}
	}
	await browser.close();
}

async function verifySettingsTaps() {
	// Real UI clicks while the display is recorded. Settings rows are ordinary
	// views, so observe-only accessibility delivers TYPE_VIEW_CLICKED. A failed
	// earlier run can leave the shade expanded; close it before launching.
	await shell(["cmd", "statusbar", "collapse"]);
	await delay(500);
	await shell(["am", "start", "-a", "android.settings.SETTINGS"]);
	await delay(2_500);
	await tapStored("Network & internet");
	await delay(1_200);
	await shell(["input", "keyevent", "KEYCODE_BACK"]);
	await delay(1_200);
	await tapStored("Display & touch");
	await delay(1_200);
	await shell(["input", "keyevent", "KEYCODE_BACK"]);
	await delay(1_000);

	const { sourcePath } = await stopTake();
	await delay(1_200);

	const telemetry = await page.evaluate(
		(path) => window.electronAPI.getCursorTelemetry(path),
		sourcePath,
	);
	assert.ok(telemetry?.success, `telemetry failed: ${JSON.stringify(telemetry)}`);
	const samples = telemetry.samples || [];
	assert.ok(samples.length > 0, "the recording has no cursor sidecar samples");
	const clicks = samples.filter((sample) => sample.interactionType === "click");
	const ups = samples.filter((sample) => sample.interactionType === "mouseup");
	assert.ok(clicks.length >= 2, `expected at least two taps, got ${clicks.length}`);
	assert.equal(clicks.length, ups.length, "each tap should emit a click and a mouseup");
	for (const sample of [...clicks, ...ups]) {
		assert.ok(
			sample.cx >= 0 && sample.cx <= 1 && sample.cy >= 0 && sample.cy <= 1,
			`normalized position out of range: ${JSON.stringify(sample)}`,
		);
		assert.equal(sample.mouseButton, 1, `touch sample lacks the left-button marker: ${JSON.stringify(sample)}`);
	}
	for (let index = 1; index < samples.length; index++) {
		assert.ok(
			samples[index].timeMs >= samples[index - 1].timeMs,
			"sidecar timestamps are not monotonic",
		);
	}

	assert.doesNotMatch(
		await savedNotification(),
		/No taps detected|Tap focus was disconnected|Couldn't save all taps/,
		"A take with paired taps must not display a tap warning",
	);

	await writeFile(new URL("telemetry-samples.json", outputDir), JSON.stringify(samples, null, 2));
	await writeFile(
		new URL("telemetry-capture.json", outputDir),
		JSON.stringify(
			{
				sourcePath,
				sampleCount: samples.length,
				clicks: clicks.length,
				firstClick: clicks[0],
				lastClick: clicks[clicks.length - 1],
			},
			null,
			2,
		),
	);
	await writeFile(
		new URL("recording-with-taps.mp4", outputDir),
		await execOut(["run-as", packageName, "cat", sourcePath]),
	);
	console.log(
		JSON.stringify(
			{
				ok: true,
				sourcePath,
				sampleCount: samples.length,
				clicks: clicks.length,
				firstClick: clicks[0],
				lastClick: clicks[clicks.length - 1],
			},
			null,
			2,
		),
	);
}

async function verifyPauseResume() {
	await shell(["cmd", "statusbar", "collapse"]);
	await delay(500);
	await shell(["am", "start", "-a", "android.settings.SETTINGS"]);
	await delay(2_500);
	const firstTapAt = performance.now();
	await tapStored("Network & internet");
	await delay(1_200);
	await shell(["input", "keyevent", "KEYCODE_BACK"]);
	await delay(1_200);

	const pauseRequestedAt = performance.now();
	const paused = await page.evaluate(() => window.electronAPI.pauseNativeScreenRecording());
	assert.ok(paused.success, `pause failed: ${JSON.stringify(paused)}`);
	const pauseStarted = performance.now();
	await delay(3_000);
	const resumed = await page.evaluate(() => window.electronAPI.resumeNativeScreenRecording());
	assert.ok(resumed.success, `resume failed: ${JSON.stringify(resumed)}`);
	const resumedAt = performance.now();
	const pausedMs = resumedAt - pauseStarted;
	await delay(600);
	const secondTapAt = performance.now();
	await tapStored("Display & touch");
	await delay(1_200);
	await shell(["input", "keyevent", "KEYCODE_BACK"]);
	await delay(1_000);
	const { sourcePath } = await stopTake();

	const telemetry = await page.evaluate(
		(path) => window.electronAPI.getCursorTelemetry(path),
		sourcePath,
	);
	assert.ok(telemetry?.success, `telemetry failed: ${JSON.stringify(telemetry)}`);
	const samples = telemetry.samples || [];
	const clicks = samples.filter((sample) => sample.interactionType === "click");
	const ups = samples.filter((sample) => sample.interactionType === "mouseup");
	assert.equal(clicks.length, 2, "both the pre-pause and post-resume taps should survive");
	assert.equal(ups.length, 2, "each surviving tap should keep its mouseup");
	const gap = clicks[1].timeMs - clicks[0].timeMs;
	// A back navigation can take seconds on a busy emulator. Measure the
	// unpaused time instead of assuming adb and the Settings activity are fast.
	const activeMs = Math.round(pauseRequestedAt - firstTapAt + secondTapAt - resumedAt);
	assert.ok(
		Math.abs(gap - activeMs) < 1_000,
		`expected ${activeMs} ms of active time, got ${gap} ms with a ${pausedMs} ms pause`,
	);
	assert.doesNotMatch(
		await savedNotification(),
		/No taps detected|Tap focus was disconnected|Couldn't save all taps/,
		"A paused take with paired taps must not display a tap warning",
	);
	await writeFile(
		new URL("telemetry-pause.json", outputDir),
		JSON.stringify({ sourcePath, sampleCount: samples.length, pausedMs, activeMs, gap, clicks }, null, 2),
	);
	console.log(JSON.stringify({ ok: true, sourcePath, pausedMs, activeMs, gap, clicks }, null, 2));
}

async function verifyInterruption() {
	await shell(["cmd", "statusbar", "collapse"]);
	await delay(500);
	await shell(["am", "start", "-a", "android.settings.SETTINGS"]);
	await delay(2_500);
	await tapStored("Network & internet");
	await delay(1_200);
	await shell(["input", "keyevent", "KEYCODE_BACK"]);
	await delay(1_200);

	await disableTelemetry();
	const disconnected = await waitForBridgeStatus((status) => !status.trusted && !status.connected);
	assert.equal(disconnected.enabled, false, "disabling Tap focus should clear the enabled state");
	await enableTelemetry();
	await waitForBridgeStatus((status) => status.enabled && status.connected);
	await delay(500);

	await tapStored("Display & touch");
	await delay(1_200);
	await shell(["input", "keyevent", "KEYCODE_BACK"]);
	await delay(1_000);
	const { sourcePath } = await stopTake();

	const telemetry = await page.evaluate(
		(path) => window.electronAPI.getCursorTelemetry(path),
		sourcePath,
	);
	assert.ok(telemetry?.success, `telemetry failed: ${JSON.stringify(telemetry)}`);
	const samples = telemetry.samples || [];
	const clicks = samples.filter((sample) => sample.interactionType === "click");
	const ups = samples.filter((sample) => sample.interactionType === "mouseup");
	assert.equal(clicks.length, 2, "both the pre-interruption and post-reconnect taps should survive");
	assert.equal(ups.length, 2, "each surviving tap should keep its mouseup");
	assert.ok(clicks[1].cy - clicks[0].cy > 0.2, "the two surviving taps should be different Settings rows");
	assert.ok(
		samples.every((sample, index) => index === 0 || sample.timeMs >= samples[index - 1].timeMs),
		"sidecar timestamps are not monotonic",
	);
	assert.match(
		await savedNotification(),
		/Tap focus was disconnected/,
		"Missing disconnect warning on the saved recording",
	);
	await writeFile(
		new URL("telemetry-interrupt.json", outputDir),
		JSON.stringify({ sourcePath, sampleCount: samples.length, clicks }, null, 2),
	);
	console.log(JSON.stringify({ ok: true, sourcePath, samples: samples.length, clicks }, null, 2));
}
