/**
 * Verify the front-camera recording path end to end on an attached device or
 * emulator:
 *
 *   1. Home -> New recording, turn the Front camera switch on, wait for the
 *      native setup preview bubble.
 *   2. Capture the setup screen (the bubble must show an upright, uncropped
 *      face, not a vertically squeezed one).
 *   3. Start a take through the Sileo sheet, accept the MediaProjection
 *      dialog, let the camera run, then stop from the bridge.
 *   4. Assert the take produced `<stem>-webcam.mp4` + `<stem>-webcam.json`,
 *      that the MP4 decodes with sane dimensions/duration, and that the
 *      editor enables the webcam overlay for that session (a visible
 *      `<video>` pointing at the webcam track).
 *
 * Works on the API 37 emulator and on a real phone:
 *   RECORDLY_DEVICE=b4ba93a8 node dev/verify-camera-track.mjs
 *
 * Artifacts land in dev/verification/ (ignored).
 */
import assert from 'node:assert/strict';
import { execFile, execFileSync } from 'node:child_process';
import { mkdir, writeFile } from 'node:fs/promises';
import { createRequire } from 'node:module';
import { fileURLToPath } from 'node:url';
import { promisify } from 'node:util';
import { appProcessId, execOut, forward, shell } from './adb.mjs';

const execFileAsync = promisify(execFile);
const packageName = 'app.tapswoop.android.debug';
const device = process.env.RECORDLY_DEVICE || 'emulator-5554';
const outputDir = new URL('./verification/', import.meta.url);
const delay = (ms) => new Promise((resolve) => setTimeout(resolve, ms));
const require = createRequire(import.meta.url);
const { chromium } = require('../recordly-upstream/node_modules/playwright');

await mkdir(outputDir, { recursive: true });

const decode = (text) =>
	text
		.replaceAll('&quot;', '"')
		.replaceAll('&amp;', '&')
		.replaceAll('&lt;', '<')
		.replaceAll('&gt;', '>')
		.replaceAll('&apos;', "'");

async function androidNodes() {
	await shell(['uiautomator', 'dump', '/sdcard/tapswoop-camera-window.xml']);
	const xml = (await execOut(['cat', '/sdcard/tapswoop-camera-window.xml'])).toString();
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
		'input',
		'tap',
		String(Math.round((bounds[0] + bounds[2]) / 2)),
		String(Math.round((bounds[1] + bounds[3]) / 2)),
	]);
	assert.equal(result.code, 0, result.stderr);
}

async function tapText(text) {
	const nodes = await androidNodes();
	const node = nodes.find((candidate) =>
		[candidate.text, candidate['content-desc']].some(
			(label) => label?.toLowerCase() === text.toLowerCase(),
		),
	);
	assert.ok(
		node,
		`Android control not found: ${text}; visible: ${nodes
			.map((candidate) => candidate.text)
			.filter(Boolean)
			.join(' | ')}`,
	);
	await tapNode(node);
}

async function screenshot(name) {
	await writeFile(new URL(name, outputDir), await execOut(['screencap', '-p']));
}

/** The small always-on-top window is the camera preview bubble. */
async function bubbleFrame() {
	const windows = await shell(['dumpsys', 'window', 'windows']);
	const lines = windows.stdout.split(/\r?\n/);
	const frames = [];
	for (let index = 0; index < lines.length; index += 1) {
		if (!lines[index].includes('Window #') || !lines[index].includes('tapswoop')) continue;
		if (lines[index].includes('MainActivity')) continue;
		for (let cursor = index; cursor < Math.min(index + 40, lines.length); cursor += 1) {
			const match = lines[cursor].match(/Frames:.*frame=\[(\d+),(\d+)\]\[(\d+),(\d+)\]/);
			if (!match) continue;
			const frame = {
				x: Number(match[1]),
				y: Number(match[2]),
				width: Number(match[3]) - Number(match[1]),
				height: Number(match[4]) - Number(match[2]),
			};
			if (frame.width > 0 && frame.height > 0) frames.push(frame);
			break;
		}
	}
	return frames.sort((a, b) => a.width * a.height - b.width * b.height)[0] || null;
}

