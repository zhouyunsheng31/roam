// Normalization and versioned update rules of the shared desktop state (`pi.home.state`): used by the served
// HomeStore and by the instant-start pending applier. Invalid values throw without writing anything.

import { invalid, type Static } from "@earendil-works/pi-roam/v1";
import {
	HomeObserve,
	HomeState,
	HomeStateUpdate,
	type LauncherPage,
	type LauncherPages,
	type ObservedApps,
	type Wallpaper,
} from "./contract.ts";

/** Cleans a wallpaper value; invalid data is refused, writing nothing. */
export function normalizeWallpaper(wallpaper: Static<typeof Wallpaper>): Static<typeof Wallpaper> {
	if (wallpaper.kind === "theme") return { kind: "theme" };
	if (wallpaper.kind === "preset") return { kind: "preset", id: wallpaper.id };
	const dataUrl = wallpaper.dataUrl.trim();
	if (!dataUrl.startsWith("data:image/") || dataUrl.length > 4_000_000) {
		throw invalid("args", "pi.home: wallpaper.dataUrl must be an image data URL under 4 MB");
	}
	const name = wallpaper.name?.trim().slice(0, 80);
	return name ? { kind: "custom", dataUrl, name } : { kind: "custom", dataUrl };
}

/** Cleans a sparse page layout: 16 cells per page, unique non-empty app ids, at most 12 pages. */
export function normalizePages(pages: readonly LauncherPage[]): LauncherPages {
	if (pages.length > 12) throw invalid("args", "pi.home: at most 12 desktop pages");
	const seen = new Set<string>();
	return pages.map((page) => {
		if (page.length > 16) throw invalid("args", "pi.home: a desktop page holds at most 16 cells");
		const cells: (string | null)[] = [];
		for (let i = 0; i < 16; i++) {
			const value = page[i] ?? null;
			if (value === null) {
				cells.push(null);
				continue;
			}
			const id = value.trim();
			if (id.length === 0) {
				cells.push(null);
				continue;
			}
			if (id.length > 256) throw invalid("args", "pi.home: an app id is at most 256 characters");
			if (seen.has(id)) {
				cells.push(null);
				continue;
			}
			seen.add(id);
			cells.push(id);
		}
		return cells;
	});
}

/** Cleans the observed app registry snapshot: non-empty ids and titles, unique ids, at most 64 entries. */
export function normalizeApps(apps: Static<typeof ObservedApps>): Static<typeof ObservedApps> {
	if (apps.length > 64) throw invalid("args", "pi.home: at most 64 observed apps");
	const seen = new Set<string>();
	const out: { id: string; title: string; listed: boolean }[] = [];
	for (const app of apps) {
		const id = app.id.trim();
		if (id.length === 0 || id.length > 256) throw invalid("args", "pi.home: an observed app id must be 1..256 characters");
		if (seen.has(id)) continue;
		seen.add(id);
		const title = app.title.trim().slice(0, 200) || id;
		out.push({ id, title, listed: app.listed });
	}
	return out;
}

/** Applies the page's registry observation with the same version check and one increment. */
export function applyObserve(
	current: Static<typeof HomeState>,
	observe: Static<typeof HomeObserve>,
): Static<typeof HomeState> {
	if (observe.expectedVersion !== current.version) {
		throw invalid(
			"args",
			`pi.home: version conflict: expected ${observe.expectedVersion}, currentVersion: ${current.version}`,
		);
	}
	return { ...current, apps: normalizeApps(observe.apps), version: current.version + 1 };
}

/**
 * Applies `update` to `current`: checks `expectedVersion`, normalizes what is given, increments `version` once and
 * returns the new state. Throws (writing nothing) on a version conflict or an invalid value.
 */
export function applyUpdate(
	current: Static<typeof HomeState>,
	update: Static<typeof HomeStateUpdate>,
): Static<typeof HomeState> {
	if (update.expectedVersion !== current.version) {
		throw invalid(
			"args",
			`pi.home: version conflict: expected ${update.expectedVersion}, currentVersion: ${current.version}`,
		);
	}
	const next: Static<typeof HomeState> = { ...current };
	if (update.theme !== undefined) next.theme = update.theme;
	if (update.avatar !== undefined) next.avatar = update.avatar;
	if (update.themeColor !== undefined) next.themeColor = update.themeColor;
	if (update.wallpaper !== undefined) next.wallpaper = normalizeWallpaper(update.wallpaper);
	if (update.pages !== undefined) next.pages = normalizePages(update.pages);
	next.version = current.version + 1;
	return next;
}
