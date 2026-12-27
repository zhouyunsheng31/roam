// Standalone Roam desktop entry (instant-start/CONTRACT.md v1.1 §3).
//
// Mounts the exact existing Launcher component from ../../../launcher-ui/src (same component, same assets,
// same CSS, same gestures) with a host adapter that works while Pi is still starting:
//  - synchronous boot from Android/Pi handoff or localStorage -> real desktop paints on the first frame,
//    including custom wallpapers (never a fake desktop, never a loading animation);
//  - every commit is persisted synchronously, mirrored to localStorage and sent to Android via chunked
//    saveStart/saveChunk/saveCommit snapshots;
//  - app/Dock taps become requestOpen messages and immediately show the light, themeColor-tinted handoff
//    panel (same event loop, no chat controls);
//  - explicit avatar picks notify setIcon after a successful local save; themeColor is passed through
//    untouched; current page is restored before first paint and persisted on every page change;
//  - html[data-roam-instant-idle] + window.__roamInstantIsIdle() track sheet/drag/swipe/panel activity.

import { flushSync } from "react-dom";
import { createRoot } from "react-dom/client";
import { Launcher, MAX_PAGES } from "../../../launcher-ui/src/index.tsx";
import { createDefaultState } from "../../../launcher-ui/src/layout.ts";
import type { AiStatus, AvatarId, LauncherHost, LauncherState } from "../../../launcher-ui/src/types.ts";
import {
	CODING_APP_ID,
	HOME_APP_ID,
	LEGACY_DESKTOP_APP_ID,
	resolveLauncherApps,
	type ObservedApp,
} from "./apps.tsx";
import {
	getLastReply,
	getOutbox,
	installNativeReceiver,
	notifyCancelOpen,
	notifyCopyDiagnostic,
	notifyOpenRequest,
	notifyPageChanged,
	notifyReady,
	notifyRetryPi,
	notifySetIcon,
	redactWallpaper,
	sendBridge,
	sendSnapshot,
} from "./bridge.ts";
import {
	cancelActiveHandoff,
	hideHandoff,
	initHandoff,
	isHandoffVisible,
	setActionTaken,
	setStatus as setHandoffStatus,
	showHandoff,
} from "./handoff.ts";
import { desktopFingerprint } from "./fingerprint.ts";
import {
	appendPendingOpen,
	chooseInitialDesktop,
	clearPendingOpens,
	DEFAULT_STATUS,
	parseInstantStatus,
	readBootPayload,
	readPendingOpens,
	readSavedDesktop,
	toSavedDesktop,
	writeSavedDesktop,
	writeSavedDesktopJson,
	type BootPayload,
	type InstantStatus,
	type PendingOpenRequest,
	type SavedDesktop,
} from "./state.ts";
import { applyThemeColorToRoot, type ThemeColor } from "./theme-colors.ts";

const INSTANT_VERSION = 1;

function stageMark(name: string): void {
	try {
		performance.mark(`roam:${name}`);
	} catch {
		// ignore
	}
}

stageMark("main-start");

type PublicDesktopState = {
	readonly version: number;
	readonly theme: LauncherState["theme"];
	readonly avatar: AvatarId;
	readonly themeColor: ThemeColor;
	readonly wallpaper: ReturnType<typeof redactWallpaper>;
	readonly pages: LauncherState["pages"];
	readonly apps: readonly ObservedApp[];
	readonly aiStatus: AiStatus;
};

type RoamDesktopApi = {
	getState: () => PublicDesktopState | null;
	handleBack?: () => boolean;
};

type RoamInstantApi = {
	readonly version: number;
	readonly mode: "standalone";
	getState: () => (PublicDesktopState & { page: number; pending: boolean }) | null;
	getSnapshot: () => SavedDesktop | null;
	getPendingOpens: () => PendingOpenRequest[];
	clearPendingOpens: () => void;
	requestOpenApp: (appId: string, source?: "icon" | "dock") => PendingOpenRequest | null;
	requestOpenProgramming: () => PendingOpenRequest | null;
	getOutbox: typeof getOutbox;
	getLastReply: typeof getLastReply;
	markSynced: (version?: number) => SavedDesktop | null;
	fingerprint: (state?: Pick<LauncherState, "avatar" | "wallpaper" | "pages">) => string;
	isIdle: () => boolean;
	getStatus: () => InstantStatus;
};

declare global {
	interface Window {
		RoamDesktop?: RoamDesktopApi;
		RoamHome?: { handleBack?: () => boolean };
		RoamIcon?: { setIcon?: (name: string) => void };
		RoamInstant?: RoamInstantApi;
		__roamInstantInteractiveAt?: number;
		__roamInstantSnapshot?: SavedDesktop | null;
		__roamInstantIsIdle?: () => boolean;
	}
}

// ------------------------------ synchronous boot ------------------------------

const bootPayload: BootPayload | null = readBootPayload();
const savedDesktop = readSavedDesktop();

