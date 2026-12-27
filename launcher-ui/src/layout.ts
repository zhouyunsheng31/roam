// Pure launcher layout and state logic (no React, no DOM): sparse 4×4 page grids, normalization,
// persistence schema, drag reflow (empty slots kept, occupied slots swapped) and cross-page movement.
// Unit-tested by test/layout.test.mjs.

import type {
	AvatarId,
	LauncherPage,
	LauncherState,
	ThemeId,
	Wallpaper,
	WallpaperPresetId,
} from "./types.ts";

export const GRID_COLS = 4;
export const GRID_ROWS = 4;
export const PAGE_CAPACITY = GRID_COLS * GRID_ROWS;
export const MAX_PAGES = 12;
export const STATE_SCHEMA = 1 as const;
export const MAX_CUSTOM_WALLPAPER_CHARS = 4_000_000;

export const THEMES: readonly ThemeId[] = ["A", "B", "C"];
export const AVATARS: readonly AvatarId[] = ["roam", "orange", "blue"];
export const WALLPAPER_PRESETS: readonly WallpaperPresetId[] = ["coast", "paper", "midnight"];

/** Legacy mapping: each old theme's own wallpaper, used only when migrating old saved states. */
export const THEME_WALLPAPER: Readonly<Record<ThemeId, WallpaperPresetId>> = {
	A: "coast",
	B: "paper",
	C: "midnight",
};

/** Default wallpaper preset when no valid wallpaper choice exists (the original coast desktop). */
export const DEFAULT_WALLPAPER_PRESET: WallpaperPresetId = "coast";

export const AVATAR_NAMES: Readonly<Record<AvatarId, string>> = {
	roam: "小芽",
	orange: "橘子",
	blue: "小浪",
};

export const WALLPAPER_NAMES: Readonly<Record<WallpaperPresetId, string>> = {
	coast: "海岸",
	paper: "纸面",
	midnight: "午夜",
};

export function isThemeId(value: unknown): value is ThemeId {
	return typeof value === "string" && (THEMES as readonly string[]).includes(value);
}

export function isAvatarId(value: unknown): value is AvatarId {
	return typeof value === "string" && (AVATARS as readonly string[]).includes(value);
}

export function isWallpaperPresetId(value: unknown): value is WallpaperPresetId {
	return typeof value === "string" && (WALLPAPER_PRESETS as readonly string[]).includes(value);
}

function isRecord(value: unknown): value is Record<string, unknown> {
	return typeof value === "object" && value !== null && !Array.isArray(value);
}

/** The concrete preset an old theme-following (`kind: "theme"`) choice migrates to. */
export function legacyWallpaperForTheme(theme: unknown): WallpaperPresetId {
	return isThemeId(theme) ? THEME_WALLPAPER[theme] : DEFAULT_WALLPAPER_PRESET;
}

/**
 * Validates an untrusted wallpaper value. Old `{ kind: "theme" }` choices (and missing/malformed values
 * from old states) migrate to the concrete preset matching the old saved theme (A→coast, B→paper,
 * C→midnight; unknown defaults to coast). Explicit presets and custom local images are preserved unchanged.
 */
export function sanitizeWallpaper(value: unknown, legacyTheme: unknown = "A"): Wallpaper {
	if (isRecord(value)) {
		if (value.kind === "preset" && isWallpaperPresetId(value.id)) return { kind: "preset", id: value.id };
		if (value.kind === "custom") {
			const dataUrl = value.dataUrl;
			if (
				typeof dataUrl === "string" &&
				dataUrl.startsWith("data:image/") &&
				dataUrl.length <= MAX_CUSTOM_WALLPAPER_CHARS
			) {
				const name = typeof value.name === "string" ? value.name.slice(0, 80) : undefined;
				return name === undefined ? { kind: "custom", dataUrl } : { kind: "custom", dataUrl, name };
			}
		}
		if (value.kind === "theme") return { kind: "preset", id: legacyWallpaperForTheme(legacyTheme) };
	}
	return { kind: "preset", id: legacyWallpaperForTheme(legacyTheme) };
}

