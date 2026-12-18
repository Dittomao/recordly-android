import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import vm from 'node:vm';

const source = readFileSync(new URL('./android.js', import.meta.url), 'utf8');
const microphone = {
    deviceId: 'default', kind: 'audioinput', label: 'Default microphone', groupId: 'android-default',
};

function adapter(enumerateDevices, nativeDevices = [microphone]) {
    const mediaDevices = { enumerateDevices };
    const window = {
        navigator: { mediaDevices },
        __recordlyHost: {
            getSync: () => JSON.stringify(nativeDevices), invoke() {}, subscribe() {},
        },
    };
    vm.runInNewContext(source, { window });
    return mediaDevices;
}

test('Android exposes its native microphone without requesting browser label permission', async () => {
    const camera = { deviceId: 'camera-1', kind: 'videoinput', label: 'Camera' };
    const devices = adapter(async () => [
        { deviceId: '', kind: 'audioinput', label: '' }, camera,
    ]);
    const result = await devices.enumerateDevices();
    assert.equal(result[0], camera);
    assert.deepEqual(JSON.parse(JSON.stringify(result[1])), microphone);
    assert.deepEqual(JSON.parse(JSON.stringify(result[1].toJSON())), microphone);
});

test('native microphone remains selectable when browser enumeration fails', async () => {
    const devices = adapter(async () => { throw new Error('WebView permission denied'); });
    assert.deepEqual(JSON.parse(JSON.stringify(await devices.enumerateDevices())), [microphone]);
});

test('devices without a native microphone keep browser enumeration', async () => {
    const enumerate = async () => [];
    assert.equal(adapter(enumerate, []).enumerateDevices, enumerate);
});

// ---------------------------------------------------------------------------
// Tier 1.1 — durable localStorage seeding + mirroring
// ---------------------------------------------------------------------------

function makeStorageClass() {
    return class FakeStorage {
        constructor() { this.map = new Map(); }
        getItem(key) { const k = String(key); return this.map.has(k) ? this.map.get(k) : null; }
        setItem(key, value) { this.map.set(String(key), String(value)); }
        removeItem(key) { this.map.delete(String(key)); }
        clear() { this.map.clear(); }
    };
}

function storageHarness({ snapshot = '{}', seed = {} } = {}) {
    const StorageClass = makeStorageClass();
    const local = new StorageClass();
    for (const [key, value] of Object.entries(seed)) local.map.set(key, value);
    const session = new StorageClass();
    const calls = { set: [], remove: [], clear: 0 };
    const window = {
        navigator: {},
        localStorage: local,
        sessionStorage: session,
        __recordlyHost: {
            getSync: () => JSON.stringify([]),
            invoke() {},
            subscribe() {},
            readWebStorageSnapshot: () => snapshot,
            setWebStorageItem: (key, value) => calls.set.push([key, value]),
            removeWebStorageItem: (key) => calls.remove.push(key),
            clearWebStorage: () => { calls.clear += 1; },
        },
    };
    vm.runInNewContext(source, { window, Storage: StorageClass });
    return { window, local, session, calls };
}

test('web storage seeds missing native keys without overwriting local ones', () => {
    const { local, calls } = storageHarness({
        snapshot: JSON.stringify({ a: '1', b: 'native', token: 'abc' }),
        seed: { b: 'local-wins' },
    });
    assert.equal(local.getItem('a'), '1');
    assert.equal(local.getItem('b'), 'local-wins');
    assert.equal(local.getItem('token'), 'abc');
    // Seeding writes through the captured original, never back to the host.
    assert.deepEqual(calls.set, []);
});

test('web storage mirrors localStorage mutations only, never sessionStorage', () => {
    const { local, session, calls } = storageHarness({ snapshot: '{"x":"seed"}' });
    assert.equal(local.getItem('x'), 'seed');

    local.setItem('k', 'v');
    session.setItem('s', '1');
    assert.deepEqual(calls.set, [['k', 'v']]);

    session.removeItem('s');
    local.removeItem('x');
    assert.deepEqual(calls.remove, ['x']);
    assert.equal(local.getItem('x'), null);

    session.clear();
    assert.equal(calls.clear, 0);
    local.clear();
    assert.equal(calls.clear, 1);
    assert.equal(local.getItem('k'), null);
});

