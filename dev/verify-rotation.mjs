/**
 * Live mid-take rotation verification (emulator only).
 *
 *   node dev/verify-rotation.mjs
 *   node dev/verify-rotation.mjs --landscape
 *   node dev/verify-rotation.mjs --two-rotations
 *   RECORDLY_DEVICE=emulator-5554 node dev/verify-rotation.mjs
 *
 * Default (portrait-dominant): starts a real screen recording in portrait,
 * taps the Clock timer keypad, rotates the emulator to landscape mid-take,
 * taps a tab near the right/bottom edge (the area that used to clamp to
 * x=1.0 under swapped dimensions), rotates back to portrait and taps again.
 *
 * `--landscape` (landscape-dominant): starts in landscape, taps a tab,
 * rotates briefly to portrait and taps the keypad, rotates back to landscape
 * and taps again, then dwells in landscape so landscape segments dominate
 * the take by active duration.
 *
 * ScreenCaptureService resizes the VirtualDisplay at each orientation
 * boundary and encodes a fresh segment per orientation; at stop the join
 * targets the dominant-orientation canvas (CaptureGeometry.dominantCanvas),
 * transcoding minority segments onto it
 * (RecordingTranscoder.transcodeToCanvas) and remapping cursor samples with
 * the same fit. Both modes prove:
 *
 *   a) ffprobe shows one clean, constant-size video stream at the dominant
 *      orientation's encode size (portrait by default, landscape with
 *      `--landscape`, where width > height);
 *   b) the .cursor.json clicks from both orientations land where the
 *      segment-local recording plus dominant-canvas remap predict: dominant
 *      taps keep identity coordinates, minority taps land in the fitted
 *      band (letterbox into portrait, pillarbox into landscape);
 *   c) the editor loads the take and generates a fitted zoom region per tap.
 *
 * `--landscape` additionally samples a landscape-phase frame and asserts the
 * top/bottom bands carry content (no full-bleed letterbox bars). The
 * original rotation settings are restored in `finally` on every path.
 *
 * `--two-rotations` (portrait-dominant only) repeats the cycle after the
 * first portrait -> landscape -> portrait round trip, for
 * portrait -> landscape -> portrait -> landscape -> portrait (four
 * rotation boundaries, five taps). Every mode also asserts one continuous
 * timeline across the joins: monotonic video frame timestamps with no
 * long gap, matching container/video/audio durations, and exactly one
 * AAC audio stream.
 *
 * Artifacts land in dev/verification/ (ignored).
 */
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { mkdir, writeFile } from "node:fs/promises";
import { createRequire } from "node:module";
import { fileURLToPath } from "node:url";
import { appProcessId, devices, execOut, forward, shell } from "./adb.mjs";

const packageName = "app.tapswoop.android.debug";
const serviceName = `${packageName}/app.recordly.android.TelemetryAccessibilityService`;
// Same safety guard as verify-autozoom.mjs: never run against a phone.
assert.match(process.env.RECORDLY_DEVICE || "emulator-5554", /^emulator-/, "Use a test emulator");
const target = process.env.RECORDLY_DEVICE || "emulator-5554";
const landscapeDominant = process.argv.includes("--landscape");
const twoRotations = process.argv.includes("--two-rotations");
assert.ok(
	!(twoRotations && landscapeDominant),
	"--two-rotations repeats the portrait-dominant cycle; run it without --landscape",
);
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

const report = {
	device: target,
	attachedDevices: (await devices()).trim().split(/\r?\n/).filter(Boolean),
};
assert.ok(
	report.attachedDevices.some((line) => line.startsWith(target)),
	`${target} is not connected; attached: ${report.attachedDevices.join(", ")}`,
);

async function androidNodes() {
	let lastError;
	for (let attempt = 0; attempt < 5; attempt++) {
		try {
			await shell(["rm", "-f", "/sdcard/recordly-window.xml"]);
			const dump = await shell(["uiautomator", "dump", "/sdcard/recordly-window.xml"]);
			if (dump.code === 0) {
				const xml = (await execOut(["cat", "/sdcard/recordly-window.xml"])).toString();
				if (xml.includes("<hierarchy")) {
					return [...xml.matchAll(/<node\b([^>]*)>/g)].map((match) =>
						Object.fromEntries(
							[...match[1].matchAll(/([\w:-]+)="([^"]*)"/g)].map((attribute) => [
								attribute[1],
								decode(attribute[2]),
							]),
						),
					);
				}
			}
		} catch (error) {
			lastError = error;
		}
		await delay(400);
	}
	throw new Error(`Could not read the Android window: ${lastError ?? "empty hierarchy"}`);
}

function nodeCentre(node) {
	const bounds = node.bounds.match(/\d+/g).map(Number);
	assert.equal(bounds.length, 4, `bad bounds: ${node.bounds}`);
	return {
		bounds,
		x: Math.round((bounds[0] + bounds[2]) / 2),
		y: Math.round((bounds[1] + bounds[3]) / 2),
	};
}

async function tapNode(node) {
	const centre = nodeCentre(node);
	const result = await shell(["input", "tap", String(centre.x), String(centre.y)]);
	assert.equal(result.code, 0, result.stderr);
	return centre;
}

async function dismissAnr(nodes) {
	const wait = nodes.find((node) => node.text === "Wait");
	const close = nodes.find((node) => node.text === "Close app");
	if (!wait || !close) return false;
	await tapNode(wait);
	await delay(1_000);
	return true;
}

async function tapText(text, snapshot) {
	let nodes = snapshot ?? (await androidNodes());
	if (!snapshot && (await dismissAnr(nodes))) nodes = await androidNodes();
	const node = nodes.find((candidate) => candidate.text === text || candidate["content-desc"] === text);
	assert.ok(
		node,
		`Android control not found: ${text}; visible: ${nodes.map((candidate) => candidate.text).filter(Boolean)}`,
	);
	return tapNode(node);
}

async function showClock() {
	const result = await shell([
		"am",
		"start",
		"-n",
		"com.google.android.deskclock/com.android.deskclock.DeskClock",
	]);
	assert.equal(result.code, 0, result.stderr);
}

