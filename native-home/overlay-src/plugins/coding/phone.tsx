// Roam Coding phone shell: a real Pi Roam phone view, not a second
// chat. Top bar circles are native controls (rail menu, command-menu search, real appearance preference, account);
// the big white panel holds the real StartComposer or SessionFrame; the capsule is the native ModelPicker; the
// floating composer is Pi's real Composer (attach / contenteditable / send); the bottom nav has three merged real
// destinations (Home, the native sessions/projects drawer, Pi Settings). Pulling down (or the Home button) folds the
// real page back to where it opened from; the top bar and shell use the person's chosen theme color.

import { PI_WORKSPACE } from "@earendil-works/pi-roam/v1";
import { HomeApp, HomeStateKind, SettingsApp, themeColorOption } from "@earendil-works/pi-roam/v1/home";
import {
	ChatBubbleIcon,
	createPortal,
	HomeIcon,
	homePath,
	navigate,
	SettingsIcon,
	useAction,
	useLinkHref,
	useThing,
	useThings,
} from "@earendil-works/pi-roam/v1/web";
import { Theme } from "@earendil-works/pi-roam/v1/web/chrome";
import { usePreference } from "@earendil-works/pi-roam/v1/web/preferences";
import { type ReactNode, useCallback, useEffect, useLayoutEffect, useRef, useState } from "react";
import { ROAM_MARK_SRC } from "./roam-mark.ts";
import styles from "./phone.module.css";

/** A natural, time-of-day greeting for the phone hero (not a person's message; a real local clock). */
export function greetingFor(date: Date): string {
	const hour = date.getHours();
	if (hour >= 5 && hour < 11) return "早上好，今天想做点什么？";
	if (hour >= 11 && hour < 14) return "中午好，想做点什么？";
	if (hour >= 14 && hour < 18) return "下午好，今天想做点什么？";
	if (hour >= 18 && hour < 23) return "晚上好，想做点什么？";
	return "夜深了，想做点什么？";
}

function SunIcon() {
	return (
		<svg width="20" height="20" viewBox="0 0 24 24" fill="none" aria-hidden="true" focusable="false">
			<circle cx="12" cy="12" r="4.1" stroke="currentColor" strokeWidth="1.7" />
			<path
				d="M12 2.8v2.4M12 18.8v2.4M2.8 12h2.4M18.8 12h2.4M5.5 5.5l1.7 1.7M16.8 16.8l1.7 1.7M18.5 5.5l-1.7 1.7M7.2 16.8l-1.7 1.7"
				stroke="currentColor"
				strokeWidth="1.7"
				strokeLinecap="round"
			/>
		</svg>
	);
}

function MoonIcon() {
	return (
		<svg width="20" height="20" viewBox="0 0 24 24" fill="none" aria-hidden="true" focusable="false">
			<path
				d="M20.2 14.6A8.4 8.4 0 0 1 9.4 3.8 8.4 8.4 0 1 0 20.2 14.6Z"
				stroke="currentColor"
				strokeWidth="1.7"
				strokeLinejoin="round"
			/>
		</svg>
	);
}

/** The real appearance preference control in the phone top bar (system → light → dark → system). */
export function PhoneThemeToggle() {
	const [theme, set] = usePreference(Theme);
	const action = useAction();
	const next = theme === "system" ? "light" : theme === "light" ? "dark" : "system";
	const state = theme === "system" ? "跟随系统" : theme === "light" ? "浅色" : "深色";
	const nextLabel = next === "system" ? "跟随系统" : next === "light" ? "浅色" : "深色";
	return (
		<button
			type="button"
			className={styles.roundButton}
			data-roam-phone-theme=""
			data-theme-state={theme}
			aria-label={`外观：${state}，点击切换到${nextLabel}`}
			title={`外观：${state}`}
			onClick={() => {
				action.run((ctx) => set(next, ctx));
			}}
		>
			{theme === "dark" ? <MoonIcon /> : <SunIcon />}
		</button>
	);
}

/** The centered Roam mark and natural greeting at the top of the phone start screen. */
export function PhoneStartHero() {
	const [greeting] = useState(() => greetingFor(new Date()));
	return (
		<div className={styles.hero} data-roam-hero="" data-roam-phone-pull-zone="">
			<img
				className={styles.heroMark}
				src={ROAM_MARK_SRC}
				alt=""
				draggable={false}
				data-roam-mark=""
			/>
			<h2 className={styles.heroGreeting} data-roam-greeting="">
				{greeting}
			</h2>
		</div>
	);
}

