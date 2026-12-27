import assert from "node:assert/strict";
import { test } from "node:test";
import {
	GRID_COLS,
	MAX_PAGES,
	PAGE_CAPACITY,
	addTrailingPage,
	applyDrag,
	createDefaultState,
	dropDrag,
	DEFAULT_WALLPAPER_PRESET,
	effectiveWallpaper,
	findApp,
	firstEmptySlot,
	legacyWallpaperForTheme,
	needsStateMigration,
	packApps,
	reconcilePages,
	resetLayout,
	sanitizeState,
	sanitizeWallpaper,
	slotFromPoint,
	slotFromPointClamped,
} from "../src/layout.ts";

const slots = (page) => Array.from({ length: PAGE_CAPACITY }, (_, i) => page[i] ?? null);
const defaultPage = () => Array.from({ length: PAGE_CAPACITY }, () => null);

test("default state: theme A (internal), avatar roam, coast preset wallpaper, sparse 16-cell pages", () => {
	const s = createDefaultState(["coding", "settings"]);
	assert.equal(s.theme, "A");
	assert.equal(s.avatar, "roam");
	assert.equal(DEFAULT_WALLPAPER_PRESET, "coast");
	assert.deepEqual(s.wallpaper, { kind: "preset", id: "coast" });
	assert.equal(s.pages.length, 1);
	assert.equal(s.pages[0].length, PAGE_CAPACITY);
	assert.equal(s.pages[0][0], "coding");
	assert.equal(s.pages[0][1], "settings");
	assert.equal(s.pages[0][2], null);
	assert.deepEqual(findApp(s.pages, "settings"), { page: 0, slot: 1 });
});

test("dragging an icon to an empty slot keeps it there (no compaction back to the top-left)", () => {
	const base = packApps(["a", "b"]);
	const preview = applyDrag(base, "a", 0, 10);
	assert.equal(preview[0][10], "a");
	assert.equal(preview[0][0], null);
	assert.equal(preview[0][1], "b");
	const dropped = dropDrag(base, "a", 0, 10);
	assert.equal(dropped[0][10], "a");
	assert.equal(dropped[0][0], null);
	assert.equal(dropped[0][1], "b");
	assert.deepEqual(findApp(dropped, "a"), { page: 0, slot: 10 });
	assert.deepEqual(findApp(dropped, "b"), { page: 0, slot: 1 });
});

test("dragging onto an occupied slot swaps the two icons (the other makes way across holes)", () => {
	const base = packApps(["a", "b"]);
	// first move a to slot 10, then drag b onto a's slot
	const moved = dropDrag(base, "a", 0, 10);
	const swapped = dropDrag(moved, "b", 0, 10);
	assert.equal(swapped[0][10], "b");
	assert.equal(swapped[0][1], "a");
	assert.equal(swapped[0][0], null);
});

test("with only two apps, a drag to the right edge creates a second page and keeps both pages", () => {
	const base = packApps(["a", "b"]);
	const extended = addTrailingPage(base);
	assert.equal(extended.length, 2);
	const preview = applyDrag(extended, "a", 1, 0);
	assert.equal(preview[0][1], "b");
	assert.equal(preview[0][0], null);
	assert.equal(preview[1][0], "a");
	const dropped = dropDrag(extended, "a", 1, 0);
	assert.equal(dropped.length, 2);
	assert.equal(dropped[0][1], "b");
	assert.equal(dropped[1][0], "a");
	assert.deepEqual(findApp(dropped, "a"), { page: 1, slot: 0 });
});

test("cross-page swap moves the displaced icon to the dragged icon's origin page/slot", () => {
	const base = packApps(["a", "b", "c"]);
	// drag c from page 0 slot 2 to page 1 slot 5 first
	const toPage1 = dropDrag([...addTrailingPage(base)], "c", 1, 5);
	assert.equal(toPage1[1][5], "c");
	const swapped = dropDrag(toPage1, "a", 1, 5);
	// a took page1 slot5, c went to page0 slot0 (a's origin)
	assert.equal(swapped[1][5], "a");
	assert.equal(swapped[0][0], "c");
	assert.equal(swapped[0][1], "b");
});

