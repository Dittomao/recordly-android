/**
 * Exercise the packaged Sileo recorder surface in Chromium.
 *
 * The renderer half of the floating setup: the actual Sileo component, the
 * shared Record control, compact arrival, tap-to-expand, the 20 s idle fold,
 * outside-tap fold, Back dismissal, reduced motion and small-phone
 * containment. The Android window (spring entrance, watch-outside-touch,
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

const nativeShim = `
window.__rec = { resizes: [], start: null, closed: false, ready: false, focusChecks: 0 };
window.TapswoopRecorder = {
  tapFocusStatus() {
    window.__rec.focusChecks++;
    return JSON.stringify({ trusted: true, enabled: true, connected: true });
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
		for (const [width, height] of [[360, 720], [390, 790], [430, 850]]) {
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
				await cameraToggle.tap();
				await page.waitForFunction(() => document.querySelector('[aria-label="Front camera"]')?.getAttribute("aria-checked") === "false");
				assert.equal(await page.evaluate(() => window.__rec.cameraEnabled), false, `${tag}: camera toggle-off not reported`);
				await page.screenshot({ path: join(out, `recorder-${width}.png`), animations: "disabled" });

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

		console.log("Recorder UI: compact arrival, 10 s unexpanded auto-dismiss, tap-to-expand, 20 s idle fold, controls, Back, reduced motion and phone containment pass.");
	} finally {
		await browser.close();
	}
} finally {
	server.kill();
}
