/** Start with an open editor project on an API 34+ gesture-navigation device. */
import assert from "node:assert/strict";
import { createRequire } from "node:module";
import { mkdir, writeFile } from "node:fs/promises";
import { appProcessId, execOut, forward, shell } from "./adb.mjs";

const serial = process.env.RECORDLY_DEVICE || "emulator-5554";
assert(
	process.argv.includes("--phone") || /^emulator-/.test(serial),
	"Use an emulator, or pass --phone to run the touch gesture on a physical device",
);
const pkg = "app.tapswoop.android.debug";
const pid = await appProcessId(pkg);
assert(pid, "Launch TapSwoop first");
const size = (await shell(["wm", "size"])).stdout.matchAll(/(\d+)x(\d+)/g);
const [, width, height] = [...size].at(-1);
const y = Math.round(Number(height) * .46);
const motion = async (action, x) => {
	const result = await shell(["input", "motionevent", action, String(x), String(y)]);
	assert.equal(result.code, 0, result.stderr);
};
await forward(9222, `localabstract:webview_devtools_remote_${pid}`);
const { chromium } = createRequire(import.meta.url)("../recordly-upstream/node_modules/playwright");
const browser = await chromium.connectOverCDP("http://127.0.0.1:9222");
try {
	const page = browser.contexts().flatMap((context) => context.pages())
		.find((candidate) => candidate.url().includes("windowType=editor"));
	page.setDefaultTimeout(10_000);
	const editor = page.locator(".cut-editor:not([data-home-open])");
	await editor.waitFor();
	const home = page.locator(".cut-dashboard:not([data-back-destination])");
	assert.equal(await home.count(), 0);
	const start = Math.round(width * .02);
	await motion("DOWN", 1);
	try {
		for (const fraction of [.06, .14, .28, .45, .6]) await motion("MOVE", Math.round(width * fraction));
		await page.waitForFunction(() => {
			const current = document.querySelector(".cut-editor[data-back-source]");
			return document.querySelector(".cut-dashboard[data-back-destination]") &&
				current?.getBoundingClientRect().x > 10;
		});
		assert.equal(await home.count(), 0, "Gesture must not open Home before release");
		const dir = new URL("./verification/", import.meta.url);
		await mkdir(dir, { recursive: true });
		await writeFile(new URL("back-peek.png", dir), await execOut(["screencap", "-p"]));
		await motion("MOVE", start);
	} finally {
		await motion("CANCEL", start);
	}
	await page.waitForFunction(() => !document.querySelector("[data-back-source], [data-back-destination]"));
	await editor.waitFor();
	assert.equal(await home.count(), 0, "Cancellation must leave the editor open");
	const swipe = await shell(["input", "swipe", String(width - 1), String(y), start.toString(), String(y), "650"]);
	assert.equal(swipe.code, 0, swipe.stderr);
	await home.waitFor();
	console.log("Native left-edge peek, cancellation and right-edge commit passed");
} finally {
	await browser.close();
}