/* ---------- Theme color for the phone Coding top bar and shell ---------- */

const FALLBACK_TINT = "hsl(203 58% 91%)";
const THEME_COLOR_CACHE_KEY = "roam.coding.theme-color";

function readCachedThemeColor(): string | null {
	try {
		const raw = sessionStorage.getItem(THEME_COLOR_CACHE_KEY);
		if (raw === null) return null;
		const option = themeColorOption(raw);
		return option.id === raw ? raw : null;
	} catch {
		return null;
	}
}

function applyThemeColor(root: HTMLElement, id: string): void {
	const option = themeColorOption(id);
	root.style.setProperty("--roam-theme-color-light", option.light);
	root.style.setProperty("--roam-theme-color-dark", option.dark);
	root.style.setProperty("--roam-theme-color-accent", option.accent);
	root.dataset.roamCodingTheme = option.id;
}

/**
 * Reads the shared desktop state's theme color and exposes its light/dark surfaces as CSS variables on <html>.
 * The Coding top bar (and the stage behind its white panel) uses them; wallpapers are never sampled for it.
 */
function useHomeThemeColor(): void {
	const listed = useThings(PI_WORKSPACE, { kind: HomeStateKind });
	const listedRow = listed.kind === "ready" ? listed.rows.find((row) => row.kind === HomeStateKind.name) : undefined;
	const stateHold = useThing(HomeStateKind, PI_WORKSPACE, listedRow?.thing, ["themeColor"]);
	const raw = stateHold.kind === "ready" ? (stateHold.held.data as { themeColor?: unknown }).themeColor : undefined;
	const [cached] = useState<string | null>(() => readCachedThemeColor());
	const id = raw !== undefined ? themeColorOption(raw).id : (cached ?? "coast");

	useLayoutEffect(() => {
		const root = document.documentElement;
		applyThemeColor(root, id);
		try {
			sessionStorage.setItem(THEME_COLOR_CACHE_KEY, id);
		} catch {
			// storage unavailable: the color is still applied for this page
		}
	}, [id]);

	useEffect(
		() => () => {
			const root = document.documentElement;
			root.style.removeProperty("--roam-theme-color-light");
			root.style.removeProperty("--roam-theme-color-dark");
			root.style.removeProperty("--roam-theme-color-accent");
			delete root.dataset.roamCodingTheme;
		},
		[],
	);
}

/* ---------- Real send readiness signal ---------- */

function visibleElement(element: Element | null): element is HTMLElement {
	if (!(element instanceof HTMLElement) || element.hidden) return false;
	if (element.getAttribute("aria-hidden") === "true") return false;
	const style = getComputedStyle(element);
	if (style.display === "none" || style.visibility === "hidden" || style.opacity === "0") return false;
	const rect = element.getBoundingClientRect();
	return rect.width > 0 && rect.height > 0;
}

/** A model capsule showing a concrete, currently offered model (its provider label follows the model name). */
function modelCapsuleChosen(trigger: HTMLElement): boolean {
	if (trigger.querySelector("[data-providers-gone]") !== null) return false;
	const name = trigger.querySelector("[data-providers-name]");
	if (!(name instanceof HTMLElement)) return false;
	const text = (name.textContent ?? "").trim();
	if (text.length === 0) return false;
	// The "choose a model" placeholder renders the label alone; a chosen model is followed by its provider.
	return name.nextElementSibling !== null;
}

/**
 * Whether a send with non-empty draft text would really pass every native precondition right now (not counting the
 * user's typing and not treating a visible disabled button as ready):
 * - the phone Coding view is shown, not the denied/no-session start page;
 * - a real native composer is visible with an editable field and Send/Stop affordance;
 * - on the start screen, StartComposer's own StartState is ready with a chosen model (make + models loaded);
 * - on a session, the composer carries no blocking state notice (no model / refused models / restore) and a concrete
 *   model capsule is chosen.
 * Read from the live DOM; the native composer only mounts once the session hold and its Send grant are ready.
 */