async function enableTelemetry() {
	const existing = (await shell(["settings", "get", "secure", "enabled_accessibility_services"])).stdout.trim();
	const set = new Set(existing.split(":").filter((entry) => entry && entry !== "null"));
	set.add(serviceName);
	await shell(["settings", "put", "secure", "enabled_accessibility_services", [...set].join(":")]);
	await shell(["settings", "put", "secure", "accessibility_enabled", "1"]);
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

async function getRotationSetting(name) {
	return (await shell(["settings", "get", "system", name])).stdout.trim();
}

/**
 * Force a user_rotation, polling until the setting sticks, then wait for the
 * window/telemetry state to settle (TouchTelemetry.setCurrentDisplaySize
 * follows the new display size; tap focus also rebinds after a rotation).
 */
async function setUserRotation(value) {
	await shell(["settings", "put", "system", "accelerometer_rotation", "0"]);
	await shell(["settings", "put", "system", "user_rotation", String(value)]);
	const deadline = Date.now() + 15_000;
	while (Date.now() < deadline) {
		if ((await getRotationSetting("user_rotation")) === String(value)) break;
		await delay(300);
	}
	assert.equal(
		await getRotationSetting("user_rotation"),
		String(value),
		`user_rotation did not become ${value}`,
	);
	// Window state and the telemetry service track the swapped size here.
	await delay(1_800);
}

// --- CaptureGeometry replica (TouchTelemetry.kt) ---------------------------
// Only aspects matter; a portrait take rotated to landscape letterboxes into
// the locked portrait frame, so landscape taps land in a horizontal band.

function geometryFit(currentWidth, currentHeight, lockedWidth, lockedHeight) {
	const effectiveLockedWidth = lockedWidth > 1 ? lockedWidth : currentWidth;
	const effectiveLockedHeight = lockedHeight > 1 ? lockedHeight : currentHeight;
	const currentAspect = currentWidth / currentHeight;
	const lockedAspect = effectiveLockedWidth / effectiveLockedHeight;
	if (currentAspect > lockedAspect) {
		const renderedHeightFraction = lockedAspect / currentAspect;
		return { offsetX: 0, offsetY: (1 - renderedHeightFraction) / 2, scaleX: 1, scaleY: renderedHeightFraction };
	}
	const renderedWidthFraction = currentAspect / lockedAspect;
	return { offsetX: (1 - renderedWidthFraction) / 2, offsetY: 0, scaleX: renderedWidthFraction, scaleY: 1 };
}

function geometryMapPoint(centerXpx, centerYpx, currentWidth, currentHeight, lockedWidth, lockedHeight) {
	const fit = geometryFit(currentWidth, currentHeight, lockedWidth, lockedHeight);
	const clamp = (value) => Math.max(0, Math.min(value, 1));
	return {
		cx: clamp(fit.offsetX + (centerXpx / currentWidth) * fit.scaleX),
		cy: clamp(fit.offsetY + (centerYpx / currentHeight) * fit.scaleY),
		fit,
	};
}

async function stopRecording(page, usedSileo = false) {
	await shell(["cmd", "statusbar", "collapse"]);
	await shell(["am", "start", "-W", "-n", `${packageName}/app.recordly.android.MainActivity`]);
	if (usedSileo) {
		await page.evaluate(() => window.electronAPI.stopNativeScreenRecording());
	} else {
		// Click the HUD's Stop control so the renderer opens the editor with the take.
		await page.getByRole("button", { name: "Stop", exact: true }).click({ timeout: 60_000 });
	}
	const log = await waitForLog(/recording written: (.+\.mp4) \(/, 60_000);
	const sourcePath = log.match(/recording written: (.+\.mp4) \(/)[1];
	await shell(["cmd", "statusbar", "collapse"]);
	await page.waitForURL(/windowType=editor/, { timeout: 60_000 });
	return sourcePath;
}

let originalRotation = null;
let stoppedCapture = false;
let browser;
let page = null;

async function restoreRotation() {
	if (!originalRotation) return;
	// user_rotation first (while accelerometer stays off), then the
	// accelerometer preference, so the device never auto-rotates mid-restore.
	await shell(["settings", "put", "system", "user_rotation", originalRotation.userRotation]).catch(() => {});
	await shell(["settings", "put", "system", "accelerometer_rotation", originalRotation.accelerometerRotation]).catch(() => {});
	report.restoredRotation = {
		userRotation: await getRotationSetting("user_rotation").catch(() => null),
		accelerometerRotation: await getRotationSetting("accelerometer_rotation").catch(() => null),
	};
}

try {
	originalRotation = {
		userRotation: await getRotationSetting("user_rotation"),
		accelerometerRotation: await getRotationSetting("accelerometer_rotation"),
	};
	report.originalRotation = originalRotation;

	// Clean idle start: overlay allowed (Sileo setup path), telemetry on, and
	// a known portrait orientation before capture locks its geometry.
	const appopsBefore = (await shell(["appops", "get", packageName, "SYSTEM_ALERT_WINDOW"])).stdout.trim();
	report.overlayAppopBefore = appopsBefore;
	await shell(["appops", "set", "--uid", packageName, "SYSTEM_ALERT_WINDOW", "allow"]);
	await shell(["appops", "set", packageName, "SYSTEM_ALERT_WINDOW", "allow"]);
	await enableTelemetry();
	const initialRotation = landscapeDominant ? 1 : 0;
	await setUserRotation(initialRotation);
	assert.equal(await getRotationSetting("accelerometer_rotation"), "0", "accelerometer_rotation must be off");
	assert.equal(
		await getRotationSetting("user_rotation"),
		String(initialRotation),
		`user_rotation must start ${landscapeDominant ? "landscape" : "portrait"}`,
	);
	report.landscapeDominant = landscapeDominant;
	report.twoRotations = twoRotations;

	const sizeOutput = (await shell(["wm", "size"])).stdout;
	const screen =
		sizeOutput.match(/Override size:\s*(\d+)x(\d+)/) ||
		sizeOutput.match(/Physical size:\s*(\d+)x(\d+)/);
	assert.ok(screen, `Could not read display size: ${sizeOutput}`);
	const portraitWidth = Number(screen[1]);
	const portraitHeight = Number(screen[2]);
	report.portraitSize = { width: portraitWidth, height: portraitHeight };
	report.landscapeSize = { width: portraitHeight, height: portraitWidth };

	// Resolve every target before recording: UiAutomator dumps rebind Tap
	// focus on API 37, so mid-take we only dump once (portrait-dominant mode's
	// landscape layout). Landscape-dominant mode resolves both orientations
	// up front and never dumps mid-take.
	let portraitFive = null;
	let portraitStopwatchTab = null;
	let portraitTimersTab = null;
	let landscapeTimersTab = null;
	let landscapeBedtimeTab = null;
	let landscapeStopwatchTab = null;
	async function resolvePortraitTargets() {
		await setUserRotation(0);
		await delay(500);
		let nodes = await androidNodes();
		if (await dismissAnr(nodes)) nodes = await androidNodes();
		if (!nodes.some((node) => node.text === "1")) {
			await tapText("Timers", nodes);
			await delay(1_000);
			nodes = await androidNodes();
		}
		portraitFive = nodes.find((node) => node.text === "5");
		portraitStopwatchTab = nodes.find(
			(node) => node["content-desc"] === "Stopwatch" && node.clickable === "true",
		);
		portraitTimersTab = nodes.find((node) => node["content-desc"] === "Timers");
		assert.ok(portraitFive, "Portrait Clock keypad '5' not found before recording");
		assert.ok(portraitStopwatchTab, "Portrait Clock Stopwatch tab not found before recording");
		if (twoRotations && !landscapeDominant) {
			assert.ok(portraitTimersTab, "Portrait Clock Timers tab not found before recording (second-cycle target)");
		}
		report.portraitTargets = {
			five: { bounds: portraitFive.bounds, centre: nodeCentre(portraitFive) },
			stopwatchTab: { bounds: portraitStopwatchTab.bounds, centre: nodeCentre(portraitStopwatchTab) },
			...(portraitTimersTab
				? { timersTab: { bounds: portraitTimersTab.bounds, centre: nodeCentre(portraitTimersTab) } }
				: {}),
		};
	}
	await showClock();
	await delay(2_000);
	if (landscapeDominant) {
		let landscapeNodes = await androidNodes();
		if (await dismissAnr(landscapeNodes)) landscapeNodes = await androidNodes();
		// The selected tab reports clickable=false, so resolve by desc only;
		// selection is normalized below so the mid-take taps really click.
		landscapeTimersTab = landscapeNodes.find((node) => node["content-desc"] === "Timers");
		landscapeBedtimeTab = landscapeNodes.find((node) => node["content-desc"] === "Bedtime");
		landscapeStopwatchTab = landscapeNodes.find((node) => node["content-desc"] === "Stopwatch");
		assert.ok(landscapeTimersTab, "Landscape Clock Timers tab not found before recording");
		assert.ok(landscapeBedtimeTab, "Landscape Clock Bedtime tab not found before recording");
		assert.ok(landscapeStopwatchTab, "Landscape Clock Stopwatch tab not found before recording");
		report.landscapeTargets = {
			timersTab: { bounds: landscapeTimersTab.bounds, centre: nodeCentre(landscapeTimersTab) },
			bedtimeTab: { bounds: landscapeBedtimeTab.bounds, centre: nodeCentre(landscapeBedtimeTab) },
		};
		await resolvePortraitTargets();
		await setUserRotation(1);
		// Normalize onto the Stopwatch page so the Timers tab (first mid-take
		// tap) is unselected and clickable; that tap also leaves Clock on the
		// Timers page, which the brief portrait keypad tap needs.
		await tapNode(landscapeStopwatchTab).catch(() => {});
		await delay(800);
	} else {
		await resolvePortraitTargets();
	}

	await shell(["am", "start", "-n", `${packageName}/app.recordly.android.MainActivity`]);
	await delay(2_000);
	let pid = "";
	for (let attempt = 0; attempt < 20; attempt++) {
		pid = await appProcessId(packageName);
		if (pid) break;
		await delay(500);
	}
	assert.ok(pid, "Could not start Recordly on the emulator");
	await forward(9222, `localabstract:webview_devtools_remote_${pid}`);
	for (let attempt = 0; attempt < 5; attempt++) {
		try {
			browser = await chromium.connectOverCDP("http://127.0.0.1:9222", { timeout: 30_000 });
			break;
		} catch (error) {
			if (attempt === 4) throw error;
			await delay(2_000);
		}
	}
	assert.ok(browser, "Could not connect to the Recordly WebView");
	await shell(["logcat", "-c"]);
	await delay(1_000);
	page = browser
		.contexts()
		.flatMap((context) => context.pages())
		.find((candidate) => candidate.url().startsWith("http://127.0.0.1:"));
	assert.ok(page, "Recordly renderer not found");

	// A previous failed run may have left a take running or an export card up.
	if (/capture started/.test(await captureLog())) {
		await page.evaluate(() => window.electronAPI.stopNativeScreenRecording()).catch(() => {});
		await delay(1_500);
		report.cleanedLeftoverCapture = true;
	}
	const exportCard = await page.locator(".cut-export-card").count().catch(() => 0);
	if (exportCard > 0) {
		await page.evaluate(() => window.__recordlyDismissCutRoomOverlay?.()).catch(() => {});
		await delay(500);
		report.cleanedExportCard = true;
	}

	// Open the Sileo setup (or the fallback HUD), exactly as verify-autozoom.
	let recorderPage = browser
		.contexts()
		.flatMap((context) => context.pages())
		.find((candidate) => candidate.url().includes("recorder.html"));
	let usedSileo = Boolean(recorderPage);
	if (!usedSileo && !page.url().includes("windowType=hud-overlay")) {
		for (let attempt = 0; attempt < 3 && !usedSileo && !page.url().includes("windowType=hud-overlay"); attempt++) {
			await page
				.evaluate(() => {
					setTimeout(() => window.electronAPI.showRecordingHud(), 100);
				})
				.catch(() => {});
			await delay(1_200);
			const pages = browser.contexts().flatMap((context) => context.pages());
			recorderPage = pages.find((candidate) => candidate.url().includes("recorder.html"));
			if (recorderPage) {
				usedSileo = true;
				break;
			}
			await shell(["am", "start", "-W", "-n", `${packageName}/app.recordly.android.MainActivity`]);
			await delay(800);
			page = browser
				.contexts()
				.flatMap((context) => context.pages())
				.find((candidate) => candidate.url().startsWith("http://127.0.0.1:"));
		}
		assert.ok(usedSileo || page.url().includes("windowType=hud-overlay"), "Could not open the recording HUD or Sileo overlay");
	}
	report.usedSileo = usedSileo;
	await shell(["logcat", "-c"]);
	if (usedSileo) {
		await recorderPage.waitForFunction(() => document.querySelector(".recorder-stage")?.getAttribute("data-phase") === "setup");
		await recorderPage.locator("[data-sileo-header]").click({ timeout: 20_000 });
		await delay(400);
		// The audio-presence assertions below need a microphone track: turn
		// the sheet's own Mic switch on if a previous run left it off.
		const micSwitch = recorderPage.getByRole("switch", { name: "Microphone" });
		if (await micSwitch.count()) {
			await micSwitch.waitFor({ state: "visible", timeout: 5_000 }).catch(() => {});
			if ((await micSwitch.getAttribute("aria-checked").catch(() => null)) !== "true") {
				try {
					await micSwitch.evaluate((element) => element.click());
				} catch {
					await micSwitch.click({ timeout: 5_000 }).catch(() => {});
				}
				await recorderPage
					.waitForFunction(
						() => document.querySelector('[aria-label="Microphone"]')?.getAttribute("aria-checked") === "true",
						null,
						{ timeout: 5_000 },
					)
					.catch(() => {});
			}
			assert.equal(
				await micSwitch.getAttribute("aria-checked").catch(() => null),
				"true",
				"Microphone switch must be on for the rotation take's audio track",
			);
		}
		await recorderPage.getByRole("button", { name: "New recording" }).click({ timeout: 20_000 });
	} else {
		await page.waitForTimeout(500);
		await page.getByRole("button", { name: "Record", exact: true }).click({ timeout: 90_000 });
	}
	const consentDeadline = Date.now() + 60_000;
	let sourceSheetOpened = false;
	while (Date.now() < consentDeadline) {
		const nodes = await androidNodes();
		if (await dismissAnr(nodes)) continue;
		const find = (text) => nodes.find((node) => node.text === text);
		const tap = async (node) => {
			if (node) await tapNode(node);
			return Boolean(node);
		};
		const oneApp = find("Share one app");
		const entireScreen = find("Share entire screen");
		let acted = false;
		if (find("While using the app")) {
			acted = await tap(find("While using the app"));
		} else if (find("Allow")) {
			acted = await tap(find("Allow"));
		} else if (oneApp && entireScreen) {
			acted = await tap(entireScreen);
			sourceSheetOpened = false;
		} else if (oneApp && !sourceSheetOpened) {
			acted = await tap(oneApp);
			sourceSheetOpened = true;
		} else if (find("Next")) {
			acted = await tap(find("Next"));
			sourceSheetOpened = false;
		} else if (find("Share screen") || find("Share") || find("Start now")) {
			await tapNode(find("Share screen") ?? find("Share") ?? find("Start now"));
			break;
		} else if (entireScreen) {
			acted = await tap(entireScreen);
			sourceSheetOpened = false;
		}
		if (/capture started/.test(await captureLog())) break;
		await delay(acted ? (sourceSheetOpened ? 1_500 : 600) : 300);
	}
	await waitForLog(usedSileo ? /timeline aligned to first frame/ : /capture resumed/);
	await delay(1_500);
	const startedLog = await captureLog();
	report.captureStartedLine = startedLog.match(/capture started[^\n]*/)?.[0] ?? null;
	assert.ok(report.captureStartedLine, "No 'capture started' line in the log");
	const lockMatch = report.captureStartedLine.match(/capture started (\d+)x(\d+) \(encode (\d+)x(\d+)\)/);
	assert.ok(lockMatch, `Unexpected capture-started line: ${report.captureStartedLine}`);
	report.lockedRawSize = { width: Number(lockMatch[1]), height: Number(lockMatch[2]) };
	report.lockedEncodeSize = { width: Number(lockMatch[3]), height: Number(lockMatch[4]) };

	// --- Mid-take taps -------------------------------------------------------
	// Portrait-dominant: portrait tap, rotate landscape + tap, rotate back
	// and tap. Landscape-dominant mirrors it so landscape segments win the
	// active-duration vote for the joined canvas.
	let portraitTap = null;
	let landscapeTap = null;
	let landscapeTap2 = null;
	let landscapeCentre1 = null;
	let bedtimeCentre = null;
	let stopwatchTap = null;
	let portraitTimersTap = null;
	if (landscapeDominant) {
		await shell(["cmd", "statusbar", "collapse"]);
		await showClock();
		await delay(2_500);
		// The consent activity is portrait, so segment 1 starts portrait even
		// though the display settles landscape right after consent — and the
		// service can miss that first rotation. Force a registered boundary
		// now (portrait is a no-op for the service, landscape starts segment
		// 2) so the long first landscape phase accrues to landscape.
		await setUserRotation(0);
		await delay(400);
		await setUserRotation(1);
		// Telemetry drops its bounds cache at a rotation and needs a few
		// seconds to snapshot the new layout; settle before tapping or the
		// clicks arrive with unresolved bounds and form no pairs.
		await delay(3_000);
		landscapeCentre1 = nodeCentre(landscapeTimersTab);
		assert.ok(
			landscapeCentre1.bounds[2] > portraitWidth,
			`Landscape bounds do not exceed portrait width: ${landscapeTimersTab.bounds}`,
		);
		landscapeTap = await tapNode(landscapeTimersTab);
		report.landscapeTarget = { bounds: landscapeTimersTab.bounds, centre: landscapeCentre1, tap: landscapeTap };
		report.taps = [{ phase: "landscape", label: "Clock Timers tab", ...landscapeTap }];
		await writeFile(new URL("rotation-landscape.png", outputDir), await execOut(["screencap", "-p"]));
		await delay(9_000);

		// Brief portrait segment: tap the pre-resolved keypad target.
		await setUserRotation(0);
		await delay(3_000);
		report.rotationAfterPortraitSet = await getRotationSetting("user_rotation");
		portraitTap = await tapNode(portraitFive);
		report.taps.push({ phase: "portrait", label: "Clock keypad 5", ...portraitTap });
		await writeFile(new URL("rotation-portrait.png", outputDir), await execOut(["screencap", "-p"]));
		await delay(2_000);

		// Back to landscape for the rest of the take so landscape dominates.
		// The long dwell also outlasts the trailing portrait segment created
		// when stopRecording brings the (portrait) app forward to stop.
		await setUserRotation(1);
		report.rotationAfterLandscapeSet = await getRotationSetting("user_rotation");
		await delay(3_000);
		landscapeTap2 = await tapNode(landscapeBedtimeTab);
		report.taps.push({ phase: "landscape-again", label: "Clock Bedtime tab", ...landscapeTap2 });
		await writeFile(new URL("rotation-landscape-again.png", outputDir), await execOut(["screencap", "-p"]));
		await delay(11_000);
	} else {
		await shell(["cmd", "statusbar", "collapse"]);
		await showClock();
		await delay(4_000);
		portraitTap = await tapNode(portraitFive);
		report.taps = [{ phase: "portrait", label: "Clock keypad 5", ...portraitTap }];
		await writeFile(new URL("rotation-portrait.png", outputDir), await execOut(["screencap", "-p"]));
		await delay(2_800);

		// --- Rotate to landscape mid-take, then tap near right/bottom ------
		const logBeforeLandscapeDump = await captureLog();
		await setUserRotation(1);
		report.rotationAfterLandscapeSet = await getRotationSetting("user_rotation");
		// One deliberate mid-take dump to resolve the rotated layout. The
		// service rebinds after a dump on API 37 and repairs within ~1 s; wait
		// it out.
		const landscapeNodes = await androidNodes();
		const landscapeDelta = (await captureLog()).slice(logBeforeLandscapeDump.length);
		report.landscapeDumpLog = landscapeDelta
			.split(/\r?\n/)
			.filter((line) => /disconnect|connected|rotation|locked|setCurrentDisplaySize/i.test(line));
		const bedtimeTab = landscapeNodes.find(
			(node) => node["content-desc"] === "Bedtime" && node.clickable === "true",
		);
		assert.ok(bedtimeTab, `Landscape Bedtime tab not found; visible: ${landscapeNodes.map((n) => n["content-desc"] || n.text).filter(Boolean)}`);
		landscapeBedtimeTab = bedtimeTab;
		bedtimeCentre = nodeCentre(bedtimeTab);
		assert.ok(
			bedtimeCentre.bounds[2] > portraitWidth,
			`Landscape bounds do not exceed portrait width: ${bedtimeTab.bounds}`,
		);
		await delay(1_600);
		landscapeTap = await tapNode(bedtimeTab);
		report.landscapeTarget = { bounds: bedtimeTab.bounds, centre: bedtimeCentre, tap: landscapeTap };
		report.taps.push({ phase: "landscape", label: "Clock Bedtime tab", ...landscapeTap });
		await writeFile(new URL("rotation-landscape.png", outputDir), await execOut(["screencap", "-p"]));
		await delay(2_800);

		// --- Rotate back to portrait and tap once more ----------------------
		await setUserRotation(0);
		report.rotationAfterPortraitSet = await getRotationSetting("user_rotation");
		stopwatchTap = await tapNode(portraitStopwatchTab);
		report.taps.push({ phase: "portrait-again", label: "Clock Stopwatch tab", ...stopwatchTap });
		await writeFile(new URL("rotation-portrait-again.png", outputDir), await execOut(["screencap", "-p"]));
		await delay(2_600);

		// --- Second cycle (--two-rotations): landscape again, then portrait -
		// Reuses the pre-resolved landscape Bedtime tab (no mid-take dump on
		// the second rotation) and lands the final portrait tap on the
		// Timers tab, unselected again after the Stopwatch tap above.
		if (twoRotations) {
			await setUserRotation(1);
			report.rotationAfterLandscapeSet2 = await getRotationSetting("user_rotation");
			await delay(1_600);
			landscapeTap2 = await tapNode(landscapeBedtimeTab);
			report.taps.push({ phase: "landscape-again-2", label: "Clock Bedtime tab (second cycle)", ...landscapeTap2 });
			await writeFile(new URL("rotation-landscape-again2.png", outputDir), await execOut(["screencap", "-p"]));
			await delay(2_800);

			await setUserRotation(0);
			report.rotationAfterPortraitSet2 = await getRotationSetting("user_rotation");
			portraitTimersTap = await tapNode(portraitTimersTab);
			report.taps.push({ phase: "portrait-final", label: "Clock Timers tab (second cycle)", ...portraitTimersTap });
			await writeFile(new URL("rotation-portrait-final.png", outputDir), await execOut(["screencap", "-p"]));
			await delay(2_600);
		}
	}

	const sourcePath = await stopRecording(page, usedSileo);
	stoppedCapture = true;
	report.sourcePath = sourcePath;
	await delay(3_000);

	// The editor must load the take cleanly.
	let editorState = null;
	for (let attempt = 0; attempt < 40; attempt++) {
		editorState = await page.evaluate(() => {
			const videos = [...document.querySelectorAll("video")].map((video) => ({
				width: video.videoWidth,
				height: video.videoHeight,
				duration: video.duration,
				readyState: video.readyState,
				error: video.error?.message ?? null,
			}));
			return { url: location.href, videos };
		});
		if (editorState.videos.some((video) => video.readyState >= 2 && video.width > 0)) break;
		await delay(500);
	}
	report.editorState = editorState;
	assert.ok(
		editorState.videos.some((video) => video.readyState >= 2 && video.width > 0 && video.height > 0),
		`Editor did not decode the take: ${JSON.stringify(editorState)}`,
	);
	await writeFile(new URL("rotation-editor.png", outputDir), await execOut(["screencap", "-p"]));

	// --- (a) ffprobe: one constant stream at the dominant orientation -------
	const localMp4 = fileURLToPath(new URL("rotation-take.mp4", outputDir));
	await writeFile(new URL("rotation-take.mp4", outputDir), await execOut(["run-as", packageName, "cat", sourcePath]));
	const cursorRaw = (await execOut(["run-as", packageName, "cat", `${sourcePath}.cursor.json`])).toString();
	await writeFile(new URL("rotation-take.cursor.json", outputDir), cursorRaw);
	report.cursorSidecarBytes = cursorRaw.length;

	const probe = JSON.parse(
		execFileSync(
			"ffprobe",
			["-v", "error", "-show_streams", "-show_frames", "-select_streams", "v:0", "-of", "json", localMp4],
			{ encoding: "utf8", maxBuffer: 1 << 24 },
		),
	);
	const videoStreams = probe.streams.filter((stream) => stream.codec_type === "video");
	assert.equal(videoStreams.length, 1, `expected one video stream, got ${videoStreams.length}`);
	const video = videoStreams[0];
	const frames = (probe.frames || []).filter((frame) => frame.media_type === "video");
	report.ffprobe = {
		codec: video.codec_name,
		width: Number(video.width),
		height: Number(video.height),
		duration: Number(probe.streams[0]?.duration ?? 0) || null,
		frameCount: frames.length,
		uniqueFrameSizes: [...new Set(frames.map((frame) => `${frame.width}x${frame.height}`))],
	};
	assert.equal(video.codec_name, "h264", `unexpected codec ${video.codec_name}`);
	if (landscapeDominant) {
		assert.ok(
			Number(video.width) > Number(video.height),
			`landscape-dominant stream is not landscape: ${video.width}x${video.height}`,
		);
	} else {
		assert.ok(
			Number(video.width) < Number(video.height),
			`recorded stream is not portrait-dominant: ${video.width}x${video.height}`,
		);
	}
	// Dominant encode dims: the take-start encode dims, swapped when the
	// dominant orientation is landscape (capture starts portrait through the
	// consent activity even in --landscape mode).
	const dominantEncode = landscapeDominant
		? { width: report.lockedEncodeSize.height, height: report.lockedEncodeSize.width }
		: report.lockedEncodeSize;
	assert.equal(Number(video.width), dominantEncode.width, "stream width != dominant encode width");
	assert.equal(Number(video.height), dominantEncode.height, "stream height != dominant encode height");
	assert.ok(frames.length > 60, `only ${frames.length} video frames in the take`);
	assert.deepEqual(
		report.ffprobe.uniqueFrameSizes,
		[`${video.width}x${video.height}`],
		"video frames changed size mid-take (corrupted/mixed stream)",
	);

	// --- (a2) audio presence & continuous duration across the joins -------
	// A rotation join that dropped or duplicated a segment's audio (or
	// rebased video timestamps onto a new clock) shows up here as a
	// missing/mismatched AAC stream or a frame-timestamp gap, while the
	// constant-size video check above would still pass.
	const allProbe = JSON.parse(
		execFileSync(
			"ffprobe",
			["-v", "error", "-show_streams", "-show_format", "-of", "json", localMp4],
			{ encoding: "utf8", maxBuffer: 1 << 24 },
		),
	);
	const audioStreams = (allProbe.streams || []).filter((stream) => stream.codec_type === "audio");
	const audioStream = audioStreams[0] ?? null;
	const formatDuration = Number(allProbe.format?.duration);
	const videoDuration = Number(video.duration ?? allProbe.streams.find((stream) => stream.codec_type === "video")?.duration);
	const audioDuration = Number(audioStream?.duration);
	const frameTimes = frames
		.map((frame) => Number(frame.best_effort_timestamp_time ?? frame.pts_time))
		.filter((value) => Number.isFinite(value));
	let maxFrameGapSeconds = 0;
	let nonMonotonicFrameTimestamps = 0;
	for (let index = 1; index < frameTimes.length; index++) {
		const gap = frameTimes[index] - frameTimes[index - 1];
		if (gap < -0.001) nonMonotonicFrameTimestamps += 1;
		if (gap > maxFrameGapSeconds) maxFrameGapSeconds = gap;
	}
	report.continuity = {
		formatDurationSeconds: Number.isFinite(formatDuration) ? formatDuration : null,
		videoDurationSeconds: Number.isFinite(videoDuration) ? videoDuration : null,
		audioDurationSeconds: Number.isFinite(audioDuration) ? audioDuration : null,
		audioCodec: audioStream?.codec_name ?? null,
		audioStreamCount: audioStreams.length,
		frameTimestampCount: frameTimes.length,
		firstFrameSeconds: frameTimes[0] ?? null,
		lastFrameSeconds: frameTimes.at(-1) ?? null,
		maxVideoFrameGapSeconds: Number(maxFrameGapSeconds.toFixed(4)),
		nonMonotonicFrameTimestamps,
	};
	assert.equal(audioStreams.length, 1, `expected exactly one audio stream across the rotations, got ${audioStreams.length}`);
	assert.equal(audioStream.codec_name, "aac", `unexpected audio codec ${audioStream.codec_name}`);
	assert.ok(
		Number.isFinite(audioDuration) && audioDuration > 1,
		`audio stream has no usable duration: ${audioStream?.duration}`,
	);
	assert.ok(
		Number.isFinite(formatDuration) && formatDuration > 1 &&
			Number.isFinite(videoDuration) && videoDuration > 1,
		`container/video duration missing: ${JSON.stringify(report.continuity)}`,
	);
	assert.ok(
		Math.abs(videoDuration - audioDuration) <= 1,
		`audio/video durations diverged across the rotation join: ${JSON.stringify(report.continuity)}`,
	);
	assert.ok(
		Math.abs(formatDuration - videoDuration) <= 1,
		`container/video durations diverged across the rotation join: ${JSON.stringify(report.continuity)}`,
	);
	assert.equal(nonMonotonicFrameTimestamps, 0, `video frame timestamps went backwards across a rotation join: ${JSON.stringify(report.continuity)}`);
	assert.ok(
		maxFrameGapSeconds <= 0.5,
		`video frame timestamps have a ${maxFrameGapSeconds.toFixed(3)}s gap across a rotation join (discontinuous timeline)`,
	);

	// Landscape-dominant only: a frame from the opening landscape segment
	// must be full-bleed — top/bottom bands carry content, unlike the pure
	// black letterbox bars a portrait-locked join would produce.
	if (landscapeDominant) {
		// Segment 1 is the brief portrait lead-in (consent race + boundary
		// dance); by 12 s the joined timeline is inside the first long
		// full-bleed landscape segment.
		const frameSecond = 12;
		const gray = execFileSync(
			"ffmpeg",
			["-v", "error", "-ss", String(frameSecond), "-i", localMp4, "-frames:v", "1", "-vf", "format=gray", "-f", "rawvideo", "-"],
			{ maxBuffer: 1 << 26 },
		);
		const frameWidth = Number(video.width);
		const frameHeight = Number(video.height);
		assert.ok(gray.length >= frameWidth * frameHeight, `short gray frame: ${gray.length} bytes`);
		const bandRows = Math.max(1, Math.round(frameHeight * 0.04));
		const nonBlackFraction = (rowStart, rowEnd) => {
			let nonBlack = 0;
			let total = 0;
			for (let row = rowStart; row < rowEnd; row++) {
				const offset = row * frameWidth;
				for (let col = 0; col < frameWidth; col++) {
					total += 1;
					if (gray[offset + col] > 16) nonBlack += 1;
				}
			}
			return nonBlack / total;
		};
		const topFraction = nonBlackFraction(0, bandRows);
		const bottomFraction = nonBlackFraction(frameHeight - bandRows, frameHeight);
		report.blackBarCheck = {
			frameSecond,
			bandRows,
			topNonBlackFraction: Number(topFraction.toFixed(5)),
			bottomNonBlackFraction: Number(bottomFraction.toFixed(5)),
		};
		assert.ok(topFraction > 0.001, `top band is blank (letterbox?): non-black fraction ${topFraction}`);
		assert.ok(bottomFraction > 0.001, `bottom band is blank (letterbox?): non-black fraction ${bottomFraction}`);
	}

	// --- (b) telemetry mapping ----------------------------------------------
	const telemetry = await page.evaluate(
		(path) => window.electronAPI.getCursorTelemetry(path),
		sourcePath,
	);
	const clicks = (telemetry.samples || []).filter((sample) => sample.interactionType === "click");
	const mouseups = (telemetry.samples || []).filter((sample) => sample.interactionType === "mouseup");
	report.samples = (telemetry.samples || []).map((sample) => ({
		timeMs: sample.timeMs,
		cx: sample.cx,
		cy: sample.cy,
		interactionType: sample.interactionType,
	}));
	report.clickCount = clicks.length;
	report.mouseupCount = mouseups.length;
	const expectedClicks = twoRotations ? 5 : 3;
	assert.equal(
		clicks.length,
		expectedClicks,
		`expected ${expectedClicks} clicks (${twoRotations ? "two portrait->landscape->portrait cycles" : "portrait + landscape + portrait"}), got ${clicks.length}: ${JSON.stringify(clicks)}`,
	);
	assert.equal(mouseups.length, clicks.length, "click/mouseup pairs diverged");

	// lockedRawSize is the take-start orientation (always portrait here: the
	// consent activity is portrait). The join canvas is the dominant
	// orientation by active duration — portrait by default, landscape with
	// --landscape (the locked dimensions swapped). Telemetry records
	// segment-local normalized coordinates and the join remaps them onto
	// that canvas with the same fit geometryMapPoint models: identity on
	// the dominant orientation, fitted band for the minority orientation.
	const lockedWidth = report.lockedRawSize.width;
	const lockedHeight = report.lockedRawSize.height;
	const dominantWidth = landscapeDominant ? lockedHeight : lockedWidth;
	const dominantHeight = landscapeDominant ? lockedWidth : lockedHeight;
	const landscapeFit = geometryFit(portraitHeight, portraitWidth, dominantWidth, dominantHeight);
	const portraitFit = geometryFit(portraitWidth, portraitHeight, dominantWidth, dominantHeight);
	const expectations = landscapeDominant
		? [
				{
					phase: "landscape",
					predicted: geometryMapPoint(landscapeCentre1.x, landscapeCentre1.y, portraitHeight, portraitWidth, dominantWidth, dominantHeight),
				},
				{
					phase: "portrait",
					predicted: geometryMapPoint(portraitTap.x, portraitTap.y, portraitWidth, portraitHeight, dominantWidth, dominantHeight),
				},
				{
					phase: "landscape-again",
					predicted: geometryMapPoint(
						report.landscapeTargets.bedtimeTab.centre.x,
						report.landscapeTargets.bedtimeTab.centre.y,
						portraitHeight,
						portraitWidth,
						dominantWidth,
						dominantHeight,
					),
				},
			]
		: [
				{
					phase: "portrait",
					predicted: geometryMapPoint(portraitTap.x, portraitTap.y, portraitWidth, portraitHeight, dominantWidth, dominantHeight),
				},
				{
					phase: "landscape",
					predicted: geometryMapPoint(bedtimeCentre.x, bedtimeCentre.y, portraitHeight, portraitWidth, dominantWidth, dominantHeight),
				},
				{
					phase: "portrait-again",
					predicted: geometryMapPoint(stopwatchTap.x, stopwatchTap.y, portraitWidth, portraitHeight, dominantWidth, dominantHeight),
				},
				...(twoRotations
					? [
							{
								phase: "landscape-again-2",
								predicted: geometryMapPoint(bedtimeCentre.x, bedtimeCentre.y, portraitHeight, portraitWidth, dominantWidth, dominantHeight),
							},
							{
								phase: "portrait-final",
								predicted: geometryMapPoint(portraitTimersTap.x, portraitTimersTap.y, portraitWidth, portraitHeight, dominantWidth, dominantHeight),
							},
						]
					: []),
			];
	report.predictions = expectations.map((entry) => ({
		phase: entry.phase,
		cx: Number(entry.predicted.cx.toFixed(4)),
		cy: Number(entry.predicted.cy.toFixed(4)),
	}));
	report.landscapeFit = {
		offsetY: Number(landscapeFit.offsetY.toFixed(4)),
		scaleY: Number(landscapeFit.scaleY.toFixed(4)),
		offsetX: Number(landscapeFit.offsetX.toFixed(4)),
		scaleX: Number(landscapeFit.scaleX.toFixed(4)),
	};
	for (const [index, click] of clicks.entries()) {
		const expected = expectations[index].predicted;
		assert.ok(
			Math.abs(click.cx - expected.cx) <= 0.03,
			`${expectations[index].phase} click cx ${click.cx} != predicted ${expected.cx.toFixed(3)}`,
		);
		assert.ok(
			Math.abs(click.cy - expected.cy) <= 0.03,
			`${expectations[index].phase} click cy ${click.cy} != predicted ${expected.cy.toFixed(3)}`,
		);
	}
	if (landscapeDominant) {
		const portraitClick = clicks[1];
		report.portraitFit = {
			offsetX: Number(portraitFit.offsetX.toFixed(4)),
			scaleX: Number(portraitFit.scaleX.toFixed(4)),
			offsetY: Number(portraitFit.offsetY.toFixed(4)),
			scaleY: Number(portraitFit.scaleY.toFixed(4)),
		};
		assert.ok(
			portraitClick.cx >= portraitFit.offsetX - 0.03 &&
				portraitClick.cx <= portraitFit.offsetX + portraitFit.scaleX + 0.03,
			`portrait click cx ${portraitClick.cx} outside pillarbox band [${portraitFit.offsetX.toFixed(3)}, ${(portraitFit.offsetX + portraitFit.scaleX).toFixed(3)}]`,
		);
		assert.ok(
			portraitClick.cx > 0.2 && portraitClick.cx < 0.8,
			`portrait click cx ${portraitClick.cx} is not pillarboxed toward the centre`,
		);
	} else {
		const landscapeClick = clicks[1];
		assert.ok(
			landscapeClick.cy >= landscapeFit.offsetY - 0.02 &&
				landscapeClick.cy <= landscapeFit.offsetY + landscapeFit.scaleY + 0.02,
			`landscape click cy ${landscapeClick.cy} outside letterbox band [${landscapeFit.offsetY.toFixed(3)}, ${(landscapeFit.offsetY + landscapeFit.scaleY).toFixed(3)}]`,
		);
		assert.ok(landscapeClick.cx < 0.95, `landscape click cx ${landscapeClick.cx} looks clamped to the edge (swapped-dimension bug)`);
		assert.ok(landscapeClick.cx > 0.05, `landscape click cx ${landscapeClick.cx} is implausible for a right-side tab`);
	}

	// --- (c) editor zoom regions --------------------------------------------
	let project = null;
	const sourceName = sourcePath.split("/").pop();
	for (let attempt = 0; attempt < 90; attempt++) {
		const candidates = [];
		const current = await page.evaluate(() => window.electronAPI.loadCurrentProjectFile());
		if (current?.project) candidates.push(current.project);
		const list = await page.evaluate(() => window.electronAPI.listProjectFiles());
		const newest = (list.projects || []).sort((a, b) => (b.updatedAt || 0) - (a.updatedAt || 0))[0];
		if (newest) {
			const loaded = await page.evaluate((path) => window.electronAPI.loadProjectFile(path), newest.path);
			if (loaded?.project) candidates.push(loaded.project);
		}
		const matching = candidates.filter((candidate) => candidate.videoPath?.includes(sourceName));
		if (matching.length) {
			project =
				matching.find((candidate) => (candidate.editor?.zoomRegions || []).length > 0) || matching[0];
			if ((project.editor?.zoomRegions || []).length > 0) break;
		}
		await delay(1_000);
	}
	assert.ok(project, "No autosaved project for the rotation take");
	const regions = project.editor?.zoomRegions || [];
	report.regions = regions.map((region) => ({
		startMs: region.startMs,
		endMs: region.endMs,
		depth: region.depth,
		focus: region.focus,
		fitTransitions: region.fitTransitions,
	}));
	report.editorSettings = {
		zoomClassicMode: project.editor?.zoomClassicMode,
		connectZooms: project.editor?.connectZooms,
	};
	assert.equal(regions.length, clicks.length, `expected one zoom region per tap: ${regions.length} regions, ${clicks.length} clicks`);
	for (const click of clicks) {
		const region = regions.find((candidate) => click.timeMs >= candidate.startMs && click.timeMs <= candidate.endMs);
		assert.ok(region, `tap at ${click.timeMs}ms is not covered by a zoom region`);
		assert.equal(click.timeMs - region.startMs, 250, `tap at ${click.timeMs}ms does not have the 250 ms lead`);
		assert.equal(region.depth, 2, `tap at (${click.cx}, ${click.cy}) chose depth ${region.depth}, expected 2`);
		assert.equal(region.fitTransitions, true, "saved auto-zoom must retain fitted transitions");
	}

	const finalLog = await captureLog();
	report.rotationLogLines = finalLog
		.split(/\r?\n/)
		.filter((line) => /capture started|rotated|locked|recording written|timeline aligned/i.test(line));
	assert.doesNotMatch(
		finalLog,
		/segment \d+[^\n]*(skipping its samples|could not be fitted onto the dominant canvas)/,
		"a segment was skipped at the join or could not be fitted onto the dominant canvas",
	);
	report.ok = true;
} catch (error) {
	report.error = String(error?.message || error);
	console.error(error);
	process.exitCode = 1;
} finally {
	// Always restore the pre-run rotation settings, whatever happened above.
	await restoreRotation().catch(() => {});
	if (!stoppedCapture && page && /capture started/.test(await captureLog().catch(() => ""))) {
		await restoreRotation().catch(() => {});
		await page.evaluate(() => window.electronAPI.stopNativeScreenRecording()).catch(() => {});
		await delay(2_000);
	}
	await writeFile(new URL("rotation-report.json", outputDir), JSON.stringify(report, null, 2)).catch(() => {});
	await browser?.close().catch(() => {});
}
console.log(JSON.stringify(report, null, 2));