test("dropping the only app of a page onto a new page drops the now-empty source page", () => {
	const base = packApps(["a"]);
	const extended = addTrailingPage(base);
	const dropped = dropDrag(extended, "a", 1, 7);
	assert.equal(dropped.length, 1);
	assert.equal(dropped[0][7], "a");
});

test("sparse layout with 2 apps: dragging b into an empty slot on page 2 works and survives sanitize", () => {
	const withTwo = (() => {
		const base = packApps(["a", "b"]);
		const twoPages = dropDrag([...addTrailingPage(base)], "a", 1, 12);
		return dropDrag(twoPages, "b", 0, 9);
	})();
	assert.equal(withTwo.length, 2);
	assert.equal(withTwo[0][9], "b");
	assert.equal(withTwo[0][0], null);
	assert.equal(withTwo[1][12], "a");
	const stored = JSON.parse(JSON.stringify({ schema: 1, theme: "C", avatar: "blue", wallpaper: { kind: "theme" }, pages: withTwo }));
	const restored = sanitizeState(stored, ["b", "a"]); // host order changed; positions must stay
	assert.equal(restored.pages.length, 2);
	assert.equal(restored.pages[0][9], "b");
	assert.equal(restored.pages[1][12], "a");
	// old theme C + follow-theme wallpaper migrates to the single desktop (A) with midnight preserved
	assert.equal(restored.theme, "A");
	assert.deepEqual(restored.wallpaper, { kind: "preset", id: "midnight" });
	assert.equal(restored.avatar, "blue");
});

test("reconcile keeps existing holes and appends new apps into the earliest empty cells", () => {
	const sparse = defaultPage();
	sparse[5] = "a";
	sparse[10] = "b";
	const next = reconcilePages([sparse], ["a", "b", "c", "d"]);
	assert.equal(next.length, 1);
	assert.equal(next[0][5], "a");
	assert.equal(next[0][10], "b");
	assert.equal(next[0][0], "c");
	assert.equal(next[0][1], "d");
});

test("reconcile removes apps no longer in the host list without shifting others", () => {
	const sparse = defaultPage();
	sparse[0] = "gone";
	sparse[3] = "keep";
	sparse[11] = "also";
	const next = reconcilePages([sparse], ["keep", "also"]);
	assert.equal(next[0][0], null);
	assert.equal(next[0][3], "keep");
	assert.equal(next[0][11], "also");
	assert.equal(findApp(next, "keep")?.slot, 3);
});

test("normalization dedupes, drops empty pages, tolerates legacy dense arrays", () => {
	const legacy = sanitizeState(
		{ schema: 1, theme: "B", pages: [["a", "b"], [], ["b", "c", "zzz"]] },
		["a", "b", "c"],
	);
	assert.equal(legacy.pages.length, 2);
	assert.equal(legacy.pages[0][0], "a");
	assert.equal(legacy.pages[0][1], "b");
	assert.equal(legacy.pages[1][0], null); // b was deduped, c keeps its sparse cell
	assert.equal(legacy.pages[1][1], "c");
	assert.equal(legacy.pages[1][2], null);
	assert.equal(legacy.pages.flat().filter((x) => x === "b").length, 1);
	assert.equal(legacy.theme, "A");
	assert.deepEqual(legacy.wallpaper, { kind: "preset", id: "paper" });
});