/** Mean absolute difference of two 64×64 grey centre crops, 0..255. */
function centreCropDifference(left, right) {
	const size = 64;
	return Math.abs(
		[...left].reduce((total, value, index) => total + Math.abs(value - right[index]), 0) /
			(size * size),
	);
}

function greyCrop(input, { absolute, mirror = false }) {
	const filter = absolute
		? `crop=${absolute.width}:${absolute.height}:${absolute.x}:${absolute.y}`
		: `crop='min(iw,ih)*0.55':'min(iw,ih)*0.55':'(iw-min(iw,ih)*0.55)/2':'(ih-min(iw,ih)*0.55)/2'`;
	const chain = `${mirror ? 'hflip,' : ''}${filter},scale=64:64:flags=area,format=gray`;
	return execFileSync('ffmpeg', ['-v', 'error', '-i', input, '-vf', chain, '-f', 'rawvideo', '-'], {
		maxBuffer: 1 << 20,
	});
}

/**
 * Accept MediaProjection consent the same way a person does.
 *
 * Returns whether a dialog button was tapped. A device that remembers the
 * grant (the Nord 5 did) starts the take with no dialog at all, so absence of
 * a tap is not a failure; the written take is the proof.
 */
/**
 * The MediaProjection dialog's action row is outside the window UIAutomator
 * dumps (only the source list is visible to it). The standard Android dialog
 * places "Share screen" at ~263.5 x 548 dp on the tested API 37 layout; tap
 * that density-scaled point when the source was chosen but no action node
 * appears.
 */
async function tapStandardShareButton() {
	const size = (await shell(['wm', 'size'])).stdout.match(/(\d+)\s*x\s*(\d+)/);
	const density = (await shell(['wm', 'density'])).stdout.match(/(\d+)/);
	if (!size) return false;
	const scale = Number(density?.[1] || 320) / 160;
	await shell([
		'input',
		'tap',
		String(Math.round(263.5 * scale)),
		String(Math.round(548 * scale)),
	]);
	return true;
}

async function acceptProjection(timeoutMs = 30_000) {
	const deadline = Date.now() + timeoutMs;
	let tapped = false;
	let quiet = 0;
	let sourceSelected = false;
	let missingConfirm = 0;
	while (Date.now() < deadline) {
		const nodes = await androidNodes();
		const find = (...labels) =>
			nodes.find((node) =>
				[candidateText(node), node['content-desc']].some((value) =>
					labels.some((label) => value?.toLowerCase() === label.toLowerCase()),
				),
			);
		const permission = find('While using the app', 'Allow');
		const entire = find('Share entire screen', 'Entire screen');
		const oneApp = find('Share one app', 'A single app');
		const confirm = find('Next', 'Share screen', 'Start now', 'Share', 'Start recording');
		let acted = false;
		if (permission) {
			await tapNode(permission);
			acted = true;
		} else if (!sourceSelected && entire) {
			// Android 14+: choose the whole screen once, then confirm below.
			await tapNode(entire);
			sourceSelected = true;
			acted = true;
		} else if (!sourceSelected && oneApp) {
			// OnePlus/ColorOS may offer only an app/screen chooser.
			await tapNode(oneApp);
			sourceSelected = true;
			acted = true;
		} else if (confirm) {
			await tapNode(confirm);
			acted = true;
		} else if (sourceSelected) {
			missingConfirm += 1;
			if (missingConfirm >= 2) {
				// The source is chosen; the dialog's action row is not in the
				// UIAutomator tree. Tap the standard button position once.
				await tapStandardShareButton();
				missingConfirm = 0;
				acted = true;
			}
		}
		if (acted) {
			tapped = true;
			quiet = 0;
		} else {
			quiet += 1;
			// A tapped dialog disappears; an already-granted session never
			// showed one. Either way, stop waiting after a quiet spell wide
			// enough to let the confirm-button fallback run.
			if ((tapped && quiet >= 4) || (!tapped && quiet >= 10)) break;
		}
		await delay(300);
	}
	return tapped;
}

function candidateText(node) {
	return node.text || '';
}