function codingSendReadyNow(): boolean {
	const app = document.querySelector('[data-coding-app="phone"]');
	if (!visibleElement(app)) return false;
	if (app.closest("[hidden]") !== null) return false;
	if (document.querySelector("[data-coding-start-denied]") !== null) return false;
	const stage = app.querySelector("[data-roam-phone-stage]");
	if (!visibleElement(stage)) return false;
	const composer = [...stage.querySelectorAll("[data-composer]")].find((node) => visibleElement(node));
	if (composer === undefined) return false;
	const field = composer.querySelector('[data-composer-field] [contenteditable="true"]');
	if (!visibleElement(field) || field.getAttribute("contenteditable") === "false") return false;
	if (field.hasAttribute("disabled") || field.getAttribute("aria-disabled") === "true") return false;
	if (composer.querySelector("[data-composer-send], [data-composer-stop]") === null) return false;
	const start = app.querySelector("[data-coding-start]");
	if (start !== null) {
		// StartComposer's computed state: place + make + models ready and a concrete model for the first message.
		if (app.querySelector('[data-roam-start-send-ready="true"]') === null) return false;
	} else {
		// A session composer: any state notice above the field (no model / refused models / archived restore) means the
		// send path is not unconditionally ready.
		const notice = composer.querySelector("[data-composer-state]");
		if (visibleElement(notice)) return false;
	}
	const triggers = [...stage.querySelectorAll("[data-providers-model-trigger]")].filter((node) => visibleElement(node));
	if (!triggers.some((node) => modelCapsuleChosen(node as HTMLElement))) return false;
	return true;
}

/**
 * Publishes `html[data-roam-coding-send-ready="true"]` only while a real send would succeed right now; removes the
 * attribute otherwise and on unmount. The Android shell uses it as the codingSendReadyMs signal (with codingInputMs).
 */
function CodingSendReadySignal() {
	useEffect(() => {
		const root = document.documentElement;
		let last: boolean | null = null;
		let frame = 0;
		const evaluate = () => {
			frame = 0;
			const ready = codingSendReadyNow();
			if (ready === last) return;
			last = ready;
			if (ready) root.dataset.roamCodingSendReady = "true";
			else delete root.dataset.roamCodingSendReady;
			try {
				window.dispatchEvent(new CustomEvent("roam:coding-send-ready", { detail: { ready } }));
			} catch {
				// ignore
			}
		};
		const schedule = () => {
			if (frame === 0) frame = requestAnimationFrame(evaluate);
		};
		evaluate();
		const observer = new MutationObserver(schedule);
		observer.observe(document.body, {
			subtree: true,
			childList: true,
			attributes: true,
			characterData: true,
		});
		const timer = window.setInterval(evaluate, 250);
		return () => {
			observer.disconnect();
			window.clearInterval(timer);
			if (frame !== 0) cancelAnimationFrame(frame);
			delete root.dataset.roamCodingSendReady;
		};
	}, []);
	return null;
}

/* ---------- Stage / bottom navigation ---------- */

/** The phone shell around the real native Coding screens: rounded white panel and merged bottom navigation. */
export function PhoneStage({
	children,
	drawerOpen,
	openDrawer,
	exitToHome,
}: {
	readonly children: ReactNode;
	readonly drawerOpen: boolean;
	readonly openDrawer: () => void;
	readonly exitToHome: () => void;
}) {
	useHomeThemeColor();
	return (
		<div className={styles.phoneStage} data-roam-phone-stage="">
			<CodingSendReadySignal />
			<div className={styles.phonePanel} data-roam-phone-panel="">
				<div className={styles.phoneContent} data-roam-phone-content="">
					{children}
				</div>
				<PhoneNav drawerOpen={drawerOpen} openDrawer={openDrawer} exitToHome={exitToHome} />
			</div>
		</div>
	);
}

/**
 * The phone bottom navigation: three merged, real destinations only (Home, the native sessions/projects drawer that
 * holds native 新建, and the real Settings app). Home and pulling down share the same fold-back exit transition.
 */