test('a malformed web-storage snapshot does not break mirroring', () => {
    const { local, calls } = storageHarness({ snapshot: 'not json' });
    local.setItem('k', 'v');
    assert.equal(local.getItem('k'), 'v');
    assert.deepEqual(calls.set, [['k', 'v']]);
});

// ---------------------------------------------------------------------------
// Tier 1.4 — Back during an active export, and session protection
// ---------------------------------------------------------------------------

class FakeKeyboardEvent {
    constructor(type, init = {}) {
        this.type = type;
        Object.assign(this, init);
        this.defaultPrevented = false;
    }
}

class FakeElement {
    constructor(name) {
        this.name = name;
        this.attrs = {};
        this.queryMap = {};
        this.matchSelectors = new Set();
        this.clicked = 0;
        this.events = [];
        this.classList = { contains: () => false };
    }
    getClientRects() { return [{}]; }
    hasAttribute(name) { return name in this.attrs; }
    getAttribute(name) { return name in this.attrs ? this.attrs[name] : null; }
    setAttribute(name, value) { this.attrs[name] = String(value); }
    removeAttribute(name) { delete this.attrs[name]; }
    closest() { return null; }
    matches(selector) { return this.matchSelectors.has(selector); }
    querySelectorAll(selector) { return this.queryMap[selector] || []; }
    querySelector(selector) { return this.querySelectorAll(selector)[0] || null; }
    click() { this.clicked += 1; }
    dispatchEvent(event) { this.events.push(event); event.target = this; return true; }
    animate() {
        return { pause() {}, play() {}, cancel() {}, finished: Promise.resolve() };
    }
}

const EXPORT_CANCEL_SELECTOR =
    "[data-export-cancel], button[aria-label='Cancel export'], button[aria-label='Cancel']";

function backHarness({ exportNode = null, confirm = null, cancel = null } = {}) {
    const bySelector = {
        "[data-tapswoop-onboarding]": [],
        ".cut-account-trigger[aria-expanded='true']": [],
        "[role='menu'], [role='listbox']": [],
        "[data-export-active='true']": exportNode ? [exportNode] : [],
        "[role='alertdialog']": confirm ? [confirm] : [],
        ".dashboard-surface.cut-dashboard": [],
        "[data-cut-overlay]": [],
        "[role='dialog'], [role='alertdialog']": confirm ? [confirm] : [],
    };
    if (exportNode) {
        exportNode.queryMap = { [EXPORT_CANCEL_SELECTOR]: cancel ? [cancel] : [] };
    }
    const exportCalls = [];
    const window = {
        navigator: {},
        matchMedia: () => ({ matches: false }),
        getComputedStyle: () => ({ display: 'block', visibility: 'visible', pointerEvents: 'auto' }),
        __recordlyHost: {
            getSync: () => JSON.stringify([]),
            invoke() {},
            subscribe() {},
            setExportActive: (active) => exportCalls.push(active),
        },
    };
    const document = {
        body: { nodeType: 1 },
        head: null,
        documentElement: { appendChild() {} },
        activeElement: null,
        getElementById: () => null,
        createElement: () => ({ style: {} }),
        querySelectorAll: (selector) => bySelector[selector] || [],
        querySelector: (selector) => (bySelector[selector] || [])[0] || null,
        addEventListener() {},
    };
    const observers = [];
    class FakeMutationObserver {
        constructor(callback) { this.callback = callback; observers.push(this); }
        observe() {}
    }
    vm.runInNewContext(source, {
        window,
        document,
        MutationObserver: FakeMutationObserver,
        KeyboardEvent: FakeKeyboardEvent,
        requestAnimationFrame: (callback) => callback(),
        Storage: makeStorageClass(),
    });
    return { window, observers, bySelector, exportCalls };
}

