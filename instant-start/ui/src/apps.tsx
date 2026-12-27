// Real Roam app list for the standalone desktop.
//
// The standalone page must never invent apps. Its app list comes from the last real registry snapshot
// observed by Pi Home (`HomeState.apps`: { id, title, listed }[]) and falls back, only when no snapshot
// exists yet, to the two real built-in listed apps that Pi Home always registers and shows first:
// pi.coding.app ("编程") and pi.home.settings ("设置"). Titles and icons for those two match real Pi
// Home (CodeIcon/SettingsIcon from Pi Roam's app registry, zh-Hans catalogs).

import type { ReactNode } from "react";
import type { LauncherApp } from "../../../launcher-ui/src/types.ts";
import { CodeIcon, SettingsIcon } from "./real-icons.tsx";

export const HOME_APP_ID = "pi.home.app";
export const CODING_APP_ID = "pi.coding.app";
export const SETTINGS_APP_ID = "pi.home.settings";
export const LEGACY_DESKTOP_APP_ID = "roam.desktop.app";

export type ObservedApp = {
	readonly id: string;
	readonly title: string;
	readonly listed: boolean;
};

const BUILTIN: Readonly<Record<string, { readonly title: string; readonly order: number }>> = {
	[CODING_APP_ID]: { title: "编程", order: 0 },
	[SETTINGS_APP_ID]: { title: "设置", order: 1 },
};

function isRecord(value: unknown): value is Record<string, unknown> {
	return typeof value === "object" && value !== null && !Array.isArray(value);
}

/** Accepts a real Pi HomeState `apps` snapshot (or the looser observed shape); keeps real entries only. */
export function normalizeObservedApps(input: unknown): ObservedApp[] {
	if (!Array.isArray(input)) return [];
	const out: ObservedApp[] = [];
	const seen = new Set<string>();
	for (const raw of input) {
		if (!isRecord(raw)) continue;
		const id = typeof raw.id === "string" ? raw.id.trim() : "";
		if (id.length === 0 || id.length > 256 || seen.has(id)) continue;
		seen.add(id);
		const titleRaw = typeof raw.title === "string" ? raw.title.trim() : "";
		const builtin = BUILTIN[id];
		const title = (titleRaw.length > 0 ? titleRaw : builtin?.title ?? id).slice(0, 200);
		const listed = raw.listed !== false;
		out.push({ id, title, listed });
		if (out.length >= 64) break;
	}
	return out;
}

/**
 * Builds the real LauncherApp list. Current real snapshot entries marked listed are shown (plus the two
 * built-in listed apps if an old/empty snapshot omitted them); order matches Pi Home: Coding first,
 * Settings second, then the registry's own order. Built-in icons are the exact Pi Home icons.
 */
export function resolveLauncherApps(observedInput?: unknown): LauncherApp[] {
	const observed = normalizeObservedApps(observedInput);
	const byId = new Map<string, { id: string; title: string; order: number }>();
	observed.forEach((app, index) => {
		// Same real Pi Home rule: listed apps only, never Home itself or the retired desktop app.
		if (!app.listed || app.id === HOME_APP_ID || app.id === LEGACY_DESKTOP_APP_ID) return;
		byId.set(app.id, { id: app.id, title: app.title, order: BUILTIN[app.id]?.order ?? 50 + index });
	});
	// The real built-ins always exist in Pi Home; make sure an empty/partial snapshot still has them.
	for (const [id, meta] of Object.entries(BUILTIN)) {
		if (!byId.has(id)) byId.set(id, { id, title: meta.title, order: meta.order });
	}
	const entries = [...byId.values()].sort((a, b) => a.order - b.order);
	return entries.map((entry) => {
		const app: { id: string; title: string; icon?: ReactNode } = {
			id: entry.id,
			title: entry.title,
		};
		if (entry.id === CODING_APP_ID) app.icon = <CodeIcon />;
		else if (entry.id === SETTINGS_APP_ID) app.icon = <SettingsIcon />;
		// Other apps have no offline icon component; Launcher's own first-character fallback is used.
		return app;
	});
}
