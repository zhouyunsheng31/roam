// State fingerprint v1 (instant-start/CONTRACT.md §4.3), identical algorithm to Pi Home's
// TS/Android implementations: FNV-1a 64-bit over UTF-8 bytes, 16 lowercase hex chars. The custom
// wallpaper sub-hash is the 16-hex FNV-1a of UTF-8(dataUrl) with leading zeros preserved.

import type { LauncherState, Wallpaper } from "../../../launcher-ui/src/types.ts";

const ENCODER = new TextEncoder();
const FNV_OFFSET = 0xcbf29ce484222325n;
const FNV_PRIME = 0x100000001b3n;
const MASK64 = 0xffffffffffffffffn;

export function fnv1a64Hex(input: string | Uint8Array): string {
	const bytes = typeof input === "string" ? ENCODER.encode(input) : input;
	let hash = FNV_OFFSET;
	for (let i = 0; i < bytes.length; i++) {
		hash ^= BigInt(bytes[i]);
		hash = (hash * FNV_PRIME) & MASK64;
	}
	return hash.toString(16).padStart(16, "0");
}

/** UTF-8(dataUrl) FNV-1a 64 as 16 lowercase hex digits, leading zeros included. */
export function customWallpaperSubHash(dataUrl: string): string {
	return fnv1a64Hex(dataUrl);
}

export function wallpaperKey(wallpaper: Wallpaper): string {
	if (wallpaper.kind === "preset") return `preset:${wallpaper.id}`;
	if (wallpaper.kind === "custom") {
		const name = typeof wallpaper.name === "string" ? wallpaper.name : "";
		return `custom:${customWallpaperSubHash(wallpaper.dataUrl)}:${name}`;
	}
	return "theme";
}

export function pagesKey(pages: LauncherState["pages"]): string {
	return pages.map((page) => page.map((cell) => (cell == null ? "" : cell)).join("\u001f")).join("\u001e");
}

/** fingerprint(avatar, wallpaper, pages) — matches CONTRACT.md §4.3 exactly. */
export function desktopFingerprint(state: Pick<LauncherState, "avatar" | "wallpaper" | "pages">): string {
	const input = `roam-desktop-fingerprint-v1\n${state.avatar}\n${wallpaperKey(state.wallpaper)}\n${pagesKey(state.pages)}`;
	return fnv1a64Hex(input);
}