export function PhoneNav({
	drawerOpen,
	openDrawer,
	exitToHome,
}: {
	readonly drawerOpen: boolean;
	readonly openDrawer: () => void;
	readonly exitToHome: () => void;
}) {
	const linkHref = useLinkHref();
	const homeHref = linkHref(homePath([], HomeApp));
	const settingsHref = linkHref(homePath([], SettingsApp));
	return (
		<nav className={styles.nav} data-roam-phone-navbar="" aria-label="Roam 导航">
			<a
				className={styles.navItem}
				href={homeHref}
				data-roam-home-link=""
				data-roam-phone-nav="home"
				aria-label="回到桌面"
				title="回到桌面"
				onClick={(event) => {
					if (event.button !== 0 || event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) return;
					event.preventDefault();
					exitToHome();
				}}
			>
				<span className={styles.navIcon} aria-hidden="true">
					<HomeIcon />
				</span>
			</a>
			<button
				type="button"
				className={styles.navItem}
				data-roam-phone-nav="sessions"
				data-active=""
				aria-label="会话和项目"
				title="会话和项目"
				aria-expanded={drawerOpen}
				onClick={openDrawer}
			>
				<span className={styles.navIcon} aria-hidden="true">
					<ChatBubbleIcon />
				</span>
			</button>
			<a
				className={styles.navItem}
				href={settingsHref}
				data-roam-phone-nav="settings"
				aria-label="设置"
				title="设置"
			>
				<span className={styles.navIcon} aria-hidden="true">
					<SettingsIcon />
				</span>
			</a>
		</nav>
	);
}

/** The pull-down hint rendered at the top of the window while the pull is armed. */
export function PhonePullHint({ show }: { readonly show: boolean }) {
	if (!show || typeof document === "undefined") return null;
	return createPortal(
		<div className={styles.pullHint} data-roam-pull-hint="" role="status" aria-live="polite">
			<span className={styles.pullHintArrow} aria-hidden="true">
				↓
			</span>
			<span>松开回到桌面</span>
		</div>,
		document.body,
	);
}

const INTERACTIVE =
	'input,textarea,select,button,a,label,[contenteditable="true"],[role="button"],[role="link"],[role="combobox"],[role="textbox"],[role="menuitem"],[role="option"],[data-composer-attach],[data-composer-send],[data-upload],[data-coding-strip]';
const NO_PULL =
	'[data-transcript-scroller],[data-composer],[role="dialog"],[role="menu"],[role="listbox"],[data-coding-drawer],[data-roam-pull-block]';

function isShown(element: Element | null): element is HTMLElement {
	if (!(element instanceof HTMLElement) || element.hidden) return false;
	if (element.getAttribute("aria-hidden") === "true") return false;
	const style = getComputedStyle(element);
	if (style.display === "none" || style.visibility === "hidden" || style.opacity === "0") return false;
	if (style.pointerEvents === "none") return false;
	const rect = element.getBoundingClientRect();
	return rect.width > 0 || rect.height > 0;
}

/** Any real modal, menu, popup, open rail drawer, upload/drop overlay, or an on-screen keyboard blocks pulling. */
function pullBlocked(): boolean {
	const drawer = document.querySelector("[data-coding-drawer]");
	if (isShown(drawer)) return true;
	const overlays = document.querySelectorAll(
		'[role="dialog"],[role="alertdialog"],[role="menu"],[role="listbox"],[data-composer-send-menu],[data-base-ui-swipe-ignore]',
	);
	for (const overlay of overlays) {
		if (overlay.hasAttribute("data-coding-drawer-kept") && !overlay.hasAttribute("data-coding-drawer")) continue;
		if (isShown(overlay)) return true;
	}
	const scrim = document.querySelector("[data-attach-drop-scrim]:not([hidden])");
	if (isShown(scrim)) return true;
	if (document.querySelector("[data-keyboard-up]")) return true;
	const active = document.activeElement;
	if (active instanceof HTMLElement && active.matches('input,textarea,select,[contenteditable="true"]')) return true;
	return false;
}

function canStartPull(target: EventTarget | null): boolean {
	if (!(target instanceof Element)) return false;
	if (target.closest(INTERACTIVE) !== null) return false;
	if (target.closest(NO_PULL) !== null) return false;
	return target.closest("[data-roam-phone-pull-zone], header[data-title-bar]") !== null;
}

type OriginRect = { readonly x: number; readonly y: number; readonly width: number; readonly height: number };

const ORIGIN_KEY = "roam.coding.origin";

