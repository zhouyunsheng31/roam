// Roam launcher UI: the phone home desktop (original coast wallpaper), sparse drag-and-drop pages, touch swipe
// paging, original-color wallpapers (presets and local images), avatar switcher and a Dock that opens the host's
// native Programming app.
//
// Pure presentation/interaction: no Pi Roam imports, no navigation, no app registry, no fake chat or fake apps.
// Everything real arrives via LauncherHost (see ./types.ts).

import {
	type CSSProperties,
	type PointerEvent as ReactPointerEvent,
	memo,
	useCallback,
	useEffect,
	useLayoutEffect,
	useMemo,
	useRef,
	useState,
} from "react";
import { AppearanceSheet } from "./AppearanceSheet.tsx";
import { AVATAR_SRC, LAUNCHER_CSS } from "./generated.ts";
import { ExpandGlyph, SlidersGlyph } from "./icons.tsx";
import {
	MAX_PAGES,
	PAGE_CAPACITY,
	addTrailingPage,
	applyDrag,
	createDefaultState,
	dropDrag,
	effectiveWallpaper,
	findApp,
	GRID_COLS,
	emptyPage,
	needsStateMigration,
	reconcilePages,
	resetLayout,
	sanitizeState,
	slotFromPointClamped,
} from "./layout.ts";
import { saveLauncherState } from "./store.ts";
import type {
	AiStatus,
	AvatarId,
	LauncherApp,
	LauncherHost,
	LauncherPage,
	LauncherProps,
	LauncherState,
	LauncherStore,
	Wallpaper,
} from "./types.ts";
import { fileToWallpaper } from "./wallpaper.ts";

const LONG_PRESS_APP_MS = 340;
const LONG_PRESS_WALL_MS = 460;
const LONG_PRESS_AVATAR_MS = 480;
const EDGE_PX = 30;
const EDGE_HOLD_MS = 320;
const SWIPE_SLOP = 10;

const WEEKDAYS = ["日", "一", "二", "三", "四", "五", "六"] as const;

function pad2(n: number): string {
	return String(n).padStart(2, "0");
}
function hhmm(d: Date): string {
	return `${pad2(d.getHours())}:${pad2(d.getMinutes())}`;
}
function dateCn(d: Date): string {
	return `${d.getMonth() + 1}月${d.getDate()}日 星期${WEEKDAYS[d.getDay()]}`;
}

function toneFor(id: string): number {
	let hash = 0;
	for (let i = 0; i < id.length; i++) hash = (hash * 31 + id.charCodeAt(i)) >>> 0;
	return hash % 4;
}

function normalizeAiStatus(status: AiStatus | undefined): Required<AiStatus> {
	if (status === undefined || status === null || typeof status !== "object") return { kind: "idle", label: "" };
	const kinds: readonly string[] = ["idle", "thinking", "working", "error"];
	const kind = kinds.includes(status.kind) ? status.kind : "idle";
	const label = typeof status.label === "string" ? status.label.trim().slice(0, 32) : "";
	return { kind: kind as AiStatus["kind"], label };
}

function aiStatusText(status: Required<AiStatus>): string {
	if (status.label.length > 0) return status.label;
	switch (status.kind) {
		case "thinking":
			return "Roam 正在想…";
		case "working":
			return "Roam 正在忙…";
		case "error":
			return "Roam 遇到问题";
		default:
			return "交给 Roam…";
	}
}

type LauncherBoot = {
	readonly state: LauncherState | null;
	readonly migrated: boolean;
	readonly pending: Promise<unknown> | null;
};

function isPromiseLike(value: unknown): value is PromiseLike<unknown> {
	return (
		value !== null &&
		(typeof value === "object" || typeof value === "function") &&
		typeof (value as PromiseLike<unknown>).then === "function"
	);
}

/**
 * Reads the persisted state synchronously when the store allows it (localStorage, Pi's shared thing bridge):
 * the very first render already paints the real wallpaper (custom included), so cold start and returning from
 * another app never flash the default coast wallpaper. Async stores render a neutral loading surface (never a
 * default wallpaper) until their state resolves.
 */
function bootLauncherState(store: LauncherStore, appIds: readonly string[]): LauncherBoot {
	let raw: unknown;
	try {
		raw = store.load();
	} catch {
		return { state: createDefaultState(appIds), migrated: false, pending: null };
	}
	if (isPromiseLike(raw)) return { state: null, migrated: false, pending: Promise.resolve(raw) };
	const state = raw == null ? createDefaultState(appIds) : sanitizeState(raw, appIds);
	return { state, migrated: raw != null && needsStateMigration(raw), pending: null };
}

type WallLayerProps = {
	readonly kind: "preset" | "custom";
	readonly id: string;
	readonly dataUrl: string;
	readonly source?: string;
};

/**
 * Memoized wallpaper layer: page changes never re-render or restart it. Custom local images render as a real
 * `<img decoding="sync">` (no CSS background decode gap / repaint flash) with the same cover crop as presets.
 */
const WallLayer = memo(function WallLayer({ kind, id, dataUrl, source }: WallLayerProps) {
	if (kind === "custom") {
		return (
			<div className="rl-wall-layer rl-wall-custom" data-roam-wallpaper-layer="custom" data-roam-wallpaper-source={source ?? "custom"}>
				<img
					className="rl-wall-img"
					data-roam-wallpaper-img=""
					src={dataUrl}
					alt=""
					draggable={false}
					decoding="sync"
				/>
			</div>
		);
	}
	return <div className={`rl-wall-layer rl-wall-${id}`} data-roam-wallpaper-layer={id} data-roam-wallpaper-source={source ?? "preset"} />;
});