test("garbage state falls back to defaults; malformed wallpaper falls back to coast preset", () => {
	const s = sanitizeState({ theme: "Z", avatar: "nope", wallpaper: { kind: "custom", dataUrl: "http://evil" }, pages: "nope" }, ["a"]);
	assert.equal(s.theme, "A");
	assert.equal(s.avatar, "roam");
	assert.deepEqual(s.wallpaper, { kind: "preset", id: "coast" });
	assert.deepEqual(findApp(s.pages, "a"), { page: 0, slot: 0 });
	assert.deepEqual(sanitizeWallpaper({ kind: "preset", id: "coast" }), { kind: "preset", id: "coast" });
	assert.deepEqual(sanitizeWallpaper({ kind: "custom", dataUrl: "data:image/jpeg;base64,AAAA" }), {
		kind: "custom",
		dataUrl: "data:image/jpeg;base64,AAAA",
	});
	assert.deepEqual(sanitizeWallpaper(null), { kind: "preset", id: "coast" });
	assert.deepEqual(sanitizeWallpaper(undefined), { kind: "preset", id: "coast" });
});

test("old follow-theme wallpaper maps by legacy theme: A→coast, B→paper, C→midnight", () => {
	assert.equal(legacyWallpaperForTheme("A"), "coast");
	assert.equal(legacyWallpaperForTheme("B"), "paper");
	assert.equal(legacyWallpaperForTheme("C"), "midnight");
	assert.equal(legacyWallpaperForTheme("Z"), "coast");
	assert.deepEqual(sanitizeWallpaper({ kind: "theme" }), { kind: "preset", id: "coast" });
	assert.deepEqual(sanitizeWallpaper({ kind: "theme" }, "B"), { kind: "preset", id: "paper" });
	assert.deepEqual(sanitizeWallpaper({ kind: "theme" }, "C"), { kind: "preset", id: "midnight" });
	assert.deepEqual(sanitizeWallpaper({ kind: "theme" }, "A"), { kind: "preset", id: "coast" });
});

test("legacy B/C saved states migrate to theme A, preserve custom/preset wallpaper, avatar and sparse layout", () => {
	const layout = defaultPage();
	layout[3] = "coding";
	layout[10] = "settings";
	const custom = { kind: "custom", dataUrl: "data:image/jpeg;base64,AAAA", name: "mine.jpg" };
	const cases = [
		{
			raw: { schema: 1, theme: "B", avatar: "orange", wallpaper: { kind: "theme" }, pages: [layout] },
			wallpaper: { kind: "preset", id: "paper" },
			avatar: "orange",
		},
		{
			raw: { schema: 1, theme: "C", avatar: "blue", wallpaper: { kind: "theme" }, pages: [layout] },
			wallpaper: { kind: "preset", id: "midnight" },
			avatar: "blue",
		},
		{
			raw: { schema: 1, theme: "B", avatar: "blue", wallpaper: custom, pages: [layout] },
			wallpaper: custom,
			avatar: "blue",
		},
		{
			raw: { schema: 1, theme: "C", avatar: "orange", wallpaper: { kind: "preset", id: "coast" }, pages: [layout] },
			wallpaper: { kind: "preset", id: "coast" },
			avatar: "orange",
		},
	];
	for (const c of cases) {
		const s = sanitizeState(c.raw, ["coding", "settings"]);
		assert.equal(s.schema, 1);
		assert.equal(s.theme, "A");
		assert.equal(s.avatar, c.avatar);
		assert.deepEqual(s.wallpaper, c.wallpaper);
		assert.equal(s.pages[0][3], "coding");
		assert.equal(s.pages[0][10], "settings");
		assert.equal(s.pages[0][0], null);
	}
	assert.deepEqual(sanitizeState({ theme: "A", wallpaper: { kind: "theme" } }, []).wallpaper, { kind: "preset", id: "coast" });
});