/** The wallpaper actually drawn for `state` (migrating a legacy `kind: "theme"` value if one is passed). */
export function effectiveWallpaper(
	state: Pick<LauncherState, "theme" | "wallpaper">,
):
	| { readonly kind: "preset"; readonly id: WallpaperPresetId }
	| { readonly kind: "custom"; readonly dataUrl: string; readonly name?: string } {
	const wp = state.wallpaper;
	if (wp.kind === "custom") return wp;
	if (wp.kind === "preset") return { kind: "preset", id: wp.id };
	return { kind: "preset", id: legacyWallpaperForTheme(state.theme) };
}

/** Whether an old saved state needs migrating to the current single-desktop schema (theme fixed A, concrete wallpaper). */
export function needsStateMigration(raw: unknown): boolean {
	if (!isRecord(raw)) return false;
	if (raw.schema !== STATE_SCHEMA) return true;
	if (raw.theme !== "A") return true;
	const wp = raw.wallpaper;
	if (!isRecord(wp)) return true;
	if (wp.kind === "theme") return true;
	if (wp.kind === "preset") return !isWallpaperPresetId(wp.id);
	if (wp.kind === "custom") {
		return typeof wp.dataUrl !== "string" || !wp.dataUrl.startsWith("data:image/") || wp.dataUrl.length > MAX_CUSTOM_WALLPAPER_CHARS;
	}
	return true;
}

/** A fresh empty 4×4 page (16 null cells). */
export function emptyPage(): (string | null)[] {
	return Array.from({ length: PAGE_CAPACITY }, () => null);
}

/** Index of the first empty cell in a page, or -1 when full. */
export function firstEmptySlot(page: LauncherPage): number {
	for (let i = 0; i < PAGE_CAPACITY; i++) {
		if (page[i] == null) return i;
	}
	return -1;
}

export function pageIsEmpty(page: LauncherPage): boolean {
	for (let i = 0; i < PAGE_CAPACITY; i++) {
		if (typeof page[i] === "string" && page[i] !== "") return false;
	}
	return true;
}

export function pagesEqual(a: readonly LauncherPage[], b: readonly LauncherPage[]): boolean {
	if (a.length !== b.length) return false;
	for (let p = 0; p < a.length; p++) {
		const pa = a[p];
		const pb = b[p];
		if (pa.length !== pb.length) return false;
		for (let i = 0; i < PAGE_CAPACITY; i++) {
			if ((pa[i] ?? null) !== (pb[i] ?? null)) return false;
		}
	}
	return true;
}

/** Coerces one page (sparse array, shorter dense array, or garbage) to a 16-cell page, keeping global uniqueness. */
function coercePage(input: unknown, seen: Set<string>): (string | null)[] {
	const out = emptyPage();
	if (!Array.isArray(input)) return out;
	for (let i = 0; i < PAGE_CAPACITY; i++) {
		const id = input[i];
		if (typeof id !== "string" || id.length === 0 || seen.has(id)) continue;
		seen.add(id);
		out[i] = id;
	}
	return out;
}

/**
 * Normalizes pages: each page becomes 16 cells, duplicate/unknown values become null, empty pages are removed
 * (an empty page is never preserved after a commit; at least one page remains), at most MAX_PAGES are kept.
 */
export function normalizePages(input: readonly unknown[]): (string | null)[][] {
	const seen = new Set<string>();
	const pages: (string | null)[][] = [];
	for (const raw of input) {
		const page = coercePage(raw, seen);
		if (!pageIsEmpty(page)) pages.push(page);
	}
	if (pages.length === 0) pages.push(emptyPage());
	return pages.slice(0, MAX_PAGES);
}

/** Packs apps densely from the top-left (used for a fresh state or an explicit layout reset). */
export function packApps(appIds: readonly string[]): (string | null)[][] {
	const pages: (string | null)[][] = [];
	const seen = new Set<string>();
	let page = emptyPage();
	let slot = 0;
	for (const id of appIds) {
		if (typeof id !== "string" || id.length === 0 || seen.has(id)) continue;
		seen.add(id);
		if (slot >= PAGE_CAPACITY) {
			pages.push(page);
			page = emptyPage();
			slot = 0;
		}
		page[slot] = id;
		slot++;
	}
	pages.push(page);
	return pages;
}