test('Back during an active export requests the cancel confirmation', () => {
    const exportNode = new FakeElement('export');
    const cancel = new FakeElement('cancel');
    const { window } = backHarness({ exportNode, cancel });
    assert.equal(window.__recordlyDismissCutRoomOverlay(), true);
    assert.equal(cancel.clicked, 1);
});

test('Back during an active export without a cancel control is swallowed', () => {
    const exportNode = new FakeElement('export');
    const { window } = backHarness({ exportNode });
    assert.equal(window.__recordlyDismissCutRoomOverlay(), true);
    assert.equal(exportNode.clicked, 0);
    assert.equal(exportNode.events.length, 0);
});

test('Back with the export cancel confirmation open dismisses only it', () => {
    const exportNode = new FakeElement('export');
    const cancel = new FakeElement('cancel');
    const confirm = new FakeElement('confirm');
    confirm.matchSelectors.add("[role='dialog'], [role='alertdialog']");
    const { window } = backHarness({ exportNode, cancel, confirm });
    assert.equal(window.__recordlyDismissCutRoomOverlay(), true);
    assert.equal(confirm.events.length, 1);
    assert.equal(confirm.events[0].key, 'Escape');
    assert.equal(cancel.clicked, 0);
});

test('predictive Back preview is blocked mid-export, commit still asks to confirm', () => {
    const exportNode = new FakeElement('export');
    const cancel = new FakeElement('cancel');
    const { window } = backHarness({ exportNode, cancel });
    window.__recordlyBackPreview.start(1);
    window.__recordlyBackPreview.progress(0.6);
    assert.equal(exportNode.attrs['data-back-source'], undefined,
        'no slide-away preview while an export is running');
    assert.equal(cancel.clicked, 0, 'a cancelled preview must not click Cancel');
    window.__recordlyBackPreview.cancel();
    assert.equal(window.__recordlyDismissCutRoomOverlay(), true);
    assert.equal(cancel.clicked, 1, 'the commit still requests the confirmation');
});

test('Back with the export confirmation targets its outer modal and clicks Keep exporting', () => {
    const exportNode = new FakeElement('export');
    const cancel = new FakeElement('cancel');
    const confirm = new FakeElement('confirm');
    const keep = new FakeElement('keep-exporting');
    const outer = new FakeElement('confirm-backdrop');
    confirm.queryMap = { '[data-cut-close]': [keep] };
    confirm.closest = (selector) => (selector.includes('modal-backdrop') ? outer : null);
    const { window } = backHarness({ exportNode, cancel, confirm });
    window.__recordlyBackPreview.start(1);
    assert.equal(outer.attrs['data-back-source'], '', 'preview targets the outer modal wrapper');
    assert.equal(confirm.attrs['data-back-source'], undefined);
    window.__recordlyBackPreview.cancel();
    assert.equal(window.__recordlyDismissCutRoomOverlay(), true);
    assert.equal(keep.clicked, 1, 'the explicit Keep action wins over Escape');
    assert.equal(confirm.events.length, 0);
    assert.equal(cancel.clicked, 0);
});

test('Back with no export active and nothing open still falls through', () => {
    const { window } = backHarness();
    assert.equal(window.__recordlyDismissCutRoomOverlay(), false);
});

test('only session transitions control the export service, in order, even with a mounted card', () => {
    const { window, exportCalls } = backHarness({ exportNode: new FakeElement('export') });
    const results = [];
    window.__recordlyNativeResolve = (id, payload) => results.push([id, JSON.parse(payload).success]);
    assert.deepEqual(exportCalls, []);
    window.__recordlyNative.invoke('1', 'setExportInProgress', '[true]');
    window.__recordlyNative.invoke('2', 'setExportInProgress', '[false]');
    assert.deepEqual(exportCalls, [true, false]);
    assert.deepEqual(results, [['1', true], ['2', true]]);
});
