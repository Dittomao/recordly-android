/**
 * Android host adapter — loaded by RecordlyServer immediately before bridge.js.
 *
 * `__recordlyHost` is the object injected with WebView.addJavascriptInterface.
 * Its calls are synchronous across the bridge (JNI call from the JS thread), so
 * we expose it as the three primitives bridge.js expects and nothing more.
 *
 * This file is deliberately tiny: bridge.js stays platform-neutral and testable
 * in Chrome, and this stays trivially auditable.
 */
(function () {
	"use strict";

	var host = window.__recordlyHost;
	if (!host) {
		return;
	}

	// Tier 1.1 — durable `localStorage` across cold starts. The loopback
	// port is ephemeral, so every launch is a new origin and Chromium scopes
	// the previous run's storage away. The native host mirrors each mutation
	// into app-private preferences; here we seed the fresh origin from that
	// snapshot (React has not mounted yet — this file loads before it) and
	// then mirror every later mutation back. Only `window.localStorage`
	// mirrors: the wrappers sit on the shared `Storage.prototype`, so the
	// identity check inside is what keeps `sessionStorage` untouched.
	try {
		if (typeof host.readWebStorageSnapshot === "function" &&
			typeof Storage !== "undefined" && window.localStorage) {
			var localStorageRef = window.localStorage;
			var originalSetItem = Storage.prototype.setItem;
			var originalRemoveItem = Storage.prototype.removeItem;
			var originalClear = Storage.prototype.clear;
			try {
				var snapshot = JSON.parse(String(host.readWebStorageSnapshot() || "{}"));
				if (snapshot && typeof snapshot === "object") {
					Object.keys(snapshot).forEach(function (key) {
						try {
							if (localStorageRef.getItem(key) === null) {
								originalSetItem.call(localStorageRef, key, String(snapshot[key]));
							}
						} catch (_) {}
					});
				}
			} catch (_) {
				// A malformed snapshot must not block the mirror below.
			}
			function mirrorWrapper(original, mirror, apply) {
				if (!mirror || !original || original.__recordlyWebStorageMirror) return;
				try {
					var wrapped = function () {
						var result = original.apply(this, arguments);
						if (this === localStorageRef) {
							try { apply(mirror, arguments); } catch (_) {}
						}
						return result;
					};
					wrapped.__recordlyWebStorageMirror = true;
					return wrapped;
				} catch (_) {
					return null;
				}
			}
			if (typeof host.setWebStorageItem === "function") {
				var setWrapper = mirrorWrapper(originalSetItem, host.setWebStorageItem, function (mirror, args) {
					mirror.call(host, String(args[0]), String(args[1]));
				});
				if (setWrapper) {
					try { Storage.prototype.setItem = setWrapper; } catch (_) {}
				}
			}
			if (typeof host.removeWebStorageItem === "function") {
				var removeWrapper = mirrorWrapper(originalRemoveItem, host.removeWebStorageItem, function (mirror, args) {
					mirror.call(host, String(args[0]));
				});
				if (removeWrapper) {
					try { Storage.prototype.removeItem = removeWrapper; } catch (_) {}
				}
			}
			if (typeof host.clearWebStorage === "function") {
				var clearWrapper = mirrorWrapper(originalClear, host.clearWebStorage, function (mirror) {
					mirror.call(host);
				});
				if (clearWrapper) {
					try { Storage.prototype.clear = clearWrapper; } catch (_) {}
				}
			}
		}
	} catch (_) {
		// Storage unavailable on this origin: keep the native behavior.
	}

	// Android Back is a navigation stack, not an app exit:
	//   1. Onboarding is mandatory; Back steps to the previous page.
	//   2. An open account menu or dropdown/listbox closes.
	//   3. The top Cut Room overlay closes (Settings sheet, drawer, inline
	//      crop/tools, aspect picker, export menu, rename field, search,
	//      selection toolbar).
	//   4. A visible modal/dialog above the editor closes.
	//   5. On the editor, Back opens Home (the same as the Home button).
	//   6. On Home with nothing open, Back falls through so Android exits.
	// An active export intercepts Back earlier in the stack (see backTarget):
	// it can dismiss the cancel confirmation, or request it, but never abort
	// an export unconfirmed.
	// Escape is the renderer's own dismissal path; the close/back buttons are
	// fallbacks for surfaces that do not listen for it (e.g. HeroUI backdrop
	// siblings).
	var backTextInputSelector =
		"input:not([type]), input[type='text'], input[type='search'], " +
		"input[type='email'], input[type='number'], input[type='tel'], " +
		"input[type='url'], input[type='password'], textarea";

	function backIsVisible(element) {
		if (!element || !element.getClientRects().length ||
			element.closest("[data-back-destination], [data-exiting], [data-cut-exiting]")) return false;
		// Opening overlays fade in from opacity 0, so opacity alone is not
		// "hidden"; mounted-but-exiting overlays are identified by their state
		// attribute (and pointer-events) instead.
		if (element.hasAttribute("data-exiting") || element.hasAttribute("data-cut-exiting")) return false;
		if (element.getAttribute("data-leaving") === "studio") return false;
		var style = window.getComputedStyle(element);
		return style.display !== "none" && style.visibility !== "hidden" &&
			style.pointerEvents !== "none";
	}

	function backLastVisible(selector, root) {
		var scope = root || document;
		var elements = scope.querySelectorAll(selector);
		for (var index = elements.length - 1; index >= 0; index -= 1) {
			if (backIsVisible(elements[index])) return elements[index];
		}
		return null;
	}

	function backFirstVisible(root, selector) {
		if (!root) return null;
		var elements = root.querySelectorAll(selector);
		for (var index = 0; index < elements.length; index += 1) {
			if (backIsVisible(elements[index])) return elements[index];
		}
		return null;
	}

	function backClick(element) {
		if (!element) return false;
		element.click();
		return true;
	}

	function backEscape(element) {
		if (!element) return false;
		var event = new KeyboardEvent("keydown", {
			key: "Escape",
			code: "Escape",
			keyCode: 27,
			which: 27,
			bubbles: true,
			cancelable: true,
		});
		element.dispatchEvent(event);
		return event.defaultPrevented;
	}

	function backModalTarget(homeVisible) {
		var triggers = document.querySelectorAll(
			"[data-slot='modal-close-trigger'], [data-slot='modal-close'], " +
				"[data-cut-close], [data-cut-back], " +
				"button[aria-label='Close'], button[aria-label='Cancel']",
		);
		for (var index = triggers.length - 1; index >= 0; index -= 1) {
			var trigger = triggers[index];
			if (!backIsVisible(trigger)) continue;
			if (trigger.closest(".dashboard-surface.cut-dashboard")) continue;
			// Surfaces behind an open Home belong to the surface it replaced.
			if (homeVisible && trigger.closest(".cut-editor")) continue;
			return trigger;
		}
		var dialogs = document.querySelectorAll("[role='dialog'], [role='alertdialog']");
		for (var dialogIndex = dialogs.length - 1; dialogIndex >= 0; dialogIndex -= 1) {
			var dialog = dialogs[dialogIndex];
			if (!backIsVisible(dialog)) continue;
			if (dialog.classList.contains("dashboard-surface")) continue;
			if (homeVisible && dialog.closest(".cut-editor")) continue;
			return dialog;
		}
		return null;
	}

	function backCloseModal(target) {
		if (target.matches("[role='dialog'], [role='alertdialog']")) {
			backEscape(backFirstVisible(target, backTextInputSelector) || target);
			return true;
		}
		return backClick(target);
	}

	function backCloseOverlay(overlay, homeVisible) {
		var direct = backFirstVisible(overlay, "[data-cut-close], [data-cut-back]");
		if (backClick(direct)) return true;
		// Dialogs rendered inside the overlay (webcam crop, crop ratio) carry
		// the standard modal close trigger.
		var ownClose = backFirstVisible(
			overlay,
			"[data-slot='modal-close-trigger'], [data-slot='modal-close'], " +
				"button[aria-label='Close'], button[aria-label='Cancel']",
		);
		if (backClick(ownClose)) return true;
		// The inline rename field closes on Escape in its own input handler.
		var input = backFirstVisible(overlay, backTextInputSelector);
		if (input) {
			backEscape(input);
			return true;
		}
		// Popovers (Export, Aspect) own a dialog/body inside the overlay.
		var dialog = backFirstVisible(
			overlay,
			"[role='dialog'], [data-slot='dialog'], .aspect-ratio-picker__body",
		);
		if (dialog) {
			// Dispatch on a descendant so `.contents`'s `onKeyDownCapture`
			// handler (popover.tsx) and React Aria's wrapper handler fire;
			// Escape on the outer dialog element itself can miss both.
			var escapeTarget = document.activeElement &&
				dialog.contains(document.activeElement) &&
				document.activeElement !== dialog
				? document.activeElement
				: backFirstVisible(dialog, "button, [href], input, select, textarea, [tabindex]:not([tabindex='-1'])") || dialog;
			backEscape(escapeTarget);
			return true;
		}
		// Settings and the library drawer attach `data-cut-overlay` to the
		// backdrop; their close trigger is a sibling, so use the top modal's.
		var modal = backModalTarget(homeVisible);
		if (modal) return backCloseModal(modal);
		backEscape(overlay);
		return true;
	}

	// Resolve the same target for a gesture and a button press. Only commit
	// dispatches clicks/Escape: a cancelled peek must not save, seek or blur.
	function backTarget() {
		// Onboarding is mandatory, but its steps still navigate: the first
		// page swallows Back; later pages step back the same as its Back button.
		var onboarding = backLastVisible("[data-tapswoop-onboarding]");
		if (onboarding) {
			var onboardingBack = backFirstVisible(onboarding, "[data-cut-back]");
			return { node: onboarding, kind: onboardingBack ? "tour" : "blocked",
				dismiss: function () { backClick(onboardingBack); } };
		}

		var accountTrigger = backLastVisible(".cut-account-trigger[aria-expanded='true']");
		if (accountTrigger) return {
			node: accountTrigger.closest(".cut-account-menu").querySelector(".cut-account-card") || accountTrigger,
			dismiss: function () { backClick(accountTrigger); },
		};

		// Dropdowns and listboxes (sort, folder options, language) dismiss
		// before the sheet underneath them.
		var menu = backLastVisible("[role='menu'], [role='listbox']");
		if (menu) {
			var menuFocus = document.activeElement && menu.contains(document.activeElement)
				? document.activeElement
				: menu;
			return { node: menu, dismiss: function () { if (!backEscape(menuFocus)) backEscape(menu); } };
		}

		// Tier 1.4: an active export is never aborted by a bare Back. With
		// the cancel-confirmation alertdialog open, Back dismisses only
		// that confirmation and the export continues. Without it, Back
		// asks for the confirmation via the export card's Cancel control
		// (which opens it), or — if no such control is mounted — swallows
		// the press. Either way one Back cannot kill an export unconfirmed.
		var exportNode = backLastVisible("[data-export-active='true']");
		if (exportNode) {
			var exportConfirm = backLastVisible("[role='alertdialog']");
			if (exportConfirm) return { node: exportConfirm.closest("[role='alertdialog']") || exportConfirm,
				dismiss: function () { backCloseModal(exportConfirm); } };
			var exportCancel = null;
			try {
				if (exportNode.matches &&
					exportNode.matches("[data-export-cancel], button[aria-label='Cancel export'], button[aria-label='Cancel']")) {
					exportCancel = exportNode;
				}
			} catch (_) {}
			if (!exportCancel) {
				exportCancel = backFirstVisible(exportNode,
					"[data-export-cancel], button[aria-label='Cancel export'], button[aria-label='Cancel']");
			}
			if (exportCancel) return { node: exportNode,
				dismiss: function () { backClick(exportCancel); } };
			return { node: exportNode, kind: "blocked", dismiss: function () {} };
		}

		var home = backLastVisible(".dashboard-surface.cut-dashboard");
		// Never exit mid-handoff while Home is sliding away to Studio.
		if (document.querySelector(".cut-dashboard[data-leaving='studio']")) {
			return { kind: "blocked", dismiss: function () {} };
		}
		var overlays = [];
		var candidates = document.querySelectorAll("[data-cut-overlay]");
		for (var index = 0; index < candidates.length; index += 1) {
			var candidate = candidates[index];
			if (!backIsVisible(candidate)) continue;
			if (candidate.closest("[data-tapswoop-onboarding]")) continue;
			// Editor panels behind Home belong to the surface Home replaced.
			if (home && candidate.closest(".cut-editor")) continue;
			overlays.push(candidate);
		}
		var top = overlays[overlays.length - 1];
		if (top) return { node: top, dismiss: function () { backCloseOverlay(top, Boolean(home)); } };

		// Dialogs opened over Home (account settings, feedback, pricing,
		// announcements, version picker) dismiss even without a Cut Room
		// overlay marker; the Home shell itself has no close trigger.
		var modal = backModalTarget(Boolean(home));
		if (modal) return { node: modal.closest(".modal__backdrop, [role='dialog'], [role='alertdialog']") || modal,
			dismiss: function () { backCloseModal(modal); } };

		if (!home) {
			var header = document.querySelector(".editor-header");
			var editorHome = header
				? backFirstVisible(header.querySelector(".editor-header-start") || header, "button")
				: null;
			if (editorHome) return { node: editorHome.closest(".cut-editor"), kind: "home",
				dismiss: function () { backClick(editorHome); } };
		}
		return null;
	}

	var preview = null;
	function mountDestination(kind) {
		window.dispatchEvent(new CustomEvent("tapswoop-back-preview", { detail: kind }));
	}

	function clearPreview(state) {
		if (preview !== state) return;
		preview = null;
		state.animations.forEach(function (animation) { animation.cancel(); });
		state.node.removeAttribute("data-back-source");
		if (state.kind) mountDestination(null);
	}

	function settlePreview(commit) {
		var state = preview;
		if (state.committing) return;
		state.committing = commit;
		state.settling = true;
		var remaining = commit ? 1 - state.progress : state.progress;
		var duration = state.reduce ? 70 : Math.min(195, 95 + remaining * 110);
		state.animations.forEach(function (animation) {
			animation.playbackRate = (commit ? 1 : -1) * 1000 * remaining / duration;
			if (remaining) animation.play();
		});
		function finish() {
			if (preview !== state) return;
			if (commit) {
				// Never dismiss the next screen if the original target disappeared.
				var current = backTarget();
				if (current && current.node === state.node && current.kind === state.kind) {
					state.node.setAttribute("data-back-committed", "");
					current.dismiss();
					// React Aria may keep an exiting sheet mounted for its usual
					// reverse animation. Keep it hidden instead of replaying it.
					window.setTimeout(function () { state.node.removeAttribute("data-back-committed"); }, 350);
				}
			}
			clearPreview(state);
		}
		if (!remaining) finish();
		else Promise.all(state.animations.map(function (a) { return a.finished; })).then(finish, function () {});
	}

	window.__recordlyBackPreview = {
		start: function (direction) {
			if (preview && preview.committing) return;
			if (preview) clearPreview(preview);
			var target = backTarget();
			if (!target || !target.node || target.kind === "blocked") return;
			var node = target.node;
			var reduce = window.matchMedia("(prefers-reduced-motion: reduce)").matches;
			var state = preview = { node: node, kind: target.kind, progress: 0, animations: [], reduce: reduce };
			var sign = direction === -1 ? -1 : 1;
			function track(element, from, to) {
				if (!element) return;
				var animation = element.animate([from, to], { duration: 1000, fill: "both" });
				animation.pause();
				animation.currentTime = 0;
				state.animations.push(animation);
			}
			node.setAttribute("data-back-source", "");
			if (target.kind) {
				mountDestination(target.kind);
				var destination = document.querySelector("[data-back-destination]");
				var source = target.kind === "tour" ? node.querySelector(".cut-onboarding-page:not([inert])") : node;
				track(destination, reduce ? { opacity: 0 } : { translate: -sign * 9 + "% 0", opacity: .72 },
					{ translate: "0% 0", opacity: 1 });
				// Keep the moving page opaque so text on the two surfaces never overlaps.
				if (reduce) track(source, { opacity: 1 }, { opacity: 0 });
				else track(source, { translate: "0% 0", scale: 1 },
					{ translate: sign * 100 + "% 0", scale: .96 });
			} else {
				var panel = node.querySelector(".cut-motion-panel") || node;
				var drawer = panel.classList.contains("cut-drawer-container");
				var vertical = panel.matches(".cut-inline-inspector, .cut-motion-panel") && !drawer;
				track(node, { opacity: 1 }, { opacity: 0 });
				if (!reduce) track(panel, { translate: "0 0" }, {
					translate: vertical ? "0 48%" : (drawer ? -42 : sign * 18) + "% 0",
				});
			}
		},
		progress: function (progress) {
			if (!preview || preview.settling) return;
			preview.progress = Math.min(1, Math.max(0, progress));
			preview.animations.forEach(function (a) { a.currentTime = preview.progress * 1000; });
		},
		cancel: function () {
			if (preview && !preview.settling) settlePreview(false);
		},
	};

	window.__recordlyDismissCutRoomOverlay = function () {
		if (preview && (!preview.settling || preview.committing)) {
			settlePreview(true);
			return true;
		}
		if (preview) clearPreview(preview);
		var target = backTarget();
		if (!target) return false;
		target.dismiss();
		return true;
	};

	// Tier 1.4: mirror `[data-export-active='true']` into the native
	// keep-alive (`setExportActive` → foreground service + renderer
	// priority), so GIF/non-stream exports are protected even though no
	// export stream session exists. Stream exports also report natively;
	// either source holds protection up. Changes only — backing off to the
	// DOM is the renderer's toggle, this just forwards it.
	var lastExportActive = null;
	function exportActiveNow() {
		try { return Boolean(document.querySelector("[data-export-active='true']")); }
		catch (_) { return false; }
	}
	function syncExportActive() {
		if (typeof host.setExportActive !== "function") return;
		var active = exportActiveNow();
		if (active === lastExportActive) return;
		lastExportActive = active;
		try { host.setExportActive(active); } catch (_) {}
	}
	window.__recordlySyncExportActive = syncExportActive;
	if (typeof document !== "undefined" && typeof MutationObserver !== "undefined") {
		var exportCheckPending = false;
		function nodeHasExport(node) {
			if (!node || node.nodeType !== 1) return false;
			try {
				if (node.matches && node.matches("[data-export-active='true']")) return true;
				return Boolean(node.querySelector && node.querySelector("[data-export-active='true']"));
			} catch (_) { return false; }
		}
		function watchExportActive() {
			if (!document.body) return;
			new MutationObserver(function (records) {
				if (exportCheckPending) return;
				for (var record of records) {
					var relevant =
						(record.type === "attributes" && record.attributeName === "data-export-active") ||
						(record.type === "childList" &&
							(Array.prototype.some.call(record.addedNodes, nodeHasExport) ||
								Array.prototype.some.call(record.removedNodes, nodeHasExport)));
					if (!relevant) continue;
					exportCheckPending = true;
					requestAnimationFrame(function () {
						exportCheckPending = false;
						syncExportActive();
					});
					break;
				}
			}).observe(document.body, { childList: true, subtree: true,
				attributes: true, attributeFilter: ["data-export-active"] });
			syncExportActive();
		}
		if (document.body) watchExportActive();
		else document.addEventListener("DOMContentLoaded", watchExportActive, { once: true });
	}

	// Android can only show the launcher during a swipe if our callback is
	// already disabled at gesture start. Watch navigation changes, not video
	// frames, slider styles or the editor playhead.
	if (typeof host.setHomeAtRoot === "function") {
		var lastRoot = false;
		var rootCheckPending = false;
		var navigationNodes = ".cut-dashboard, [data-cut-overlay], [role='dialog'], [role='alertdialog'], [role='menu'], [role='listbox']";
		function checkRoot() {
			rootCheckPending = false;
			var root = Boolean(backLastVisible(".cut-dashboard") && !backTarget());
			if (root === lastRoot) return;
			lastRoot = root;
			host.setHomeAtRoot(root);
		}
		function navigationChange(node) {
			return node.nodeType === 1 && (node.matches(navigationNodes) || node.querySelector(navigationNodes));
		}
		function watchNavigation() {
			new MutationObserver(function (records) {
				if (rootCheckPending) return;
				for (var record of records) {
					if (record.type !== "attributes" &&
						!Array.prototype.some.call(record.addedNodes, navigationChange) &&
						!Array.prototype.some.call(record.removedNodes, navigationChange)) continue;
					rootCheckPending = true;
					requestAnimationFrame(checkRoot);
					break;
				}
			}).observe(document.body, { childList: true, subtree: true,
				attributeFilter: ["data-cut-overlay", "aria-expanded", "data-leaving", "data-exiting"] });
			checkRoot();
		}
		if (document.body) watchNavigation();
		else document.addEventListener("DOMContentLoaded", watchNavigation, { once: true });
	}

	// The recorder uses Android's default microphone through AudioRecord.
	// WebView device labels otherwise trigger a getUserMedia request, whose
	// denial leaves the upstream microphone picker empty. Preserve browser
	// cameras while presenting the input that the native recorder actually uses.
	var mediaDevices = window.navigator && window.navigator.mediaDevices;
	if (mediaDevices && typeof mediaDevices.enumerateDevices === "function") {
		try {
			var inputs = JSON.parse(host.getSync("getAndroidMediaDevices", "[]"));
			if (Array.isArray(inputs) && inputs.length > 0) {
				var enumerate = mediaDevices.enumerateDevices.bind(mediaDevices);
				mediaDevices.enumerateDevices = async function () {
					var browserDevices = await enumerate().catch(function () { return []; });
					return browserDevices.filter(function (device) { return device.kind !== "audioinput"; })
						.concat(inputs.map(function (input) {
							return Object.assign({}, input, { toJSON: function () { return Object.assign({}, input); } });
						}));
				};
			}
		} catch (_) {
			// Older hosts keep the browser's device enumeration.
		}
	}

	// The HUD bar is a desktop row: a 120px source selector plus record, mic,
	// countdown, home and hide controls. At phone widths it is wider than the
	// viewport and is right-aligned, so the record button starts off-screen
	// (measured: 449px bar at x=-38 on a 411px viewport). Android records the
	// display and exposes one synthetic source, so the selector is not a choice
	// here. Cap the bar and let it scroll horizontally; the record control is
	// first, so it stays on screen. Injected from the host adapter to keep
	// upstream `src/` untouched. Scope to the HUD document so this wins over
	// the desktop CSS module even when that stylesheet is inserted later.
	var HUD_STYLE_ID = "recordly-android-hud";
	if (typeof document !== "undefined" && !document.getElementById(HUD_STYLE_ID)) {
		var hudStyle = document.createElement("style");
		hudStyle.id = HUD_STYLE_ID;
		hudStyle.textContent = [
			"@media (max-width: 520px) {",
			"  html.hud-overlay-window [data-hud-surface] {",
			"    max-width: calc(100vw - 16px);",
			"    gap: 6px;",
			"    padding: 6px 8px;",
			"    overflow-x: auto;",
			"    overflow-y: hidden;",
			"    scrollbar-width: none;",
			"    touch-action: pan-x;",
			"  }",
			"  html.hud-overlay-window [data-hud-surface]::-webkit-scrollbar { display: none; }",
			"}",
		].join("\n");
		(document.head || document.documentElement).appendChild(hudStyle);
	}

	window.__recordlyNative = {
		invoke: function (id, method, argsJson) {
			host.invoke(String(id), String(method), String(argsJson));
		},
		getSync: function (method, argsJson) {
			var raw = host.getSync(String(method), String(argsJson));
			return raw === undefined || raw === null ? null : String(raw);
		},
		subscribe: function (channel) {
			host.subscribe(String(channel));
		},
	};
})();
