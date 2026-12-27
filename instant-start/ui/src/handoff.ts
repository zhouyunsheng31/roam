// Handoff panel + non-blocking failure banner for the standalone desktop (CONTRACT.md §3.4 / §1.7).
//
// Shown synchronously in the same event loop as an app/Dock tap (DOM appended before the event returns),
// so the user sees an immediate real response while Pi finishes starting. It is a light Dock-origin
// panel using the person's Pi themeColor light surface and 28px top corners — never hardcoded colors,
// never a chat: no inputs, bubbles or conversation controls, only the real app icon tile, title,
// real status text, progress and buttons.

import { CODING_APP_ID } from "./apps.tsx";
import type { InstantStatus, PendingOpenRequest } from "./state.ts";
import { themeColorOption, type ThemeColor } from "./theme-colors.ts";

export type HandoffDeps = {
	readonly getAppTitle: (appId: string) => string;
	readonly getAppTileHtml: (appId: string) => string | null;
	readonly getThemeColor: () => ThemeColor;
	readonly onCancel: (seq?: number) => void;
	readonly onRetry: () => void;
	readonly onCopy: () => void;
	readonly onVisibilityChange: () => void;
};

type State = {
	status: InstantStatus;
	actionTaken: boolean;
};

let deps: HandoffDeps | null = null;
let state: State = {
	status: { phase: "BOOTING", piReady: false, failed: false, extractPercent: 0, message: "" },
	actionTaken: false,
};
let activeRequest: PendingOpenRequest | null = null;
let layerEl: HTMLDivElement | null = null;
let panelEl: HTMLElement | null = null;
let bannerEl: HTMLDivElement | null = null;

function clampPercent(value: number): number {
	if (!Number.isFinite(value)) return 0;
	return Math.max(0, Math.min(100, Math.round(value)));
}

function statusView(req: PendingOpenRequest, current: State): { text: string; percent: number; failed: boolean } {
	const s = current.status;
	if (s.failed) {
		return { text: s.message.length > 0 ? s.message : "Roam 暂时没能启动", percent: 0, failed: true };
	}
	if (current.actionTaken) {
		return { text: "正在进入…", percent: 0, failed: false };
	}
	const percent = clampPercent(s.extractPercent);
	const phase = s.phase.toUpperCase();
	if (phase === "BOOTING" && percent > 0 && percent < 100) {
		const base = s.message.length > 0 ? s.message : "正在准备 Roam 的运行环境";
		// Android's neutral status message already includes the percent for BOOTING; append only when absent.
		const hasPercent = /\d\s*%/.test(base);
		return { text: hasPercent ? base : `${base} ${percent}%`, percent, failed: false };
	}
	if (s.message.length > 0) return { text: s.message, percent, failed: false };
	if (s.piReady) return { text: "正在打开…", percent: 0, failed: false };
	void req;
	return { text: "正在启动 Roam…", percent: 0, failed: false };
}

function appTitle(req: PendingOpenRequest): string {
	if (deps !== null) {
		const title = deps.getAppTitle(req.appId);
		if (title.length > 0) return title;
	}
	return req.appId;
}

function kindForPanel(req: PendingOpenRequest): "coding" | "app" {
	return req.kind === "programming" || req.appId === CODING_APP_ID ? "coding" : "app";
}

function makeButton(label: string, className: string, hook: string): HTMLButtonElement {
	const btn = document.createElement("button");
	btn.type = "button";
	btn.className = `ri-btn ${className}`;
	btn.textContent = label;
	btn.setAttribute(hook, "");
	return btn;
}

