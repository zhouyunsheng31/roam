// Dock / Coding icon -> Coding opening transition and the wallpaper snapshot kept for the phone pull-down.
// The browser's same-document View Transition API keeps the real desktop still while the real Coding page slides up
// from below (compositor-only transform). No DOM clone and no stylesheet serialization happen on click: only the
// wallpaper layer's computed look is remembered in page memory for the lightweight pull-down backdrop.

export type OriginRect = { readonly x: number; readonly y: number; readonly width: number; readonly height: number };

const ORIGIN_KEY = "roam.coding.origin";

function elementRect(element: Element | null): OriginRect | null {
	if (!(element instanceof HTMLElement)) return null;
	const rect = element.getBoundingClientRect();
	if (rect.width <= 0 || rect.height <= 0) return null;
	return { x: rect.x, y: rect.y, width: rect.width, height: rect.height };
}

export function dockRect(): OriginRect | null {
	return elementRect(document.querySelector(".rl-dock"));
}

export function codingIconRect(): OriginRect | null {
	return elementRect(document.querySelector('[data-roam-app="pi.coding.app"] .rl-tile'));
}

function numeric(value: number): string {
	return `${Math.round(value * 100) / 100}px`;
}

/** Publish the origin rect as CSS variables (also available to the reverse fold). */
export function setOriginVars(rect: OriginRect): void {
	const width = Math.max(1, window.innerWidth);
	const height = Math.max(1, window.innerHeight);
	const root = document.documentElement.style;
	root.setProperty("--roam-dock-x", numeric(rect.x));
	root.setProperty("--roam-dock-y", numeric(rect.y));
	root.setProperty("--roam-dock-w", numeric(rect.width));
	root.setProperty("--roam-dock-h", numeric(rect.height));
	root.setProperty("--roam-dock-left", numeric(rect.x));
	root.setProperty("--roam-dock-right", numeric(Math.max(0, width - rect.x - rect.width)));
	root.setProperty("--roam-dock-top", numeric(rect.y));
	root.setProperty("--roam-dock-bottom", numeric(Math.max(0, height - rect.y - rect.height)));
	root.setProperty("--roam-dock-sx", String(rect.width / width));
	root.setProperty("--roam-dock-sy", String(rect.height / height));
}

export function clearOriginVars(): void {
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

function saveOrigin(rect: OriginRect): void {
	try {
		sessionStorage.setItem(ORIGIN_KEY, JSON.stringify(rect));
	} catch {
		// no storage: reverse uses the fallback dock bounds
	}
}

type HomeWallBackdrop = {
	readonly backgroundImage?: string;
	readonly backgroundColor?: string;
	readonly backgroundSize?: string;
	readonly backgroundPosition?: string;
	readonly backgroundRepeat?: string;
	readonly imgSrc?: string;
};

/**
 * Remember the wallpaper layer's computed look (image / gradients / custom photo) before Home unmounts: the
 * phone pull-down draws this single layer behind the page instead of cloning the whole desktop. Stored in page
 * memory only; the custom wallpaper data URL never leaves the page.
 */
export function captureHomeWall(): void {
	const holder = window as unknown as { __roamHomeWall?: HomeWallBackdrop };
	const layer = document.querySelector(".roam-launcher .rl-wall .rl-wall-layer");
	if (!(layer instanceof HTMLElement)) {
		delete holder.__roamHomeWall;
		return;
	}
	const img = layer.querySelector("img");
	const cs = getComputedStyle(layer);
	holder.__roamHomeWall = {
		backgroundImage: cs.backgroundImage,
		backgroundColor: cs.backgroundColor,
		backgroundSize: cs.backgroundSize,
		backgroundPosition: cs.backgroundPosition,
		backgroundRepeat: cs.backgroundRepeat,
		imgSrc: img?.getAttribute("src") ?? undefined,
	};
}

function waitForCodingReady(timeout = 900): Promise<void> {
	return new Promise((resolve) => {
		const started = performance.now();
		const ready = () =>
			document.querySelector("[data-coding-app]") !== null &&
			document.querySelector("[data-roam-phone-stage]") !== null;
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

/**
 * The CSS-rise fallback: mark the page before navigating so the Coding frame plays its one-shot rise animation.
 * Never used when a View Transition drives the opening — that rise is the View Transition itself.
 */
function navigateWithCssRise(navigateToCoding: () => void): void {
	document.documentElement.dataset.roamFromHome = "programming";
	navigateToCoding();
}

/** Navigate to Coding, letting the real page slide up smoothly from the bottom (old desktop stays still). */
export function openCodingFrom(rect: OriginRect | null, navigateToCoding: () => void): void {
	const root = document.documentElement;
	// One entry animation only: clear any marker before choosing the path, and never leave one behind when a
	// View Transition (or an ignored overlapping click) handles the opening. A marker left during a View Transition
	// makes `.app[data-roam-came-from="home"]` restart its CSS rise when `data-roam-vt` is cleared at the end.
	delete root.dataset.roamFromHome;
	if (root.dataset.roamVt === "open" || root.dataset.roamVt === "close") return;
	captureHomeWall();
	const canAnimate = rect !== null && window.innerWidth < 768;
	if (!canAnimate) {
		navigateWithCssRise(navigateToCoding);
		return;
	}
	saveOrigin(rect);
	const reduced = window.matchMedia("(prefers-reduced-motion: reduce)").matches;
	const start = (
		document as Document & {
			startViewTransition?: (callback: () => Promise<void> | void) => {
				readonly ready: Promise<void>;
				readonly finished: Promise<void>;
				readonly updateCallbackDone: Promise<void>;
			};
		}
	).startViewTransition;
	if (reduced || typeof start !== "function") {
		// Fallback below md: the real Home unmounts first; the page itself rises with the CSS animation.
		navigateWithCssRise(navigateToCoding);
		return;
	}
	setOriginVars(rect);
	root.dataset.roamVt = "open";
	let transition;
	try {
		transition = start.call(document, async () => {
			navigateToCoding();
			await waitForCodingReady();
		});
	} catch {
		delete root.dataset.roamVt;
		clearOriginVars();
		navigateWithCssRise(navigateToCoding);
		return;
	}
	Promise.resolve(transition.ready).catch(() => {});
	Promise.resolve(transition.updateCallbackDone).catch(() => {});
	Promise.resolve(transition.finished)
		.catch(() => {})
		.finally(() => {
			if (root.dataset.roamVt === "open") delete root.dataset.roamVt;
			clearOriginVars();
		});
}
