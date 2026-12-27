// The Settings app's own piece of the address (pi.home.settings): its home (preferences home), the person's
// profile, any plugin section registered under preferences (Keyboard shortcuts), and the complete Pi Settings
// face. Each subpage is a real history entry so both in-page Back and the browser/Android system Back walk
// back one level; home's Back leaves the app for the desktop.

import type { RouteShape } from "@earendil-works/pi-roam/v1/web";

export type SettingsRoute =
	| { readonly kind: "home" }
	| { readonly kind: "profile" }
	| { readonly kind: "themeColor" }
	| { readonly kind: "startupReport" }
	| { readonly kind: "pi" }
	| { readonly kind: "section"; readonly name: string };

export const SETTINGS_HOME: SettingsRoute = { kind: "home" };

const SECTION_NAME = /^[a-z][a-z0-9]*(-[a-z0-9]+)*$/;

export const settingsRoute: RouteShape<SettingsRoute> = {
	parse: (segments) => {
		const [first, second, ...rest] = segments;
		if (first === undefined) return { value: SETTINGS_HOME, inner: [] };
		if (first === "profile") return rest.length === 0 && second === undefined ? { value: { kind: "profile" }, inner: [] } : undefined;
		if (first === "theme-color")
			return rest.length === 0 && second === undefined ? { value: { kind: "themeColor" }, inner: [] } : undefined;
		if (first === "startup-report")
			return rest.length === 0 && second === undefined ? { value: { kind: "startupReport" }, inner: [] } : undefined;
		if (first === "pi") return rest.length === 0 && second === undefined ? { value: { kind: "pi" }, inner: [] } : undefined;
		if (first === "section") {
			if (second === undefined || !SECTION_NAME.test(second)) return undefined;
			return { value: { kind: "section", name: second }, inner: rest };
		}
		return undefined;
	},
	format: (value) => {
		switch (value.kind) {
			case "home":
				return [];
			case "profile":
				return ["profile"];
			case "themeColor":
				return ["theme-color"];
			case "startupReport":
				return ["startup-report"];
			case "pi":
				return ["pi"];
			case "section":
				return ["section", value.name];
		}
	},
};
