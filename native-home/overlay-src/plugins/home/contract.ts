// The home plugin's app token (`@earendil-works/pi-roam/v1/home`) and the shared desktop state contract: the home
// app's name for the page, server and plugins; the seeded Pi thing `pi.home.state` the phone desktop (theme, avatar,
// wallpaper, app layout) reads and writes, with versioned updates for pages and agents. Data only: every facet imports
// this file.

import {
	arr,
	bool,
	int,
	method,
	nul,
	obj,
	oneOf,
	opt,
	participant,
	str,
	union,
	viewer,
	type IdOf,
	type Static,
} from "@earendil-works/pi-roam/v1";
import { messages } from "./messages.ts";
import { homePlugin } from "./plugin.ts";

// The plugin's message catalog, for translations (`translations`).
export { messages } from "./messages.ts";

/** The home app (`pi.home.app`), a global app drawing home as a launcher. */
export const HomeApp = homePlugin.app("app");

/** The Settings app (`pi.home.settings`), a real Roam app drawing Pi's Settings face inside an app. */
export const SettingsApp = homePlugin.app("settings");

/** The three launcher themes: A 海岸壁纸 (default), B 时间线, C 实物桌面. */
export const THEMES = ["A", "B", "C"] as const;
export const Theme = oneOf(...THEMES);
export type Theme = Static<typeof Theme>;

/** The three assistant characters: 小芽, 橘子, 小浪. */
export const AVATARS = ["roam", "orange", "blue"] as const;
export const Avatar = oneOf(...AVATARS);
export type Avatar = Static<typeof Avatar>;

/** Built-in wallpaper presets: A coast, B paper, C midnight. */
export const WALLPAPER_PRESETS = ["coast", "paper", "midnight"] as const;
export const WallpaperPresetId = oneOf(...WALLPAPER_PRESETS);
export type WallpaperPresetId = Static<typeof WallpaperPresetId>;

/** How a local custom wallpaper is stored: a data URL the page resized locally; never uploaded. */
export const CustomWallpaper = obj({
	kind: oneOf("custom"),
	dataUrl: str({ min: 1, max: 4_000_000 }),
	name: opt(str({ max: 80 })),
});
export type CustomWallpaper = Static<typeof CustomWallpaper>;

/** The launcher wallpaper choice: follow the theme, a built-in preset, or a local image data URL. */
export const Wallpaper = union([
	obj({ kind: oneOf("theme") }),
	obj({ kind: oneOf("preset"), id: WallpaperPresetId }),
	CustomWallpaper,
]);
export type Wallpaper = Static<typeof Wallpaper>;

/** One sparse 4×4 page: 16 cells, each an app id or `null` (empty slot). */
export const LauncherPage = arr(union([str({ max: 256 }), nul()]), { maxItems: 16 });
export type LauncherPage = Static<typeof LauncherPage>;

/** Pages in order (at most 12). Empty slots are kept; icons stay in the slot they were dropped in. */
export const LauncherPages = arr(LauncherPage, { maxItems: 12 });
export type LauncherPages = Static<typeof LauncherPages>;

/** One app observed in Roam's real page app registry (the launcher's own snapshot, never invented). */
export const ObservedApp = obj({
	id: str({ max: 256 }),
	title: str({ max: 200 }),
	listed: bool(),
});
export type ObservedApp = Static<typeof ObservedApp>;

/** The app registry as the launcher last observed it on its page (empty until a page reports it). */
export const ObservedApps = arr(ObservedApp, { maxItems: 64 });
export type ObservedApps = Static<typeof ObservedApps>;

/** The shared desktop state: the launcher's persisted look and layout, and the last observed registry snapshot. */
export const HomeState = obj({
	version: int({ min: 1 }),
	theme: Theme,
	avatar: Avatar,
	wallpaper: Wallpaper,
	pages: LauncherPages,
	apps: ObservedApps,
});
export type HomeState = Static<typeof HomeState>;

/** The first seeded state: theme A (coast wallpaper), avatar roam, theme wallpaper, no layout or apps observed yet. */
export const INITIAL_HOME_STATE: HomeState = {
	version: 1,
	theme: "A",
	avatar: "roam",
	wallpaper: { kind: "theme" },
	pages: [],
	apps: [],
};

