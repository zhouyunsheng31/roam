// Local persistence + boot hydration for the standalone Roam desktop (instant-start/CONTRACT.md v1.1).
//
// Everything here is synchronous so the real Launcher paints the persisted desktop on its very first
// frame. The snapshot shape is flat and matches Pi Home's HomeState fields (theme/avatar/themeColor/
// wallpaper/pages) plus the real registry snapshot (`apps`), the current page (`page`), version, savedAt
// and pending, so a takeover by real Pi Home can ingest it without translation.

import type { LauncherState } from "../../../launcher-ui/src/types.ts";
import { needsStateMigration, sanitizeState } from "../../../launcher-ui/src/layout.ts";
import { normalizeObservedApps, type ObservedApp } from "./apps.tsx";
import { DEFAULT_THEME_COLOR, normalizeThemeColor, type ThemeColor } from "./theme-colors.ts";

/** localStorage key holding the latest desktop snapshot (state + metadata). */
export const SNAPSHOT_KEY = "roam.instant.desktop.v1";
/** localStorage key holding queued open-app requests made while Pi was not ready. */
export const PENDING_OPEN_KEY = "roam.instant.pending-open.v1";

export type InstantStatus = {
	readonly phase: string;
	readonly piReady: boolean;
	readonly failed: boolean;
	readonly extractPercent: number;
	readonly message: string;
};

export type SavedDesktop = {
	readonly schema: 1;
	readonly theme: LauncherState["theme"];
	readonly avatar: LauncherState["avatar"];
	readonly themeColor: ThemeColor;
	readonly wallpaper: LauncherState["wallpaper"];
	readonly pages: LauncherState["pages"];
	/** Real Pi registry snapshot last observed, if any (empty = never observed). */
	readonly apps: readonly ObservedApp[];
	/** Pi HomeState version this snapshot is based on, when known. */
	readonly version?: number;
	/** Current launcher page (0-based). */
	readonly page: number;
	/** Wall time (ms) of the last local write. */
	readonly savedAt: number;
	/** True when local edits have not yet been acknowledged/synced by real Pi Home. */
	readonly pending: boolean;
};

export type PendingOpenRequest = {
	readonly seq: number;
	/** "app" for an app icon request; "programming" for a Dock / Coding entry request. */
	readonly kind: "app" | "programming";
	/** App id to open; for Dock requests this is pi.coding.app. */
	readonly appId: string;
	/** Where the request came from (icon vs Dock), matching Pi Home's own entry behavior. */
	readonly source: "icon" | "dock";
	readonly at: number;
};

export type BootPayload = {
	readonly rawState: unknown | null;
	readonly apps: ObservedApp[];
	readonly version: number | null;
	readonly savedAt: number | null;
	readonly pending: boolean | null;
	readonly page: number | null;
	readonly themeColor: ThemeColor | null;
	readonly status: InstantStatus | null;
	/** True when Android explicitly injected `desktop: null` (fresh install default desktop). */
	readonly desktopNull: boolean;
	/** Android collaboration flag: `desktop.echoSnapshot:false` skips echoing the unchanged boot snapshot back. */
	readonly skipEchoSnapshot: boolean;
	/** Android collaboration flag: `desktop.lightSnapshots:true` accepts omitWallpaper snapshots for unchanged custom wallpapers. */
	readonly lightSnapshots: boolean;
	/** True when the boot declared a custom wallpaperUrl whose local fetch failed/invalid (must never overwrite original with default). */
	readonly wallpaperFetchFailed: boolean;
	readonly raw: unknown;
};

export type InitialDesktop = {
	/** Sanitized state for the Launcher's first render; null = Launcher creates its default state. */
	readonly state: LauncherState | null;
	readonly observedApps: ObservedApp[];
	readonly version?: number;
	readonly themeColor: ThemeColor;
	readonly page: number;
	readonly status: InstantStatus;
	readonly pending: boolean;
	readonly source: "boot" | "boot+local-pending" | "saved" | "default";
	readonly migrate: boolean;
};

type AnyRecord = Record<string, unknown>;

function isRecord(value: unknown): value is AnyRecord {
	return typeof value === "object" && value !== null && !Array.isArray(value);
}

function parseMaybeJson(value: unknown): unknown {
	if (typeof value === "string") {
		try {
			return JSON.parse(value);
		} catch {
			return null;
		}
	}
	return value;
}