function readOriginRect(): OriginRect | null {
	try {
		const raw = sessionStorage.getItem(ORIGIN_KEY);
		if (raw !== null) {
			const parsed = JSON.parse(raw) as OriginRect;
			if (
				parsed &&
				Number.isFinite(parsed.x) &&
				Number.isFinite(parsed.y) &&
				Number.isFinite(parsed.width) &&
				Number.isFinite(parsed.height) &&
				parsed.width > 0 &&
				parsed.height > 0
			)
				return parsed;
		}
	} catch {
		// fall through to the derived Dock bounds
	}
	const width = Math.min(480, window.innerWidth);
	const dockWidth = width - 32;
	const dockHeight = 58;
	const bottom = Number.parseFloat(
		getComputedStyle(document.documentElement).getPropertyValue("--roam-safe-bottom-used") || "0",
	);
	const safeBottom = Number.isFinite(bottom) ? bottom : 0;
	return {
		x: (window.innerWidth - dockWidth) / 2,
		y: window.innerHeight - 16 - safeBottom - dockHeight,
		width: dockWidth,
		height: dockHeight,
	};
}

function applyOriginVars(rect: OriginRect): void {
	const width = Math.max(1, window.innerWidth);
	const height = Math.max(1, window.innerHeight);
	const root = document.documentElement.style;
	const px = (value: number) => `${Math.round(value * 100) / 100}px`;
	root.setProperty("--roam-dock-x", px(rect.x));
	root.setProperty("--roam-dock-y", px(rect.y));
	root.setProperty("--roam-dock-w", px(rect.width));
	root.setProperty("--roam-dock-h", px(rect.height));
	root.setProperty("--roam-dock-left", px(rect.x));
	root.setProperty("--roam-dock-right", px(Math.max(0, width - rect.x - rect.width)));
	root.setProperty("--roam-dock-top", px(rect.y));
	root.setProperty("--roam-dock-bottom", px(Math.max(0, height - rect.y - rect.height)));
	root.setProperty("--roam-dock-sx", String(rect.width / width));
	root.setProperty("--roam-dock-sy", String(rect.height / height));
}

function clearOriginVars(): void {
	const root = document.documentElement.style;
	for (const name of [
		"--roam-dock-x",
		"--roam-dock-y",
		"--roam-dock-w",
		"--roam-dock-h",
		"--roam-dock-left",
		"--roam-dock-right",
		"--roam-dock-top",
		"--roam-dock-bottom",
		"--roam-dock-sx",
		"--roam-dock-sy",
	]) root.removeProperty(name);
}

/** The previous same-document history entry's URL, when the browser exposes Navigation API entries. */
function previousSameDocumentUrl(): string | null {
	try {
		const nav = (
			window as unknown as {
				navigation?: {
					currentEntry?: { index?: number } | null;
					entries?: () => { url?: string | null; sameDocument?: boolean }[];
				};
			}
		).navigation;
		const index = nav?.currentEntry?.index;
		if (typeof index !== "number" || index <= 0 || typeof nav?.entries !== "function") return null;
		const entry = nav.entries()[index - 1];
		return entry?.sameDocument && typeof entry.url === "string" ? entry.url : null;
	} catch {
		return null;
	}
}

function isDesktopUrl(raw: string): boolean {
	try {
		const url = new URL(raw, location.href);
		return (
			url.origin === location.origin &&
			url.pathname === "/" &&
			url.searchParams.get("app") === "pi.home.app"
		);
	} catch {
		return false;
	}
}

function waitForHomeReady(timeout = 900): Promise<void> {
	return new Promise((resolve) => {
		const started = performance.now();
		const ready = () => {
			const launcher = document.querySelector("[data-roam-launcher]");
			const wall = document.querySelector(".roam-launcher .rl-wall-layer");
			return (
				launcher instanceof HTMLElement &&
				document.documentElement.dataset.roamDesktop === "ready" &&
				wall !== null
			);
		};
		let done = false;
		let timer = 0;
		let observer: MutationObserver | null = null;
		const finish = () => {
			if (done) return;
			done = true;
			if (timer !== 0) window.clearTimeout(timer);
			observer?.disconnect();
			// Never await requestAnimationFrame inside a view-transition update callback (rendering is paused).
			window.setTimeout(resolve, 0);
		};
		if (ready()) {
			finish();
			return;
		}
		if (document.body !== null) {
			observer = new MutationObserver(() => {
				if (ready()) finish();
			});
			observer.observe(document.body, { childList: true, subtree: true });
		}
		const poll = () => {
			if (ready() || performance.now() - started >= timeout) {
				finish();
				return;
			}
			timer = window.setTimeout(poll, 8);
		};
		timer = window.setTimeout(poll, 8);
	});
}