/**
 * Keeps existing sparse positions (holes and page placements untouched), removes apps no longer in `appIds`,
 * and appends newly listed apps into the earliest empty cells (new pages when every existing slot is full).
 */
export function reconcilePages(input: readonly unknown[], appIds: readonly string[]): (string | null)[][] {
	const valid = new Set(appIds.filter((id) => typeof id === "string" && id.length > 0));
	const seen = new Set<string>();
	const pages: (string | null)[][] = [];
	for (const raw of input) {
		const page = emptyPage();
		if (Array.isArray(raw)) {
			for (let i = 0; i < PAGE_CAPACITY; i++) {
				const id = raw[i];
				if (typeof id !== "string" || id.length === 0) continue;
				if (!valid.has(id) || seen.has(id)) continue;
				seen.add(id);
				page[i] = id;
			}
		}
		pages.push(page);
	}
	if (pages.length === 0) pages.push(emptyPage());
	for (const id of appIds) {
		if (typeof id !== "string" || id.length === 0 || seen.has(id) || !valid.has(id)) continue;
		seen.add(id);
		let placed = false;
		for (const page of pages) {
			const slot = firstEmptySlot(page);
			if (slot >= 0 && pages.length <= MAX_PAGES) {
				page[slot] = id;
				placed = true;
				break;
			}
		}
		if (!placed && pages.length < MAX_PAGES) {
			const page = emptyPage();
			page[0] = id;
			pages.push(page);
		}
	}
	// Drop trailing/leading empty pages only when they carry nothing; keep interior empties if any (none normally).
	const nonEmpty = pages.filter((page) => !pageIsEmpty(page));
	if (nonEmpty.length === 0) return [emptyPage()];
	return nonEmpty.slice(0, MAX_PAGES);
}

/** Fresh default state: theme A (internal schema fixed), avatar 小芽, coast wallpaper, apps packed from the top-left. */
export function createDefaultState(appIds: readonly string[] = []): LauncherState {
	return {
		schema: STATE_SCHEMA,
		theme: "A",
		avatar: "roam",
		wallpaper: { kind: "preset", id: DEFAULT_WALLPAPER_PRESET },
		pages: packApps(appIds),
	};
}

/**
 * Validates and reconciles stored state against the current real app list without moving existing icons.
 * Old B/C saves migrate to the single A desktop: an old follow-theme wallpaper becomes the matching
 * paper/midnight preset, while custom wallpapers, explicit presets, layout and avatar are preserved.
 */
export function sanitizeState(raw: unknown, appIds: readonly string[]): LauncherState {
	if (!isRecord(raw)) return createDefaultState(appIds);
	const legacyTheme = isThemeId(raw.theme) ? raw.theme : "A";
	const avatar = isAvatarId(raw.avatar) ? raw.avatar : "roam";
	const wallpaper = sanitizeWallpaper(raw.wallpaper, legacyTheme);
	const pagesInput = Array.isArray(raw.pages) ? raw.pages : [];
	const pages = reconcilePages(pagesInput, appIds);
	return { schema: STATE_SCHEMA, theme: "A", avatar, wallpaper, pages };
}

/** Where an app currently sits; `undefined` when absent. */
export function findApp(
	pages: readonly (readonly (string | null)[])[],
	appId: string,
): { readonly page: number; readonly slot: number } | undefined {
	for (let page = 0; page < pages.length; page++) {
		const slot = pages[page].indexOf(appId);
		if (slot >= 0) return { page, slot };
	}
	return undefined;
}

/** The app at a cell (or null). */
export function appAt(pages: readonly LauncherPage[], page: number, slot: number): string | null {
	return pages[page]?.[slot] ?? null;
}

/** Adds an empty trailing page for an edge-drag (returns null when MAX_PAGES is reached). */
export function addTrailingPage(pages: readonly LauncherPage[]): (string | null)[][] | null {
	if (pages.length >= MAX_PAGES) return null;
	return [...pages.map((page) => page.map((cell) => cell ?? null)), emptyPage()];
}