test("needsStateMigration flags only legacy/pre-single-desktop saves", () => {
	assert.equal(needsStateMigration({ schema: 1, theme: "A", wallpaper: { kind: "preset", id: "coast" }, avatar: "roam", pages: [] }), false);
	assert.equal(needsStateMigration({ schema: 1, theme: "A", wallpaper: { kind: "custom", dataUrl: "data:image/jpeg;base64,AA" }, avatar: "roam", pages: [] }), false);
	assert.equal(needsStateMigration(null), false);
	assert.equal(needsStateMigration({ schema: 1, theme: "A", wallpaper: { kind: "theme" } }), true);
	assert.equal(needsStateMigration({ schema: 1, theme: "B", wallpaper: { kind: "preset", id: "coast" } }), true);
	assert.equal(needsStateMigration({ schema: 1, theme: "C", wallpaper: { kind: "custom", dataUrl: "data:image/jpeg;base64,AA" } }), true);
	assert.equal(needsStateMigration({ schema: 1, theme: "A" }), true);
});

test("effective wallpaper resolves legacy theme-follow inputs but keeps explicit preset/custom", () => {
	const s = createDefaultState();
	assert.deepEqual(effectiveWallpaper(s), { kind: "preset", id: "coast" });
	assert.deepEqual(effectiveWallpaper({ ...s, theme: "A", wallpaper: { kind: "theme" } }), { kind: "preset", id: "coast" });
	assert.deepEqual(effectiveWallpaper({ ...s, theme: "B", wallpaper: { kind: "theme" } }), { kind: "preset", id: "paper" });
	assert.deepEqual(effectiveWallpaper({ ...s, theme: "C", wallpaper: { kind: "theme" } }), { kind: "preset", id: "midnight" });
	assert.deepEqual(effectiveWallpaper({ ...s, theme: "C", wallpaper: { kind: "preset", id: "coast" } }), { kind: "preset", id: "coast" });
	const custom = { kind: "custom", dataUrl: "data:image/png;base64,AA", name: "mine.png" };
	assert.deepEqual(effectiveWallpaper({ ...s, wallpaper: custom }), custom);
});

test("resetLayout packs apps densely again and keeps avatar/wallpaper with theme fixed A", () => {
	const sparse = defaultPage();
	sparse[13] = "a";
	const state = { schema: 1, theme: "C", avatar: "orange", wallpaper: { kind: "preset", id: "coast" }, pages: [sparse] };
	const reset = resetLayout(state, ["a", "b"]);
	assert.equal(reset.pages[0][0], "a");
	assert.equal(reset.pages[0][1], "b");
	assert.equal(reset.pages[0][13], null);
	assert.equal(reset.theme, "A");
	assert.equal(reset.avatar, "orange");
	assert.deepEqual(reset.wallpaper, { kind: "preset", id: "coast" });
});

test("more than 16 apps spill onto later pages; addTrailingPage respects the cap", () => {
	const ids = Array.from({ length: 18 }, (_, i) => `app${i}`);
	const pages = packApps(ids);
	assert.equal(pages.length, 2);
	assert.equal(pages[0][15], "app15");
	assert.equal(pages[1][0], "app16");
	assert.equal(pages[1][1], "app17");
	assert.equal(firstEmptySlot(pages[1]), 2);
	assert.equal(pages[0].length, PAGE_CAPACITY);
	assert.equal(MAX_PAGES > 2, true);
	let many = packApps(ids);
	while (many.length < MAX_PAGES) many = addTrailingPage(many);
	assert.equal(addTrailingPage(many), null);
});

test("slotFromPoint maps 4×4 cells and clamps outside the grid", () => {
	const rect = { left: 100, top: 200, width: 400, height: 320 };
	const corner = slotFromPoint(rect, 100, 200);
	assert.deepEqual(corner, { row: 0, col: 0, index: 0 });
	const last = slotFromPoint(rect, 499, 519);
	assert.deepEqual(last, { row: 3, col: 3, index: 15 });
	assert.equal(GRID_COLS, 4);
	assert.equal(slotFromPointClamped(rect, -500, 999), 12); // left edge, below grid → row 3 col 0
	assert.equal(slotFromPointClamped(rect, 900, -100), 3); // right edge, above grid → row 0 col 3
});