export function readStorageJson(key: string): unknown {
	try {
		const raw = globalThis.localStorage?.getItem(key);
		return raw ? parseMaybeJson(raw) : null;
	} catch {
		return null;
	}
}

export function writeStorageJson(key: string, value: unknown): boolean {
	try {
		globalThis.localStorage?.setItem(key, JSON.stringify(value));
		return true;
	} catch {
		return false;
	}
}

function looksLikeLauncherState(value: unknown): value is AnyRecord {
	return (
		isRecord(value) &&
		typeof value.avatar === "string" &&
		typeof value.wallpaper === "object" &&
		value.wallpaper !== null &&
		Array.isArray(value.pages)
	);
}

function intOrNull(value: unknown): number | null {
	if (typeof value !== "number" || !Number.isFinite(value)) return null;
	return Math.max(0, Math.trunc(value));
}

function boolOrNull(value: unknown): boolean | null {
	return typeof value === "boolean" ? value : null;
}

export const DEFAULT_STATUS: InstantStatus = {
	phase: "BOOTING",
	piReady: false,
	failed: false,
	extractPercent: 0,
	message: "",
};

/** Keeps only neutral, bounded status fields (never logs/paths). */
export function parseInstantStatus(raw: unknown): InstantStatus | null {
	if (!isRecord(raw)) return null;
	const phase = typeof raw.phase === "string" ? raw.phase.slice(0, 32) : "BOOTING";
	const message = typeof raw.message === "string" ? raw.message.trim().slice(0, 80) : "";
	const extractPercentRaw = typeof raw.extractPercent === "number" && Number.isFinite(raw.extractPercent) ? raw.extractPercent : 0;
	const extractPercent = Math.max(0, Math.min(100, extractPercentRaw));
	return {
		phase,
		piReady: raw.piReady === true,
		failed: raw.failed === true,
		extractPercent,
		message,
	};
}

/** Reads an Android-injected boot snapshot (`window.__ROAM_INSTANT_BOOT__`, CONTRACT.md §3.1). */
export function readBootPayload(): BootPayload | null {
	let raw: unknown;
	// Fast boot channel (Android collaboration): inert <template id="roam-instant-boot">JSON</template>
	// parsed with JSON.parse instead of compiling a multi-MB JS object literal. Falls back to the
	// existing window.__ROAM_INSTANT_BOOT__ assignment when the template is absent (old Android).
	try {
		if (typeof document !== "undefined") {
			const tpl = document.getElementById("roam-instant-boot");
			if (tpl !== null) {
				const text = tpl instanceof HTMLTemplateElement ? (tpl.content.textContent ?? "") : (tpl.textContent ?? "");
				if (text.length > 0) raw = parseMaybeJson(text);
			}
		}
		if (raw === undefined || raw === null) {
			const w = globalThis as unknown as Record<string, unknown>;
			raw = parseMaybeJson(w.__ROAM_INSTANT_BOOT__ ?? w.__ROAM_INSTANT_STATE__ ?? null);
		}
	} catch {
		raw = null;
	}
	if (!isRecord(raw)) return null;
	const desktopRaw = raw.desktop;
	const desktopNull = desktopRaw === null;
	const desktop = isRecord(desktopRaw) ? desktopRaw : null;
	// Optional split wallpaper channel: boot JSON may omit the huge custom dataUrl and point to an
	// inert template holding the exact original data URL (avoiding a 3.4MB JSON.parse/JS string).
	if (desktop !== null && isRecord(desktop.state)) {
		const wp = desktop.state.wallpaper;
		if (isRecord(wp) && wp.kind === "custom" && (typeof wp.dataUrl !== "string" || wp.dataUrl.length === 0) && typeof document !== "undefined") {
			const id = typeof desktop.wallpaperElementId === "string" ? desktop.wallpaperElementId : "roam-instant-wallpaper";
			const el = document.getElementById(id);
			if (el !== null) {
				const text = el instanceof HTMLTemplateElement ? (el.content.textContent ?? "") : (el.textContent ?? "");
				if (text.length > 0) {
					desktop.state = { ...desktop.state, wallpaper: { ...wp, dataUrl: text } };
				}
			}
		}
	}
	// Legacy / flat shapes are tolerated defensively; the v1.1 contract shape is { desktop: {...}, status: {...} }.
	const container: AnyRecord | null =
		desktop ??
		(desktopRaw === undefined && isRecord(raw.state) ? raw.state : desktopRaw === undefined && looksLikeLauncherState(raw) ? raw : null);
	let stateCandidate: unknown = null;
	if (container !== null) {
		if (isRecord(container.state) && looksLikeLauncherState(container.state)) stateCandidate = container.state;
		else if (looksLikeLauncherState(container)) stateCandidate = container;
	}
	const appsSource = container?.apps ?? (isRecord(stateCandidate) ? stateCandidate.apps : null) ?? raw.apps ?? null;
	const version = intOrNull(container?.version ?? raw.version ?? (isRecord(stateCandidate) ? stateCandidate.version : null));
	const savedAt = intOrNull(container?.savedAt ?? raw.savedAt ?? null);
	const pending = boolOrNull(container?.pending) ?? boolOrNull(raw.pending);
	const page = intOrNull(container?.page ?? raw.page ?? null);
	const themeColorRaw =
		(isRecord(stateCandidate) ? stateCandidate.themeColor : undefined) ??
		container?.themeColor ??
		raw.themeColor;
	const themeColor = themeColorRaw === undefined || themeColorRaw === null ? null : normalizeThemeColor(themeColorRaw);
	const status = parseInstantStatus(raw.status);
	let wallpaperFetchFailed = false;
	try {
		const wallError = (globalThis as unknown as { __roamInstantWallpaperError?: unknown }).__roamInstantWallpaperError;
		wallpaperFetchFailed = typeof wallError === "string" && wallError.length > 0;
	} catch {
		wallpaperFetchFailed = false;
	}
	return {
		rawState: stateCandidate,
		apps: normalizeObservedApps(appsSource),
		version,
		savedAt,
		pending,
		page,
		themeColor,
		status,
		desktopNull: desktopNull || (desktopRaw === null && stateCandidate === null),
		skipEchoSnapshot: desktop !== null && (desktop.echoSnapshot === false || raw.echoSnapshot === false),
		lightSnapshots: desktop !== null && (desktop.lightSnapshots === true || raw.lightSnapshots === true),
		wallpaperFetchFailed,
		raw,
	};
}

