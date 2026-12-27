// The desktop state fingerprint shared by the Pi Home page, the instant-desktop snapshot file and (in the same
// algorithm) the Android shell. It covers the launcher's look only (avatar, wallpaper, pages), never theme color,
// version or apps. UTF-8 bytes, FNV-1a 64-bit, 16 lowercase hex digits with leading zeros.
//
// wallpaperKey: preset -> "preset:" + id; custom -> "custom:" + fnv1a64Hex(utf8(dataUrl)) + ":" + (name ?? "");
// theme (legacy) -> "theme". pagesKey joins cells with U+001F and pages with U+001E (null cell -> "").
// input = "roam-desktop-fingerprint-v1\n" + avatar + "\n" + wallpaperKey + "\n" + pagesKey.

const FNV_OFFSET = 0xcbf29ce484222325n;
const FNV_PRIME = 0x100000001b3n;
const MASK_64 = 0xffffffffffffffffn;

function utf8(text: string): Uint8Array {
	return new TextEncoder().encode(text);
}

/** FNV-1a 64-bit over bytes, as 16 lowercase hex digits (leading zeros kept). */
export function fnv1a64HexBytes(bytes: Uint8Array): string {
	let hash = FNV_OFFSET;
	for (const byte of bytes) {
		hash ^= BigInt(byte);
		hash = (hash * FNV_PRIME) & MASK_64;
	}
	return hash.toString(16).padStart(16, "0");
}

/** FNV-1a 64-bit over the UTF-8 bytes of `text`, as 16 lowercase hex digits. */
export function fnv1a64Hex(text: string): string {
	return fnv1a64HexBytes(utf8(text));
}

/** The wallpaper part of the fingerprint key. */
export function wallpaperFingerprintKey(wallpaper: unknown): string {
	if (wallpaper !== null && typeof wallpaper === "object") {
		const value = wallpaper as { kind?: unknown; id?: unknown; dataUrl?: unknown; name?: unknown };
		if (value.kind === "preset") return `preset:${typeof value.id === "string" ? value.id : ""}`;
		if (value.kind === "custom") {
			const dataUrl = typeof value.dataUrl === "string" ? value.dataUrl : "";
			const name = value.name === null || value.name === undefined ? "" : String(value.name);
			return `custom:${fnv1a64Hex(dataUrl)}:${name}`;
		}
	}
	return "theme";
}

/** The pages part of the fingerprint key: cells joined with U+001F, pages with U+001E. */
export function pagesFingerprintKey(pages: readonly (readonly (string | null)[])[]): string {
	return pages
		.map((page) => page.map((cell) => (cell == null ? "" : String(cell))).join("\u001f"))
		.join("\u001e");
}

/** The full desktop state fingerprint (v1): 16 lowercase hex digits. */
export function desktopStateFingerprint(
	avatar: string,
	wallpaper: unknown,
	pages: readonly (readonly (string | null)[])[],
): string {
	const input = `roam-desktop-fingerprint-v1\n${avatar}\n${wallpaperFingerprintKey(wallpaper)}\n${pagesFingerprintKey(pages)}`;
	return fnv1a64Hex(input);
}
