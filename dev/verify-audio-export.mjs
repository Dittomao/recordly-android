/**
 * Export a short synthetic tone through the real Android editor. Test a
 * continuous split or use --mute to exercise the edited-track route.
 * Requires an open, onboarded debug install and ffmpeg/ffprobe on PATH. The
 * default guards against running on a phone; pass --phone to opt in.
 * Writes a fixture, a project, and a gallery export to the app. On a phone,
 * back up or remove those after the check. --delayed starts the microphone
 * 315 ms after video, matching a Nord 5 capture. --mute edits the second
 * clip in this fixture to force offline mixing.
 */
import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { createRequire } from "node:module";
import { mkdir, writeFile } from "node:fs/promises";
import { fileURLToPath } from "node:url";
import { appProcessId, execOut, forward, push, shell } from "./adb.mjs";

const serial = process.env.RECORDLY_DEVICE || "emulator-5554";
assert(
	process.argv.includes("--phone") || /^emulator-/.test(serial),
	"Use an emulator, or pass --phone to run the export on a physical device",
);
const pkg = "app.tapswoop.android.debug";
const pid = await appProcessId(pkg);
assert(pid, "Launch TapSwoop first");
const dir = new URL("./verification/", import.meta.url);
await mkdir(dir, { recursive: true });
const motion = process.argv.includes("--motion");
const delayed = process.argv.includes("--delayed");
const uncut = process.argv.includes("--uncut");
const mute = process.argv.includes("--mute");
assert(!mute || !uncut, "--mute requires the split");
const name = delayed
	? `av-delay-${motion ? "motion" : "tone"}.mp4`
	: motion ? "av-motion-test.mp4" : "av-back-test.mp4";
const fixture = fileURLToPath(new URL(name, dir));
const outputName = delayed
	? `audio-delay-${uncut ? "uncut" : mute ? "muted" : "split"}.mp4`
	: motion ? "audio-motion-export.mp4" : "audio-export.mp4";