export function readSavedDesktop(): SavedDesktop | null {
	const raw = readStorageJson(SNAPSHOT_KEY);
	if (!isRecord(raw)) return null;
	const container = isRecord(raw.state) ? raw.state : raw;
	if (!looksLikeLauncherState(container)) return null;
	if (raw.schema !== undefined && raw.schema !== 1) return null;
	const apps = normalizeObservedApps(raw.apps);
	const version = intOrNull(raw.version) ?? undefined;
	const savedAt = intOrNull(raw.savedAt) ?? Date.now();
	const pending = raw.pending === true || raw.pending === "true";
	const page = intOrNull(raw.page) ?? 0;
	const themeColor = normalizeThemeColor(raw.themeColor ?? container.themeColor);
	return {
		schema: 1,
		theme: container.theme === "B" || container.theme === "C" ? (container.theme as "B" | "C") : "A",
		avatar: container.avatar as LauncherState["avatar"],
		themeColor,
		wallpaper: container.wallpaper as LauncherState["wallpaper"],
		pages: container.pages as LauncherState["pages"],
		apps,
		version,
		page,
		savedAt,
		pending,
	};
}

export type ChooseInputs = {
	readonly boot?: BootPayload | null;
	readonly saved?: SavedDesktop | null;
};

/**
 * Chooses the initial desktop synchronously (CONTRACT.md §3.1):
 *  - local pending edits always win over an older Pi/Android snapshot;
 *  - otherwise an injected boot snapshot wins over a stale local cache — including an explicit
 *    `desktop: null` (fresh install default desktop);
 *  - when no boot payload exists, the local cache restores the desktop across restarts;
 *  - no saved and no boot state: null, so the real Launcher builds its own fresh default state.
 */