/**
 * Same-origin wallpaperUrl read failed (Android local intercept missing/unavailable/corrupt). Never render or
 * persist a default fallback over the person's original wallpaper: abort before Launcher mounts / before any
 * localStorage or bridge write, show a minimal retry screen, and let Android's instantReady timeout fall back
 * to the legacy flow. The original Android/Pi state remains untouched.
 */
function renderWallpaperFailure(): void {
	try {
		const el = document.documentElement;
		el.dataset.roamInstantIdle = "false";
		el.dataset.roamWallpaperError = "1";
		const root = document.getElementById("root");
		if (root === null) return;
		root.textContent = "";
		const box = document.createElement("div");
		box.setAttribute("data-roam-instant-wallpaper-failed", "");
		box.style.cssText =
			"position:fixed;inset:0;display:flex;flex-direction:column;align-items:center;justify-content:center;gap:12px;padding:24px;background:#0b0f16;color:#f2f4f6;font-family:system-ui,-apple-system,sans-serif;text-align:center";
		const title = document.createElement("div");
		title.textContent = "壁纸加载失败";
		title.style.cssText = "font-size:18px;font-weight:700";
		const sub = document.createElement("div");
		sub.textContent = "未改动原壁纸，请重试";
		sub.style.cssText = "font-size:13px;color:#9aa1ad";
		const retry = document.createElement("button");
		retry.type = "button";
		retry.textContent = "重试";
		retry.setAttribute("data-roam-instant-wallpaper-retry", "");
		retry.style.cssText = "height:40px;padding:0 18px;border:0;border-radius:999px;background:#dcecf7;color:#123a2c;font-weight:700;font-size:14px";
		retry.addEventListener("click", () => {
			try {
				location.reload();
			} catch {
				// ignore
			}
		});
		box.append(title, sub, retry);
		root.appendChild(box);
	} catch {
		// ignore
	}
}

