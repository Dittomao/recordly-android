/**
 * Exercise the packaged Sileo recorder surface in Chromium.
 *
 * The renderer half of the floating setup: the actual Sileo component, the
 * shared Record control, compact arrival, tap-to-expand, the 20 s idle fold,
 * outside-tap fold, Back dismissal, reduced motion and small-phone
 * containment, and the short inset-constrained native WebView sizes
 * (336x420, 374x280) where the options list scrolls but the actions stay
 * visible. The Android window (spring entrance, watch-outside-touch,
 * capture handoff) is covered by the emulator check.
 */
import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { mkdir } from "node:fs/promises";
import { createRequire } from "node:module";
import { fileURLToPath } from "node:url";
import { join } from "node:path";

const root = fileURLToPath(new URL("..", import.meta.url));
const out = join(root, "dev", "verification", "recorder");
const { chromium } = createRequire(import.meta.url)("../recordly-upstream/node_modules/playwright");
const port = Number(process.env.RECORDER_TEST_PORT || 4489);
const origin = `http://127.0.0.1:${port}`;
const server = spawn(process.execPath, ["dev/serve.mjs", "--port", String(port), "--root", "android/app/src/main/assets/renderer"], { cwd: root });

/**
 * Short sizes below are actual browser viewports, not a simulated native
 * height: the native WebView is MATCH_PARENT constrained by the 12dp
 * top/bottom margins, so resizing the page to 336x420 / 374x280 reproduces
 * the surface the renderer really lays out in.
 */
const nativeShim = `
window.__rec = { resizes: [], start: null, closed: false, ready: false, focusChecks: 0, microphoneEnabled: true, cameraEnabled: false, cameraPreviewEnabled: false, tapFocusStatus: null };
window.TapswoopRecorder = {
  tapFocusStatus() {
    window.__rec.focusChecks++;
    return JSON.stringify(window.__rec.tapFocusStatus || { trusted: true, enabled: true, connected: true });
  },
  openTapFocusSettings() {
    window.__rec.tapFocusSettingsOpened = true;
  },
  ready() {
    window.__rec.ready = true;
  },
  resize(height, pill, expanded) {
    window.__rec.resizes.push({ height, pill, expanded });
  },
  start(microphone) {
    window.__rec.start = { microphone, at: performance.now() };
  },
  close() {
    window.__rec.closed = true;
  },
  microphone() {
    return window.__rec.microphoneEnabled !== false;
  },
  setMicrophone(enabled) {
    window.__rec.microphoneEnabled = enabled;
  },
  camera() {
    return window.__rec.cameraEnabled === true;
  },
  setCamera(enabled) {
    window.__rec.cameraEnabled = enabled;
  },
  cameraShape() {
    return window.__rec.cameraShape || "CIRCLE";
  },
  setCameraShape(shape) {
    window.__rec.cameraShape = shape;
  },
  showCameraPreviewWhileRecording() {
    return window.__rec.cameraPreviewEnabled === true;
  },
  setShowCameraPreviewWhileRecording(enabled) {
    window.__rec.cameraPreviewEnabled = enabled;
  },
  hudPause() {
    window.__rec.hud = window.__rec.hud || {};
    window.__rec.hud.pause = (window.__rec.hud.pause || 0) + 1;
  },
  hudResume() {
    window.__rec.hud = window.__rec.hud || {};
    window.__rec.hud.resume = (window.__rec.hud.resume || 0) + 1;
  },
  hudStop() {
    window.__rec.hud = window.__rec.hud || {};
    window.__rec.hud.stop = (window.__rec.hud.stop || 0) + 1;
  },
  hudHide() {
    window.__rec.hud = window.__rec.hud || {};
    window.__rec.hud.hide = (window.__rec.hud.hide || 0) + 1;
  },
  hudPanel() {
    window.__rec.hud = window.__rec.hud || {};
    window.__rec.hud.panel = (window.__rec.hud.panel || 0) + 1;
  },
};
`;

async function wait(ms) {
	return new Promise((resolve) => setTimeout(resolve, ms));
}

