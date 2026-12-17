/**
 * Passive A/B check: leave Android Settings open and run once without and
 * once during a user-started recording. Scroll the same list on both runs.
 * No input, screenshots, UI dumps, permission changes or capture commands.
 */
import assert from "node:assert/strict";
import { setTimeout as wait } from "node:timers/promises";
import { shell } from "./adb.mjs";

const app = "app.tapswoop.android.debug";
const seconds = Number(process.argv[2] ?? 15);
assert(Number.isInteger(seconds) && seconds >= 3 && seconds <= 120, "Expected 3–120 seconds");
const read = async (...args) => (await shell(args)).stdout;
const number = (text, pattern) => Number(text.match(pattern)?.[1] ?? NaN);
const mib = (kb) => Math.round(kb / 1024);

const [processes, activity, hz] = await Promise.all([
	read("ps", "-A", "-o", "PID,NAME"),
	read("dumpsys", "activity", "processes"),
	read("getconf", "CLK_TCK").then(Number),
]);
assert(hz > 0, "Cannot read the device clock tick rate");
const rows = processes.trim().split(/\r?\n/).map((line) => line.trim().split(/\s+/));
const pid = rows.find(([, name]) => name === app)?.[0];
assert(pid, "Open TapSwoop first");
// Attribute sandboxed renderers by their owner, never by WebView name alone.
const owner = activity.split(`${pid}:${app}/`)[1]?.match(/^(u\d+a\d+)\b/)?.[1];
const names = new Map([
	[app, "app"], [`${app}:telemetry`, "telemetry"], ["com.android.settings", "settings"],
	["surfaceflinger", "surfaceflinger"], ["media.swcodec", "softwareCodec"],
]);
const targets = new Map();
for (const [id, name] of rows) {
	if (names.has(name)) targets.set(id, names.get(name));
	if (owner && name.includes(":sandboxed_process") && activity.includes(`${id}:${name}/${owner}i`)) {
		targets.set(id, "webview");
	}
}

async function deviceState() {
	const [projection, thermal, mem] = await Promise.all([
		read("dumpsys", "media_projection"),
		read("dumpsys", "thermalservice"),
		read("cat", "/proc/meminfo"),
	]);
	return {
		projecting: projection ? projection.includes(app) : null,
		thermalStatus: number(thermal, /Thermal Status:\s*(\d+)/i),
		availableMiB: mib(number(mem, /MemAvailable:\s+(\d+)/)),
	};
}

async function sample() {
	const [proc, gfx, vm] = await Promise.all([
		read("cat", "/proc/uptime", ...Array.from(targets.keys(), (id) => `/proc/${id}/stat`)),
		read("dumpsys", "gfxinfo", "com.android.settings"),
		read("cat", "/proc/vmstat"),
	]);
	const ticks = new Map();
	for (const [, id, fields] of proc.matchAll(/^(\d+) \(.+\) (.+)$/gm)) {
		// Fields 14/15 (utime/stime); the command in parentheses can have spaces.
		const parts = fields.split(/\s+/);
		ticks.set(id, Number(parts[11]) + Number(parts[12]));
	}
	return {
		time: parseFloat(proc), ticks,
		since: gfx.match(/Stats since: (\d+)/)?.[1],
		frames: number(gfx, /Total frames rendered: (\d+)/),
		jank: number(gfx, /Janky frames: (\d+)/),
		swapIn: number(vm, /^pswpin\s+(\d+)/m),
		swapOut: number(vm, /^pswpout\s+(\d+)/m),
		majorFaults: number(vm, /^pgmajfault\s+(\d+)/m),
	};
}

// Keep the slower service dumps and PSS walks outside the CPU/frame interval.
const before = await deviceState();
console.error(`Sampling for ${seconds}s…`);
const start = await sample();
await wait(seconds * 1000);
const end = await sample();
const [after, displays] = await Promise.all([deviceState(), read("dumpsys", "display")]);
const displayLines = displays.split(/\r?\n/).filter((line) => line.includes("DisplayDeviceInfo{"));
const renderHz = (line) => number(line ?? "", /renderFrameRate\s+([\d.]+)/);
const elapsed = end.time - start.time;
const cpu = {};
const pss = {};
for (const [id, name] of targets) {
	const delta = end.ticks.get(id) - start.ticks.get(id);
	if (!Number.isFinite(delta) || delta < 0) continue;
	cpu[name] = (cpu[name] ?? 0) + delta;
	if (["app", "webview", "telemetry"].includes(name)) {
		const kb = number(await read("dumpsys", "meminfo", id), /TOTAL PSS:\s+(\d+)/);
		if (Number.isFinite(kb)) pss[name] = (pss[name] ?? 0) + kb;
	}
}
assert("app" in cpu && elapsed > 0, "TapSwoop restarted or /proc accounting is unavailable");
const frames = end.frames - start.frames;
const janky = end.jank - start.jank;
console.log(JSON.stringify({
	seconds: +elapsed.toFixed(2),
	start: before,
	end: after,
	displayRenderHz: {
		internal: renderHz(displayLines.find((line) => line.includes("type INTERNAL"))),
		capture: renderHz(displayLines.find((line) => line.includes('"recordly-capture"') && line.includes(app))),
	},
	deviceMemoryActivity: {
		swapPagesIn: end.swapIn - start.swapIn,
		swapPagesOut: end.swapOut - start.swapOut,
		majorFaults: end.majorFaults - start.majorFaults,
	},
	cpuPercentOfOneCore: Object.fromEntries(Object.entries(cpu).map(
		([name, ticks]) => [name, +(100 * ticks / hz / elapsed).toFixed(1)],
	)),
	pssMiB: Object.fromEntries(Object.entries(pss).map(([name, kb]) => [name, mib(kb)])),
	settings: start.since && start.since === end.since && frames > 0 && janky >= 0 && janky <= frames
		? { frames, janky, jankPercent: +(100 * janky / frames).toFixed(1) } : null,
}, null, 2));