/**
 * The storage/thing method update fields; each given field replaces its own, the rest stay.
 * `theme` is the legacy stored field kept for Web/Pi storage compatibility (no longer a public agent field).
 */
export const HomeStateFields = {
	theme: opt(Theme),
	avatar: opt(Avatar),
	wallpaper: opt(Wallpaper),
	pages: opt(LauncherPages),
};

/** The fields an agent-facing update may change: avatar, wallpaper and layout; no legacy theme. */
export const HomeStateAgentFields = {
	avatar: opt(Avatar),
	wallpaper: opt(Wallpaper),
	pages: opt(LauncherPages),
};

/** An agent-facing state update: `expectedVersion` against the current version, then avatar/wallpaper/layout only. */
export const HomeStateAgentUpdate = obj({
	expectedVersion: int({ min: 1 }),
	...HomeStateAgentFields,
});
export type HomeStateAgentUpdate = Static<typeof HomeStateAgentUpdate>;

/** A state update: `expectedVersion` must equal the current version, else it is refused and writes nothing. */
export const HomeStateUpdate = obj({
	expectedVersion: int({ min: 1 }),
	...HomeStateFields,
});
export type HomeStateUpdate = Static<typeof HomeStateUpdate>;

/** The page's registry observation: replaces the observed app snapshot with the same version check. */
export const HomeObserve = obj({
	expectedVersion: int({ min: 1 }),
	apps: ObservedApps,
});
export type HomeObserve = Static<typeof HomeObserve>;

/** The redacted wallpaper in prompts and tool answers: a custom local image only by its description, no name or URL. */
export const PublicWallpaper = union([
	obj({ kind: oneOf("theme") }),
	obj({ kind: oneOf("preset"), id: WallpaperPresetId }),
	obj({ kind: oneOf("custom"), description: oneOf("custom local image") }),
]);
export type PublicWallpaper = Static<typeof PublicWallpaper>;

/**
 * What prompts and agent tools see of the state: no legacy theme; custom wallpapers carry no filename and no data URL.
 * The stored HomeState keeps its legacy theme field for Web/Pi storage compatibility, but it is not exposed here.
 */
export const HomeStatePublic = obj({
	version: int({ min: 1 }),
	avatar: Avatar,
	wallpaper: PublicWallpaper,
	pages: LauncherPages,
	apps: ObservedApps,
});
export type HomeStatePublic = Static<typeof HomeStatePublic>;

/** The public (redacted) view of a state: never includes a custom wallpaper's filename or data URL. */
export function publicHomeState(state: Static<typeof HomeState>): Static<typeof HomeStatePublic> {
	return {
		version: state.version,
		avatar: state.avatar,
		wallpaper:
			state.wallpaper.kind === "custom"
				? { kind: "custom", description: "custom local image" }
				: state.wallpaper,
		pages: state.pages,
		apps: state.apps,
	};
}

/** Reads one desktop state: `{ state }`. */
export const HomeStateRead = obj({ state: HomeState });

/** The seeded shared desktop state: everyone present at Pi reads it; Participants and above write it. */
export const HomeStateKind = homePlugin.thing("state", {
	version: 1,
	state: {
		version: int(),
		theme: str(),
		avatar: str(),
		wallpaper: Wallpaper,
		pages: LauncherPages,
		apps: ObservedApps,
	},
	methods: {
		/** Applies the fields given in one commit, answers the whole new state; stale versions are refused. */
		update: method(HomeStateUpdate, HomeState),
		/** The page's registry observation: replaces the observed app snapshot; stale versions are refused. */
		observe: method(HomeObserve, HomeState),
	},
	ticks: {
		read: {
			label: messages.message("stateTickRead"),
			gives: ["version", "theme", "avatar", "wallpaper", "pages", "apps"],
			atLeast: viewer,
		},
		write: {
			label: messages.message("stateTickWrite"),
			gives: ["read", "update", "observe"],
			atLeast: participant,
		},
	},
	seed: { name: "Roam 桌面", input: {} },
});

/** A desktop state thing's id. */
export type HomeStateId = IdOf<typeof HomeStateKind>;
export const HomeStateId = str<HomeStateId>();