const wallpaperFetchFailed = bootPayload !== null && bootPayload.wallpaperFetchFailed;
if (wallpaperFetchFailed) {
	renderWallpaperFailure();
} else {
function observedForBoot(boot: BootPayload | null, saved: SavedDesktop | null): ObservedApp[] {
	if (saved !== null && saved.pending) {
		return boot !== null && boot.apps.length > 0 ? boot.apps : saved.apps;
	}
	if (boot !== null) return boot.apps;
	if (saved !== null) return saved.apps;
	return [];
}
const observedCandidate = observedForBoot(bootPayload, savedDesktop);
const apps = resolveLauncherApps(observedCandidate);
const appIds = apps.map((app) => app.id);
const initial = chooseInitialDesktop(appIds, { boot: bootPayload, saved: savedDesktop });
const initialState: LauncherState = initial.state ?? createDefaultState(appIds);

let observedApps: ObservedApp[] = [...initial.observedApps];
let baseVersion: number | undefined = initial.version;
let themeColor: ThemeColor = initial.themeColor;
let pending = initial.pending;
let latestState: LauncherState = initialState;
let lastSaveOk = true;
let latestSnapshot: SavedDesktop | null = null;
let currentStatus: InstantStatus = bootPayload?.status ?? initial.status ?? DEFAULT_STATUS;
let currentPage = 0;
// Snapshot persistence / serialization state. Multi-MB custom wallpapers must never be serialized,
// copied to localStorage or sent over the bridge before the first paint (or repeatedly on unrelated edits).
const LARGE_WALLPAPER_CHARS = 100_000;
let cachedWallpaperRef: SavedDesktop["wallpaper"] | null = null;
let cachedWallpaperJson = "";
let initialPersistDone = false;
let initialFlushTimer: number | null = null;
let fullSnapshotSent = false;
let pendingLargeSnapshot: { snapshot: SavedDesktop } | null = null;
let largeFlushTimer: number | null = null;
let pendingLargeBackupTimer: number | null = null;
let pendingAvatarIcon: AvatarId | null = null;
let largeSaveDeferred = false;
let initialLargeBackupPending = false;
const skipInitialBridgeEcho =
	bootPayload !== null &&
	bootPayload.skipEchoSnapshot === true &&
	(initial.source === "boot" || initial.source === "boot+local-pending");
// Android collaboration (gated): boot desktop.lightSnapshots:true lets the bridge snapshot omit the custom
// wallpaper when it is unchanged from what Android already stored (omitWallpaper:true), avoiding repeated
// multi-MB chunk transfers on avatar/layout edits. Legacy Android (no flag) keeps full snapshots.
const lightSnapshots = bootPayload !== null && bootPayload.lightSnapshots === true;
let bridgeWallpaper: LauncherState["wallpaper"] = initial.state?.wallpaper ?? createDefaultState([]).wallpaper;
let bridgeHasWallpaper = bootPayload !== null && bootPayload.rawState !== null && initial.state !== null;

function visiblePageCount(pages: readonly LauncherState["pages"][number][]): number {
	return Math.max(Math.min(pages.length, MAX_PAGES), 2);
}
currentPage = Math.max(0, Math.min(initial.page, visiblePageCount(initialState.pages) - 1));

const aiStatus: AiStatus = { kind: "idle" };

applyThemeColorToRoot(document.documentElement, themeColor);
stageMark("boot-parsed");

// ------------------------------ helpers ------------------------------

function getAppTitle(appId: string): string {
	const found = apps.find((app) => app.id === appId);
	if (found !== undefined) return found.title;
	if (appId === CODING_APP_ID) return "编程";
	if (appId === "pi.home.settings") return "设置";
	return appId;
}

function getAppTileHtml(appId: string): string | null {
	try {
		const nodes = document.querySelectorAll<HTMLElement>("[data-roam-app]");
		for (const node of nodes) {
			if (node.getAttribute("data-roam-app") === appId) {
				const tile = node.querySelector(".rl-tile");
				if (tile !== null) return tile.outerHTML;
			}
		}
	} catch {
		// ignore
	}
	return null;
}

function snapshotNow(savedAt?: number): SavedDesktop {
	return toSavedDesktop(latestState, {
		apps: observedApps,
		version: baseVersion,
		pending,
		themeColor,
		page: currentPage,
		savedAt,
	});
}

function bridgeAvailable(): boolean {
	try {
		return typeof (window as unknown as { __RoamInstantNative?: { postMessage?: unknown } }).__RoamInstantNative?.postMessage === "function";
	} catch {
		return false;
	}
}

/**
 * Serializes a flat SavedDesktop snapshot once, reusing the cached JSON of the (usually huge and
 * unchanged) wallpaper object. The output matches JSON.stringify(toSavedDesktop(...)) byte-for-byte
 * including property order, so the bridge/Android/localStorage receive the same snapshot shape.
 */
function serializeSnapshot(snapshot: SavedDesktop): string {
	let wallpaperJson: string;
	if (snapshot.wallpaper === cachedWallpaperRef && cachedWallpaperJson.length > 0) {
		wallpaperJson = cachedWallpaperJson;
	} else {
		cachedWallpaperRef = snapshot.wallpaper;
		cachedWallpaperJson = JSON.stringify(snapshot.wallpaper);
		wallpaperJson = cachedWallpaperJson;
	}
	let out =
		`{"schema":1,"theme":${JSON.stringify(snapshot.theme)},"avatar":${JSON.stringify(snapshot.avatar)}` +
		`,"themeColor":${JSON.stringify(snapshot.themeColor)},"wallpaper":${wallpaperJson}` +
		`,"pages":${JSON.stringify(snapshot.pages)},"apps":${JSON.stringify(snapshot.apps)}`;
	if (snapshot.version !== undefined && snapshot.version !== null) out += `,"version":${JSON.stringify(snapshot.version)}`;
	out += `,"page":${snapshot.page},"savedAt":${snapshot.savedAt},"pending":${snapshot.pending ? "true" : "false"}}`;
	return out;
}

function sameWallpaper(a: LauncherState["wallpaper"], b: LauncherState["wallpaper"]): boolean {
	if (a === b) return true;
	if (a.kind !== b.kind) return false;
	if (a.kind === "preset" && b.kind === "preset") return a.id === b.id;
	if (a.kind === "custom" && b.kind === "custom") return a.dataUrl.length === b.dataUrl.length && a.dataUrl === b.dataUrl && (a.name ?? "") === (b.name ?? "");
	return a.kind === b.kind;
}

/** Bridge-only snapshot variant for lightSnapshots: same fields minus wallpaper + omitWallpaper:true. */
function serializeLightSnapshot(snapshot: SavedDesktop): string {
	let out =
		`{"schema":1,"theme":${JSON.stringify(snapshot.theme)},"avatar":${JSON.stringify(snapshot.avatar)}` +
		`,"themeColor":${JSON.stringify(snapshot.themeColor)}` +
		`,"pages":${JSON.stringify(snapshot.pages)},"apps":${JSON.stringify(snapshot.apps)}`;
	if (snapshot.version !== undefined && snapshot.version !== null) out += `,"version":${JSON.stringify(snapshot.version)}`;
	out += `,"page":${snapshot.page},"savedAt":${snapshot.savedAt},"pending":${snapshot.pending ? "true" : "false"},"omitWallpaper":true}`;
	return out;
}

function canSendLightSnapshot(snapshot: SavedDesktop, large: boolean): boolean {
	return lightSnapshots && large && bridgeHasWallpaper && sameWallpaper(snapshot.wallpaper, bridgeWallpaper);
}

function hasLargeWallpaper(state: LauncherState): boolean {
	return state.wallpaper.kind === "custom" && state.wallpaper.dataUrl.length >= LARGE_WALLPAPER_CHARS;
}

/**
 * First snapshot after paint. Small snapshots are flushed synchronously right after instantReady. Large
 * custom-wallpaper snapshots are deferred until 750ms after paint and only while the desktop is idle,
 * so multi-MB serialization/localStorage/bridge work never delays the first frame or an immediate tap
 * (Android already has the same state from boot; handoff flushes immediately via markSynced).
 */
function markInitialPersisted(): void {
	try {
		(window as unknown as Record<string, unknown>).__roamInstantInitialPersisted = true;
	} catch {
		// ignore
	}
}

function flushInitialSnapshot(forceSync = false): void {
	if (initialPersistDone) return;
	initialPersistDone = true;
	clearInitialFlushTimer();
	if (pendingLargeSnapshot !== null) {
		// A newer user edit is already queued; let that coalesced flush own persistence.
		markInitialPersisted();
		stageMark("initial-flush-skip");
		return;
	}
	if (fullSnapshotSent) {
		markInitialPersisted();
		stageMark("initial-flush-skip");
		return;
	}
	const snapshot = latestSnapshot ?? snapshotNow();
	const fullJson = serializeSnapshot(snapshot);
	const large = hasLargeWallpaper(latestState);
	latestSnapshot = snapshot;
	fullSnapshotSent = true;
	if (!skipInitialBridgeEcho) {
		if (canSendLightSnapshot(snapshot, large)) {
			// Android already has the custom wallpaper: send only the light snapshot (tiny, sync).
			sendSnapshot(snapshot, serializeLightSnapshot(snapshot));
		} else {
			const bridgeJson = large ? fullJson : fullJson;
			if (!large) bridgeWallpaper = snapshot.wallpaper;
			if (!bridgeHasWallpaper) {
				bridgeWallpaper = snapshot.wallpaper;
				bridgeHasWallpaper = true;
			}
			sendSnapshot(snapshot, bridgeJson);
		}
	} else {
		bridgeWallpaper = snapshot.wallpaper;
		bridgeHasWallpaper = true;
	}
	const finishLocalBackup = (): void => {
		const okLocal = writeSavedDesktopJson(fullJson);
		lastSaveOk = okLocal || bridgeAvailable() || skipInitialBridgeEcho;
		markInitialPersisted();
		stageMark("initial-flush-done");
	};
	if (large && !forceSync) {
		// Multi-MB localStorage backup (~235ms at 4x) waits until the desktop is idle, never before a tap.
		initialLargeBackupPending = true;
		scheduleLargeLocalBackup(350);
	} else {
		finishLocalBackup();
	}
}

function scheduleInitialFlush(delayMs: number): void {
	if (initialPersistDone) return;
	if (initialFlushTimer !== null) window.clearTimeout(initialFlushTimer);
	initialFlushTimer = window.setTimeout(() => {
		initialFlushTimer = null;
		if (!initialPersistDone && !computeIdle()) {
			scheduleInitialFlush(400);
			return;
		}
		flushInitialSnapshot();
	}, delayMs);
}

function clearInitialFlushTimer(): void {
	if (initialFlushTimer !== null) {
		window.clearTimeout(initialFlushTimer);
		initialFlushTimer = null;
	}
}

function sendAvatarIconIfPending(ok: boolean): void {
	const wanted = pendingAvatarIcon;
	pendingAvatarIcon = null;
	if (ok && wanted !== null && latestState.avatar === wanted) notifySetIcon(wanted);
}

function flushPendingLargeSnapshot(forceSync = false): void {
	if (largeFlushTimer !== null) {
		window.clearTimeout(largeFlushTimer);
		largeFlushTimer = null;
	}
	const pending = pendingLargeSnapshot;
	if (pending === null) return;
	pendingLargeSnapshot = null;
	const snapshot = pending.snapshot;
	latestSnapshot = snapshot;
	fullSnapshotSent = true;
	const large = hasLargeWallpaper(latestState);
	const light = canSendLightSnapshot(snapshot, large);
	let fullJson: string | null = null;
	if (light) {
		// Bridge gets a tiny omitWallpaper snapshot; Android already stored the unchanged wallpaper.
		sendSnapshot(snapshot, serializeLightSnapshot(snapshot));
		lastSaveOk = true;
		markInitialPersisted();
		sendAvatarIconIfPending(true);
		if (forceSync) {
			fullJson = serializeSnapshot(snapshot);
			writeSavedDesktopJson(fullJson);
			stageMark("large-flush-done");
		} else {
			scheduleLargeLocalBackup(300);
		}
		return;
	}
	if (!bridgeHasWallpaper) bridgeWallpaper = snapshot.wallpaper;
	if (!light) {
		bridgeWallpaper = snapshot.wallpaper;
		bridgeHasWallpaper = true;
	}
	fullJson = serializeSnapshot(snapshot);
	sendSnapshot(snapshot, fullJson);
	const ok = bridgeAvailable();
	lastSaveOk = ok;
	markInitialPersisted();
	sendAvatarIconIfPending(ok);
	if (forceSync) {
		writeSavedDesktopJson(fullJson);
		stageMark("large-flush-done");
	} else {
		scheduleLargeLocalBackup(300);
	}
}

function scheduleLargeSnapshotFlush(): void {
	if (largeFlushTimer !== null) return;
	largeFlushTimer = window.setTimeout(() => {
		largeFlushTimer = null;
		flushPendingLargeSnapshot();
	}, 40);
}

function scheduleLargeLocalBackup(delayMs = 300): void {
	if (pendingLargeBackupTimer !== null) window.clearTimeout(pendingLargeBackupTimer);
	pendingLargeBackupTimer = window.setTimeout(() => {
		pendingLargeBackupTimer = null;
		if (!computeIdle()) {
			scheduleLargeLocalBackup(250);
			return;
		}
		if (!initialPersistDone || latestSnapshot === null) return;
		writeSavedDesktopJson(serializeSnapshot(latestSnapshot));
		if (initialLargeBackupPending) {
			initialLargeBackupPending = false;
			markInitialPersisted();
			stageMark("initial-flush-done");
		}
		stageMark("large-backup-done");
	}, delayMs);
}

function flushAllDeferredPersistence(): void {
	if (!initialPersistDone) flushInitialSnapshot(true);
	if (pendingLargeSnapshot !== null) flushPendingLargeSnapshot(true);
	if (pendingLargeBackupTimer !== null) {
		window.clearTimeout(pendingLargeBackupTimer);
		pendingLargeBackupTimer = null;
		if (latestSnapshot !== null) writeSavedDesktopJson(serializeSnapshot(latestSnapshot));
	}
	if (initialLargeBackupPending) {
		initialLargeBackupPending = false;
		markInitialPersisted();
	}
}

/** Persists + announces one local save (serialized exactly once). Large custom wallpapers are coalesced
 *  and flushed just after the interaction task so multi-MB localStorage/bridge work never blocks a drag,
 *  swipe or tap; small snapshots remain fully synchronous. */
function persistAndSendSnapshot(
	nextState: LauncherState,
	nextPending: boolean,
	forceSync = false,
): { ok: boolean; snapshot: SavedDesktop } {
	const snapshot = toSavedDesktop(nextState, {
		apps: observedApps,
		version: baseVersion,
		pending: nextPending,
		themeColor,
		page: currentPage,
		savedAt: Date.now(),
	});
	latestSnapshot = snapshot;
	initialPersistDone = true;
	clearInitialFlushTimer();
	if (hasLargeWallpaper(nextState) && !forceSync) {
		// Coalesce rapid commits into the latest snapshot; wallpaper JSON is cached and the multi-MB
		// bridge/localStorage work is deferred to a yielding pump + idle backup.
		pendingLargeSnapshot = { snapshot };
		largeSaveDeferred = true;
		lastSaveOk = true;
		scheduleLargeSnapshotFlush();
		return { ok: true, snapshot };
	}
	largeSaveDeferred = false;
	if (pendingLargeSnapshot !== null) {
		pendingLargeSnapshot = null;
		if (largeFlushTimer !== null) {
			window.clearTimeout(largeFlushTimer);
			largeFlushTimer = null;
		}
	}
	const json = serializeSnapshot(snapshot);
	const large = hasLargeWallpaper(nextState);
	const light = canSendLightSnapshot(snapshot, large);
	const okLocal = writeSavedDesktopJson(json);
	const ok = okLocal || bridgeAvailable();
	if (!light && large) {
		bridgeWallpaper = snapshot.wallpaper;
		bridgeHasWallpaper = true;
	} else if (!light && !large) {
		bridgeWallpaper = snapshot.wallpaper;
		bridgeHasWallpaper = true;
	}
	if (ok) {
		fullSnapshotSent = true;
		sendSnapshot(snapshot, light ? serializeLightSnapshot(snapshot) : json);
		markInitialPersisted();
	}
	return { ok, snapshot };
}

function currentPublicState(): PublicDesktopState {
	return {
		version: baseVersion ?? 0,
		theme: latestState.theme,
		avatar: latestState.avatar,
		themeColor,
		wallpaper: redactWallpaper(latestState.wallpaper),
		pages: latestState.pages,
		apps: observedApps,
		aiStatus,
	};
}

function publishState(): void {
	const pub = currentPublicState();
	if (window.RoamDesktop === undefined) window.RoamDesktop = { getState: () => currentPublicState(), handleBack };
	const el = document.documentElement;
	el.dataset.roamDesktop = "ready";
	el.dataset.roamVersion = String(pub.version);
	el.dataset.roamTheme = pub.theme;
	el.dataset.roamAvatar = pub.avatar;
	el.dataset.roamThemeColor = themeColor;
	el.dataset.roamWallpaper = latestState.wallpaper.kind === "preset" ? latestState.wallpaper.id : "custom";
	el.dataset.roamAiStatus = pub.aiStatus.kind;
	try {
		window.dispatchEvent(new CustomEvent("roam:desktop-state", { detail: pub }));
	} catch {
		// ignore
	}
}

// ------------------------------ idle marker ------------------------------

let gesturePointerId: number | null = null;
let gestureMoved = false;
let gestureDownX = 0;
let gestureDownY = 0;
let cooldownUntil = 0;
let cooldownTimer: number | null = null;
let idleFlag = true;

function computeIdle(): boolean {
	const root = document.querySelector<HTMLElement>("[data-roam-launcher]");
	const sheetOpen =
		(root !== null && root.getAttribute("data-roam-sheet") === "appearance") ||
		document.querySelector(".rl-sheet-layer") !== null;
	const dragging = root !== null && root.hasAttribute("data-roam-dragging");
	const panelOpen = isHandoffVisible();
	const cooling = performance.now() < cooldownUntil;
	const active = gesturePointerId !== null;
	return !(sheetOpen || dragging || panelOpen || cooling || active);
}

function syncIdle(): boolean {
	const next = computeIdle();
	idleFlag = next;
	try {
		document.documentElement.dataset.roamInstantIdle = next ? "true" : "false";
	} catch {
		// ignore
	}
	return next;
}

function updateIdle(): void {
	syncIdle();
}

function handleBack(): boolean {
	if (cancelActiveHandoff()) return true;
	try {
		const sheet = document.querySelector('.rl-sheet-layer, [data-roam-appearance], [data-roam-launcher][data-roam-sheet="appearance"]');
		if (sheet !== null) {
			window.dispatchEvent(new KeyboardEvent("keydown", { key: "Escape", bubbles: true }));
			return true;
		}
	} catch {
		// ignore
	}
	return false;
}

// ------------------------------ requests / handoff ------------------------------

let resumeRequest: PendingOpenRequest | null = null;

function requestOpen(input: { readonly appId: string; readonly source: "icon" | "dock" }): PendingOpenRequest | null {
	const appId = typeof input.appId === "string" ? input.appId.trim() : "";
	if (appId.length === 0 || appId === HOME_APP_ID || appId === LEGACY_DESKTOP_APP_ID) return null;
	const request = appendPendingOpen({
		kind: input.source === "dock" ? "programming" : "app",
		appId,
		source: input.source,
	});
	// Immediate real response in the same event loop: the light handoff panel exists before this returns.
	showHandoff(request);
	notifyOpenRequest(request);
	updateIdle();
	return request;
}

function markSynced(version?: number): SavedDesktop | null {
	if (typeof version === "number" && Number.isFinite(version)) baseVersion = Math.max(0, Math.trunc(version));
	pending = false;
	const { ok, snapshot } = persistAndSendSnapshot(latestState, false, true);
	lastSaveOk = ok;
	publishState();
	updateIdle();
	return snapshot;
}

const handoffDeps = {
	getAppTitle,
	getAppTileHtml,
	getThemeColor: () => themeColor,
	onCancel: (seq?: number) => {
		clearPendingOpens();
		notifyCancelOpen(seq);
		resumeRequest = null;
		updateIdle();
	},
	onRetry: () => {
		notifyRetryPi();
	},
	onCopy: () => {
		notifyCopyDiagnostic();
	},
	onVisibilityChange: () => {
		updateIdle();
	},
};

// ------------------------------ native -> page events ------------------------------

function handleNativeEvent(message: Record<string, unknown>): void {
	const event = message.event;
	if (event === "status") {
		const next = parseInstantStatus(message.status);
		if (next !== null) {
			currentStatus = next;
			setHandoffStatus(next);
		}
		return;
	}
	if (event === "failed") {
		currentStatus = {
			...currentStatus,
			failed: true,
			message: currentStatus.message.length > 0 ? currentStatus.message : "Roam 暂时没能启动",
		};
		setActionTaken(false);
		setHandoffStatus(currentStatus);
		return;
	}
	if (event === "retrying") {
		currentStatus = { ...currentStatus, phase: "BOOTING", failed: false, extractPercent: 0, message: "正在重新启动 Roam…" };
		setActionTaken(false);
		setHandoffStatus(currentStatus);
		return;
	}
	if (event === "actionTaken") {
		setActionTaken(true);
		return;
	}
	if (event === "handoff") {
		if (message.ok === false) return;
		const version =
			typeof message.version === "number" && Number.isFinite(message.version)
				? Math.max(0, Math.trunc(message.version))
				: undefined;
		resumeRequest = null;
		clearPendingOpens();
		hideHandoff();
		currentStatus = { ...currentStatus, piReady: true, failed: false, message: "" };
		setHandoffStatus(currentStatus);
		markSynced(version);
		return;
	}
}

// ------------------------------ page changes ------------------------------

function handlePageAttributeChange(): void {
	const root = document.querySelector<HTMLElement>("[data-roam-launcher]");
	if (root === null) return;
	const raw = root.getAttribute("data-roam-current-page");
	if (raw === null) return;
	const next = Number(raw);
	if (!Number.isFinite(next) || next < 0) return;
	const normalized = Math.trunc(next);
	if (normalized === currentPage) return;
	currentPage = normalized;
	const base = latestSnapshot ?? snapshotNow();
	const updated: SavedDesktop = { ...base, page: currentPage, savedAt: Date.now() };
	latestSnapshot = updated;
	if (pendingLargeSnapshot !== null) {
		pendingLargeSnapshot = { snapshot: updated };
		if (initialPersistDone) scheduleLargeSnapshotFlush();
	} else if (hasLargeWallpaper(latestState)) {
		// Large custom wallpaper: persist the page into the localStorage backup off the interaction path;
		// Android already receives the small pageChanged message and reads the DOM for handoff.
		if (initialPersistDone) scheduleLargeLocalBackup(300);
	} else if (initialPersistDone) {
		writeSavedDesktopJson(serializeSnapshot(updated));
	}
	notifyPageChanged(currentPage);
	publishState();
}

// ------------------------------ host ------------------------------

const host: LauncherHost = {
	apps,
	store: {
		load: () => initialState,
		save: (next: LauncherState) => {
			latestState = next;
			pending = true;
			const { ok } = persistAndSendSnapshot(next, true);
			lastSaveOk = ok;
			if (!ok) throw new Error("桌面状态保存失败");
			publishState();
		},
	},
	openApp: (appId: string) => {
		void requestOpen({ appId, source: "icon" });
	},
	openProgramming: () => {
		void requestOpen({ appId: CODING_APP_ID, source: "dock" });
	},
	onAvatarChange: (avatar: AvatarId) => {
		if (!lastSaveOk || latestState.avatar !== avatar) return;
		if (largeSaveDeferred && pendingLargeSnapshot !== null) {
			// setIcon is sent after the coalesced large snapshot is persisted (success path only).
			pendingAvatarIcon = avatar;
			return;
		}
		notifySetIcon(avatar);
	},
	onStateChange: (next: LauncherState) => {
		latestState = next;
		publishState();
	},
	aiStatus,
};

// ------------------------------ mount ------------------------------

const rootEl = document.getElementById("root");
if (rootEl === null) throw new Error("missing #root");
const root = createRoot(rootEl);

// flushSync commits the React tree (and the Launcher's useLayoutEffect stylesheet injection) synchronously
// while the parser-blocking inline script runs, before the browser's first paint.
stageMark("mount-start");
flushSync(() => {
	root.render(<Launcher host={host} />);
});
stageMark("mounted");

// Restore the saved current page before the first paint. The Launcher has no initial-page prop, so we
// synthesize a keyboard-style dot activation (detail 0) inside flushSync while transitions are disabled.
let noAnimStyle: HTMLStyleElement | null = null;
if (currentPage > 0) {
	const launcherRoot = document.querySelector<HTMLElement>("[data-roam-launcher]");
	if (launcherRoot !== null) {
		noAnimStyle = document.createElement("style");
		noAnimStyle.textContent = ".rl-page.is-animating{transition:none !important;}";
		document.head.appendChild(noAnimStyle);
		const dot = launcherRoot.querySelector<HTMLElement>(`.rl-dot:nth-child(${currentPage + 1})`);
		if (dot !== null) {
			try {
				flushSync(() => {
					dot.dispatchEvent(new MouseEvent("click", { bubbles: true, cancelable: true, detail: 0 }));
				});
			} catch {
				// If synthetic activation fails the desktop stays on page 0; state still valid.
			}
		}
	}
}
{
	const launcherRoot = document.querySelector<HTMLElement>("[data-roam-launcher]");
	const attr = launcherRoot?.getAttribute("data-roam-current-page");
	const actual = attr === null || attr === undefined ? 0 : Number(attr);
	currentPage = Number.isFinite(actual) ? Math.max(0, Math.trunc(actual)) : 0;
}

// Build the in-memory snapshot only (no JSON.stringify/localStorage/bridge before first paint).
latestSnapshot = snapshotNow(Date.now());
stageMark("boot-snapshot-ready");

// ------------------------------ APIs / bridge / overlay ------------------------------

initHandoff(currentStatus, handoffDeps);
installNativeReceiver(handleNativeEvent);

window.RoamHome = { handleBack };
window.RoamDesktop = {
	getState: () => currentPublicState(),
	handleBack,
};
window.__roamInstantIsIdle = () => syncIdle();
if (window.RoamIcon === undefined) {
	window.RoamIcon = {
		setIcon: (name: string) => {
			if (name === "roam" || name === "orange" || name === "blue") notifySetIcon(name);
		},
	};
}
window.RoamInstant = {
	version: INSTANT_VERSION,
	mode: "standalone",
	getState: () => ({ ...currentPublicState(), page: currentPage, pending }),
	getSnapshot: () => latestSnapshot,
	getPendingOpens: readPendingOpens,
	clearPendingOpens: () => {
		clearPendingOpens();
		publishState();
	},
	requestOpenApp: (appId: string, source: "icon" | "dock" = "icon") => requestOpen({ appId, source }),
	requestOpenProgramming: () => requestOpen({ appId: CODING_APP_ID, source: "dock" }),
	getOutbox,
	getLastReply,
	markSynced: (version?: number) => markSynced(version),
	fingerprint: (state?: Pick<LauncherState, "avatar" | "wallpaper" | "pages">) => desktopFingerprint(state ?? latestState),
	isIdle: () => syncIdle(),
	getStatus: () => currentStatus,
};
publishState();
updateIdle();

// ------------------------------ observers ------------------------------

{
	const launcherRoot = document.querySelector<HTMLElement>("[data-roam-launcher]");
	if (launcherRoot !== null) {
		const observer = new MutationObserver((mutations) => {
			let pageChanged = false;
			for (const mutation of mutations) {
				if (mutation.attributeName === "data-roam-current-page") pageChanged = true;
			}
			if (pageChanged) handlePageAttributeChange();
			updateIdle();
		});
		observer.observe(launcherRoot, {
			attributes: true,
			attributeFilter: ["data-roam-sheet", "data-roam-dragging", "data-roam-current-page"],
		});
	}
}

window.addEventListener(
	"pointerdown",
	(event) => {
		const target = event.target as Element | null;
		if (target === null || target.closest(".rl-stage") === null) return;
		gesturePointerId = event.pointerId;
		gestureMoved = false;
		gestureDownX = event.clientX;
		gestureDownY = event.clientY;
		updateIdle();
	},
	true,
);
window.addEventListener(
	"pointermove",
	(event) => {
		if (gesturePointerId === null || event.pointerId !== gesturePointerId) return;
		if (!gestureMoved && Math.hypot(event.clientX - gestureDownX, event.clientY - gestureDownY) > 8) {
			gestureMoved = true;
			updateIdle();
		}
	},
	true,
);
function endGesture(event: PointerEvent): void {
	if (gesturePointerId === null) return;
	if (event.pointerId !== undefined && event.pointerId !== gesturePointerId) return;
	gesturePointerId = null;
	if (gestureMoved) {
		cooldownUntil = performance.now() + 340;
		if (cooldownTimer !== null) window.clearTimeout(cooldownTimer);
		cooldownTimer = window.setTimeout(() => {
			cooldownTimer = null;
			updateIdle();
		}, 350);
	}
	gestureMoved = false;
	// React pointer handlers (app open -> panel, drag commit, page switch) run after capture listeners;
	// recompute once they and the DOM attribute mutations have settled.
	window.setTimeout(updateIdle, 0);
}
window.addEventListener("pointerup", endGesture, true);
window.addEventListener("pointercancel", endGesture, true);

// Startup with an unfinished pending open (CONTRACT.md §3.4): show its panel on the first frame and
// resend requestOpen after instantReady.
{
	const queued = readPendingOpens();
	if (queued.length > 0) {
		const latest = queued[queued.length - 1];
		resumeRequest = latest;
		showHandoff(latest);
		updateIdle();
	}
}

stageMark("setup-done");

// ------------------------------ first-paint announcement ------------------------------

function announcePainted(): void {
	stageMark("announce-start");
	const at = performance.now();
	window.__roamInstantInteractiveAt = at;
	window.__roamInstantSnapshot = latestSnapshot ?? snapshotNow();
	try {
		performance.mark("roam:desktop-painted");
		window.dispatchEvent(new CustomEvent("roam:instant-painted", { detail: { at } }));
	} catch {
		// ignore
	}
	notifyReady({
		source: initial.source,
		pending,
		appIds: apps.map((app) => app.id),
		wallpaperKind: latestState.wallpaper.kind === "preset" ? latestState.wallpaper.id : "custom",
		hasCustomWallpaper: latestState.wallpaper.kind === "custom",
	});
	stageMark("ready-sent");
	// The preload <img> only served the first frame; free its DOM node now that Launcher painted its own.
	try {
		const preloadImg = (window as unknown as { __roamInstantPreloadImg?: HTMLImageElement }).__roamInstantPreloadImg;
		if (preloadImg !== undefined && preloadImg.parentNode !== null) preloadImg.parentNode.removeChild(preloadImg);
		(window as unknown as { __roamInstantPreloadImg?: HTMLImageElement | null }).__roamInstantPreloadImg = null;
	} catch {
		// ignore
	}
	if (resumeRequest !== null) {
		notifyOpenRequest(resumeRequest);
		resumeRequest = null;
	}
	if (hasLargeWallpaper(latestState)) {
		// Multi-MB custom wallpaper: first snapshot waits until after paint + idle, never in front of a tap.
		scheduleInitialFlush(750);
	} else {
		flushInitialSnapshot();
	}
	stageMark("snapshot-sent");
	updateIdle();
}

// If the page is hidden/closed before the deferred large snapshot flush, persist it synchronously
// (localStorage backup) so no local edit is lost.
window.addEventListener("pagehide", () => {
	flushAllDeferredPersistence();
});
document.addEventListener("visibilitychange", () => {
	if (document.visibilityState === "hidden") flushAllDeferredPersistence();
});

// Two animation frames: the first lets pending style/layout run, the second fires after the frame that
// actually painted the desktop. Timing tests still verify a real tap before declaring success.
requestAnimationFrame(() => {
	requestAnimationFrame(() => {
		if (noAnimStyle !== null) {
			noAnimStyle.remove();
			noAnimStyle = null;
		}
		announcePainted();
	});
});
}