async function open(browser, width, height, reducedMotion = "no-preference", query = "") {
	const page = await browser.newPage({
		viewport: { width, height }, hasTouch: true, isMobile: true, reducedMotion,
	});
	page.setDefaultTimeout(12_000);
	const errors = [];
	page.on("pageerror", (error) => errors.push(error.message));
	page.on("console", (message) => {
		if (message.type() === "error") errors.push(message.text());
	});
	await page.addInitScript(nativeShim);
	await page.goto(`${origin}/recorder.html${query}`);
	const toast = page.locator("[data-sileo-toast]");
	await toast.waitFor();
	await page.waitForFunction(() => window.__rec.ready === true);
	// The boot pill owns the single entrance; the Sileo swap happens after it.
	await page.waitForFunction(
		() => document.querySelector(".recorder-stage")?.getAttribute("data-booted") === "true",
	);
	assert.equal(await page.locator("#boot").count(), 0, "Boot pill must hand off");
	return { page, toast, errors };
}

/** Native arrival leaves the compact pill; it must not auto-expand. */
async function arrive(page) {
	await page.evaluate(() => window.dispatchEvent(new Event("tapswoop-recorder-arrived")));
	await page.waitForFunction(
		() => document.querySelector(".recorder-stage")?.getAttribute("data-phase") === "setup",
	);
	assert.equal(
		await page.locator("[data-sileo-toast]").getAttribute("data-expanded"),
		"false",
		"Arrival must stay compact",
	);
}

async function expand(page) {
	await page.locator("[data-sileo-header-stack]").tap();
	await page.waitForFunction(
		() => document.querySelector("[data-sileo-toast]")?.getAttribute("data-expanded") === "true",
	);
}

/**
 * Mirror SileoOverlay.emitRecorderSync: the caller first updates the mock
 * native readers (microphone()/camera()/showCameraPreviewWhileRecording()
 * backing stores on window.__rec), then this dispatches the same
 * tapswoop-recorder-sync CustomEvent the native host sends, with the
 * effective detail it computes (preview only counts while the camera is
 * on). The renderer rereads all three getters on sync.
 */
async function emitRecorderSync(page) {
	await page.evaluate(() => {
		const rec = window.__rec;
		window.dispatchEvent(new CustomEvent("tapswoop-recorder-sync", {
			detail: {
				cameraEnabled: rec.cameraEnabled === true,
				showCameraPreviewWhileRecording: rec.cameraEnabled === true && rec.cameraPreviewEnabled === true,
				microphoneEnabled: rec.microphoneEnabled !== false,
			},
		}));
	});
}

/** Scroll the options list to its bottom; it must actually overflow first. */
async function scrollRecorderOptionsToBottom(page, tag) {
	const metrics = await page.locator(".recorder-options").evaluate((node) => {
		node.scrollTop = node.scrollHeight;
		return { scrollTop: node.scrollTop, scrollHeight: node.scrollHeight, clientHeight: node.clientHeight };
	});
	assert(metrics.scrollHeight > metrics.clientHeight,
		`${tag}: recorder options do not overflow the short viewport ${JSON.stringify(metrics)}`);
	await page.waitForFunction(() => {
		const node = document.querySelector(".recorder-options");
		return Boolean(node && node.scrollTop > 0);
	});
	return metrics;
}

/** Wait for the Sileo spring and the reported native height to settle. */
async function waitForRecorderSettled(page, tag) {
	let previous = null;
	for (let attempt = 0; attempt < 25; attempt++) {
		const snapshot = await page.evaluate(() => ({
			last: window.__rec.resizes.at(-1) ?? null,
			bodyHeight: document.querySelector("[data-sileo-body]")?.getBoundingClientRect().height ?? 0,
			visible: document.querySelector("[data-sileo-content]")?.getAttribute("data-visible") ?? null,
		}));
		const key = `${snapshot.last?.expanded}:${snapshot.last?.height}:${Math.round(snapshot.bodyHeight)}`;
		if (snapshot.visible === "true" && snapshot.last?.expanded === true && snapshot.bodyHeight > 120 && key === previous) {
			return snapshot;
		}
		previous = key;
		await wait(250);
	}
	throw new Error(`${tag}: recorder sheet never settled (visible/resize/body height)`);
}

/**
 * Strict bottom-button fit for the tallest setup state. A Playwright
 * bounding box alone cannot prove this: getBoundingClientRect reports the
 * layout rect even when an overflow-hidden ancestor (Sileo content/body)
 * or the short native WebView viewport clips it. Require visibility,
 * hit-testing at the centre and inset corners, containment by every
 * clipping/marked ancestor, and containment by the actual viewport
 * (the width/height CSS px passed in: tall phone sizes, or the short
 * 336x420 / 374x280 WebView sizes).
 */