function buildPanel(req: PendingOpenRequest): { layer: HTMLDivElement; panel: HTMLElement } {
	const layer = document.createElement("div");
	layer.className = "ri-handoff-layer";
	layer.setAttribute("data-roam-instant-handoff-layer", "");

	const panel = document.createElement("section");
	panel.className = "ri-handoff";
	panel.setAttribute("data-roam-instant-handoff", "");
	panel.setAttribute("data-action-taken", "false");
	panel.setAttribute("data-kind", kindForPanel(req));
	panel.setAttribute("data-app-id", req.appId);
	panel.setAttribute("role", "dialog");
	panel.setAttribute("aria-modal", "true");
	panel.setAttribute("aria-label", `正在打开 ${appTitle(req)}`);

	const grip = document.createElement("div");
	grip.className = "ri-handoff-grip";
	grip.setAttribute("aria-hidden", "true");

	const head = document.createElement("div");
	head.className = "ri-handoff-head";

	const tile = document.createElement("span");
	tile.className = "ri-handoff-tile";
	const tileHtml = deps?.getAppTileHtml(req.appId) ?? null;
	if (tileHtml !== null && tileHtml.length > 0) {
		tile.innerHTML = tileHtml;
	} else {
		const fallback = document.createElement("span");
		fallback.className = "ri-handoff-fallback";
		fallback.textContent = Array.from(appTitle(req))[0] ?? "·";
		tile.appendChild(fallback);
	}

	const titles = document.createElement("div");
	titles.className = "ri-handoff-titles";
	const titleEl = document.createElement("div");
	titleEl.className = "ri-handoff-app";
	titleEl.setAttribute("data-roam-instant-handoff-app", "");
	titleEl.textContent = appTitle(req);
	const statusEl = document.createElement("div");
	statusEl.className = "ri-handoff-status";
	statusEl.setAttribute("data-roam-instant-handoff-status", "");
	statusEl.id = "ri-handoff-status";
	statusEl.setAttribute("role", "status");
	statusEl.setAttribute("aria-live", "polite");
	panel.setAttribute("aria-describedby", "ri-handoff-status");
	titles.append(titleEl, statusEl);
	head.append(tile, titles);

	const progress = document.createElement("div");
	progress.className = "ri-handoff-progress";
	progress.setAttribute("data-roam-instant-handoff-progress", "");
	progress.setAttribute("aria-hidden", "true");
	const bar = document.createElement("i");
	progress.appendChild(bar);

	const actions = document.createElement("div");
	actions.className = "ri-handoff-actions";

	const cancel = makeButton("取消", "ri-btn-cancel", "data-roam-instant-handoff-cancel");
	const retry = makeButton("重试", "ri-btn-primary", "data-roam-instant-handoff-retry");
	const copy = makeButton("复制诊断", "ri-btn-ghost", "data-roam-instant-handoff-copy");
	retry.hidden = true;
	copy.hidden = true;
	cancel.addEventListener("click", (event) => {
		event.preventDefault();
		event.stopPropagation();
		cancelActive();
	});
	retry.addEventListener("click", (event) => {
		event.preventDefault();
		event.stopPropagation();
		deps?.onRetry();
	});
	copy.addEventListener("click", (event) => {
		event.preventDefault();
		event.stopPropagation();
		deps?.onCopy();
	});
	actions.append(cancel, retry, copy);

	panel.append(grip, head, progress, actions);
	layer.appendChild(panel);
	return { layer, panel };
}

function applyPanelState(): void {
	if (panelEl === null || activeRequest === null) return;
	const req = activeRequest;
	const view = statusView(req, state);
	panelEl.setAttribute("data-failed", view.failed ? "true" : "false");
	const statusEl = panelEl.querySelector("[data-roam-instant-handoff-status]");
	if (statusEl !== null) statusEl.textContent = view.text;
	const progress = panelEl.querySelector<HTMLElement>("[data-roam-instant-handoff-progress]");
	const bar = progress?.firstElementChild as HTMLElement | null;
	if (progress !== null) {
		const show = !view.failed && view.percent > 0 && view.percent < 100;
		progress.hidden = !show;
		if (show) progress.style.display = "";
		else progress.style.display = "none";
		if (bar !== null) bar.style.width = `${view.percent}%`;
	}
	const retry = panelEl.querySelector<HTMLElement>("[data-roam-instant-handoff-retry]");
	const copy = panelEl.querySelector<HTMLElement>("[data-roam-instant-handoff-copy]");
	if (retry !== null) retry.hidden = !view.failed;
	if (copy !== null) copy.hidden = !view.failed;
}

function animateFromDock(layer: HTMLDivElement, panel: HTMLElement): void {
	try {
		if (typeof panel.animate !== "function") return;
		if (window.matchMedia?.("(prefers-reduced-motion: reduce)").matches === true) return;
		const dock = document.querySelector("[data-roam-dock]")?.getBoundingClientRect();
		const rect = panel.getBoundingClientRect();
		if (dock === undefined || rect.width <= 0 || rect.height <= 0) return;
		const top = Math.max(0, dock.top - rect.top);
		const right = Math.max(0, rect.right - dock.right);
		const bottom = Math.max(0, rect.bottom - dock.bottom);
		const left = Math.max(0, dock.left - rect.left);
		// Start clipped to the Dock capsule's exact place, grow upward to the panel with 28px top corners.
		panel.animate(
			[
				{ clipPath: `inset(${top}px ${right}px ${bottom}px ${left}px round 29px)` },
				{ clipPath: "inset(0px 0px 0px 0px round 28px 28px 0px 0px)" },
			],
			{ duration: 300, easing: "cubic-bezier(.2,.86,.24,1)" },
		);
	} catch {
		// animation is optional; panel is already visible
	}
	layer.setAttribute("data-animated", "true");
}

