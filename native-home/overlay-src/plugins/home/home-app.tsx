// The home app (target §21, "Home"): the built-in Roam launcher — a phone home screen drawn by the home app itself
// with the visual Launcher UI (theme A/B/C, wallpapers, sparse draggable icon pages, appearance sheet and the Dock).
// Apps are the real registered Roam apps (pi.coding.app, pi.home.settings, …); the Dock and the Coding icon open the
// real native Coding app (model config, sessions, rail). No custom chat, no fake ticket/checklist data.

import { PI_WORKSPACE, type ViewId, type WorkspaceId } from "@earendil-works/pi-roam/v1";
import { CodingApp } from "@earendil-works/pi-roam/v1/coding";
import {
	ErrorLine,
	NotAvailable,
	useWorkspace,
} from "@earendil-works/pi-roam/v1/web";
import { SessionWorkspace } from "@earendil-works/pi-roam/v1/sessions";
import {
	Apps,
	homePath,
	navigate,
	useAction,
	useErrorText,
	useLinkHref,
	useLinks,
	useLocate,
	useMessageText,
	useRegistry,
	useThing,
	useThings,
} from "@earendil-works/pi-roam/v1/web";
import { type AppProps } from "@earendil-works/pi-roam/v1/web";
import { useChrome } from "@earendil-works/pi-roam/v1/web/chrome";
import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import {
	type HomeState,
	HomeStateKind,
	HomeApp,
	type ObservedApps,
	type PublicWallpaper,
	SettingsApp,
	type ThemeColor,
} from "./contract.ts";
import { AVATAR_SRC, Launcher, needsStateMigration, reconcilePages } from "./launcher/index.tsx";
import type {
	AiStatus,
	AvatarId,
	LauncherApp,
	LauncherHost,
	LauncherState,
	LauncherStore,
} from "./launcher/types.ts";
import { desktopStateFingerprint } from "./fingerprint.ts";
import styles from "./roam-home.module.css";
import { codingIconRect, dockRect, openCodingFrom } from "./home-transition.ts";

/** What the launcher state part of the shared thing reads. */
const STATE_READ = ["version", "theme", "avatar", "themeColor", "wallpaper", "pages", "apps"] as const;

declare global {
	interface Window {
		RoamDesktop?: { getState: () => PublicDesktopState | null };
		RoamIcon?: { setIcon?: (avatar: string) => void };
	}
}

/** The state exposed to the Android shell / page bridge. */
type PublicDesktopState = {
	readonly version: number;
	readonly theme: HomeState["theme"];
	readonly avatar: HomeState["avatar"];
	readonly themeColor: ThemeColor;
	readonly wallpaper: PublicWallpaper;
	readonly pages: HomeState["pages"];
	readonly apps: ObservedApps;
	readonly aiStatus: AiStatus;
};

/** Redacts a custom wallpaper to its description only: no filename and no data URL leave the page. */
function publicWallpaper(wallpaper: HomeState["wallpaper"]): PublicWallpaper {
	if (wallpaper.kind === "custom") return { kind: "custom", description: "custom local image" };
	return wallpaper;
}

function sameApps(a: ObservedApps, b: ObservedApps): boolean {
	if (a.length !== b.length) return false;
	for (let i = 0; i < a.length; i++) {
		if (a[i]?.id !== b[i]?.id || a[i]?.title !== b[i]?.title || a[i]?.listed !== b[i]?.listed) return false;
	}
	return true;
}

function toLauncherState(state: HomeState): LauncherState {
	return {
		schema: 1,
		theme: state.theme,
		avatar: state.avatar,
		wallpaper: state.wallpaper,
		pages: state.pages.map((page) => page.map((cell) => cell ?? null)),
	};
}

function sameLauncher(a: LauncherState, b: LauncherState): boolean {
	if (a.theme !== b.theme || a.avatar !== b.avatar) return false;
	if (JSON.stringify(a.wallpaper) !== JSON.stringify(b.wallpaper)) return false;
	if (a.pages.length !== b.pages.length) return false;
	for (let p = 0; p < a.pages.length; p++) {
		const pa = a.pages[p] ?? [];
		const pb = b.pages[p] ?? [];
		if (pa.length !== pb.length) return false;
		for (let i = 0; i < Math.max(pa.length, pb.length); i++) {
			if ((pa[i] ?? null) !== (pb[i] ?? null)) return false;
		}
	}
	return true;
}

