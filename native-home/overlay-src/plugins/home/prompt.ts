// The text of the shared Roam desktop state for the agents' prompt: rendered before every request so the agent sees
// the current version, look, app registry snapshot and layout of the person's phone home screen. A custom wallpaper is
// only named "custom local image": its filename and data URL never enter the prompt (or the tools' answers).
// The section carries objective state facts only; no rules, workflows or instructions. The legacy stored theme is
// not exposed; wallpaper {"kind":"theme"} is the default wallpaper.

import type { Static } from "@earendil-works/pi-roam/v1";
import type { HomeStatePublic } from "./contract.ts";

/** The prompt section's text for `state` (the redacted public state): the current desktop state as facts. */
export function renderHomePrompt(thing: string, state: Static<typeof HomeStatePublic>): string {
	const avatarName =
		state.avatar === "roam" ? "roam (小芽)" : state.avatar === "orange" ? "orange (橘子)" : "blue (小浪)";
	const wallpaper =
		state.wallpaper.kind === "theme"
			? "default wallpaper"
			: state.wallpaper.kind === "preset"
				? `preset: ${state.wallpaper.id}`
				: "custom local image";
	const lines = [
		"## Roam desktop state (shared with the person's phone home screen)",
		"",
		`thing: ${thing}`,
		`version: ${state.version}`,
		`avatar: ${avatarName} (the Dock's assistant character)`,
		`themeColor: ${state.themeColor} (the phone coding top bar accent color; light and dark surfaces)`,
		`wallpaper: ${wallpaper}`,
		"",
		"Apps observed in the launcher's real Roam app registry on its last page load (a snapshot, not live server",
		"knowledge: the registry can change as plugins are installed or switched on/off; it may contain more than the",
		"apps placed on the pages below; listed/unlisted is the registry's flag):",
	];
	if (state.apps.length === 0) {
		lines.push(
			"- none observed yet: the launcher has not reported its app registry. The pages below show only the last",
			"  saved layout, so other installed apps may exist that are not named here.",
		);
	} else {
		for (const app of state.apps) {
			const notes: string[] = [app.listed ? "listed" : "unlisted"];
			if (app.id === "pi.home.app") notes.push("Home itself, not repeated on its own desktop");
			if (app.id === "roam.desktop.app") notes.push("legacy desktop app, ignored by Home");
			lines.push(`- ${app.id} — ${app.title} (${notes.join("; ")})`);
		}
	}
	lines.push("", "pages (the person's last saved app layout; 16 cells per page, null is an empty slot):");
	if (state.pages.length === 0) {
		lines.push("- none saved yet: the launcher places the observed apps itself");
	} else {
		state.pages.forEach((page, index) => {
			lines.push(`- page ${index + 1}: ${JSON.stringify(page)}`);
		});
	}
	return lines.join("\n");
}