export function chooseInitialDesktop(appIds: readonly string[], inputs?: ChooseInputs): InitialDesktop {
	const boot = inputs && "boot" in inputs ? (inputs.boot ?? null) : readBootPayload();
	const saved = inputs && "saved" in inputs ? (inputs.saved ?? null) : readSavedDesktop();
	const savedSanitized = saved === null ? null : sanitizeState(saved as unknown, appIds);
	const bootRaw = boot?.rawState ?? null;
	const bootSanitized =
		bootRaw !== null && bootRaw !== undefined && isRecord(bootRaw) && looksLikeLauncherState(bootRaw)
			? sanitizeState(bootRaw, appIds)
			: null;

	if (saved !== null && savedSanitized !== null && saved.pending) {
		const observedApps = boot !== null && boot.apps.length > 0 ? boot.apps : saved.apps;
		return {
			state: savedSanitized,
			observedApps,
			version: boot?.version ?? saved.version,
			themeColor: saved.themeColor,
			page: saved.page,
			status: boot?.status ?? DEFAULT_STATUS,
			pending: true,
			source: boot !== null ? "boot+local-pending" : "saved",
			migrate: needsStateMigration(saved as unknown),
		};
	}
	if (boot !== null) {
		// Boot exists: even desktop:null is authoritative (default desktop), never a stale local cache.
		const bootState = bootSanitized;
		return {
			state: bootState,
			observedApps: boot.apps,
			version: boot.version ?? undefined,
			themeColor: boot.themeColor ?? DEFAULT_THEME_COLOR,
			page: boot.page ?? 0,
			status: boot.status ?? DEFAULT_STATUS,
			pending: bootState !== null && boot.pending === true,
			source: "boot",
			migrate: bootRaw !== null && needsStateMigration(bootRaw),
		};
	}
	if (saved !== null && savedSanitized !== null) {
		return {
			state: savedSanitized,
			observedApps: saved.apps,
			version: saved.version,
			themeColor: saved.themeColor,
			page: saved.page,
			status: DEFAULT_STATUS,
			pending: saved.pending,
			source: "saved",
			migrate: needsStateMigration(saved as unknown),
		};
	}
	return {
		state: null,
		observedApps: [],
		version: undefined,
		themeColor: DEFAULT_THEME_COLOR,
		page: 0,
		status: DEFAULT_STATUS,
		pending: false,
		source: "default",
		migrate: false,
	};
}

/** Builds the flat snapshot written to localStorage / handed to Pi/Android (CONTRACT.md §3.2). */
export function toSavedDesktop(
	state: LauncherState,
	meta: {
		readonly apps: readonly ObservedApp[];
		readonly version?: number;
		readonly pending: boolean;
		readonly themeColor: ThemeColor;
		readonly page: number;
		readonly savedAt?: number;
	},
): SavedDesktop {
	return {
		schema: 1,
		theme: "A",
		avatar: state.avatar,
		themeColor: normalizeThemeColor(meta.themeColor),
		wallpaper: state.wallpaper,
		pages: state.pages.map((page) => page.map((cell) => cell ?? null)),
		apps: meta.apps,
		version: meta.version,
		page: Math.max(0, Math.trunc(meta.page)),
		savedAt: meta.savedAt ?? Date.now(),
		pending: meta.pending,
	};
}

export function writeSavedDesktop(snapshot: SavedDesktop): boolean {
	return writeStorageJson(SNAPSHOT_KEY, snapshot);
}

/** Writes a pre-serialized snapshot JSON string (avoids serializing a multi-MB snapshot twice). */
export function writeSavedDesktopJson(json: string): boolean {
	try {
		globalThis.localStorage?.setItem(SNAPSHOT_KEY, json);
		return true;
	} catch {
		return false;
	}
}

export function readPendingOpens(): PendingOpenRequest[] {
	const raw = readStorageJson(PENDING_OPEN_KEY);
	if (!Array.isArray(raw)) return [];
	const out: PendingOpenRequest[] = [];
	for (const item of raw) {
		if (!isRecord(item)) continue;
		const kind = item.kind === "programming" ? "programming" : item.kind === "app" ? "app" : null;
		const appId = typeof item.appId === "string" ? item.appId : "";
		const seq = typeof item.seq === "number" && Number.isFinite(item.seq) ? Math.trunc(item.seq) : 0;
		const at = typeof item.at === "number" && Number.isFinite(item.at) ? item.at : 0;
		const source = item.source === "dock" ? "dock" : "icon";
		if (kind === null || appId.length === 0) continue;
		out.push({ seq, kind, appId, source, at });
		if (out.length >= 32) break;
	}
	return out;
}

export function appendPendingOpen(request: Omit<PendingOpenRequest, "seq" | "at">): PendingOpenRequest {
	const queue = readPendingOpens();
	const nextSeq = queue.reduce((max, item) => Math.max(max, item.seq), 0) + 1;
	const full: PendingOpenRequest = { ...request, seq: nextSeq, at: Date.now() };
	const next = [...queue, full].slice(-32);
	writeStorageJson(PENDING_OPEN_KEY, next);
	return full;
}

export function clearPendingOpens(): void {
	try {
		globalThis.localStorage?.removeItem(PENDING_OPEN_KEY);
	} catch {
		// ignore
	}
}