const MIN_VISIBLE_PAGES = 2;

/** Pages the person can swipe between right now: at least two (a second empty page is always reachable). */
function visiblePageCount(state: LauncherState | null): number {
	const stored = state?.pages.length ?? 1;
	return Math.max(Math.min(stored, MAX_PAGES), MIN_VISIBLE_PAGES);
}

/** Pads a page list with an empty trailing page so a second page is available for swiping / dropping. */
function padVisiblePages(pages: readonly LauncherPage[]): readonly LauncherPage[] {
	if (pages.length >= MIN_VISIBLE_PAGES) return pages;
	return [...pages, emptyPage()];
}

function samePages(a: readonly LauncherPage[], b: readonly LauncherPage[]): boolean {
	if (a.length !== b.length) return false;
	for (let p = 0; p < a.length; p++) {
		if (a[p].length !== b[p].length) return false;
		for (let i = 0; i < PAGE_CAPACITY; i++) {
			if ((a[p][i] ?? null) !== (b[p][i] ?? null)) return false;
		}
	}
	return true;
}

type GridLayout = { readonly left: number; readonly top: number; readonly width: number; readonly height: number };

type PendingAppGesture = {
	readonly kind: "app-pending";
	readonly pointerId: number;
	readonly appId: string;
	readonly pointerType: string;
	readonly startX: number;
	readonly startY: number;
	readonly timer: number;
};
type PendingBgGesture = {
	readonly kind: "bg-pending";
	readonly pointerId: number;
	readonly pointerType: string;
	readonly startX: number;
	readonly startY: number;
	readonly timer: number;
};
type SwipeGesture = {
	readonly kind: "swipe";
	readonly pointerId: number;
	readonly startX: number;
	readonly startY: number;
	readonly startPage: number;
	dx: number;
	lastX: number;
	lastT: number;
	vx: number;
};
type DragGesture = {
	readonly kind: "drag";
	readonly pointerId: number;
	readonly pointerType: string;
	readonly appId: string;
	basePages: (string | null)[][];
	page: number;
	slot: number;
	clientX: number;
	clientY: number;
	grid: GridLayout;
	edge: "left" | "right" | null;
	edgeArmed: boolean;
	edgeTimer: number | null;
};
type Gesture = PendingAppGesture | PendingBgGesture | SwipeGesture | DragGesture;

type DragVisual = {
	readonly appId: string;
	readonly page: number;
	readonly slot: number;
	readonly preview: readonly LauncherPage[];
	readonly x: number;
	readonly y: number;
};

type AvatarPress = {
	readonly pointerId: number;
	readonly startX: number;
	readonly startY: number;
	readonly timer: number;
	fired: boolean;
};

type DotPress = {
	readonly pointerId: number;
	readonly index: number;
	readonly startX: number;
	readonly startY: number;
};