async function assertBottomButtonsFit(page, tag, width, height) {
	await waitForRecorderSettled(page, tag);
	const lastResize = await page.evaluate(() => window.__rec.resizes.at(-1) ?? null);
	const toastBox = await page.locator("[data-sileo-toast]").boundingBox();
	const details = await page.evaluate(() => {
		const wanted = ["New recording", "Cancel"];
		const buttons = [...document.querySelectorAll("button")].filter((button) => {
			const label = button.getAttribute("aria-label") || (button.textContent || "").trim();
			return wanted.some((name) => label.includes(name));
		});
		const describeRect = (rect) => ({
			x: rect.x, y: rect.y, width: rect.width, height: rect.height, right: rect.right, bottom: rect.bottom,
		});
		return buttons.map((button) => {
			const label = button.getAttribute("aria-label") || (button.textContent || "").trim();
			const name = wanted.find((candidate) => label.includes(candidate)) ?? label;
			const rect = button.getBoundingClientRect();
			const style = getComputedStyle(button);
			// The record control is a 50px-radius pill: its bounding-box
			// corners are outside the painted pill and legitimately miss
			// hit-testing. Probe 14px inside instead, which is on the pill
			// (and inside the Cancel button's 12px radius) on every side.
			const inset = 14;
			const points = [
				[rect.left + rect.width / 2, rect.top + rect.height / 2],
				[rect.left + inset, rect.top + inset],
				[rect.right - inset, rect.top + inset],
				[rect.left + inset, rect.bottom - inset],
				[rect.right - inset, rect.bottom - inset],
			];
			const hits = points.map(([x, y]) => {
				const hit = document.elementFromPoint(x, y);
				return Boolean(hit && (hit === button || button.contains(hit) || hit.closest?.("button") === button));
			});
			const clippingAncestors = [];
			let ancestor = button.parentElement;
			while (ancestor) {
				const ancestorRect = ancestor.getBoundingClientRect();
				const ancestorStyle = getComputedStyle(ancestor);
				const clippedOverflow = /hidden|clip|scroll|auto/.test(`${ancestorStyle.overflowX} ${ancestorStyle.overflowY}`);
				const marked = ancestor.matches(
					"[data-sileo-content],[data-sileo-description],[data-sileo-body],[data-sileo-toast],[data-sileo-viewport],.recorder-stage,.recorder-controls,.recorder-options,.recorder-actions",
				);
				if ((clippedOverflow || marked) && ancestorRect.width > 0 &&
					(rect.left < ancestorRect.left - 1 || rect.right > ancestorRect.right + 1 ||
						rect.top < ancestorRect.top - 1 || rect.bottom > ancestorRect.bottom + 1)) {
					clippingAncestors.push({
						selector: ancestor.tagName.toLowerCase() +
							(typeof ancestor.className === "string" && ancestor.className.trim()
								? `.${ancestor.className.trim().replaceAll(/\s+/g, ".")}`
								: ""),
						rect: describeRect(ancestorRect),
						overflowX: ancestorStyle.overflowX,
						overflowY: ancestorStyle.overflowY,
					});
				}
				ancestor = ancestor.parentElement;
			}
			return {
				name,
				rect: describeRect(rect),
				display: style.display,
				visibility: style.visibility,
				opacity: style.opacity,
				disabled: button.disabled,
				hits,
				clippingAncestors,
			};
		});
	});
	assert.deepEqual(
		details.map((entry) => entry.name).sort(),
		["Cancel", "New recording"],
		`${tag}: expected exactly the New recording and Cancel buttons, got ${JSON.stringify(details.map((e) => e.name))}`,
	);
	for (const entry of details) {
		const { name, rect } = entry;
		assert.equal(await page.getByRole("button", { name }).isVisible(), true, `${tag}: ${name} is not visible in the tall setup state`);
		assert.ok(rect.width > 0 && rect.height >= 43.5, `${tag}: ${name} has no usable clickable box ${JSON.stringify(rect)}`);
		assert.equal(entry.disabled, false, `${tag}: ${name} is disabled`);
		assert.notEqual(entry.display, "none", `${tag}: ${name} display:none`);
		assert.notEqual(entry.visibility, "hidden", `${tag}: ${name} visibility:hidden`);
		assert.ok(rect.x >= 0 && rect.y >= 0 && rect.right <= width + 1 && rect.bottom <= height + 1,
			`${tag}: ${name} escapes the ${width}x${height} viewport ${JSON.stringify(rect)}`);
		assert.ok(toastBox && lastResize?.expanded === true && rect.bottom <= toastBox.y + lastResize.height + 1,
			`${tag}: ${name} bottom ${rect.bottom}px exceeds the reported native window height ${JSON.stringify(lastResize)} from toast y=${toastBox?.y}`);
		assert.deepEqual(entry.clippingAncestors, [], `${tag}: ${name} is clipped by an ancestor ${JSON.stringify(entry.clippingAncestors)}`);
		assert.ok(entry.hits.every(Boolean), `${tag}: ${name} is not hit-testable at centre/corners ${JSON.stringify(entry.hits)} rect=${JSON.stringify(rect)}`);
	}
}