const output = fileURLToPath(new URL(outputName, dir));
execFileSync("ffmpeg", [
	"-loglevel", "error", "-y", "-f", "lavfi", "-i", "testsrc2=size=360x800:rate=12:duration=4",
	// Account for 1024 samples of AAC encoder priming at 48 kHz. Leave
	// room for the last packet so audio cannot extend the 4 s fixture.
	...(delayed ? ["-itsoffset", "0.336333"] : []),
	"-f", "lavfi", "-i", `sine=frequency=440:duration=${delayed ? 3.64 : 4}:sample_rate=48000`,
	"-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac", "-b:a", "128k", fixture,
]);
async function installFixture(file, filename) {
	const temp = `/data/local/tmp/${filename}`;
	await push(file, temp);
	const copy = await shell(["run-as", pkg, "cp", temp, `files/media/recordings/${filename}`]);
	assert.equal(copy.code, 0, copy.stderr);
}
await installFixture(fixture, name);
if (motion) {
	const samples = [800, 2650].flatMap((timeMs, index) =>
		["click", "mouseup"].map((interactionType, step) => ({
			timeMs: timeMs + step * 60, cx: index ? .7 : .25, cy: index ? .65 : .3, interactionType, button: 1,
		})));
	await writeFile(`${fixture}.cursor.json`, JSON.stringify({ version: 1, samples }));
	await installFixture(`${fixture}.cursor.json`, `${name}.cursor.json`);
}
await forward(9222, `localabstract:webview_devtools_remote_${pid}`);
const { chromium } = createRequire(import.meta.url)("../recordly-upstream/node_modules/playwright");
const browser = await chromium.connectOverCDP("http://127.0.0.1:9222");
try {
	const page = browser.contexts().flatMap((context) => context.pages())
		.find((candidate) => candidate.url().includes("windowType=editor"));
	assert(page, "Open the editor first");
	page.setDefaultTimeout(60_000);
	const button = (name) => page.getByRole("button", { name, exact: true });
	await page.evaluate(async (name) => {
		const api = window.electronAPI;
		const file = (await api.listRecordings()).value.find((entry) => entry.path.endsWith(`/${name}`));
		if (!file || !(await api.setCurrentVideoPath(file.path)).success) throw Error("Fixture unavailable");
	}, name);
	await page.reload();
	if (motion) await page.locator('[data-variant="zoom"]').nth(1).waitFor();
	// The ruler's scrub gesture only accepts touch pointers (a mouse click is
	// deliberately ignored), so dispatch real touch events through CDP.
	await page.locator('[data-timeline-item][data-variant="clip"]').first().waitFor();
	// Let the project-open motion finish before measuring the ruler; a pointer
	// dispatched mid-transition can miss the moving target.
	await page.waitForFunction(() => {
		const root = document.querySelector(".cut-editor");
		return root && root.getAnimations().every((animation) => animation.playState !== "running");
	});
	await page.waitForTimeout(500);
	const cdp = await page.context().newCDPSession(page);
	const splitReady = () => page.evaluate(() => {
		const split = [...document.querySelectorAll("button")].find((node) =>
			node.textContent.includes("Split here"));
		return Boolean(split && !split.disabled);
	});
	try {
		const ruler = page.locator(".cut-timeline-ruler");
		const box = await ruler.boundingBox();
		const point = { x: box.x + box.width * .4, y: box.y + box.height / 2 };
		// A slow emulator can drop the first touch while the editor is still
		// settling right after reload; seek again until the split is available.
		for (let attempt = 0; attempt < 4 && !(await splitReady()); attempt++) {
			await cdp.send("Input.dispatchTouchEvent", { type: "touchStart", touchPoints: [point] });
			await page.waitForTimeout(120);
			await cdp.send("Input.dispatchTouchEvent", { type: "touchEnd", touchPoints: [] });
			await page.waitForTimeout(250);
		}
		if (!uncut) assert(await splitReady(), "Touch seek did not select a split point");
	} finally {
		await cdp.detach().catch(() => {});
	}
	if (!uncut) {
		await button("Split here").click();
		await page.locator('[data-variant="clip"]').nth(1).waitFor();
	}
	if (mute) {
		// Reload the generated project with a real audio edit. An unchanged
		// split is eligible for passthrough and cannot exercise the mixer.
		await page.waitForFunction(async (name) => {
			const { project } = await window.electronAPI.loadCurrentProjectFile();
			return project?.videoPath.endsWith(`/${name}`) && project.editor.clipRegions.length === 2;
		}, name, { polling: 300 });
		await page.evaluate(async (name) => {
			const api = window.electronAPI;
			const { project, path } = await api.loadCurrentProjectFile();
			if (!project?.videoPath.endsWith(`/${name}`) || project.editor.clipRegions.length !== 2) {
				throw Error("Expected the generated two-clip audio fixture");
			}
			project.editor.clipRegions[1].muted = true;
			delete project.history;
			if (!(await api.saveProjectFile(project, "", path)).success) throw Error("Could not save fixture");
		}, name);
		await page.reload();
		await page.locator('[data-variant="clip"]').nth(1).waitFor();
	}
	await button("Export").click();
	const local = page.getByRole("row", { name: "Save to device" });
	if ((await local.getAttribute("aria-selected")) !== "true") await local.click();
	const binding = await page.evaluateHandle(() => {
		const api = window.electronAPI;
		const names = ["appendExportDiagnostic", "finalizeExportedVideo", "saveExportedVideo"];
		const original = Object.fromEntries(names.map((name) => [name, api[name]]));
		const state = { result: null, diagnostics: [], restore: () => Object.assign(api, original) };
		api.appendExportDiagnostic = (entry) => {
			if (/\[export\] (timings|rendered|configured) /.test(entry)) state.diagnostics.push(entry);
			if (entry.includes("[export] pipeline-completed") && entry.includes('"success":false')) {
				state.result = { error: entry };
			}
			return original.appendExportDiagnostic(entry);
		};
		for (const name of names.slice(1)) {
			api[name] = async (...args) => {
				const start = performance.now();
				const result = await original[name](...args);
				state.result = { ...result, saveMs: performance.now() - start };
				return result;
			};
		}
		return state;
	});
	const start = Date.now();
	let saved;
	try {
		await button("Export Video").click();
		saved = await (await page.waitForFunction((state) => state.result, binding, { timeout: 180_000 })).jsonValue();
		console.log({ elapsedMs: Date.now() - start, saveMs: saved.saveMs,
			diagnostics: await binding.evaluate((state) => state.diagnostics) });
		assert(saved.success, saved.error);
	} finally {
		await binding.evaluate((state) => state.restore()).catch(() => {});
		await binding.dispose();
	}
	const readAs = saved.path.startsWith("/data/") ? ["run-as", pkg] : [];
	await writeFile(output, await execOut([...readAs, "cat", saved.path]));
	const { streams } = JSON.parse(execFileSync("ffprobe", [
		"-v", "error", "-show_entries", "stream=start_time,duration,codec_name,avg_frame_rate,nb_frames,width,height",
		"-of", "json", output,
	]));
	const video = streams.find((stream) => stream.codec_name === "h264");
	const audio = streams.find((stream) => stream.codec_name === "aac");
	assert.equal(video?.avg_frame_rate, "60/1");
	assert.equal(video.width / video.height, 360 / 800, "Lost portrait source dimensions on export");
	assert.equal(Number(video.nb_frames), 240);
	assert(audio, "Missing AAC track");
	if (!mute && delayed) {
		const packets = (path) => JSON.parse(execFileSync("ffprobe", [
			"-v", "error", "-select_streams", "a:0", "-show_entries", "packet=pts_time,data_hash",
			"-show_data_hash", "sha256", "-of", "json", path,
		])).packets;
		const source = packets(fixture);
		const exported = packets(output);
		assert(Math.abs(Number(source[0].pts_time) - .315) < .001);
		assert.equal(exported.length, source.length);
		for (const [i, packet] of exported.entries()) {
			assert.equal(packet.data_hash, source[i].data_hash, `Changed AAC packet ${i}`);
			assert(Math.abs(packet.pts_time - source[i].pts_time) < .00003,
				`AAC packet ${i}: ${packet.pts_time}s, expected ${source[i].pts_time}s`);
		}
	} else {
		assert(Math.abs(Number(audio.duration) - 4) < .08, "AAC must cover the entire split timeline");
	}
	// A broken held-frame cache can satisfy the frame count with a frozen
	// image. The 12 fps pattern has 45 small, framed visual changes; during
	// the two zoom ramps the 60 fps compositor must add intermediate changes.
	const pixels = execFileSync("ffmpeg", [
		"-v", "error", "-i", output, "-vf", "scale=36:80", "-pix_fmt", "gray", "-f", "rawvideo", "-",
	]);
	const stride = 36 * 80;
	let changed = 0;
	for (let offset = stride; offset < pixels.length; offset += stride) {
		let delta = 0;
		for (let i = offset; i < offset + stride; i++) delta += Math.abs(pixels[i] - pixels[i - stride]);
		if (delta / stride > .5) changed++;
	}
	assert(changed >= (motion ? 60 : 36), `Only ${changed} visible changes across 240 frames`);
	const pcm = execFileSync("ffmpeg", ["-v", "error", "-i", output, "-vn", "-af", "aresample=8000:async=1:first_pts=0", "-ac", "1", "-f", "s16le", "-"]);
	if (delayed) {
		let onset = 0;
		while (onset < pcm.length / 2 && Math.abs(pcm.readInt16LE(onset * 2)) < 500) onset++;
		console.log(`First audible tone at ${onset / 8} ms`);
		assert(Math.abs(onset / 8 - 336) < 2, "Tone lost its source offset");
	}
	for (const second of [0, 1, 2, 3]) {
		let energy = 0;
		for (let sample = 0; sample < 7600; sample++) {
			energy += pcm.readInt16LE(2 * (second * 8000 + sample)) ** 2;
		}
		const rms = Math.sqrt(energy / 7600);
		if (!mute || second === 0) assert(rms > 500, `Missing tone at ${second}s`);
		else if (second === 3) assert(rms < 50, "Muted clip is still audible");
	}
	console.log({ streams, changed });
} finally {
	await browser.close();
}
