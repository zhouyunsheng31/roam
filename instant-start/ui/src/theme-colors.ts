// Theme-color mapping shared with Pi Home: the exact same six options and light/dark/accent
// values as native-home/overlay-src/plugins/home/contract.ts THEME_COLOR_OPTIONS. The standalone desktop
// only passes themeColor through (it never edits it); the handoff panel uses the light surface so it matches
// the real Pi Coding phone top bar, and its top corners follow the same 28px language.

export const THEME_COLOR_OPTIONS = [
	{ id: "coast", name: "海岸蓝", light: "hsl(203 58% 91%)", dark: "hsl(203 32% 15%)", accent: "hsl(203 62% 44%)" },
	{ id: "jade", name: "青竹绿", light: "hsl(155 42% 90%)", dark: "hsl(158 30% 13%)", accent: "hsl(158 48% 34%)" },
	{ id: "sakura", name: "樱粉", light: "hsl(338 58% 93%)", dark: "hsl(338 28% 15%)", accent: "hsl(338 55% 52%)" },
	{ id: "iris", name: "紫藤", light: "hsl(262 52% 93%)", dark: "hsl(262 28% 16%)", accent: "hsl(262 48% 53%)" },
	{ id: "apricot", name: "暖杏", light: "hsl(34 72% 91%)", dark: "hsl(32 28% 14%)", accent: "hsl(30 66% 45%)" },
	{ id: "coral", name: "珊瑚", light: "hsl(12 62% 92%)", dark: "hsl(10 28% 15%)", accent: "hsl(10 62% 49%)" },
] as const;

export const THEME_COLORS = ["coast", "jade", "sakura", "iris", "apricot", "coral"] as const;
export type ThemeColor = (typeof THEME_COLORS)[number];
export const DEFAULT_THEME_COLOR: ThemeColor = "coast";

export function isThemeColor(value: unknown): value is ThemeColor {
	return typeof value === "string" && (THEME_COLORS as readonly string[]).includes(value);
}

/** Passthrough validation: a valid Pi themeColor is kept verbatim; missing/unknown falls back to coast. */
export function normalizeThemeColor(value: unknown): ThemeColor {
	return isThemeColor(value) ? value : DEFAULT_THEME_COLOR;
}

export function themeColorOption(id: unknown): (typeof THEME_COLOR_OPTIONS)[number] {
	return THEME_COLOR_OPTIONS.find((option) => option.id === id) ?? THEME_COLOR_OPTIONS[0];
}

/** Exposes the same CSS variables as Pi Coding's phone shell (and the resolved id for debugging). */
export function applyThemeColorToRoot(root: HTMLElement, id: unknown): ThemeColor {
	const option = themeColorOption(id);
	root.style.setProperty("--roam-theme-color-light", option.light);
	root.style.setProperty("--roam-theme-color-dark", option.dark);
	root.style.setProperty("--roam-theme-color-accent", option.accent);
	root.dataset.roamThemeColor = option.id;
	return option.id;
}