/** Close the topmost visible phone overlay/menu/drawer with Escape; used by the Android Back hook. */
export function closeVisiblePhoneOverlay(): boolean {
	const visible = (element: Element): element is HTMLElement => {
		if (!(element instanceof HTMLElement) || element.hidden) return false;
		if (element.getAttribute("aria-hidden") === "true") return false;
		const style = getComputedStyle(element);
		if (style.display === "none" || style.visibility === "hidden" || style.opacity === "0") return false;
		const rect = element.getBoundingClientRect();
		return rect.width > 0 || rect.height > 0;
	};
	const drawer = document.querySelector("[data-coding-drawer]");
	if (visible(drawer)) {
		dispatchEscape();
		return true;
	}
	for (const element of document.querySelectorAll(
		'[role="dialog"], [role="alertdialog"], [role="menu"], [role="listbox"], [data-composer-send-menu]',
	)) {
		if (element.hasAttribute("data-coding-drawer-kept") && !element.hasAttribute("data-coding-drawer")) continue;
		if (visible(element)) {
			dispatchEscape();
			return true;
		}
	}
	return false;
}

function dispatchEscape(): void {
	const target = document.activeElement instanceof HTMLElement ? document.activeElement : document.body;
	target.dispatchEvent(new KeyboardEvent("keydown", { key: "Escape", code: "Escape", bubbles: true, cancelable: true }));
}

/** What the launcher's wallpaper looked like when Coding opened (kept in page memory, never sent anywhere). */
type HomeWallBackdrop = {
	readonly backgroundImage?: string;
	readonly backgroundColor?: string;
	readonly backgroundSize?: string;
	readonly backgroundPosition?: string;
	readonly backgroundRepeat?: string;
	readonly imgSrc?: string;
};

declare global {
	interface Window {
		__roamHomeWall?: HomeWallBackdrop;
	}
}

function createHomeBackdrop(): HTMLElement {
	const backdrop = document.createElement("div");
	backdrop.setAttribute("data-roam-home-backdrop", "");
	backdrop.setAttribute("aria-hidden", "true");
	backdrop.style.cssText =
		"position:fixed;inset:0;z-index:0;overflow:hidden;pointer-events:none;background:#0d1117;";
	const info = window.__roamHomeWall;
	if (info?.imgSrc !== undefined && info.imgSrc.length > 0) {
		const img = document.createElement("img");
		img.src = info.imgSrc;
		img.alt = "";
		img.draggable = false;
		img.style.cssText =
			"position:absolute;inset:-2%;width:104%;height:104%;max-width:none;object-fit:cover;object-position:center;";
		backdrop.appendChild(img);
		return backdrop;
	}
	if (info?.backgroundImage !== undefined && info.backgroundImage !== "none") {
		backdrop.style.backgroundImage = info.backgroundImage;
		backdrop.style.backgroundColor = info.backgroundColor ?? "transparent";
		backdrop.style.backgroundSize = info.backgroundSize ?? "cover";
		backdrop.style.backgroundPosition = info.backgroundPosition ?? "center";
		backdrop.style.backgroundRepeat = info.backgroundRepeat ?? "no-repeat";
		return backdrop;
	}
	const bodyTint = getComputedStyle(document.body).backgroundColor;
	backdrop.style.background =
		bodyTint.length > 0 && bodyTint !== "rgba(0, 0, 0, 0)" && bodyTint !== "transparent" ? bodyTint : FALLBACK_TINT;
	return backdrop;
}

/**
 * Real touch/mouse pull-down on the phone Coding app: follows the finger over a lightweight wallpaper backdrop,
 * arms past a distance threshold, cancels a short pull, and folds the page back to its origin rect with a View
 * Transition on release. The Home button calls the same exit. Only starts in the safe grab zones (top bar blank
 * area, the start hero, the native session title in the panel header) and never over history scrolling,
 * composer/input, menus or dialogs.
 */
