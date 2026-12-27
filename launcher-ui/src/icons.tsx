// Small inline glyphs used by the launcher chrome (no icon dependency).

export function SlidersGlyph() {
	return (
		<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" aria-hidden="true">
			<path d="M5 7h8M17 7h2M5 17h2M11 17h8M5 12h3M12 12h7" />
			<circle cx="15" cy="7" r="2" />
			<circle cx="9" cy="17" r="2" />
			<circle cx="10" cy="12" r="2" />
		</svg>
	);
}

export function CloseGlyph() {
	return (
		<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2.2" strokeLinecap="round" aria-hidden="true">
			<path d="M6 6l12 12M18 6L6 18" />
		</svg>
	);
}

export function UploadGlyph() {
	return (
		<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
			<path d="M12 16V6M8 10l4-4 4 4M5 17.5v1A1.5 1.5 0 0 0 6.5 20h11a1.5 1.5 0 0 0 1.5-1.5v-1" />
		</svg>
	);
}

export function ExpandGlyph() {
	return (
		<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2.1" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
			<path d="M7 12.2l5-5 5 5M7 17.8l5-5 5 5" />
		</svg>
	);
}