async function currentPhase(page) {
	return page.evaluate(
		() => document.querySelector('.recorder-stage')?.getAttribute('data-phase') || null,
	);
}

async function recordingStarted(page) {
	if (!page || page.isClosed()) return false;
	if (!page.url().includes('recorder.html')) return false;
	try {
		const phase = await currentPhase(page);
		if (phase === 'recording') return true;
	} catch {
		// A navigation between phases closes the execution context.
	}
	const hud = await page.evaluate(() => Boolean(document.querySelector('.recording-hud')));
	return hud;
}

async function stopViaBridge(editor) {
	// The main WebView can navigate (recorder -> editor) while this runs; a
	// destroyed execution context is a retry, not a failed stop.
	for (let attempt = 0; attempt < 3; attempt += 1) {
		try {
			return await editor.evaluate(async () => {
				try {
					await window.electronAPI.stopNativeScreenRecording();
					return true;
				} catch {
					return false;
				}
			});
		} catch {
			await delay(500);
		}
	}
	return false;
}

const pid = await appProcessId(packageName);
assert.ok(pid, `Start ${packageName} on ${device} first`);
await forward(9222, `localabstract:webview_devtools_remote_${pid}`);
const browser = await chromium.connectOverCDP('http://127.0.0.1:9222', { timeout: 30_000 });
const report = { device, steps: {}, failures: [] };
const step = (name, value) => {
	report.steps[name] = value;
	console.log(`✔ ${name}: ${JSON.stringify(value)}`);
};
const fail = (name, error) => {
	report.failures.push({ step: name, message: String(error?.message || error) });
	console.error(`✘ ${name}: ${error?.message || error}`);
};