export function usePhonePullDown({
	enabled,
	homeHref,
}: {
	readonly enabled: boolean;
	readonly homeHref: string;
}): { readonly armed: boolean; readonly exitToHome: () => void } {
	const [armed, setArmed] = useState(false);
	const armedRef = useRef(false);
	const homeRef = useRef(homeHref);
	homeRef.current = homeHref;
	const exitRef = useRef<(() => void) | null>(null);

	useLayoutEffect(() => {
		if (!enabled) return;
		const root = document.documentElement;
		root.dataset.roamCodingPhone = "on";
		return () => {
			delete root.dataset.roamCodingPhone;
			delete root.dataset.roamPull;
			delete root.dataset.roamPullArmed;
			delete root.dataset.roamPullSettle;
			root.style.removeProperty("--roam-pull-y");
		};
	}, [enabled]);

	useEffect(() => {
		if (!enabled) {
			armedRef.current = false;
			setArmed(false);
			exitRef.current = null;
			return;
		}
		const root = document.documentElement;
		const SLOP = 8;
		const threshold = () => Math.max(96, Math.min(150, window.innerHeight * 0.16));
		let drag: {
			id: number;
			x: number;
			y: number;
			active: boolean;
			dy: number;
		} | null = null;
		let settleTimer = 0;
		let navigateTimer = 0;
		let frame = 0;
		let exiting = false;
		let backdrop: HTMLElement | null = null;

		const setY = (value: number) => {
			root.style.setProperty("--roam-pull-y", `${Math.max(0, value)}px`);
		};
		const setArmedState = (value: boolean) => {
			if (armedRef.current === value) return;
			armedRef.current = value;
			setArmed(value);
			if (value) root.dataset.roamPullArmed = "on";
			else delete root.dataset.roamPullArmed;
		};
		const ensureBackdrop = () => {
			if (backdrop !== null) return;
			backdrop = createHomeBackdrop();
			document.body.insertBefore(backdrop, document.body.firstChild);
		};
		const removeBackdrop = () => {
			backdrop?.remove();
			backdrop = null;
		};
		const cleanupDrag = () => {
			window.removeEventListener("pointermove", onMove, true);
			window.removeEventListener("pointerup", onUp, true);
			window.removeEventListener("pointercancel", onCancel, true);
			if (frame !== 0) {
				cancelAnimationFrame(frame);
				frame = 0;
			}
		};

		const runExit = (dy: number) => {
			if (exiting || root.dataset.roamVt !== undefined) return;
			exiting = true;
			if (settleTimer !== 0) {
				window.clearTimeout(settleTimer);
				settleTimer = 0;
			}
			if (navigateTimer !== 0) {
				window.clearTimeout(navigateTimer);
				navigateTimer = 0;
			}
			armedRef.current = false;
			setArmed(false);
			delete root.dataset.roamPullArmed;
			delete root.dataset.roamPullSettle;
			root.style.removeProperty("--roam-pull-y");
			const origin = readOriginRect();
			const reduced = window.matchMedia("(prefers-reduced-motion: reduce)").matches;
			const startVT = (
				document as Document & {
					startViewTransition?: (callback: () => Promise<void> | void) => {
						readonly ready: Promise<void>;
						readonly finished: Promise<void>;
						readonly updateCallbackDone: Promise<void>;
					};
				}
			).startViewTransition;
			const goHome = () => {
				const prev = previousSameDocumentUrl();
				if (prev !== null && isDesktopUrl(prev)) {
					window.history.back();
					return;
				}
				navigate(homeRef.current);
			};
			if (reduced || origin === null || typeof startVT !== "function") {
				if (dy > 0) {
					// No View Transition: slide the page down over the backdrop, then open the real Home entry.
					root.dataset.roamPull = "armed";
					root.dataset.roamPullSettle = "on";
					frame = requestAnimationFrame(() => {
						frame = 0;
						setY(window.innerHeight);
					});
					navigateTimer = window.setTimeout(() => {
						navigateTimer = 0;
						goHome();
					}, 190);
				} else {
					goHome();
				}
				return;
			}
			applyOriginVars(origin);
			root.style.setProperty("--roam-close-from-y", `${Math.max(0, dy)}px`);
			root.dataset.roamPull = "closing";
			root.dataset.roamVt = "close";
			let transition;
			try {
				transition = startVT.call(document, async () => {
					goHome();
					await waitForHomeReady();
				});
			} catch {
				if (root.dataset.roamVt === "close") delete root.dataset.roamVt;
				root.style.removeProperty("--roam-close-from-y");
				clearOriginVars();
				delete root.dataset.roamPull;
				goHome();
				return;
			}
			Promise.resolve(transition.ready).catch(() => {});
			Promise.resolve(transition.updateCallbackDone).catch(() => {});
			Promise.resolve(transition.finished)
				.catch(() => {})
				.finally(() => {
					if (root.dataset.roamVt === "close") delete root.dataset.roamVt;
					delete root.dataset.roamPull;
					root.style.removeProperty("--roam-close-from-y");
					clearOriginVars();
					exiting = false;
					removeBackdrop();
				});
		};

		const onPointerDown = (event: PointerEvent) => {
			if (drag !== null || exiting || settleTimer !== 0 || navigateTimer !== 0) return;
			if (root.dataset.roamVt !== undefined) return;
			if (event.pointerType === "mouse" && event.button !== 0) return;
			if (!event.isPrimary) return;
			if (!canStartPull(event.target)) return;
			if (pullBlocked()) return;
			drag = { id: event.pointerId, x: event.clientX, y: event.clientY, active: false, dy: 0 };
			window.addEventListener("pointermove", onMove, true);
			window.addEventListener("pointerup", onUp, true);
			window.addEventListener("pointercancel", onCancel, true);
		};
		const onMove = (event: PointerEvent) => {
			if (drag === null || event.pointerId !== drag.id) return;
			const dx = event.clientX - drag.x;
			const raw = event.clientY - drag.y;
			if (!drag.active) {
				if (Math.abs(raw) < SLOP && Math.abs(dx) < SLOP) return;
				if (raw <= 0 || Math.abs(dx) > raw * 0.8) {
					cleanupDrag();
					drag = null;
					return;
				}
				drag.active = true;
				ensureBackdrop();
				root.dataset.roamPull = "pulling";
				document.getSelection?.()?.removeAllRanges();
			}
			if (event.cancelable) event.preventDefault();
			const dy = Math.max(0, raw);
			drag.dy = dy;
			setY(dy);
			setArmedState(dy >= threshold());
		};
		const finish = (cancel: boolean) => (event: PointerEvent) => {
			if (drag === null || event.pointerId !== drag.id) return;
			const current = drag;
			cleanupDrag();
			if (!current.active) {
				drag = null;
				return;
			}
			const armedNow = !cancel && current.dy >= threshold();
			if (armedNow) {
				drag = null;
				runExit(current.dy);
			} else {
				drag = null;
				root.dataset.roamPull = "canceling";
				setArmedState(false);
				root.dataset.roamPullSettle = "on";
				frame = requestAnimationFrame(() => {
					frame = 0;
					setY(0);
				});
				settleTimer = window.setTimeout(() => {
					settleTimer = 0;
					delete root.dataset.roamPull;
					delete root.dataset.roamPullSettle;
					delete root.dataset.roamPullArmed;
					root.style.removeProperty("--roam-pull-y");
					removeBackdrop();
				}, 230);
			}
		};
		const onUp = finish(false);
		const onCancel = finish(true);
		const onBlur = () => {
			if (drag !== null) onCancel({ pointerId: drag.id } as PointerEvent);
		};

		exitRef.current = () => runExit(0);
		document.addEventListener("pointerdown", onPointerDown, true);
		window.addEventListener("blur", onBlur);
		return () => {
			document.removeEventListener("pointerdown", onPointerDown, true);
			window.removeEventListener("blur", onBlur);
			cleanupDrag();
			if (settleTimer !== 0) window.clearTimeout(settleTimer);
			if (navigateTimer !== 0) window.clearTimeout(navigateTimer);
			drag = null;
			exitRef.current = null;
			delete root.dataset.roamPull;
			delete root.dataset.roamPullArmed;
			delete root.dataset.roamPullSettle;
			root.style.removeProperty("--roam-pull-y");
			removeBackdrop();
			if (root.dataset.roamVt !== "close") {
				root.style.removeProperty("--roam-close-from-y");
				clearOriginVars();
			}
		};
	}, [enabled]);

	const exitToHome = useCallback(() => {
		exitRef.current?.();
	}, []);

	return { armed, exitToHome };
}

