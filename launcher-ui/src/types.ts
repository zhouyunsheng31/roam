// Public types of the Roam launcher UI module.
// The launcher owns only its own presentation state (avatar, wallpaper, sparse app layout and the legacy
// `theme` field fixed at "A"). Everything about the host (real app list, navigation, persistence, native coding,
// AI status) arrives through `LauncherHost`.

import type { ReactNode } from "react";

/**
 * Legacy theme ids. The UI no longer offers themes: launcher state always stores "A"; "B"/"C" remain in the
 * type only so older saved states and the existing host schema keep compiling.
 */
export type ThemeId = "A" | "B" | "C";

/** The three anime character avatars. */
export type AvatarId = "roam" | "orange" | "blue";

/** Built-in original-color wallpaper presets: coast (default), paper, midnight. */
export type WallpaperPresetId = "coast" | "paper" | "midnight";

/**
 * Wallpaper choice:
 * - `preset`: one explicit built-in wallpaper (default coast)
 * - `custom`: a local image, stored as a data URL (never uploaded anywhere)
 * - `theme`: legacy only; old saves are migrated to the matching concrete preset on load
 */
export type Wallpaper =
	| { readonly kind: "theme" }
	| { readonly kind: "preset"; readonly id: WallpaperPresetId }
	| { readonly kind: "custom"; readonly dataUrl: string; readonly name?: string };

/**
 * One launcher page: a sparse 4×4 grid of 16 cells. Each cell is an app id or `null` (an empty slot).
 * Icons keep the slot they were dropped in — empty slots are never compacted away.
 */
export type LauncherPage = readonly (string | null)[];

/** Persisted launcher state, schema 1. `theme` is always "A" (kept for old schema/host compatibility). */
export type LauncherState = {
	readonly schema: 1;
	readonly theme: ThemeId;
	readonly avatar: AvatarId;
	readonly wallpaper: Wallpaper;
	/** Pages in order; each page has 16 cells (4 columns × 4 rows), `null` for empty slots. At least one page. */
	readonly pages: readonly LauncherPage[];
};

/** One real app supplied by the host (from Roam's app registry). The UI never invents its own apps. */
export type LauncherApp = {
	/** Stable app id, also persisted in the layout. */
	readonly id: string;
	/** Localized title shown under the icon. */
	readonly title: string;
	/** Real icon node from the host (for example a Pi Roam icon component element). */
	readonly icon?: ReactNode;
	/** Optional CSS color for the icon tile background. */
	readonly tint?: string;
};

/** Persistence adapter. The host can back this with a shared thing, SQLite or localStorage. */
export type LauncherStore = {
	load(): unknown | Promise<unknown>;
	save(state: LauncherState): void | Promise<void>;
};

/** Real AI session status from the host (derived from the live session, never invented by the launcher). */
export type AiStatus = {
	readonly kind: "idle" | "thinking" | "working" | "error";
	/** Optional host-provided label shown in the Dock; when absent the launcher uses a neutral default. */
	readonly label?: string;
};

/** Host contract: real apps, real navigation, real persistence, real AI status. */
export type LauncherHost = {
	readonly apps: readonly LauncherApp[];
	readonly store: LauncherStore;
	/** Open a real app by id (host navigates). */
	openApp(appId: string): void;
	/** Open Roam's native Programming (Coding) interface from the Dock. */
	openProgramming(): void;
	/** Called only when the person explicitly picks an avatar in the appearance sheet. */
	onAvatarChange?(avatar: AvatarId): void;
	/** Called after every committed launcher state change. */
	onStateChange?(state: LauncherState): void;
	/** Clock source; defaults to the real local device clock. */
	now?(): Date;
	/** Live AI status derived by the host from the real session; `idle` when unknown. */
	readonly aiStatus?: AiStatus;
};

/** Props of `<Launcher host={...} />`. */
export type LauncherProps = {
	readonly host: LauncherHost;
	/** Optional extra class on the root. */
	readonly className?: string;
};
