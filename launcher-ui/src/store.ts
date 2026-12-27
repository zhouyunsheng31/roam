// Persistence adapters for the launcher state. The host may pass its own store (shared Pi thing, SQLite,
// host bridge); these two cover local web / tests without any external dependency.

import { createDefaultState, sanitizeState } from "./layout.ts";
import type { LauncherState, LauncherStore } from "./types.ts";

/** In-memory store (tests, SSR, or hosts that persist elsewhere). */
export function createMemoryStore(initial?: LauncherState | null): LauncherStore & {
	get(): LauncherState | null;
} {
	let value: LauncherState | null = initial ?? null;
	return {
		load: () => value,
		save: (state) => {
			value = state;
		},
		get: () => value,
	};
}

/** localStorage-backed store (device-local, survives reloads). Safe when localStorage is unavailable. */
export function createLocalStorageStore(key = "roam.launcher.v1"): LauncherStore {
	return {
		load: () => {
			try {
				const raw = globalThis.localStorage?.getItem(key);
				return raw ? JSON.parse(raw) : null;
			} catch {
				return null;
			}
		},
		save: (state) => {
			try {
				globalThis.localStorage?.setItem(key, JSON.stringify(state));
			} catch {
				// Quota or privacy mode: keep in memory for this page; host store can persist elsewhere.
			}
		},
	};
}

/** Loads through any store (sync or async) and returns a sanitized state for the current app list. */
export async function loadLauncherState(
	store: LauncherStore,
	appIds: readonly string[],
): Promise<LauncherState> {
	try {
		const raw = await store.load();
		const state = raw == null ? createDefaultState(appIds) : sanitizeState(raw, appIds);
		return state;
	} catch {
		return createDefaultState(appIds);
	}
}

/** Saves a state without letting a rejected save break the UI (caller may surface errors). */
export async function saveLauncherState(store: LauncherStore, state: LauncherState): Promise<boolean> {
	try {
		await store.save(state);
		return true;
	} catch {
		return false;
	}
}