const LOADING_LABEL = "正在进入 Roam";

/** Loading page while Pi's workspace and shared desktop state arrive (operit-like calm dark screen). */
function RoamLoading() {
	return (
		<div className={styles.loading} data-roam-loading="">
			<div className={styles.loadingGlow} aria-hidden="true" />
			<div className={styles.loadingCard}>
				<img className={styles.loadingLogo} src={AVATAR_SRC.roam} alt="" />
				<div className={styles.loadingTitle}>Roam</div>
				<div className={styles.loadingText}>{LOADING_LABEL}…</div>
				<div className={styles.loadingBar} aria-hidden="true">
					<i />
				</div>
			</div>
		</div>
	);
}

/** Home, drawn by the home app: the phone desktop (launcher UI) over Pi's shared state and real apps. */
export function HomeAppView(_props: AppProps) {
	useChrome(false);
	const errorText = useErrorText();
	const text = useMessageText();
	const href = useLinkHref();
	const registry = useRegistry(Apps);
	const links = useLinks();

	// Remember the last real Coding session on this device; opening Coding from Home returns to it if Pi still
	// locates it (never a stale path: an id gone or unreadable falls back to Coding's own start screen).
	const [lastSession] = useState<string | null>(() => {
		try {
			return localStorage.getItem("roam.coding.last-session");
		} catch {
			return null;
		}
	});
	const located = useLocate(
		lastSession === null ? undefined : { kind: "workspace", workspace: lastSession as WorkspaceId },
	);
	const lastPath = located.kind === "ready" ? located.path : undefined;
	const lastPresent =
		lastPath !== undefined &&
		lastPath.length > 0 &&
		lastPath[lastPath.length - 1]?.workspace === lastSession &&
		lastPath[lastPath.length - 1]?.present !== false;

	const observedApps = useMemo<ObservedApps>(() => {
		if (registry === undefined) return [];
		const registered = [...registry.byId.values()];
		const out: { id: string; title: string; listed: boolean }[] = [];
		for (const { value: app } of registered) {
			if (out.length >= 64) break;
			let title = text(app.title);
			if (typeof title !== "string" || title.length === 0) title = app.id;
			out.push({ id: app.id as string, title: title.slice(0, 200), listed: app.listed !== false });
		}
		return out;
	}, [registry, text]);
	const observedKey = useMemo(
		() => observedApps.map((app) => `${app.listed ? "1" : "0"}:${app.id}:${app.title}`).join("\u0000"),
		[observedApps],
	);
	const observedAppsRef = useRef<ObservedApps>(observedApps);
	observedAppsRef.current = observedApps;
	const observedQueuedRef = useRef<string>("");


	// Pi as held by the page's chrome (its id, presence and children: session status for the real AI status).
	const piHold = useWorkspace(PI_WORKSPACE, ["info", "children"]);
	const piInfo = piHold.kind === "ready" ? piHold.held.data.info : undefined;
	const childRows = piHold.kind === "ready" ? piHold.held.data.children.rows : undefined;
	// The most recently active session under Pi the current reader can see (Pi-persisted fallback when browser
	// storage is gone, e.g. an Android cold start on a new dynamic port). Only visible child rows count, so another
	// person's private session is never chosen.
	const latestSession = useMemo<string | null>(() => {
		const rows = (childRows ?? []).filter(
			(row) => row.kind === SessionWorkspace.name && row.presence.kind === "present",
		);
		let best: { id: string; at: number } | null = null;
		for (const row of rows) {
			if (row.presence.kind !== "present") continue;
			const at = row.presence.touchedAt;
			if (best === null || at > best.at) best = { id: row.workspace, at };
		}
		return best?.id ?? null;
	}, [childRows]);

	// The shared desktop state thing, seeded at Pi (`pi.home.state`).
	const listed = useThings(PI_WORKSPACE, { kind: HomeStateKind });
	const listedRow =
		listed.kind === "ready" ? listed.rows.find((row) => row.kind === HomeStateKind.name) : undefined;
	const stateHold = useThing(HomeStateKind, PI_WORKSPACE, listedRow?.thing, STATE_READ);
	const snap = stateHold.kind === "ready" ? stateHold.held : undefined;
	const state = snap?.data;
	const action = useAction(snap);

	// Refs the store and queue read between renders.
	const stateRef = useRef<HomeState | undefined>(state);
	stateRef.current = state;
	const snapRef = useRef(snap);
	snapRef.current = snap;
	const actionRef = useRef(action);
	actionRef.current = action;
	const versionRef = useRef(1);
	const pendingWritesRef = useRef(0);
	const loadedRef = useRef<LauncherState | null>(null);
	const pendingAvatarRef = useRef<AvatarId | null>(null);
	const queueRef = useRef<Promise<void>>(Promise.resolve());
	const publicRef = useRef<PublicDesktopState | null>(null);
	const stateHashRef = useRef<string | null>(null);
	const [externalRev, setExternalRev] = useState(0);
	const readyRef = useRef(false);

	// Real AI status from live session child rows at Pi (never invented): working > error > idle.
	const aiStatus = useMemo<AiStatus>(() => {
		const rows = (childRows ?? []).filter((row) => row.kind === SessionWorkspace.name);
		let working = false;
		let failed = false;
		for (const row of rows) {
			if (row.presence.kind !== "present") continue;
			if (row.presence.attention === "working") working = true;
			else if (row.presence.attention === "failed") failed = true;
		}
		if (working) return { kind: "working" };
		if (failed) return { kind: "error" };
		return { kind: "idle" };
	}, [childRows]);
	const aiStatusRef = useRef(aiStatus);
	aiStatusRef.current = aiStatus;

	// Keep the reference version in step with the held state when no local write is in flight.
	useEffect(() => {
		if (state !== undefined && pendingWritesRef.current === 0) versionRef.current = state.version;
	}, [state]);

	// React to external changes (agent or another device): remount the launcher with the new state; own writes
	// already updated `loadedRef` before the hold catches up, so they do not remount it.
	useEffect(() => {
		if (state === undefined) return;
		const next = toLauncherState(state);
		if (loadedRef.current === null) {
			loadedRef.current = next;
			return;
		}
		if (pendingWritesRef.current > 0) return;
		if (!sameLauncher(next, loadedRef.current)) {
			loadedRef.current = next;
			setExternalRev((rev) => rev + 1);
		}
	}, [state]);

	const publish = useCallback((pub: PublicDesktopState | null) => {
		publicRef.current = pub;
		const el = document.documentElement;
		if (pub === null) {
			delete el.dataset.roamDesktop;
			delete el.dataset.roamVersion;
			delete el.dataset.roamTheme;
			delete el.dataset.roamAvatar;
			delete el.dataset.roamThemeColor;
			delete el.dataset.roamWallpaper;
			delete el.dataset.roamAiStatus;
			delete el.dataset.roamStateHash;
			return;
		}
		el.dataset.roamDesktop = "ready";
		el.dataset.roamVersion = String(pub.version);
		el.dataset.roamTheme = pub.theme;
		el.dataset.roamAvatar = pub.avatar;
		el.dataset.roamThemeColor = pub.themeColor;
		el.dataset.roamWallpaper =
			pub.wallpaper.kind === "theme"
				? "theme"
				: pub.wallpaper.kind === "preset"
					? pub.wallpaper.id
					: "custom";
		el.dataset.roamAiStatus = pub.aiStatus.kind;
		if (stateHashRef.current !== null) el.dataset.roamStateHash = stateHashRef.current;
		window.dispatchEvent(new CustomEvent("roam:desktop-state", { detail: pub }));
	}, []);

	// Publish the ready state to the Android/page bridge; clean up when Home leaves.
	useEffect(() => {
		if (state === undefined) return;
		if (!readyRef.current) {
			readyRef.current = true;
			versionRef.current = state.version;
			loadedRef.current = toLauncherState(state);
		}
		stateHashRef.current = desktopStateFingerprint(state.avatar, state.wallpaper, state.pages);
		const pub: PublicDesktopState = {
			version: state.version,
			theme: state.theme,
			avatar: state.avatar,
			themeColor: state.themeColor ?? "coast",
			wallpaper: publicWallpaper(state.wallpaper),
			pages: state.pages,
			apps: state.apps,
			aiStatus: aiStatusRef.current,
		};
		publicRef.current = pub;
		window.RoamDesktop = { getState: () => publicRef.current };
		publish(pub);
	}, [state, publish]);

	useEffect(() => {
		if (state === undefined) return;
		const pub = publicRef.current;
		if (pub !== null) publish({ ...pub, aiStatus });
	}, [aiStatus, state, publish]);

	useEffect(
		() => () => {
			readyRef.current = false;
			loadedRef.current = null;
			publicRef.current = null;
			stateHashRef.current = null;
			publish(null);
			if (window.RoamDesktop !== undefined) delete window.RoamDesktop;
		},
		[publish],
	);

	// Serialized writes to the shared thing: queue, expectedVersion, conflict refusal; full-state saves from the
	// launcher become a field update. On success update the reference state and call RoamIcon only for an explicit
	// user avatar pick (never for agent/remote changes).
	const save = useCallback(
		(next: LauncherState): Promise<void> => {
			pendingWritesRef.current += 1;
			const run = async () => {
				try {
					const curSnap = snapRef.current;
					const update = curSnap?.can.write?.update;
					if (update === undefined) throw new Error("当前账号只能查看桌面");
					const expectedVersion = versionRef.current;
					const result = await actionRef.current.overlap((ctx) =>
						update(
							{
								expectedVersion,
								theme: next.theme,
								avatar: next.avatar,
								wallpaper: next.wallpaper,
								pages: next.pages.map((page) => page.map((cell) => cell ?? null)),
							},
							ctx,
						),
					);
					if (result.kind !== "done") {
						if (/version conflict|currentVersion/i.test(result.error)) {
							pendingAvatarRef.current = null;
							throw new Error("桌面已在别处更新，已同步最新状态，请再试一次");
						}
						pendingAvatarRef.current = null;
						throw new Error(errorText(result.error));
					}
					const saved = result.value;
					versionRef.current = saved.version;
					loadedRef.current = toLauncherState(saved);
					const picked = pendingAvatarRef.current;
					if (picked !== null) {
						pendingAvatarRef.current = null;
						if (saved.avatar === picked) {
							try {
								window.RoamIcon?.setIcon?.(saved.avatar);
							} catch {
								// The shell bridge is optional.
							}
						}
					}
				} catch (error) {
					pendingAvatarRef.current = null;
					throw error instanceof Error ? error : new Error(String(error));
				} finally {
					pendingWritesRef.current = Math.max(0, pendingWritesRef.current - 1);
				}
			};
			const chained = queueRef.current.then(run, run);
			queueRef.current = chained.catch(() => {});
			return chained;
		},
		[errorText],
	);

	const enqueueObserve = useCallback((appsSnapshot: ObservedApps) => {
		pendingWritesRef.current += 1;
		const run = async () => {
			try {
				const curSnap = snapRef.current;
				const observe = curSnap?.can.write?.observe;
				if (observe === undefined) return;
				const result = await actionRef.current.overlap((ctx) =>
					observe({ expectedVersion: versionRef.current, apps: appsSnapshot }, ctx),
				);
				if (result.kind === "done") versionRef.current = result.value.version;
			} finally {
				pendingWritesRef.current = Math.max(0, pendingWritesRef.current - 1);
			}
		};
		const chained = queueRef.current.then(run, run);
		queueRef.current = chained.catch(() => {});
	}, []);

	// Report the real app registry observed on this page into the shared thing (for the agent prompt/tools); the
	// launcher's own layout writes never carry it.
	useEffect(() => {
		if (state === undefined || observedApps.length === 0) return;
		if (sameApps(state.apps, observedApps)) return;
		if (observedQueuedRef.current === observedKey) return;
		observedQueuedRef.current = observedKey;
		enqueueObserve(observedApps);
	}, [state, observedApps, observedKey, enqueueObserve]);

	const store = useMemo<LauncherStore>(
		() => ({
			load: () => {
				const cur = stateRef.current;
				return cur === undefined ? null : toLauncherState(cur);
			},
			save: (next) => save(next),
		}),
		[save],
	);

	const apps = useMemo<readonly LauncherApp[]>(() => {
		const registered = registry === undefined ? [] : [...registry.byId.values()];
		const order = new Map<string, number>([
			[CodingApp as string, 0],
			[SettingsApp as string, 1],
		]);
		const list = registered
			.filter(({ value }) => value.listed && value.id !== HomeApp && value.id !== "roam.desktop.app")
			.map(({ value: app }) => {
				const Icon = app.icon;
				let title = text(app.title);
				if (typeof title !== "string" || title.length === 0) title = app.id;
				return {
					id: app.id as string,
					title,
					icon: Icon === undefined ? undefined : <Icon />,
				};
			});
		list.sort((a, b) => {
			const ao = order.get(a.id) ?? 50;
			const bo = order.get(b.id) ?? 50;
			return ao - bo;
		});
		return list;
	}, [registry, text]);

	// Fallback for a concrete-wallpaper state whose pages were never saved (pages=[] / all empty): the real
	// Launcher reconciles the same default layout for its first frame, so persist exactly that reconciled layout
	// into pi.home.state (and its snapshot). Legacy theme-following states are left to the Launcher's own migration
	// save; a non-empty user layout is never touched.
	const layoutSavingRef = useRef(false);
	useEffect(() => {
		if (state === undefined || apps.length === 0 || layoutSavingRef.current) return;
		if (state.pages.some((page) => page.some((cell) => typeof cell === "string" && cell.length > 0))) return;
		const launcherState = toLauncherState(state);
		if (needsStateMigration(launcherState)) return;
		const pages = reconcilePages([], apps.map((app) => app.id));
		if (!pages.some((page) => page.some((cell) => cell !== null))) return;
		layoutSavingRef.current = true;
		void save({ ...launcherState, pages })
			.catch(() => {})
			.finally(() => {
				layoutSavingRef.current = false;
			});
	}, [state, apps, save]);

	const openCoding = useCallback(
		(origin: "dock" | "icon") => {
			// Coding opens from the clicked Dock/icon rect: the real page grows upward out of that spot and Back
			// returns to Home because this is an ordinary history step.
			try {
				document.documentElement.dataset.roamFromHome = "programming";
			} catch {
				// ignore
			}
			const fromStorage = lastPresent && lastSession !== null ? (lastSession as WorkspaceId) : null;
			const target = fromStorage ?? (latestSession as WorkspaceId | null);
			const navigateToCoding = () => {
				if (target !== null) {
					links.open({ kind: "workspace", workspace: target }, { kind: "app", app: CodingApp });
				} else {
					navigate(homePath([], CodingApp));
				}
			};
			const rect = origin === "dock" ? dockRect() : (codingIconRect() ?? dockRect());
			openCodingFrom(rect, navigateToCoding);
		},
		[links, lastPresent, lastSession, latestSession],
	);

	const openProgramming = useCallback(() => openCoding("dock"), [openCoding]);

	const openApp = useCallback(
		(appId: string) => {
			if (appId === HomeApp || appId === "roam.desktop.app") return;
			if (appId === CodingApp) {
				openCoding("icon");
				return;
			}
			navigate(homePath([], appId as ViewId));
		},
		[openCoding],
	);

	const onAvatarChange = useCallback((avatar: AvatarId) => {
		// Only remember it; the icon is switched after the shared write succeeds (never on agent/remote changes).
		pendingAvatarRef.current = avatar;
	}, []);

	const onStateChange = useCallback(
		(next: LauncherState) => {
			const cur = stateRef.current;
			stateHashRef.current = desktopStateFingerprint(next.avatar, next.wallpaper, next.pages);
			const pub: PublicDesktopState = {
				version: versionRef.current,
				theme: next.theme,
				avatar: next.avatar,
				themeColor: cur?.themeColor ?? "coast",
				wallpaper: publicWallpaper(next.wallpaper),
				pages: next.pages.map((page) => page.map((cell) => cell ?? null)),
				apps: cur?.apps ?? [],
				aiStatus: aiStatusRef.current,
			};
			void cur;
			publish(pub);
		},
		[publish],
	);

	const host = useMemo<LauncherHost>(
		() => ({
			apps,
			store,
			openApp,
			openProgramming,
			onAvatarChange,
			onStateChange,
			aiStatus,
		}),
		[apps, store, openApp, openProgramming, onAvatarChange, onStateChange, aiStatus],
	);

	// Loading / unavailable / failed states (never a blank page): a calm loading screen, then Pi's own words.
	if (piHold.kind === "unavailable") return <NotAvailable />;
	if (piHold.kind === "failed") return <ErrorLine text={piHold.error} />;
	if (piHold.kind !== "ready") return <RoamLoading />;
	if (piInfo === undefined) return <RoamLoading />;
	if (stateHold.kind === "unavailable") return <NotAvailable />;
	if (stateHold.kind === "failed") return <ErrorLine text={stateHold.error} />;
	if (state === undefined) return <RoamLoading />;

	return (
		<div className={styles.root} data-roam-home-app="">
			<Launcher key={externalRev} host={host} className={styles.launcher} />
		</div>
	);
}

export { SettingsAppView } from "./settings-app.tsx";
