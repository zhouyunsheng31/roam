// The plugin's shared names and the shapes exchanged between its server and its page.
// Data only: every facet imports this file.

import { webAppsPlugin } from "./plugin.ts";

/** The app `roam.web-apps.app` registered in Roam's app registry, so Roam Home can show it on the desktop. */
export const WebAppsApp = webAppsPlugin.app("app");

/** The authenticated status/config endpoints of the plugin (usable from its own page). */
export const STATUS_PATH = webAppsPlugin.route("status");
export const REFRESH_PATH = webAppsPlugin.route("refresh");
export const ADD_PATH = webAppsPlugin.route("apps/add");
export const REMOVE_PATH = webAppsPlugin.route("apps/remove");
export const TOGGLE_PATH = webAppsPlugin.route("apps/toggle");

export type AppPhase = "starting" | "ready" | "error" | "disabled";

export type AppErrorView = {
	readonly code: string;
	readonly message: string;
};

export type AppStatusView = {
	readonly id: string;
	readonly title: string;
	readonly state: AppPhase;
	readonly openable: boolean;
	readonly enabled: boolean;
	readonly origin: string | null;
	readonly host: string | null;
	readonly port: number | null;
	readonly upstream: string;
	readonly verify: { readonly path: string; readonly contains?: string; readonly status?: number } | null;
	readonly verified: boolean;
	readonly error: AppErrorView | null;
	readonly lastProbeAt: number | null;
	readonly lastProbeOk: boolean | null;
};

export type StatusView = {
	readonly ok: true;
	readonly generatedAt: string;
	readonly dataDir: string;
	readonly baseDir: string;
	readonly configPath: string;
	readonly statePath: string;
	readonly registryPath: string;
	readonly portRange: { readonly min: number; readonly max: number };
	readonly probeIntervalMs: number;
	readonly fatalError: string | null;
	readonly configError: string | null;
	readonly configErrors: readonly string[];
	readonly apps: readonly AppStatusView[];
};