export function Launcher({ host, className }: LauncherProps) {
	const hostRef = useRef(host);
	hostRef.current = host;
	const appsRef = useRef<readonly LauncherApp[]>(host.apps);
	appsRef.current = host.apps;
	const appsById = useMemo(() => new Map(host.apps.map((app) => [app.id, app])), [host.apps]);
	const idsKey = useMemo(() => host.apps.map((app) => app.id).join("\u0000"), [host.apps]);

	const [boot] = useState<LauncherBoot>(() => bootLauncherState(host.store, appsRef.current.map((app) => app.id)));
	const bootStoreRef = useRef(host.store);
	const [state, setState] = useState<LauncherState | null>(boot.state);
	const stateRef = useRef<LauncherState | null>(boot.state);
	const [page, setPage] = useState(0);
	const pageRef = useRef(0);
	const [sheet, setSheet] = useState<null | "appearance">(null);
	const sheetRef = useRef<null | "appearance">(null);
	sheetRef.current = sheet;
	const [drag, setDrag] = useState<DragVisual | null>(null);
	const [swipeDx, setSwipeDx] = useState(0);
	const [swiping, setSwiping] = useState(false);
	const [busy, setBusy] = useState(false);
	const [wallError, setWallError] = useState<string | null>(null);
	const [saveFailed, setSaveFailed] = useState(false);
	const [now, setNow] = useState<Date>(() => new Date());

	const stageRef = useRef<HTMLDivElement | null>(null);
	const gridRefs = useRef<Array<HTMLDivElement | null>>([]);
	const gestureRef = useRef<Gesture | null>(null);
	const dragRef = useRef<DragGesture | null>(null);
	const avatarPressRef = useRef<AvatarPress | null>(null);
	const suppressAvatarClickRef = useRef(false);
	const dotPressRef = useRef<DotPress | null>(null);
	// Long-press opens the sheet while the finger is still down; swallow the click synthesized on release
	// so it cannot hit a wallpaper/avatar/footer control that appeared under the finger.
	const suppressSheetClickRef = useRef(false);
	const suppressSheetClickTimerRef = useRef<number | null>(null);

	const goPage = useCallback((next: number) => {
		const count = visiblePageCount(stateRef.current);
		const clamped = Math.max(0, Math.min(next, count - 1));
		pageRef.current = clamped;
		setPage(clamped);
	}, []);

	// Page dots act on pointer release (not waiting for the synthesized click, which can be dropped under
	// load); the button's click handler still handles keyboard activation (detail === 0).
	const selectPageDot = useCallback((index: number) => {
		if (dragRef.current !== null) return;
		goPage(index);
	}, [goPage]);

	const onDotPointerDown = (event: ReactPointerEvent<HTMLButtonElement>, index: number) => {
		if (event.pointerType === "mouse" && event.button !== 0) return;
		event.stopPropagation();
		dotPressRef.current = { pointerId: event.pointerId, index, startX: event.clientX, startY: event.clientY };
	};
	const onDotPointerUp = (event: ReactPointerEvent<HTMLButtonElement>, index: number) => {
		const press = dotPressRef.current;
		if (press === null || press.pointerId !== event.pointerId || press.index !== index) return;
		dotPressRef.current = null;
		if (event.pointerType === "mouse" && event.button !== 0) return;
		if (Math.hypot(event.clientX - press.startX, event.clientY - press.startY) > 10) return;
		event.stopPropagation();
		selectPageDot(index);
	};
	const onDotPointerCancel = () => {
		dotPressRef.current = null;
	};

	const commit = useCallback((next: LauncherState) => {
		stateRef.current = next;
		setState(next);
		const h = hostRef.current;
		void saveLauncherState(h.store, next).then((ok) => setSaveFailed(!ok));
		h.onStateChange?.(next);
	}, []);

	// --- CSS (constructed stylesheet; CSP style-src friendly) ---
	// useLayoutEffect adopts the sheet synchronously before the first paint, so the first frame after cold
	// start or returning from another app is already fully styled (no unstyled wallpaper/control frame).
	useLayoutEffect(() => {
		const cssSheet = new CSSStyleSheet();
		cssSheet.replaceSync(LAUNCHER_CSS);
		document.adoptedStyleSheets = [...document.adoptedStyleSheets, cssSheet];
		return () => {
			document.adoptedStyleSheets = document.adoptedStyleSheets.filter((item) => item !== cssSheet);
		};
	}, []);

	// --- real clock ---
	useEffect(() => {
		const tick = () => {
			const fn = hostRef.current.now;
			setNow(typeof fn === "function" ? fn() : new Date());
		};
		tick();
		const id = window.setInterval(tick, 10_000);
		return () => window.clearInterval(id);
	}, []);

	// --- persisted state load (sync stores are already applied on the first render; migrate old saves once) ---
	useEffect(() => {
		let cancelled = false;
		const store = host.store;
		const applyRaw = (raw: unknown) => {
			if (cancelled) return;
			const finalIds = appsRef.current.map((app) => app.id);
			const next = raw == null ? createDefaultState(finalIds) : sanitizeState(raw, finalIds);
			stateRef.current = next;
			setState(next);
			pageRef.current = 0;
			setPage(0);
			if (raw != null && needsStateMigration(raw)) {
				void saveLauncherState(store, next).then((ok) => {
					if (!cancelled) setSaveFailed(!ok);
				});
			}
		};
		if (store === bootStoreRef.current) {
			if (boot.pending !== null) {
				void boot.pending.then(applyRaw, () => applyRaw(null));
			} else if (boot.migrated && boot.state !== null) {
				void saveLauncherState(store, boot.state).then((ok) => {
					if (!cancelled) setSaveFailed(!ok);
				});
			}
			return () => {
				cancelled = true;
			};
		}
		// Store identity changed after mount: reload from the new store (async or sync).
		bootStoreRef.current = store;
		let raw: unknown;
		try {
			raw = store.load();
		} catch {
			raw = null;
		}
		if (isPromiseLike(raw)) void Promise.resolve(raw).then(applyRaw, () => applyRaw(null));
		else applyRaw(raw);
		return () => {
			cancelled = true;
		};
	}, [host.store, boot]);

	// --- keep layout in sync with the live app list (existing slots stay put; new apps fill earliest holes) ---
	useEffect(() => {
		const cur = stateRef.current;
		if (cur === null) return;
		const nextPages = reconcilePages(cur.pages, appsRef.current.map((app) => app.id));
		if (!samePages(nextPages, cur.pages)) commit({ ...cur, pages: nextPages });
	}, [idsKey, commit]);

	// --- clamp current page when pages shrink ---
	const pageCount = state?.pages.length ?? 0;
	useEffect(() => {
		if (pageCount === 0) return;
		const visible = Math.max(pageCount, MIN_VISIBLE_PAGES);
		if (pageRef.current > visible - 1) {
			pageRef.current = visible - 1;
			setPage(visible - 1);
		}
	}, [pageCount]);

	// --- Escape closes the sheet ---
	useEffect(() => {
		if (sheet === null) return;
		const onKey = (event: KeyboardEvent) => {
			if (event.key === "Escape") setSheet(null);
		};
		window.addEventListener("keydown", onKey);
		return () => window.removeEventListener("keydown", onKey);
	}, [sheet]);

	// --- cleanup timers on unmount ---
	useEffect(
		() => () => {
			const g = gestureRef.current;
			if (g && (g.kind === "app-pending" || g.kind === "bg-pending")) window.clearTimeout(g.timer);
			const d = dragRef.current;
			if (d?.edgeTimer != null) window.clearTimeout(d.edgeTimer);
			const a = avatarPressRef.current;
			if (a) window.clearTimeout(a.timer);
			dotPressRef.current = null;
			if (suppressSheetClickTimerRef.current != null) {
				window.clearTimeout(suppressSheetClickTimerRef.current);
				suppressSheetClickTimerRef.current = null;
			}
		},
		[],
	);

	// ============================== gestures ==============================

	const clearGesture = () => {
		const g = gestureRef.current;
		if (g && (g.kind === "app-pending" || g.kind === "bg-pending")) window.clearTimeout(g.timer);
		gestureRef.current = null;
	};

	const clearEdgeTimer = (g: DragGesture) => {
		if (g.edgeTimer != null) {
			window.clearTimeout(g.edgeTimer);
			g.edgeTimer = null;
		}
	};

	const armSheetClickSuppression = () => {
		suppressSheetClickRef.current = true;
		if (suppressSheetClickTimerRef.current != null) window.clearTimeout(suppressSheetClickTimerRef.current);
		suppressSheetClickTimerRef.current = null;
	};

	const releaseSheetClickSuppressionSoon = () => {
		if (!suppressSheetClickRef.current) return;
		if (suppressSheetClickTimerRef.current != null) window.clearTimeout(suppressSheetClickTimerRef.current);
		suppressSheetClickTimerRef.current = window.setTimeout(() => {
			suppressSheetClickRef.current = false;
			suppressSheetClickTimerRef.current = null;
		}, 350);
	};

	const pushDragVisual = (g: DragGesture) => {
		const stage = stageRef.current;
		const rect = stage?.getBoundingClientRect();
		const preview = applyDrag(g.basePages, g.appId, g.page, g.slot);
		setDrag({
			appId: g.appId,
			page: g.page,
			slot: g.slot,
			preview,
			x: rect ? g.clientX - rect.left : g.clientX,
			y: rect ? g.clientY - rect.top : g.clientY,
		});
	};

	const startDrag = (appId: string, pointerId: number, pointerType: string, clientX: number, clientY: number) => {
		const cur = stateRef.current;
		const stage = stageRef.current;
		if (cur === null || stage === null) return;
		const loc = findApp(cur.pages, appId);
		if (loc === undefined) return;
		const stageRect = stage.getBoundingClientRect();
		const gridEl = gridRefs.current[loc.page];
		const gridRect = gridEl ? gridEl.getBoundingClientRect() : null;
		// Measure grid geometry relative to the stage; all pages share it, and the measured page is on screen now
		// (page transforms cannot shift it while it is the current page).
		const grid: GridLayout = gridRect
			? {
					left: gridRect.left - stageRect.left,
					top: gridRect.top - stageRect.top,
					width: gridRect.width,
					height: gridRect.height,
				}
			: { left: stageRect.width * 0.1, top: stageRect.height * 0.28, width: stageRect.width * 0.8, height: stageRect.height * 0.42 };
		const g: DragGesture = {
			kind: "drag",
			pointerId,
			pointerType,
			appId,
			basePages: cur.pages.map((p) => p.map((cell) => cell ?? null)),
			page: loc.page,
			slot: loc.slot,
			clientX,
			clientY,
			grid,
			edge: null,
			edgeArmed: true,
			edgeTimer: null,
		};
		dragRef.current = g;
		gestureRef.current = g;
		const preview = applyDrag(g.basePages, appId, g.page, g.slot);
		setDrag({
			appId,
			page: g.page,
			slot: g.slot,
			preview,
			x: clientX - stageRect.left,
			y: clientY - stageRect.top,
		});
	};

	const slotForClientPoint = (g: DragGesture, clientX: number, clientY: number): number => {
		const stageRect = stageRef.current?.getBoundingClientRect();
		if (stageRect === undefined) return g.slot;
		return slotFromPointClamped(
			{
				left: g.grid.left + stageRect.left,
				top: g.grid.top + stageRect.top,
				width: g.grid.width,
				height: g.grid.height,
			},
			clientX,
			clientY,
		);
	};

	const rowForClientY = (g: DragGesture, clientY: number): number => {
		const stageRect = stageRef.current?.getBoundingClientRect();
		if (stageRect === undefined) return 0;
		const rel = (clientY - (stageRect.top + g.grid.top)) / (g.grid.height / 4);
		return Math.max(0, Math.min(3, Math.floor(rel)));
	};

	const flipDragPage = (g: DragGesture, direction: "left" | "right") => {
		if (dragRef.current !== g || g.edgeTimer !== null) return;
		const target = direction === "left" ? g.page - 1 : g.page + 1;
		if (target < 0) return;
		if (target >= g.basePages.length) {
			const extended = addTrailingPage(g.basePages);
			if (extended === null || target >= extended.length) return;
			g.basePages = extended;
			g.page = target;
			g.slot = 0;
		} else {
			const row = rowForClientY(g, g.clientY);
			const col = direction === "right" ? GRID_COLS - 1 : 0;
			g.page = target;
			g.slot = row * GRID_COLS + col;
		}
		g.edge = null;
		g.edgeArmed = false;
		pushDragVisual(g);
	};

	const updateDrag = (g: DragGesture, clientX: number, clientY: number) => {
		g.clientX = clientX;
		g.clientY = clientY;
		g.slot = slotForClientPoint(g, clientX, clientY);
		const stageRect = stageRef.current?.getBoundingClientRect();
		if (stageRect !== null && stageRect !== undefined) {
			const inLeft = clientX < stageRect.left + EDGE_PX;
			const inRight = clientX > stageRect.right - EDGE_PX;
			const edge: "left" | "right" | null = inLeft ? "left" : inRight ? "right" : null;
			if (edge === null) {
				g.edgeArmed = true;
				if (g.edge !== null) {
					clearEdgeTimer(g);
					g.edge = null;
				}
			} else if (edge !== g.edge) {
				clearEdgeTimer(g);
				g.edge = edge;
				if (g.edgeArmed) {
					const canLeft = edge === "left" && g.page > 0;
					const canRight = edge === "right" && (g.page < g.basePages.length - 1 || g.basePages.length < MAX_PAGES);
					if (canLeft || canRight) {
						const dir = edge;
						g.edgeTimer = window.setTimeout(() => {
							if (dragRef.current !== g) return;
							g.edgeTimer = null;
							flipDragPage(g, dir);
						}, EDGE_HOLD_MS);
					}
				}
			}
		}
		pushDragVisual(g);
	};

	const finishDrag = (commitDrag: boolean) => {
		const g = dragRef.current;
		if (g === null) return;
		clearEdgeTimer(g);
		dragRef.current = null;
		if (gestureRef.current === g) gestureRef.current = null;
		setDrag(null);
		if (!commitDrag) return;
		const cur = stateRef.current;
		if (cur === null) return;
		const pages = dropDrag(g.basePages, g.appId, g.page, g.slot);
		if (!samePages(pages, cur.pages)) commit({ ...cur, pages });
		const loc = findApp(pages, g.appId);
		goPage(loc ? loc.page : g.page);
	};

	const beginSwipe = (pointerId: number, startX: number, startY: number, clientX: number, timeStamp: number) => {
		const g: SwipeGesture = {
			kind: "swipe",
			pointerId,
			startX,
			startY,
			startPage: pageRef.current,
			dx: clientX - startX,
			lastX: clientX,
			lastT: timeStamp,
			vx: 0,
		};
		gestureRef.current = g;
		setSwiping(true);
		setSwipeDx(g.dx);
	};

	const onStagePointerDown = (event: ReactPointerEvent<HTMLDivElement>) => {
		if (stateRef.current === null) return;
		if (event.pointerType === "mouse" && event.button !== 0) return;
		const target = event.target as Element | null;
		if (target === null) return;
		if (target.closest(".rl-dock, .rl-dots, .rl-look, .rl-sheet-layer, .rl-ghost")) return;
		const stage = stageRef.current;
		if (stage === null) return;
		const appEl = target.closest(".rl-app") as HTMLElement | null;
		const pointerId = event.pointerId;
		const pointerType = event.pointerType || "mouse";
		const x = event.clientX;
		const y = event.clientY;
		if (appEl !== null && stage.contains(appEl)) {
			const appId = appEl.dataset.roamApp;
			if (appId === undefined) return;
			try {
				stage.setPointerCapture(pointerId);
			} catch {
				// ignore
			}
			const timer = window.setTimeout(() => {
				const g = gestureRef.current;
				if (g === null || g.kind !== "app-pending" || g.pointerId !== pointerId) return;
				gestureRef.current = null;
				startDrag(appId, pointerId, pointerType, x, y);
			}, LONG_PRESS_APP_MS);
			const g: PendingAppGesture = { kind: "app-pending", pointerId, appId, pointerType, startX: x, startY: y, timer };
			gestureRef.current = g;
			return;
		}
		try {
			stage.setPointerCapture(pointerId);
		} catch {
			// ignore
		}
		const timer = window.setTimeout(() => {
			const g = gestureRef.current;
			if (g === null || g.kind !== "bg-pending" || g.pointerId !== pointerId) return;
			gestureRef.current = null;
			setWallError(null);
			armSheetClickSuppression();
			setSheet("appearance");
		}, LONG_PRESS_WALL_MS);
		const g: PendingBgGesture = { kind: "bg-pending", pointerId, pointerType, startX: x, startY: y, timer };
		gestureRef.current = g;
	};

	const onStagePointerMove = (event: ReactPointerEvent<HTMLDivElement>) => {
		const g = gestureRef.current;
		if (g === null || g.pointerId !== event.pointerId) return;
		if (event.cancelable) event.preventDefault();
		if (g.kind === "app-pending") {
			const dx = event.clientX - g.startX;
			const dy = event.clientY - g.startY;
			const dist = Math.hypot(dx, dy);
			if (dist <= 10) return;
			if (g.pointerType === "mouse") {
				if (dist <= 6) return;
				window.clearTimeout(g.timer);
				gestureRef.current = null;
				startDrag(g.appId, g.pointerId, "mouse", event.clientX, event.clientY);
				const d = dragRef.current;
				if (d !== null) updateDrag(d, event.clientX, event.clientY);
				return;
			}
			window.clearTimeout(g.timer);
			gestureRef.current = null;
			const maxPage = visiblePageCount(stateRef.current) - 1;
			if (maxPage >= 1 && Math.abs(dx) > Math.abs(dy) * 1.15 && Math.abs(dx) > 12) {
				beginSwipe(g.pointerId, g.startX, g.startY, event.clientX, event.timeStamp);
			}
			return;
		}
		if (g.kind === "bg-pending") {
			const dx = event.clientX - g.startX;
			const dy = event.clientY - g.startY;
			const dist = Math.hypot(dx, dy);
			if (dist <= SWIPE_SLOP) return;
			window.clearTimeout(g.timer);
			gestureRef.current = null;
			const maxPage = visiblePageCount(stateRef.current) - 1;
			if (maxPage >= 1 && Math.abs(dx) >= Math.abs(dy) * 0.8) {
				beginSwipe(g.pointerId, g.startX, g.startY, event.clientX, event.timeStamp);
			}
			return;
		}
		if (g.kind === "swipe") {
			const dxRaw = event.clientX - g.startX;
			const maxPage = visiblePageCount(stateRef.current) - 1;
			const atEdge = (g.startPage === 0 && dxRaw > 0) || (g.startPage >= maxPage && dxRaw < 0);
			const dt = Math.max(1, event.timeStamp - g.lastT);
			g.vx = (event.clientX - g.lastX) / dt;
			g.lastX = event.clientX;
			g.lastT = event.timeStamp;
			g.dx = dxRaw;
			setSwipeDx(atEdge ? dxRaw * 0.32 : dxRaw);
			return;
		}
		if (g.kind === "drag") {
			updateDrag(g, event.clientX, event.clientY);
		}
	};

	const finishSwipe = (event: ReactPointerEvent<HTMLDivElement>, cancelled: boolean) => {
		const g = gestureRef.current;
		if (g === null || g.kind !== "swipe" || g.pointerId !== event.pointerId) return;
		gestureRef.current = null;
		let target = g.startPage;
		if (!cancelled) {
			const width = stageRef.current?.getBoundingClientRect().width ?? 360;
			const pages = visiblePageCount(stateRef.current);
			const threshold = Math.min(72, width * 0.2);
			const raw = g.dx;
			const fling = Math.abs(g.vx) > 0.35 && Math.abs(raw) > 28;
			if (raw < 0 && (raw < -threshold || (fling && g.vx < 0))) target = Math.min(pages - 1, g.startPage + 1);
			else if (raw > 0 && (raw > threshold || (fling && g.vx > 0))) target = Math.max(0, g.startPage - 1);
		}
		setSwiping(false);
		setSwipeDx(0);
		if (target !== pageRef.current) goPage(target);
	};

	const onStagePointerUp = (event: ReactPointerEvent<HTMLDivElement>) => {
		if (suppressSheetClickRef.current) releaseSheetClickSuppressionSoon();
		const g = gestureRef.current;
		if (g === null || g.pointerId !== event.pointerId) return;
		if (g.kind === "app-pending") {
			window.clearTimeout(g.timer);
			gestureRef.current = null;
			hostRef.current.openApp(g.appId);
			return;
		}
		if (g.kind === "bg-pending") {
			window.clearTimeout(g.timer);
			gestureRef.current = null;
			return;
		}
		if (g.kind === "swipe") {
			finishSwipe(event, false);
			return;
		}
		if (g.kind === "drag") {
			finishDrag(true);
		}
	};

	const onStagePointerCancel = (event: ReactPointerEvent<HTMLDivElement>) => {
		if (suppressSheetClickRef.current) releaseSheetClickSuppressionSoon();
		const g = gestureRef.current;
		if (g === null || g.pointerId !== event.pointerId) return;
		if (g.kind === "app-pending" || g.kind === "bg-pending") {
			window.clearTimeout(g.timer);
			gestureRef.current = null;
			return;
		}
		if (g.kind === "swipe") {
			finishSwipe(event, true);
			return;
		}
		if (g.kind === "drag") finishDrag(false);
	};

	// ============================== dock avatar long-press ==============================

	const onAvatarPointerDown = (event: ReactPointerEvent<HTMLButtonElement>) => {
		if (event.pointerType === "mouse" && event.button !== 0) return;
		if (avatarPressRef.current !== null) window.clearTimeout(avatarPressRef.current.timer);
		const pointerId = event.pointerId;
		const startX = event.clientX;
		const startY = event.clientY;
		const press: AvatarPress = {
			pointerId,
			startX,
			startY,
			fired: false,
			timer: window.setTimeout(() => {
				if (avatarPressRef.current !== press) return;
				press.fired = true;
				setWallError(null);
				armSheetClickSuppression();
				setSheet("appearance");
			}, LONG_PRESS_AVATAR_MS),
		};
		avatarPressRef.current = press;
	};
	const onAvatarPointerMove = (event: ReactPointerEvent<HTMLButtonElement>) => {
		const press = avatarPressRef.current;
		if (press === null || press.pointerId !== event.pointerId) return;
		if (Math.hypot(event.clientX - press.startX, event.clientY - press.startY) > 8) {
			window.clearTimeout(press.timer);
			avatarPressRef.current = null;
		}
	};
	const onAvatarPointerUp = (event: ReactPointerEvent<HTMLButtonElement>) => {
		const press = avatarPressRef.current;
		if (press === null || press.pointerId !== event.pointerId) return;
		window.clearTimeout(press.timer);
		avatarPressRef.current = null;
		if (press.fired) {
			suppressAvatarClickRef.current = true;
			window.setTimeout(() => {
				suppressAvatarClickRef.current = false;
			}, 180);
		}
	};
	const onAvatarClick = () => {
		if (suppressAvatarClickRef.current) {
			suppressAvatarClickRef.current = false;
			return;
		}
		if (sheetRef.current !== null) return;
		hostRef.current.openProgramming();
	};

	// ============================== appearance actions ==============================

	const setAvatar = (avatar: AvatarId) => {
		const cur = stateRef.current;
		if (cur === null || cur.avatar === avatar) return;
		commit({ ...cur, avatar });
		hostRef.current.onAvatarChange?.(avatar);
	};
	const setWallpaper = (wallpaper: Wallpaper) => {
		const cur = stateRef.current;
		if (cur === null) return;
		commit({ ...cur, wallpaper });
	};
	const pickWallpaperFile = async (file: File) => {
		setBusy(true);
		setWallError(null);
		try {
			const result = await fileToWallpaper(file);
			const cur = stateRef.current;
			if (cur === null) return;
			commit({ ...cur, wallpaper: { kind: "custom", dataUrl: result.dataUrl, name: result.name } });
		} catch (error) {
			setWallError(error instanceof Error ? error.message : "图片处理失败");
		} finally {
			setBusy(false);
		}
	};
	const resetLayoutToDefault = () => {
		const cur = stateRef.current;
		if (cur === null) return;
		const next = resetLayout(cur, appsRef.current.map((app) => app.id));
		commit(next);
		goPage(0);
	};
	const openAppearance = () => {
		setWallError(null);
		setSheet("appearance");
	};
	const closeSheet = () => {
		setWallError(null);
		setSheet(null);
	};

	// ============================== render ==============================

	const activeStatus = normalizeAiStatus(host.aiStatus);
	const statusText = aiStatusText(activeStatus);
	const liveState = state;
	if (liveState === null) {
		// Async store still loading: neutral surface only — never paint the default coast wallpaper first.
		return (
			<div className={`roam-launcher ${className ?? ""}`.trim()} data-roam-launcher="" data-ready="false" data-roam-theme="A" data-roam-avatar="roam" data-roam-ai-status={activeStatus.kind}>
				<div className="rl-stage" data-theme="A" data-wallpaper-custom="false">
					<div className="rl-wall" aria-hidden="true" data-roam-wallpaper-pending="" />
				</div>
			</div>
		);
	}

	const displayPages: readonly LauncherPage[] = padVisiblePages(drag ? drag.preview : liveState.pages);
	const currentPage = drag ? drag.page : Math.min(page, displayPages.length - 1);
	const effective = effectiveWallpaper(liveState);
	const wallpaperAttr = effective.kind === "preset" ? effective.id : "custom";
	const avatarSrc = AVATAR_SRC[liveState.avatar] ?? AVATAR_SRC.roam;
	const isCustomWall = effective.kind === "custom";

	const pageEls = displayPages.map((cells, pageIndex) => {
		const offset = pageIndex - currentPage;
		const isCurrent = pageIndex === currentPage;
		const transform = `translate3d(calc(${offset} * 100% + ${swipeDx}px), 0, 0)`;
		const style: CSSProperties = { transform };
		return (
			<section
				key={pageIndex}
				className={`rl-page ${isCurrent ? "is-current" : ""} ${!swiping && drag === null ? "is-animating" : ""}`}
				style={style}
				data-roam-page={pageIndex}
				data-page-index={pageIndex}
				aria-label={`第 ${pageIndex + 1} 页`}
				aria-hidden={!isCurrent}
			>
				<div
					className="rl-grid"
					ref={(el) => {
						gridRefs.current[pageIndex] = el;
					}}
				>
					{cells.map((appId, slot) => {
						if (appId === null || appId === undefined) return null;
						const app = appsById.get(appId);
						if (app === undefined) return null;
						const row = Math.floor(slot / GRID_COLS);
						const col = slot % GRID_COLS;
						const dragging = drag !== null && drag.appId === appId;
						return (
							<button
								key={appId}
								type="button"
								className={`rl-app ${dragging ? "is-drag-source" : ""}`}
								data-roam-app={app.id}
								data-slot={slot}
								data-page={pageIndex}
								style={{ gridRow: row + 1, gridColumn: col + 1 }}
								aria-label={app.title}
								aria-keyshortcuts={undefined}
								tabIndex={isCurrent ? 0 : -1}
								onClick={(event) => {
									if (event.detail === 0) hostRef.current.openApp(app.id);
								}}
							>
								<span
									className="rl-tile"
									data-tone={toneFor(app.id)}
									style={app.tint ? { background: app.tint } : undefined}
								>
									<span className="rl-icon">
										{app.icon ?? <span className="rl-icon-fallback">{Array.from(app.title)[0] ?? "·"}</span>}
									</span>
								</span>
								<span className="rl-app-label">{app.title}</span>
							</button>
						);
					})}
				</div>
			</section>
		);
	});

	const ghostApp = drag ? appsById.get(drag.appId) : undefined;

	return (
		<div
			className={`roam-launcher ${className ?? ""}`.trim()}
			data-roam-launcher=""
			data-ready="true"
			data-roam-theme={liveState.theme}
			data-roam-avatar={liveState.avatar}
			data-roam-wallpaper-kind={effective.kind}
			data-roam-wallpaper={wallpaperAttr}
			data-roam-current-page={currentPage}
			data-roam-pages={displayPages.length}
			data-roam-sheet={sheet ?? "closed"}
			data-roam-ai-status={activeStatus.kind}
			data-roam-dragging={drag ? drag.appId : undefined}
		>
			<div
				ref={stageRef}
				className="rl-stage"
				data-theme={liveState.theme}
				data-wallpaper-custom={isCustomWall ? "true" : "false"}
				onPointerDown={onStagePointerDown}
				onPointerMove={onStagePointerMove}
				onPointerUp={onStagePointerUp}
				onPointerCancel={onStagePointerCancel}
				onClickCapture={(event) => {
					if (!suppressSheetClickRef.current) return;
					suppressSheetClickRef.current = false;
					if (suppressSheetClickTimerRef.current != null) {
						window.clearTimeout(suppressSheetClickTimerRef.current);
						suppressSheetClickTimerRef.current = null;
					}
					event.preventDefault();
					event.stopPropagation();
				}}
				onContextMenu={(event) => event.preventDefault()}
			>
				<div className="rl-wall" aria-hidden="true">
					<WallLayer
						kind={isCustomWall ? "custom" : "preset"}
						id={effective.kind === "preset" ? effective.id : ""}
						dataUrl={effective.kind === "custom" ? effective.dataUrl : ""}
						source={effective.kind === "custom" ? "custom" : "preset"}
					/>
				</div>

				<header className="rl-head-a" aria-label="当前时间日期">
					<div className="rl-a-clock">{hhmm(now)}</div>
					<div className="rl-a-date">{dateCn(now)}</div>
				</header>

				<button
					type="button"
					className="rl-look"
					data-roam-appearance-open=""
					aria-label="桌面设置：壁纸、形象"
					onClick={openAppearance}
				>
					<SlidersGlyph />
				</button>

				<main className="rl-pages" aria-label="桌面应用">
					{pageEls}
				</main>

				<nav className={`rl-dots ${displayPages.length <= 1 ? "is-single" : ""}`} aria-label="桌面页面">
					{displayPages.map((_, index) => (
						<button
							key={index}
							type="button"
							className="rl-dot"
							aria-label={`第 ${index + 1} 页`}
							aria-current={index === currentPage ? "true" : undefined}
							onPointerDown={(event) => onDotPointerDown(event, index)}
							onPointerUp={(event) => onDotPointerUp(event, index)}
							onPointerCancel={onDotPointerCancel}
							onClick={(event) => {
								if (event.detail === 0) selectPageDot(index);
							}}
						>
							<i />
						</button>
					))}
				</nav>

				<footer className="rl-dock" data-roam-dock="" data-ai-status={activeStatus.kind}>
					<button
						type="button"
						className="rl-dock-ava"
						data-roam-open-programming=""
						data-roam-dock-avatar=""
						data-ai-status={activeStatus.kind}
						aria-label={`打开 Roam 编程 · ${statusText}`}
						onPointerDown={onAvatarPointerDown}
						onPointerMove={onAvatarPointerMove}
						onPointerUp={onAvatarPointerUp}
						onPointerCancel={onAvatarPointerUp}
						onClick={onAvatarClick}
						onContextMenu={(event) => event.preventDefault()}
					>
						<img alt="" src={avatarSrc} draggable={false} />
						<span className="rl-ai-dot" data-status={activeStatus.kind} aria-hidden="true" />
						{activeStatus.kind === "thinking" || activeStatus.kind === "working" ? (
							<span className="rl-ai-ring" aria-hidden="true" />
						) : null}
					</button>
					<span className="rl-dock-sep" aria-hidden="true" />
					<button
						type="button"
						className="rl-dock-field"
						data-roam-dock-field=""
						data-roam-open-programming=""
						aria-label={`打开 Roam 编程 · ${statusText}`}
						onClick={() => hostRef.current.openProgramming()}
					>
						<span data-roam-dock-label="" data-roam-ai-label={activeStatus.kind}>{statusText}</span>
					</button>
					<button
						type="button"
						className="rl-dock-expand"
						data-roam-open-programming=""
						data-roam-dock-expand=""
						aria-label={`向上展开 Roam 编程 · ${statusText}`}
						onClick={() => hostRef.current.openProgramming()}
					>
						<ExpandGlyph />
					</button>
				</footer>

				{drag !== null && ghostApp !== undefined && (
					<div
						className="rl-ghost"
						aria-hidden="true"
						style={{ left: drag.x, top: drag.y }}
					>
						<span className="rl-tile" data-tone={toneFor(ghostApp.id)} style={ghostApp.tint ? { background: ghostApp.tint } : undefined}>
							<span className="rl-icon">
								{ghostApp.icon ?? <span className="rl-icon-fallback">{Array.from(ghostApp.title)[0] ?? "·"}</span>}
							</span>
						</span>
						<span className="rl-app-label">{ghostApp.title}</span>
					</div>
				)}

				{sheet === "appearance" && (
					<AppearanceSheet
						state={liveState}
						busy={busy}
						error={wallError}
						saveFailed={saveFailed}
						onClose={closeSheet}
						onAvatar={setAvatar}
						onWallpaper={setWallpaper}
						onPickFile={(file) => {
							void pickWallpaperFile(file);
						}}
						onResetLayout={resetLayoutToDefault}
					/>
				)}
			</div>
		</div>
	);
}