const readDots = (page) => page.locator(".recording-hud circle").evaluateAll(
	(nodes) => nodes.map((node) => getComputedStyle(node).opacity),
);

try {
	await new Promise((resolve, reject) => {
		const timer = setTimeout(() => reject(new Error("Recorder server did not listen")), 6000);
		server.once("error", reject);
		server.stdout.once("data", () => { clearTimeout(timer); resolve(); });
	});
	await mkdir(out, { recursive: true });
	const browser = await chromium.launch({ channel: process.env.PLAYWRIGHT_CHROMIUM_CHANNEL || "chrome" });
	try {
		for (const [width, height] of [[360, 720], [390, 790], [412, 915], [430, 850]]) {
			const { page, toast, errors } = await open(browser, width, height);
			const tag = `${width}x${height}`;
			try {
				// A freshly opened surface is a pill only.
				assert.equal(await toast.getAttribute("data-expanded"), "false");
				assert((await page.locator("[data-sileo-body]").evaluate((node) => node.getBoundingClientRect().height)) < 1);
				assert.equal(await page.locator("[data-sileo-content]").getAttribute("data-visible"), "false");
				assert.equal(await page.locator("[data-sileo-content]").getAttribute("inert"), "");
				const box = await toast.boundingBox();
				assert(box && box.width <= width - 24 && box.x >= 0 && box.x + box.width <= width + 1,
					`${tag}: pill exceeds the phone width ${JSON.stringify(box)}`);

				// Native arrival: still the compact pill, not an open card.
				await arrive(page);
				assert((await page.locator("[data-sileo-body]").evaluate((node) => node.getBoundingClientRect().height)) < 1,
					`${tag}: arrival body opened by itself`);

				// Tapping the pill is what opens the real Sileo spring.
				await expand(page);
				const samples = [];
				for (let index = 0; index < 8; index++) {
					samples.push(await page.locator("[data-sileo-body]").evaluate((node) => node.getBoundingClientRect().height));
					await wait(70);
				}
				const settled = await page.locator("[data-sileo-body]").evaluate((node) => node.getBoundingClientRect().height);
				assert(settled > 120, `${tag}: expanded body ${settled}`);
				assert(samples[0] < settled && samples.some((value) => value > 0 && value < settled),
					`${tag}: expected a spring, sampled ${samples.join(",")}`);
				await page.waitForFunction(
					() => document.querySelector("[data-sileo-content]")?.getAttribute("data-visible") === "true",
				);

				// All setup controls are reachable, inside the surface, and at
				// least 44px tall where they are ordinary buttons.
				for (const [name, locator] of [
					["Microphone", page.getByRole("switch", { name: "Microphone" })],
					["New recording", page.getByRole("button", { name: "New recording" })],
					["Cancel", page.getByRole("button", { name: "Cancel" })],
				]) {
					const target = await locator.boundingBox();
					assert(target, `${tag}: ${name} missing`);
					assert(target.x >= 0 && target.x + target.width <= width + 1, `${tag}: ${name} clipped horizontally`);
					assert(target.height >= 43.5, `${tag}: ${name} is ${target.height}px tall`);
				}
				assert.equal(await page.getByRole("switch", { name: "Microphone" }).getAttribute("aria-checked"), "true");

				// Front camera is off by default and the setup sheet carries no
				// shape picker: shape/placement are editor decisions. Toggling
				// only reports the native camera switch.
				const cameraToggle = page.getByRole("switch", { name: "Front camera" });
				assert.equal(await cameraToggle.getAttribute("aria-checked"), "false", `${tag}: camera must default off`);
				// The switches live in stacked full-width rows: they must fit
				// the sheet width and never overlap each other.
				const micBox = await page.getByRole("switch", { name: "Microphone" }).boundingBox();
				const camBox = await cameraToggle.boundingBox();
				assert(micBox && camBox, `${tag}: switch boxes missing`);
				assert(camBox.x + camBox.width <= width + 1, `${tag}: camera switch clipped horizontally`);
				assert(
					micBox.y + micBox.height <= camBox.y || camBox.y + camBox.height <= micBox.y,
					`${tag}: switches overlap ${JSON.stringify({ micBox, camBox })}`,
				);
				assert.equal(await page.locator(".recorder-shapes").count(), 0, `${tag}: setup must not carry a shape picker`);
				await cameraToggle.tap();
				await page.waitForFunction(() => document.querySelector('[aria-label="Front camera"]')?.getAttribute("aria-checked") === "true");
				assert.equal(await page.evaluate(() => window.__rec.cameraEnabled), true, `${tag}: setCamera not reported`);
				assert.equal(await page.locator(".recorder-shapes").count(), 0, `${tag}: setup grew a shape picker`);

				// Tallest setup state, deliberately with Front camera still ON
				// (toggling it straight back off hid the bottom-button clipping
				// this guards): enable "Camera visible while recording" so its
				// extra row/note render, then force a Tap-focus warning so the
				// late warning row is included in the measured sheet height.
				const previewToggle = page.getByRole("switch", { name: /Keep camera visible while recording/ });
				await previewToggle.waitFor();
				assert.equal(await previewToggle.getAttribute("aria-checked"), "false", `${tag}: camera-visible must default off (Mode A)`);
				await previewToggle.tap();
				await page.waitForFunction(
					() => document.querySelector('[aria-label^="Keep camera visible while recording"]')?.getAttribute("aria-checked") === "true",
				);
				assert.equal(await page.evaluate(() => window.__rec.cameraPreviewEnabled), true, `${tag}: setShowCameraPreviewWhileRecording not reported`);
				assert.equal(await page.evaluate(() => window.TapswoopRecorder.showCameraPreviewWhileRecording()), true, `${tag}: showCameraPreviewWhileRecording mock disagrees`);
				await page.evaluate(() => {
					window.__rec.tapFocusStatus = { trusted: false, enabled: false, connected: false };
				});
				await page.waitForFunction(
					() => document.querySelector(".recorder-tap-warning")?.textContent?.includes("Tap focus is off"),
					null,
					{ timeout: 8000 },
				);
				assert.equal(await cameraToggle.getAttribute("aria-checked"), "true", `${tag}: Front camera must stay on for the tall-state check`);
				await assertBottomButtonsFit(page, tag, width, height);
				await page.screenshot({ path: join(out, `recorder-${width}-tall.png`), animations: "disabled" });
				await page.screenshot({ path: join(out, `recorder-${width}.png`), animations: "disabled" });

				// Same tall state (camera on, live preview on, Tap-focus
				// warning showing) in the short WebViews the native host
				// really presents: 336 wide at a 360dp display, up to 374 in
				// landscape, between the 12dp top/bottom margins. The
				// options list scrolls; New recording/Cancel stay visible
				// and hit-testable before and after scrolling it.
				for (const [shortWidth, shortHeight] of [[336, 420], [374, 280]]) {
					const shortTag = `${tag} in ${shortWidth}x${shortHeight} viewport`;
					await page.setViewportSize({ width: shortWidth, height: shortHeight });
					await assertBottomButtonsFit(page, shortTag, shortWidth, shortHeight);
					await scrollRecorderOptionsToBottom(page, shortTag);
					await assertBottomButtonsFit(page, `${shortTag} after scrolling options`, shortWidth, shortHeight);
				}
				await page.screenshot({ path: join(out, `recorder-${width}-short.png`), animations: "disabled" });
				await page.setViewportSize({ width, height });
				await waitForRecorderSettled(page, tag);

				// The whole visible pill is the fold control, including its
				// 8px padding; tap its edge rather than the centre.
				const pillButton = page.locator("[data-sileo-header-stack]");
				const pillBox = await pillButton.boundingBox();
				assert(pillBox && pillBox.height >= 39.5, `${tag}: pill hit area ${pillBox?.height}`);
				await pillButton.tap({ position: { x: 3, y: 3 } });
				await page.waitForFunction(
					() => document.querySelector("[data-sileo-toast]")?.getAttribute("data-expanded") === "false",
				);
				await wait(900);
				const last = await page.evaluate(() => window.__rec.resizes.at(-1));
				assert(last && last.expanded === false, `${tag}: no collapsed resize report`);
				assert(last.height < 120, `${tag}: collapsed window ${last.height}`);

				// Outside touch (native ACTION_OUTSIDE) folds an open body.
				await expand(page);
				await page.evaluate(() => window.dispatchEvent(new Event("tapswoop-recorder-outside")));
				await page.waitForFunction(
					() => document.querySelector("[data-sileo-toast]")?.getAttribute("data-expanded") === "false",
				);

				// Mic is a real toggle; the Record control reveals and starts
				// with the chosen microphone state.
				await expand(page);
				await page.waitForFunction(
					() => document.querySelector("[data-sileo-content]")?.getAttribute("data-visible") === "true",
				);
				await page.getByRole("switch", { name: "Microphone" }).tap();
				await page.waitForFunction(
					() => document.querySelector('[aria-label="Microphone"]')?.getAttribute("aria-checked") === "false",
				);
				assert.match(await page.locator(".recorder-option").first().innerText(), /Mic\s+off/);
				// The options appear before the lower action row has finished expanding.
				// Check its actual touch targets again on this re-open.
				await assertBottomButtonsFit(page, tag, width, height);
				const record = page.getByRole("button", { name: "New recording" });
				await record.tap();
				await page.waitForFunction(() => window.__rec.start !== null, null, { timeout: 4000 });
				assert.deepEqual(
					await page.evaluate(() => ({ microphone: window.__rec.start.microphone })),
					{ microphone: false },
				);
				await page.waitForFunction(
					() => document.querySelector("[data-sileo-toast]")?.getAttribute("data-expanded") === "false",
				);
				assert(errors.length === 0, `${tag}: console errors ${errors.join(" | ")}`);

				// Cancel and Back both dismiss through the native close call.
				for (const [label, dismiss] of [
					["Cancel", async () => {
						await expand(page);
						await page.getByRole("button", { name: "Cancel" }).tap();
					}],
					["Back", () => page.evaluate(() => window.dispatchEvent(new Event("tapswoop-recorder-back")))],
				]) {
					await page.reload();
					await page.waitForFunction(() => window.__rec.ready === true);
					await arrive(page);
					await dismiss();
					await page.waitForFunction(() => window.__rec.closed === true, null, { timeout: 3000 });
					assert.equal(await page.evaluate(() => window.__rec.closed), true, `${tag}: ${label} did not close`);
				}
			} finally {
				await page.close();
			}
		}

		// Native changes while the surface is open arrive as
		// tapswoop-recorder-sync: update the mock readers, emit the event,
		// and the toggles must follow without being tapped (microphone
		// changed in Settings, camera permission granted/denied).
		const syncSurface = await open(browser, 390, 790);
		try {
			const page = syncSurface.page;
			await arrive(page);
			await expand(page);
			await page.waitForFunction(
				() => document.querySelector("[data-sileo-content]")?.getAttribute("data-visible") === "true",
			);
			assert.equal(await page.getByRole("switch", { name: "Microphone" }).getAttribute("aria-checked"), "true");
			assert.equal(await page.getByRole("switch", { name: "Front camera" }).getAttribute("aria-checked"), "false");
			assert.equal(await page.getByRole("switch", { name: /Keep camera visible while recording/ }).count(), 0);

			await page.evaluate(() => { window.__rec.microphoneEnabled = false; });
			await emitRecorderSync(page);
			await page.waitForFunction(
				() => document.querySelector('[aria-label="Microphone"]')?.getAttribute("aria-checked") === "false",
			);
			assert.match(await page.locator(".recorder-option").first().innerText(), /Mic\s+off/);
			await page.evaluate(() => { window.__rec.microphoneEnabled = true; });
			await emitRecorderSync(page);
			await page.waitForFunction(
				() => document.querySelector('[aria-label="Microphone"]')?.getAttribute("aria-checked") === "true",
			);

			// Camera granted natively (pref + permission): the camera row
			// and its live-preview row appear, both on.
			await page.evaluate(() => {
				window.__rec.cameraEnabled = true;
				window.__rec.cameraPreviewEnabled = true;
			});
			await emitRecorderSync(page);
			await page.waitForFunction(
				() => document.querySelector('[aria-label="Front camera"]')?.getAttribute("aria-checked") === "true",
			);
			await page.waitForFunction(
				() => document.querySelector('[aria-label^="Keep camera visible while recording"]')?.getAttribute("aria-checked") === "true",
			);
			assert.deepEqual(
				await page.evaluate(() => ({
					microphone: window.TapswoopRecorder.microphone(),
					camera: window.TapswoopRecorder.camera(),
					preview: window.TapswoopRecorder.showCameraPreviewWhileRecording(),
				})),
				{ microphone: true, camera: true, preview: true },
			);

			// Camera denied/revoked natively: the toggle flips off at once
			// and the live-preview row goes with it, not left claiming a
			// track that will not run.
			await page.evaluate(() => { window.__rec.cameraEnabled = false; });
			await emitRecorderSync(page);
			await page.waitForFunction(
				() => document.querySelector('[aria-label="Front camera"]')?.getAttribute("aria-checked") === "false",
			);
			await page.waitForFunction(
				() => document.querySelector('[aria-label^="Keep camera visible while recording"]') === null,
			);
			assert.equal(await page.getByRole("switch", { name: /Keep camera visible while recording/ }).count(), 0);

			// A microphone switched off natively is what Start reports.
			await page.evaluate(() => { window.__rec.microphoneEnabled = false; });
			await emitRecorderSync(page);
			await page.waitForFunction(
				() => document.querySelector('[aria-label="Microphone"]')?.getAttribute("aria-checked") === "false",
			);
			await page.getByRole("button", { name: "New recording" }).tap();
			await page.waitForFunction(() => window.__rec.start !== null, null, { timeout: 4000 });
			assert.deepEqual(
				await page.evaluate(() => ({ microphone: window.__rec.start.microphone })),
				{ microphone: false },
			);
			assert(syncSurface.errors.length === 0, `Sync test console errors ${syncSurface.errors.join(" | ")}`);
		} finally {
			await syncSurface.page.close();
		}

		// Reduced motion keeps the state change and drops the travel.
		const { page } = await open(browser, 390, 790, "reduce");
		try {
			await arrive(page);
			await expand(page);
			await wait(60);
			const height = await page.locator("[data-sileo-body]").evaluate((node) => node.getBoundingClientRect().height);
			assert(height > 120, `reduced motion body ${height}`);
			await page.evaluate(() => window.dispatchEvent(new Event("tapswoop-recording-started")));
			await page.locator(".recording-hud").waitFor();
			const still = await readDots(page);
			assert.equal(still.length, 21);
			await wait(340);
			assert.deepEqual(await readDots(page), still, "Reduced motion must hold the wave still");
			await page.waitForFunction(() => document.querySelector(".recorder-halogen-time")?.textContent === "0:01");
		} finally {
			await page.close();
		}

		// A compact pill folds an open body after the idle timeout; any touch
		// inside the setup resets that timer. The verifier shortens it.
		const idle = await open(browser, 390, 790, "no-preference", "?idleMs=1200");
		try {
			await arrive(idle.page);
			await expand(idle.page);
			await wait(700);
			assert.equal(await idle.toast.getAttribute("data-expanded"), "true", "Idle timeout fired too early");
			await idle.page.getByRole("switch", { name: "Microphone" }).tap();
			await idle.page.waitForFunction(
				() => document.querySelector('[aria-label="Microphone"]')?.getAttribute("aria-checked") === "false",
			);
			await wait(700);
			assert.equal(await idle.toast.getAttribute("data-expanded"), "true", "Interaction must reset the idle timer");
			await wait(800);
			await idle.page.waitForFunction(
				() => document.querySelector("[data-sileo-toast]")?.getAttribute("data-expanded") === "false",
			);
			await wait(900);
			const collapsed = await idle.page.evaluate(() => window.__rec.resizes.at(-1));
			assert(collapsed && collapsed.expanded === false && collapsed.height < 120,
				`Idle fold did not shrink the window: ${JSON.stringify(collapsed)}`);
			assert(idle.errors.length === 0, `Idle test console errors ${idle.errors.join(" | ")}`);
		} finally {
			await idle.page.close();
		}

		// A compact pill dismisses itself after 10 s when never expanded; a
		// second Home press (`ping`) refreshes that timer without opening it.
		const compactIdle = await open(browser, 390, 790, "no-preference", "?compactIdleMs=900");
		try {
			await arrive(compactIdle.page);
			await wait(550);
			assert.equal(await compactIdle.toast.getAttribute("data-exiting"), "false", "Compact idle fired too early");
			await compactIdle.page.evaluate(() => window.dispatchEvent(new Event("tapswoop-recorder-ping")));
			await wait(550);
			assert.equal(await compactIdle.toast.getAttribute("data-expanded"), "false", "Ping must not open the body");
			assert.equal(await compactIdle.toast.getAttribute("data-exiting"), "false", "Ping must reset the compact idle timer");
			await compactIdle.page.waitForFunction(() => window.__rec.closed === true, null, { timeout: 3000 });
			assert.equal(await compactIdle.page.evaluate(() => window.__rec.closed), true, "Compact pill did not auto-dismiss");
			assert(compactIdle.errors.length === 0, `Compact idle console errors ${compactIdle.errors.join(" | ")}`);
		} finally {
			await compactIdle.page.close();
		}

		// Recording phase: the same page becomes the in-take HUD — an HTML
		// capsule with the Halogen timer compact, Pause/Stop/Hide expanded,
		// pause/resume/stop reported to the native bridge, stopped closes.
		const hud = await open(browser, 390, 790);
		try {
			await arrive(hud.page);
			await hud.page.evaluate(() => window.dispatchEvent(new Event("tapswoop-recording-started")));
			await hud.page.waitForFunction(
				() => document.querySelector(".recording-hud") !== null,
				null,
				{ timeout: 4000 },
			);
			await hud.page.waitForFunction(
				() => /^\d+:\d{2}$/.test(document.querySelector("svg text")?.textContent?.trim() ?? ""),
				null,
				{ timeout: 4000 },
			);
			await wait(900); // entrance spring settles
			const hudBox = await hud.page.locator(".recording-hud").boundingBox();
			assert(hudBox && hudBox.width <= 140 && hudBox.width >= 80, `pill width ${hudBox?.width}`);
			assert(hudBox && Math.abs(hudBox.height - 40) <= 1, `pill height ${hudBox?.height}`);
			const checks = await hud.page.evaluate(() => window.__rec.focusChecks);
			assert(checks > 0, "Setup must check Tap focus");
			const initialDots = await readDots(hud.page);
			await wait(330);
			assert.notDeepEqual(await readDots(hud.page), initialDots, "Recording wave did not advance");
			// Compact recording pill must not auto-dismiss or poll the closed setup.
			await wait(1200);
			assert.equal(await hud.page.evaluate(() => window.__rec.closed), false, "recording pill dismissed itself");
			assert.equal(await hud.page.evaluate(() => window.__rec.focusChecks), checks, "HUD is polling Tap focus");
			// Tapping the pill asks the native host for the controls panel;
			// the pill itself must not resize or move.
			const before = await hud.page.locator(".recording-hud").boundingBox();
			await hud.page.locator(".recording-hud").tap();
			await hud.page.waitForFunction(() => window.__rec.hud?.panel === 1);
			const after = await hud.page.locator(".recording-hud").boundingBox();
			assert(
				before && after && Math.abs(before.x - after.x) < 0.5 && Math.abs(before.y - after.y) < 0.5 && Math.abs(before.width - after.width) < 0.5 && Math.abs(before.height - after.height) < 0.5,
				`pill moved on panel toggle ${JSON.stringify({ before, after })}`,
			);
			await hud.page.evaluate(() => window.dispatchEvent(
				new CustomEvent("tapswoop-recording-paused", { detail: { elapsedMs: 59_800 } }),
			));
			await hud.page.waitForFunction(
				() => document.querySelector(".recorder-halogen-time")?.textContent === "0:59",
			);
			const frozenDots = await readDots(hud.page);
			await wait(360);
			assert.deepEqual(await readDots(hud.page), frozenDots, "Paused wave moved");
			assert.equal(await hud.page.locator(".recorder-halogen-time").textContent(), "0:59");
			await hud.page.evaluate(() => window.dispatchEvent(new Event("tapswoop-recording-resumed")));
			await hud.page.waitForFunction(() => document.querySelector(".recorder-halogen-time")?.textContent === "1:00");
			assert.notDeepEqual(await readDots(hud.page), frozenDots, "Resuming did not restart the wave");
			await hud.page.evaluate(() => window.dispatchEvent(new Event("tapswoop-recording-stopped")));
			await hud.page.waitForFunction(() => window.__rec.closed === true, null, { timeout: 4000 });
			assert(hud.errors.length === 0, `HUD console errors ${hud.errors.join(" | ")}`);
		} finally {
			await hud.page.close();
		}

		console.log("Recorder UI: compact arrival, 10 s unexpanded auto-dismiss, tap-to-expand, 20 s idle fold, controls, short-viewport scrolling options with always-visible actions, mic/camera sync, Back, reduced motion and phone containment pass.");
	} finally {
		await browser.close();
	}
} finally {
	server.kill();
}