/**
 * Recomputes pages for dragging `appId` onto `(targetPage, targetSlot)`, from the drag-start snapshot `basePages`.
 * Pure and deterministic, so pointer moves can call it repeatedly without drift:
 *  - the dragged app is lifted from its origin (leaving a hole);
 *  - dropped on an empty cell: it lands exactly there, every other icon stays put (sparse layout preserved);
 *  - dropped on a cell holding another app: the two swap (the other app moves to the dragged app's origin,
 *    across pages too) — the other icon makes way without compacting the layout;
 *  - interior/trailing empty pages stay during the drag so page indices do not shift; `dropDrag` cleans up.
 */
export function applyDrag(
	basePages: readonly (readonly (string | null)[])[],
	appId: string,
	targetPage: number,
	targetSlot: number,
): (string | null)[][] {
	const pages: (string | null)[][] = basePages.map((page) => {
		const copy = emptyPage();
		for (let i = 0; i < PAGE_CAPACITY; i++) {
			const id = page[i];
			copy[i] = typeof id === "string" && id.length > 0 ? id : null;
		}
		return copy;
	});
	while (pages.length <= targetPage && pages.length < MAX_PAGES) pages.push(emptyPage());
	const pageIndex = Math.max(0, Math.min(targetPage, pages.length - 1));
	const slot = Math.max(0, Math.min(PAGE_CAPACITY - 1, Math.trunc(targetSlot)));
	// Lift the dragged app.
	let originPage = -1;
	let originSlot = -1;
	for (let p = 0; p < pages.length; p++) {
		const index = pages[p].indexOf(appId);
		if (index >= 0) {
			originPage = p;
			originSlot = index;
			pages[p][index] = null;
			break;
		}
	}
	const target = pages[pageIndex];
	const occupant = target[slot];
	if (occupant === null || occupant === appId) {
		target[slot] = appId;
	} else if (originPage >= 0 && originSlot >= 0) {
		// Swap: the occupant takes the dragged app's origin slot (it "makes way").
		target[slot] = appId;
		pages[originPage][originSlot] = occupant;
	} else {
		// Unknown origin (defensive): overwrite target, occupant is lost only if there is nowhere to put it.
		target[slot] = appId;
	}
	return pages;
}

/** Committed result of dropping: drops empty pages (page indices normalize) and keeps at least one page. */
export function dropDrag(
	basePages: readonly (readonly (string | null)[])[],
	appId: string,
	targetPage: number,
	targetSlot: number,
): (string | null)[][] {
	return normalizePages(applyDrag(basePages, appId, targetPage, targetSlot));
}

/** Resets the app layout to dense host order while keeping avatar and wallpaper (theme stays fixed at A). */
export function resetLayout(state: LauncherState, appIds: readonly string[]): LauncherState {
	return { ...state, theme: "A", pages: packApps(appIds) };
}

/** Converts a pointer position to a 4×4 slot index for the given grid rect. */
export function slotFromPoint(
	rect: { readonly left: number; readonly top: number; readonly width: number; readonly height: number },
	x: number,
	y: number,
): { readonly row: number; readonly col: number; readonly index: number } {
	const col = Math.max(0, Math.min(GRID_COLS - 1, Math.floor(((x - rect.left) / rect.width) * GRID_COLS)));
	const row = Math.max(0, Math.min(GRID_ROWS - 1, Math.floor(((y - rect.top) / rect.height) * GRID_ROWS)));
	return { row, col, index: row * GRID_COLS + col };
}

/** Nearest grid cell to a pointer even when it is outside the grid rect (clamped). */
export function slotFromPointClamped(
	rect: { readonly left: number; readonly top: number; readonly width: number; readonly height: number },
	x: number,
	y: number,
): number {
	const col = Math.max(0, Math.min(GRID_COLS - 1, Math.floor(((x - rect.left) / rect.width) * GRID_COLS)));
	const row = Math.max(0, Math.min(GRID_ROWS - 1, Math.floor(((y - rect.top) / rect.height) * GRID_ROWS)));
	return row * GRID_COLS + col;
}

/** Whether `pages` has any free cell (or room for a new page). */
export function hasRoom(pages: readonly LauncherPage[]): boolean {
	if (pages.length < MAX_PAGES) return true;
	return pages.some((page) => firstEmptySlot(page) >= 0);
}