function showPanelNow(req: PendingOpenRequest): void {
	if (panelEl !== null && activeRequest !== null && layerEl !== null) {
		// Switch the visible panel to the new request without losing the layer.
		activeRequest = req;
		panelEl.setAttribute("data-kind", kindForPanel(req));
		panelEl.setAttribute("data-app-id", req.appId);
		panelEl.setAttribute("aria-label", `正在打开 ${appTitle(req)}`);
		const titleEl = panelEl.querySelector("[data-roam-instant-handoff-app]");
		if (titleEl !== null) titleEl.textContent = appTitle(req);
		applyPanelState();
		updateBanner();
		deps?.onVisibilityChange();
		return;
	}
	activeRequest = req;
	const built = buildPanel(req);
	layerEl = built.layer;
	panelEl = built.panel;
	document.body.appendChild(layerEl);
	applyPanelState();
	updateBanner();
	animateFromDock(layerEl, panelEl);
	deps?.onVisibilityChange();
}

function hidePanelInternal(): void {
	if (layerEl !== null) {
		try {
			layerEl.remove();
		} catch {
			// ignore
		}
	}
	layerEl = null;
	panelEl = null;
	activeRequest = null;
	updateBanner();
	deps?.onVisibilityChange();
}

function cancelActive(): void {
	const seq = activeRequest?.seq;
	hidePanelInternal();
	deps?.onCancel(seq);
}

// ---------- non-blocking failure banner ----------

function buildBanner(): HTMLDivElement {
	const banner = document.createElement("div");
	banner.className = "ri-failure";
	banner.setAttribute("data-roam-instant-failure", "");
	banner.setAttribute("role", "status");
	banner.setAttribute("aria-live", "polite");
	const text = document.createElement("span");
	text.className = "ri-failure-text";
	text.setAttribute("data-roam-instant-failure-text", "");
	const retry = makeButton("重试", "ri-btn-primary", "data-roam-instant-failure-retry");
	retry.classList.add("ri-btn-small");
	retry.addEventListener("click", (event) => {
		event.preventDefault();
		deps?.onRetry();
	});
	const copy = makeButton("复制诊断", "ri-btn-ghost", "data-roam-instant-failure-copy");
	copy.classList.add("ri-btn-small");
	copy.addEventListener("click", (event) => {
		event.preventDefault();
		deps?.onCopy();
	});
	banner.append(text, retry, copy);
	return banner;
}

function updateBanner(): void {
	const failed = state.status.failed && layerEl === null;
	if (!failed) {
		if (bannerEl !== null) bannerEl.hidden = true;
		return;
	}
	if (bannerEl === null) {
		bannerEl = buildBanner();
		document.body.appendChild(bannerEl);
	}
	bannerEl.hidden = false;
	const text = bannerEl.querySelector("[data-roam-instant-failure-text]");
	if (text !== null) {
		text.textContent = state.status.message.length > 0 ? state.status.message : "Roam 暂时没能启动";
	}
}

// ---------- public API ----------

export function initHandoff(initialStatus: InstantStatus, handoffDeps: HandoffDeps): void {
	deps = handoffDeps;
	state = { status: initialStatus, actionTaken: false };
	// Pi may already have failed before this page mounted (boot status.failed): show the non-blocking
	// failure banner immediately; the desktop stays fully usable.
	updateBanner();
}

/** Shows the handoff panel for a request immediately (synchronously, append happens before return). */
export function showHandoff(request: PendingOpenRequest): void {
	state.actionTaken = false;
	showPanelNow(request);
}

export function hideHandoff(): void {
	hidePanelInternal();
}

export function setStatus(status: InstantStatus): void {
	state.status = status;
	state.actionTaken = false;
	applyPanelState();
	updateBanner();
}

export function setActionTaken(taken: boolean): void {
	state.actionTaken = taken;
	if (panelEl !== null) panelEl.setAttribute("data-action-taken", taken ? "true" : "false");
	applyPanelState();
}

export function isHandoffVisible(): boolean {
	return layerEl !== null;
}

export function getActiveHandoff(): PendingOpenRequest | null {
	return activeRequest;
}

/** Called by window.RoamHome.handleBack / Android back while the panel is open. */
export function cancelActiveHandoff(): boolean {
	if (layerEl === null) return false;
	cancelActive();
	return true;
}

export function handoffThemeCss(): string {
	return themeColorOption(deps?.getThemeColor()).light;
}