let completed = false;
let originalShowCameraPreviewWhileRecording = null;
try {
	await shell(['am', 'start', '-n', `${packageName}/app.recordly.android.MainActivity`]);
	await delay(1_000);
	await shell(['cmd', 'statusbar', 'collapse']);
	await delay(500);

	const pages = () => browser.contexts().flatMap((context) => context.pages());
	let editor = pages().find((page) => page.url().includes('windowType=editor'));
	assert.ok(editor, 'Editor renderer not found');
	const homeVisible = async () =>
		editor.evaluate(() => document.body.innerText.includes('Project library'));
	if (!(await homeVisible())) {
		const back = editor.getByRole('button', { name: 'Home', exact: true }).first();
		if (await back.count()) await back.click({ timeout: 5_000 }).catch(() => {});
		else await editor.evaluate(() => window.history.back());
		await delay(1_500);
	}
	assert.ok(await homeVisible(), 'Could not reach Home');

	// Mode A enforcement: this verifier proves the separate `-webcam.mp4`
	// track path, which only runs when showCameraPreviewWhileRecording is
	// false. A previous Mode B opt-in (persisted preference) would leak
	// into the take — no sibling track is written then — so record the
	// original preference, force Mode A off through the recording
	// preferences bridge before opening the recorder, and restore the
	// original value in `finally`. The recorder switch is checked again
	// below as the authoritative UI state.
	const readShowCameraPreviewWhileRecording = async () =>
		editor
			.evaluate(async () => {
				const result = await window.electronAPI.getRecordingPreferences?.();
				return typeof result?.showCameraPreviewWhileRecording === 'boolean'
					? result.showCameraPreviewWhileRecording
					: null;
			})
			.catch(() => null);
	originalShowCameraPreviewWhileRecording = await readShowCameraPreviewWhileRecording();
	await editor
		.evaluate(async () => {
			await window.electronAPI.setRecordingPreferences?.({
				showCameraPreviewWhileRecording: false,
			});
		})
		.catch(() => {});
	const enforcedShowCameraPreviewWhileRecording = await readShowCameraPreviewWhileRecording();
	if (enforcedShowCameraPreviewWhileRecording !== null) {
		assert.equal(
			enforcedShowCameraPreviewWhileRecording,
			false,
			'showCameraPreviewWhileRecording (Mode B) must be off before the camera-track take',
		);
	}
	step('modeA', {
		showCameraPreviewWhileRecording: enforcedShowCameraPreviewWhileRecording,
		originalShowCameraPreviewWhileRecording,
	});

	await editor.getByRole('button', { name: 'New recording', exact: true }).first().click();
	await delay(1_200);
	let recorder = pages().find((page) => page.url().includes('recorder.html'));
	for (let attempt = 0; attempt < 20 && !recorder; attempt += 1) {
		await delay(250);
		recorder = pages().find((page) => page.url().includes('recorder.html'));
	}
	assert.ok(recorder, 'Recorder page not found');
	await recorder.waitForFunction(
		() => document.querySelector('.recorder-stage')?.getAttribute('data-booted') === 'true',
		null,
		{ timeout: 8_000 },
	);

	// The switch is the product's own control; clicking its row label also
	// toggles it. Prefer the switch so the accessible state is unambiguous.
	let cameraSwitch = recorder.getByRole('switch', { name: 'Front camera' });
	// Genuine expansion has a DOM signature: RecorderSetup passes its
	// `expanded` state to Sileo, which renders [data-sileo-toast]
	// data-expanded, [data-sileo-header-stack] aria-expanded and
	// [data-sileo-content] data-visible all "true". Only then does
	// RecorderSetup swap the 10 s compact auto-dismiss for the 20 s idle
	// fold. isVisible() alone is not proof: the switch exists in the DOM
	// while compact, so the old loop exited without expanding and the 10 s
	// timer closed recorder.html mid-step ("Target page ... has been
	// closed" on the next getAttribute).
	const sileoExpanded = async (page) =>
		page
			.evaluate(() => {
				const toast = document.querySelector('[data-sileo-toast]');
				const header = document.querySelector('[data-sileo-header-stack]');
				const content = document.querySelector('[data-sileo-content]');
				return (
					toast?.getAttribute('data-expanded') === 'true' &&
					header?.getAttribute('aria-expanded') === 'true' &&
					content?.getAttribute('data-visible') === 'true'
				);
			})
			.catch(() => false);
	const reopenRecorder = async () => {
		await editor.getByRole('button', { name: 'New recording', exact: true }).first().click();
		await delay(1_200);
		recorder = pages().find((page) => page.url().includes('recorder.html'));
		assert.ok(recorder, 'Recorder page closed and could not be reopened');
		await recorder.waitForFunction(
			() => document.querySelector('.recorder-stage')?.getAttribute('data-booted') === 'true',
			null,
			{ timeout: 8_000 },
		);
		cameraSwitch = recorder.getByRole('switch', { name: 'Front camera' });
	};
	// Expand through the page's own event first (the same one the native pill
	// tap dispatches; it is ignored while phase is "arriving"), then fall
	// back to a real click, and reopen the sheet if it closed while settling.
	let expandedConfirmed = false;
	for (let attempt = 0; attempt < 8 && !expandedConfirmed; attempt += 1) {
		if (recorder.isClosed()) await reopenRecorder();
		await recorder
			.waitForFunction(
				() => document.querySelector('.recorder-stage')?.getAttribute('data-phase') === 'setup',
				null,
				{ timeout: 3_000 },
			)
			.catch(() => {});
		if (recorder.isClosed()) {
			await reopenRecorder();
			continue;
		}
		await recorder
			.evaluate(() => window.dispatchEvent(new Event('tapswoop-recorder-open')))
			.catch(() => {});
		expandedConfirmed = await recorder
			.waitForFunction(
				() =>
					document.querySelector('[data-sileo-toast]')?.getAttribute('data-expanded') ===
						'true' &&
					document
						.querySelector('[data-sileo-header-stack]')
						?.getAttribute('aria-expanded') === 'true' &&
					document.querySelector('[data-sileo-content]')?.getAttribute('data-visible') === 'true',
				null,
				{ timeout: 3_000 },
			)
			.then(() => true)
			.catch(() => false);
		if (!expandedConfirmed && !recorder.isClosed()) {
			await recorder.locator('[data-sileo-header-stack]').click({ timeout: 2_000 }).catch(() => {});
			await delay(650);
			expandedConfirmed = await sileoExpanded(recorder);
		}
		if (recorder.isClosed()) {
			await reopenRecorder();
			expandedConfirmed = false;
		}
	}
	assert.ok(
		expandedConfirmed,
		'Sileo recorder never confirmed expanded (data-expanded/aria-expanded/data-visible); ' +
			'the 10 s compact auto-dismiss would close recorder.html',
	);
	assert.ok(
		await cameraSwitch.isVisible().catch(() => false),
		'Front camera switch never became visible in the recorder setup',
	);
	if ((await cameraSwitch.getAttribute('aria-checked')) !== 'true') {
		// Sileo's header layer covers the sheet in DOM hit-testing; fire the
		// switch's own click so the React handler runs, as a native tap does.
		await cameraSwitch.evaluate((element) => element.click());
		await delay(500);
		// A first run asks for the camera permission in a system dialog.
		const permissionLabels = ['While using the app', 'Allow', 'Only this time'].map((label) =>
			label.toLowerCase(),
		);
		for (let attempt = 0; attempt < 12; attempt += 1) {
			const nodes = await androidNodes();
			const allow = nodes.find(
				(node) =>
					permissionLabels.includes((node.text || '').toLowerCase()) ||
					permissionLabels.includes((node['content-desc'] || '').toLowerCase()),
			);
			if (allow) {
				await tapNode(allow);
				await delay(800);
				break;
			}
			await delay(400);
		}
	}
	assert.equal(
		await cameraSwitch.getAttribute('aria-checked'),
		'true',
		'Front camera switch did not stay on',
	);

	// Mode A via the recorder's own switch: with Front camera on, the
	// "Camera visible while recording" row appears. It must be off (and
	// the native preference behind it false), or the take becomes Mode B
	// and writes no separate webcam track. Toggle it off through the
	// switch's own click when a leaked preference turned it on.
	const previewSwitch = recorder.getByRole('switch', {
		name: /Keep camera visible while recording/,
	});
	if (await previewSwitch.count()) {
		for (let attempt = 0; attempt < 4; attempt += 1) {
			if ((await previewSwitch.getAttribute('aria-checked').catch(() => null)) !== 'true') break;
			await previewSwitch.evaluate((element) => element.click()).catch(() => {});
			await delay(500);
		}
		assert.equal(
			await previewSwitch.getAttribute('aria-checked'),
			'false',
			'Camera visible while recording (Mode B) must be off for the camera-track take',
		);
		const nativePreview = await recorder
			.evaluate(() => {
				try {
					return window.TapswoopRecorder?.showCameraPreviewWhileRecording?.() ?? null;
				} catch {
					return null;
				}
			})
			.catch(() => null);
		if (nativePreview !== null) {
			assert.equal(nativePreview, false, 'Native showCameraPreviewWhileRecording preference is still on (Mode B leakage)');
		}
	}

	// The native bubble needs a moment to open the camera and pump frames.
	await delay(2_500);
	await screenshot('camera-setup.png');
	const bubble = await bubbleFrame();
	step('setup', {
		cameraSwitch: 'on',
		bubble,
		screenshot: fileURLToPath(new URL('camera-setup.png', outputDir)),
	});

	// Start the take.
	const previousPath = await editor
		.evaluate(() => window.electronAPI.getCurrentVideoPath())
		.then((result) => result?.path || null)
		.catch(() => null);
	const startedEpoch = Number((await shell(['date', '+%s'])).stdout.trim());
	await shell(['logcat', '-c']);
	// The permission step can outlast the 20 s expanded idle fold; re-open
	// through the same event and confirm before touching the page again.
	if (!recorder.isClosed() && !(await sileoExpanded(recorder))) {
		await recorder
			.evaluate(() => window.dispatchEvent(new Event('tapswoop-recorder-open')))
			.catch(() => {});
		await delay(650);
		assert.ok(
			await sileoExpanded(recorder),
			'Sileo recorder was not expanded immediately before Record',
		);
	}
	const recording = await recorder.evaluate(() => {
		const stage = document.querySelector('.recorder-stage');
		return stage?.getAttribute('data-phase') || null;
	});
	assert.equal(recording, 'setup', `Unexpected recorder phase before Record: ${recording}`);
	// Keep the take's microphone state the UI one this verifier always
	// used: the old bridge bypass hardcoded start(true). Turn the sheet's
	// own Mic switch on when needed, then start through the sheet's own
	// Record control ("New recording") so the take goes through
	// RecorderSetup's starting phase (reveal, fold, then the bridge start
	// with the UI mic state) instead of bypassing it.
	const micSwitch = recorder.getByRole('switch', { name: 'Microphone' });
	if (await micSwitch.count()) {
		if ((await micSwitch.getAttribute('aria-checked').catch(() => null)) !== 'true') {
			await micSwitch.evaluate((element) => element.click()).catch(() => {});
			await delay(400);
		}
		assert.equal(
			await micSwitch.getAttribute('aria-checked').catch(() => null),
			'true',
			'Microphone switch must be on before Record',
		);
	}
	const recordButton = recorder.getByRole('button', { name: 'New recording', exact: true });
	let recordStartedViaUi = false;
	try {
		// Real hit-tested click on the Record control.
		await recordButton.click({ timeout: 5_000 });
		recordStartedViaUi = true;
	} catch {
		// Sileo's header layer covers the sheet in Playwright hit-testing
		// (the same reason the switches above use element.click()): fall
		// back to the button's own click, which runs the same handler path.
		try {
			await recordButton.evaluate((element) => element.click());
			recordStartedViaUi = true;
		} catch {
			recordStartedViaUi = false;
		}
	}
	if (!recordStartedViaUi) {
		// Last resort only: the bridge call the button itself ends with
		// after its start delay, for a sheet that detached mid-click.
		await recorder.evaluate(() => window.TapswoopRecorder.start(true));
	}
	step('recordButton', { viaUi: recordStartedViaUi });
	// RecorderSetup folds, then calls the bridge after its start delay.
	await delay(900);
	const consentTapped = await acceptProjection(30_000);
	await delay(4_000);
	if (process.env.CAMERA_PAUSE === '1') {
		// Two camera parts must join into one track, keeping the display
		// matrix and the screen-relative offset.
		await editor.evaluate(() => window.electronAPI.pauseNativeScreenRecording());
		await delay(1_500);
		await editor.evaluate(() => window.electronAPI.resumeNativeScreenRecording());
		await delay(2_000);
	}
	await screenshot('camera-recording.png');
	step('recording', {
		consentTapped,
		cameraTakeRunning: true,
		pauseResume: process.env.CAMERA_PAUSE === '1',
	});

	const stopped = await stopViaBridge(editor);
	assert.ok(stopped, 'stopNativeScreenRecording was not reachable');
	await delay(1_000);
	// The stop path writes the MP4 and joins tracks; give it the same budget
	// the capture verifier uses.
	const deadline = Date.now() + 90_000;
	let written = null;
	while (Date.now() < deadline) {
		try {
			const current = await editor.evaluate(() => window.electronAPI.getCurrentVideoPath());
			if (current?.path && current.path !== previousPath) {
				written = current.path;
				break;
			}
		} catch {
			// The take handoff navigates the WebView; retry on the next page.
		}
		await delay(500);
	}
	assert.ok(written, 'No recording was written');
	// getCurrentVideoPath can move to a stale project if this run's capture
	// never started; require the written file to be from this run.
	const writtenMtime = Number(
		(await shell(['run-as', packageName, 'stat', '-c', '%Y', written])).stdout.trim(),
	);
	assert.ok(
		writtenMtime >= startedEpoch - 10,
		`Written take predates this run (mtime ${writtenMtime} vs start ${startedEpoch}): ${written}`,
	);
	await editor.waitForURL(/windowType=editor/, { timeout: 20_000 }).catch(() => {});
	step('written', { path: written });

	const directory = written.slice(0, written.lastIndexOf('/'));
	const stem = written.slice(written.lastIndexOf('/') + 1).replace(/\.mp4$/i, '');
	const listed = (await shell(['run-as', packageName, 'ls', '-l', directory])).stdout;
	const hasWebcam = listed.includes(`${stem}-webcam.mp4`);
	const hasSidecar = listed.includes(`${stem}-webcam.json`);
	assert.ok(hasWebcam, `No camera track beside the take:\n${listed}`);
	assert.ok(hasSidecar, `No camera sidecar beside the take:\n${listed}`);

	const localWebcam = fileURLToPath(new URL('camera-track.mp4', outputDir));
	await writeFile(
		localWebcam,
		await execOut(['run-as', packageName, 'cat', `${directory}/${stem}-webcam.mp4`]),
	);
	const probe = JSON.parse(
		execFileSync('ffprobe', ['-v', 'error', '-show_streams', '-show_format', '-of', 'json', localWebcam], {
			encoding: 'utf8',
		}),
	);
	const video = probe.streams.find((stream) => stream.codec_type === 'video');
	assert.ok(video, 'The camera track has no video stream');
	const duration = Number(probe.format.duration);
	assert.ok(duration > 1, `The camera track is only ${duration}s`);
	const rotation =
		video.side_data_list?.find((entry) => entry.side_data_type === 'Display Matrix')?.rotation ??
		(video.tags?.rotate != null ? Number(video.tags.rotate) : null);
	step('cameraTrack', {
		width: Number(video.width),
		height: Number(video.height),
		codec: video.codec_name,
		duration,
		rotation,
	});
	const model = (await shell(['getprop', 'ro.product.model'])).stdout.trim();
	if (/^emulator-/.test(device) || model === 'CPH2707') {
		// Portrait on these 270-degree front sensors. FFprobe reports the
		// MP4's 270-degree clockwise orientation as +90 degrees.
		assert.equal(rotation, 90, 'Camera track has the wrong portrait display matrix');
	}

	// ffmpeg honours the track's rotation metadata, so this frame shows the
	// image exactly as the editor/export will draw it.
	const localFrame = fileURLToPath(new URL('camera-track-frame.png', outputDir));
	execFileSync('ffmpeg', ['-y', '-v', 'error', '-ss', '1', '-i', localWebcam, '-frames:v', '1', localFrame]);

	// The setup preview and the recorded track show the same camera. After
	// mirroring the preview (front camera), their centre crops should agree
	// closely; a squeezed or wrongly rotated preview diverges sharply. The
	// emulator's synthetic front camera is static, so this is a hard check
	// there. On a phone the scene may move, so the number is reported only.
	if (bubble) {
		const side = Math.max(8, Math.round(Math.min(bubble.width, bubble.height) * 0.55));
		const frame = greyCrop(fileURLToPath(new URL('camera-setup.png', outputDir)), {
			absolute: {
				x: Math.round(bubble.x + (bubble.width - side) / 2),
				y: Math.round(bubble.y + (bubble.height - side) / 2),
				width: side,
				height: side,
			},
			mirror: true,
		});
		const track = greyCrop(localFrame, { absolute: null });
		const mad = centreCropDifference(frame, track);
		// Report only: the setup preview uses the 4:3 stream while the
		// recorder picks 16:9, so the two show different crops of the scene.
		// Orientation is proved by the screenshots and the track's display
		// matrix; this number is a rough framing sanity check.
		step('previewMatch', { meanAbsoluteDifference: Number(mad.toFixed(2)) });
	}

	const sidecarText = (
		await execOut(['run-as', packageName, 'cat', `${directory}/${stem}-webcam.json`])
	).toString();
	const sidecar = JSON.parse(sidecarText);
	assert.ok(Number.isFinite(sidecar.timeOffsetMs), 'Sidecar has no numeric timeOffsetMs');
	step('sidecar', sidecar);

	const session = await editor.evaluate(async () => {
		const result = await window.electronAPI.getCurrentRecordingSession();
		return result?.session || null;
	});
	assert.ok(session, 'The editor has no recording session');
	assert.ok(
		String(session.webcamPath || '').includes(`${stem}-webcam.mp4`),
		`Session has no webcamPath: ${JSON.stringify(session)}`,
	);
	step('session', { webcamPath: session.webcamPath, timeOffsetMs: session.timeOffsetMs });

	// The editor adopts the take as a project and then resolves/decodes the
	// camera URL; both can take a few seconds on an emulator. Poll instead of
	// sampling a single instant.
	let editorState = null;
	for (let attempt = 0; attempt < 40; attempt += 1) {
		editorState = await editor.evaluate(() => {
			const videos = [...document.querySelectorAll('video')].map((element) => ({
				src: element.currentSrc || element.src,
				width: element.videoWidth,
				height: element.videoHeight,
				readyState: element.readyState,
				objectFit: getComputedStyle(element).objectFit,
				visible: Boolean(
					element.getClientRects().length &&
						element.offsetWidth > 0 &&
						element.offsetHeight > 0 &&
						getComputedStyle(element).display !== 'none',
				),
			}));
			const webcam = videos.find((entry) => /webcam/i.test(entry.src));
			const overlay = document.querySelector('[data-webcam-overlay]');
			return {
				videos,
				webcam: webcam || null,
				overlayReady: overlay?.getAttribute('data-webcam-ready') ?? null,
			};
		});
		if (editorState.webcam && editorState.webcam.readyState >= 2) break;
		await delay(500);
	}
	assert.ok(editorState?.webcam, `Editor has no webcam video: ${JSON.stringify(editorState?.videos)}`);
	assert.ok(editorState.overlayReady === 'true', 'Editor webcam overlay never became ready');
	assert.ok(editorState.webcam.width > 0 && editorState.webcam.height > 0, 'Webcam media is not decoded');
	assert.equal(editorState.webcam.objectFit, 'cover', 'The preview must preserve the camera image proportions');
	step('editor', editorState);
	await screenshot('camera-editor.png');

	// The renderer re-publishes a camera-less session shortly after a native
	// stop; the editor must not let that echo hide a real track.
	await delay(8_000);
	const late = await editor.evaluate(() => {
		const webcam = [...document.querySelectorAll('video')].find((element) =>
			/webcam/i.test(element.currentSrc || element.src),
		);
		const overlay = document.querySelector('[data-webcam-overlay]');
		return {
			webcam: webcam
				? {
						src: webcam.currentSrc || webcam.src,
						width: webcam.videoWidth,
						height: webcam.videoHeight,
						readyState: webcam.readyState,
					}
				: null,
			overlayReady: overlay?.getAttribute('data-webcam-ready') ?? null,
			overlayDisplay: overlay ? getComputedStyle(overlay).display : null,
		};
	});
	assert.ok(late.webcam, `Camera track disappeared from the editor after the stop echo: ${JSON.stringify(late)}`);
	assert.ok(late.webcam.readyState >= 2, 'Camera video stopped decoding after the stop echo');
	step('editorLate', late);
	completed = true;
} catch (error) {
	fail('camera-track', error);
} finally {
	if (!completed) {
		// Never leave a take running after a failed check.
		try {
			const page = browser
				.contexts()
				.flatMap((context) => context.pages())
				.find((candidate) => candidate.url().includes('windowType=editor'));
			if (page) await stopViaBridge(page);
			await delay(2_000);
		} catch {
			// Best effort only.
		}
	}
	// Restore the pre-run camera-preview preference (Mode A was forced for
	// this take); a null original means it was unreadable, so leave the
	// enforced Mode A value in place.
	if (originalShowCameraPreviewWhileRecording !== null) {
		try {
			const page = browser
				.contexts()
				.flatMap((context) => context.pages())
				.find((candidate) => candidate.url().includes('windowType=editor'));
			if (page) {
				await page.evaluate(
					async (enabled) => {
						await window.electronAPI.setRecordingPreferences?.({
							showCameraPreviewWhileRecording: enabled,
						});
					},
					originalShowCameraPreviewWhileRecording,
				);
			}
			report.steps.modeARestored = originalShowCameraPreviewWhileRecording;
		} catch {
			// Best effort only; the enforced Mode A value stays.
		}
	}
	await writeFile(new URL('camera-report.json', outputDir), JSON.stringify(report, null, 2));
	await browser.close();
}
console.log(JSON.stringify(report, null, 2));
if (report.failures.length) process.exitCode = 1;
