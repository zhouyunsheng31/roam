// The Settings app (`pi.home.settings`): a clean preferences home backed by Pi's real preference rows, the
// person's profile, every registered preference section (e.g. Keyboard shortcuts), and the complete Pi Settings
// face as subpages. Every subpage is a real history entry: in-page Back and the browser/Android system Back walk
// back level by level; Back at the preferences home returns to the desktop and never descends into a detail page.

import { PI_WORKSPACE } from "@earendil-works/pi-roam/v1";
import {
	type AppProps,
	ChevronRightIcon,
	ChoiceRow,
	ErrorLine,
	homePath,
	navigate,
	NotAvailable,
	PersonDetails,
	PersonIcon,
	RowHeading,
	RowList,
	Settings,
	SettingsIcon,
	useAction,
	useLinkHref,
	useMe,
	useMessageText,
	useRegistry,
	useThing,
	useThings,
	useWorkspace,
} from "@earendil-works/pi-roam/v1/web";
import { useChrome } from "@earendil-works/pi-roam/v1/web/chrome";
import { PersonName } from "@earendil-works/pi-roam/v1/web/kit";
import {
	type PreferenceSection,
	PreferenceSections,
	PreferenceViews,
	type PreferenceView,
} from "@earendil-works/pi-roam/v1/web/preferences";
import {
	type CSSProperties,
	type MouseEvent as ReactMouseEvent,
	type ReactNode,
	useCallback,
	useEffect,
	useMemo,
	useRef,
	useState,
} from "react";
import {
	HomeApp,
	HomeStateKind,
	SettingsApp,
	THEME_COLOR_OPTIONS,
	type ThemeColor,
	themeColorOption,
} from "./contract.ts";
import { SETTINGS_HOME, type SettingsRoute } from "./settings-route.ts";
import styles from "./settings-app.module.css";

declare global {
	interface Window {
		RoamHome?: { handleBack?: () => boolean };
	}
}

/** The previous same-document entry's URL, when the browser exposes Navigation API entries. */
function previousSameDocumentUrl(): string | null {
	try {
		const nav = (window as unknown as { navigation?: { currentEntry?: { index?: number } | null; entries?: () => { url?: string | null; sameDocument?: boolean }[] } }).navigation;
		const index = nav?.currentEntry?.index;
		if (typeof index !== "number" || index <= 0 || typeof nav?.entries !== "function") return null;
		const entry = nav.entries()[index - 1];
		return entry?.sameDocument && typeof entry.url === "string" ? entry.url : null;
	} catch {
		return null;
	}
}

function urlOf(raw: string): URL | null {
	try {
		const url = new URL(raw, location.href);
		return url.origin === location.origin ? url : null;
	} catch {
		return null;
	}
}

function isDesktopUrl(raw: string): boolean {
	const url = urlOf(raw);
	return url !== null && url.pathname === "/" && url.searchParams.get("app") === "pi.home.app";
}

function isSettingsUrl(raw: string): boolean {
	const url = urlOf(raw);
	return url !== null && url.searchParams.get("app") === "pi.home.settings";
}

/** A Pi page (desktop, Coding, another app): same-document history can step back to it exactly. */
function isPiUiUrl(raw: string): boolean {
	const url = urlOf(raw);
	return url !== null && !url.pathname.startsWith("/_pi-roam/");
}

function visible(element: Element): element is HTMLElement {
	if (!(element instanceof HTMLElement) || element.hidden) return false;
	if (element.getAttribute("aria-hidden") === "true") return false;
	const style = getComputedStyle(element);
	if (style.display === "none" || style.visibility === "hidden" || style.opacity === "0") return false;
	const rect = element.getBoundingClientRect();
	return rect.width > 0 || rect.height > 0;
}

/** Close a visible sheet, menu or dialog with Escape (for the Android/Back hook). */
function closeOverlayWithEscape(): boolean {
	const sheet = document.querySelector('.rl-sheet-layer, [data-rl-sheet], [data-roam-sheet]:not([data-roam-sheet="closed"])');
	if (sheet !== null && visible(sheet)) {
		dispatchEscape();
		return true;
	}
	for (const element of document.querySelectorAll('[role="dialog"], [role="alertdialog"], [role="menu"], [role="listbox"]')) {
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

/** The Settings app view: preferences home, profile, registered preference sections and the Pi Settings face. */
export function SettingsAppView({ route }: AppProps<SettingsRoute>) {
	useChrome(false);
	const linkHref = useLinkHref();
	const homeHref = linkHref(homePath([], HomeApp));
	const value = route.value;
	const sections = useRegistry(PreferenceSections) ?? [];
	const section = value.kind === "section" ? sections.find((entry) => entry.name === value.name) : undefined;
	const text = useMessageText();
	const title =
		value.kind === "home"
			? "设置"
			: value.kind === "profile"
				? "个人资料"
				: value.kind === "themeColor"
					? "主题色"
					: value.kind === "startupReport"
						? "自动上报启动耗时"
						: value.kind === "pi"
							? "全部设置"
							: section === undefined
								? "偏好设置"
								: text(section.title);

	// The Back control returns to wherever the person opened Settings from (the desktop, Coding, another Pi app)
	// by walking the same-document history one entry; only a direct deep link with no Pi page before it falls back
	// to the desktop. Returning by history keeps the original session URL and its unsent draft intact.
	const goDesktop = useCallback(() => {
		const prev = previousSameDocumentUrl();
		if (prev !== null && isPiUiUrl(prev) && !isSettingsUrl(prev)) {
			window.history.back();
			return;
		}
		navigate(homeHref);
	}, [homeHref]);

	const goParent = useCallback(() => {
		const prev = previousSameDocumentUrl();
		if (prev !== null && isSettingsUrl(prev)) {
			window.history.back();
			return;
		}
		route.replace(SETTINGS_HOME);
	}, [route]);

	const backHome = useCallback((event: ReactMouseEvent<HTMLAnchorElement>) => {
		const prev = previousSameDocumentUrl();
		if (prev !== null && isPiUiUrl(prev) && !isSettingsUrl(prev)) {
			event.preventDefault();
			window.history.back();
		}
		// Otherwise the real link navigates to the desktop (a history step) as usual.
	}, []);

	const prevUrl = previousSameDocumentUrl();
	const backToPiSource = prevUrl !== null && isPiUiUrl(prevUrl) && !isSettingsUrl(prevUrl);
	const homeLabel = backToPiSource && !isDesktopUrl(prevUrl) ? "返回" : "桌面";

	// Android / system Back hook: overlays first, subpages walk up, the home page returns to the desktop.
	useEffect(() => {
		const handler = () => {
			if (closeOverlayWithEscape()) return true;
			if (route.value.kind === "home") goDesktop();
			else goParent();
			return true;
		};
		const before = window.RoamHome;
		const next = { ...(before ?? {}), handleBack: handler };
		window.RoamHome = next;
		return () => {
			if (window.RoamHome === next) {
				if (before !== undefined) window.RoamHome = before;
				else delete window.RoamHome;
			}
		};
	}, [route.value.kind, goDesktop, goParent]);

	const onSectionPiece = useCallback(
		(piece: readonly string[]) => {
			if (route.value.kind === "section") route.replace(route.value, piece);
		},
		[route],
	);

	let body: ReactNode;
	if (value.kind === "home") body = <PreferencesHome routes={{ linkHref }} />;
	else if (value.kind === "profile") body = <ProfilePage />;
	else if (value.kind === "themeColor") body = <ThemeColorPage />;
	else if (value.kind === "startupReport") body = <StartupReportPage />;
	else if (value.kind === "pi") body = <PiSettingsPage />;
	else if (section === undefined)
		body = (
			<div className={styles.page} data-roam-settings-section={value.name}>
				<NotAvailable />
			</div>
		);
	else {
		const Section = section.component;
		body = (
			<div className={styles.page} data-roam-settings-section={value.name}>
				<Section onPiece={onSectionPiece} piece={route.inner} />
			</div>
		);
	}

	return (
		<div className={styles.app} data-roam-settings-app="">
			<header className={styles.bar}>
				{value.kind === "home" ? (
					<a
						aria-label={homeLabel === "桌面" ? "回到桌面" : "返回来源"}
						className={styles.back}
						data-roam-back-home=""
						href={homeHref}
						onClick={backHome}
					>
						<span aria-hidden="true">‹</span> {homeLabel}
					</a>
				) : (
					<button
						aria-label="返回上一级"
						className={styles.back}
						data-roam-settings-back=""
						onClick={goParent}
						type="button"
					>
						<span aria-hidden="true">‹</span> 返回
					</button>
				)}
				<div className={styles.title} data-roam-settings-title="">
					{value.kind === "home" ? <SettingsIcon /> : null}
					<span>{title}</span>
				</div>
				<span className={styles.barEnd} aria-hidden="true" />
			</header>
			<main className={styles.main} data-roam-settings-main="">
				{body}
			</main>
		</div>
	);
}

/** The preferences home: Pi's real preference rows under their groups, then profile, sections and the Pi face. */
function PreferencesHome({ routes }: { readonly routes: { readonly linkHref: (path: string) => string } }) {
	const text = useMessageText();
	const views = useRegistry(PreferenceViews) ?? [];
	const sections = useRegistry(PreferenceSections) ?? [];
	const me = useMe();
	const groups = useMemo(() => groupViews(views, text), [views, text]);
	const hrefOf = (piece: readonly string[]) => routes.linkHref(homePath(piece, SettingsApp));
	return (
		<div className={styles.page} data-roam-settings-home="">
			<div data-roam-settings-home-head="">
				<div className={styles.profileName}>偏好设置</div>
			</div>
			{groups.map((group) => (
				<section data-preference-group={group.heading ?? ""} key={group.heading ?? "rest"}>
					{group.heading === undefined ? null : <RowHeading>{group.heading}</RowHeading>}
					<RowList data={{ "data-roam-settings-prefs": "" }}>
						{group.views.map((view) => (
							<PreferenceRow key={view.preference.name} view={view} />
						))}
					</RowList>
				</section>
			))}
			<RowHeading>更多</RowHeading>
			<RowList data={{ "data-roam-settings-more": "" }}>
				<ChoiceRow
					data={{ "data-roam-settings-row": "profile" }}
					end={<ChevronRightIcon />}
					href={hrefOf(["profile"])}
					Icon={PersonIcon}
					name="个人资料"
					description={me?.kind === "person" ? me.name : undefined}
				/>
				<ThemeColorRow href={hrefOf(["theme-color"])} />
				<StartupReportRow href={hrefOf(["startup-report"])} />
				{sections.map((entry) => (
					<ChoiceRow
						data={{ "data-roam-settings-row": `section-${entry.name}` }}
						end={<ChevronRightIcon />}
						href={hrefOf(["section", entry.name])}
						Icon={entry.icon}
						key={entry.name}
						name={text(entry.title)}
					/>
				))}
				<ChoiceRow
					data={{ "data-roam-settings-row": "pi" }}
					end={<ChevronRightIcon />}
					href={hrefOf(["pi"])}
					Icon={SettingsIcon}
					name="全部设置"
					description="Pi、Agent 工具、条目、备份与 Roam 桌面"
				/>
			</RowList>
		</div>
	);
}

type PreferenceGroup = { readonly heading: string | undefined; readonly views: readonly PreferenceView[] };

function groupViews(
	views: readonly PreferenceView[],
	text: (message: NonNullable<PreferenceView["title"]>) => string,
): readonly PreferenceGroup[] {
	const grouped = new Map<string, PreferenceView[]>();
	const rest: PreferenceView[] = [];
	for (const view of views) {
		if (view.group === undefined) {
			rest.push(view);
			continue;
		}
		const heading = text(view.group);
		const listed = grouped.get(heading);
		if (listed === undefined) grouped.set(heading, [view]);
		else listed.push(view);
	}
	const groups = [...grouped].map(([heading, listed]) => ({ heading, views: listed }));
	return rest.length === 0 ? groups : [...groups, { heading: undefined, views: rest }];
}

function PreferenceRow({ view }: { readonly view: PreferenceView }) {
	const text = useMessageText();
	const Row = view.component;
	return <Row description={view.description === undefined ? undefined : text(view.description)} label={text(view.title)} />;
}

/** The person's own profile page: their real editable name and groups. */
function ProfilePage() {
	const me = useMe();
	if (me?.kind !== "person") return <NotAvailable />;
	return (
		<div className={styles.page} data-roam-settings-profile="">
			<div className={styles.profileName}>
				<PersonName person={me.person} />
			</div>
			<PersonDetails person={me.person} />
		</div>
	);
}

/** The complete Pi Settings face (Agent tools, things, backups, plugins and more) as a real subpage. */
function PiSettingsPage() {
	const piHold = useWorkspace(PI_WORKSPACE, ["info"]);
	if (piHold.kind === "unavailable") return <NotAvailable />;
	if (piHold.kind === "failed") return <ErrorLine text={piHold.error} />;
	if (piHold.kind !== "ready")
		return (
			<div className={styles.loadingLine} data-roam-settings-pi="">
				正在读取设置…
			</div>
		);
	const workspace = piHold.held.data.info.workspace;
	return (
		<div className={styles.page} data-roam-settings-pi="">
			<Settings target={{ kind: "workspace", workspace }} />
		</div>
	);
}


/* ---------- Theme color setting ---------- */

const THEME_STATE_READ = ["version", "themeColor"] as const;

function useThemeColorRead() {
	const listed = useThings(PI_WORKSPACE, { kind: HomeStateKind });
	const listedRow = listed.kind === "ready" ? listed.rows.find((row) => row.kind === HomeStateKind.name) : undefined;
	const stateHold = useThing(HomeStateKind, PI_WORKSPACE, listedRow?.thing, THEME_STATE_READ);
	const snap = stateHold.kind === "ready" ? stateHold.held : undefined;
	const data = snap?.data as { version?: number; themeColor?: string } | undefined;
	return { snap, data, current: themeColorOption(data?.themeColor) };
}

/** The preferences-home row: a colour dot, the name and the current theme colour. */
function ThemeColorRow({ href }: { readonly href: string }) {
	const { current } = useThemeColorRead();
	const Icon = useMemo(() => {
		function ThemeDotIcon() {
			return (
				<span
					className={styles.rowSwatch}
					data-row-theme-swatch={current.id}
					style={{ "--row-swatch": current.light, "--row-swatch-accent": current.accent } as CSSProperties}
					aria-hidden="true"
				/>
			);
		}
		return ThemeDotIcon;
	}, [current]);
	return (
		<ChoiceRow
			data={{ "data-roam-settings-row": "theme-color" }}
			end={<ChevronRightIcon />}
			href={href}
			Icon={Icon}
			name="主题色"
			description={`编程界面顶栏颜色 · ${current.name}`}
		/>
	);
}

/** The theme color picker: six accent colors; only the accent changes, the desktop layout stays single. */
function ThemeColorPage() {
	const { snap, data, current } = useThemeColorRead();
	const action = useAction(snap);
	const [pendingPick, setPendingPick] = useState<ThemeColor | null>(null);
	const [busy, setBusy] = useState(false);
	const [notice, setNotice] = useState("");
	const snapRef = useRef(snap);
	snapRef.current = snap;
	const actionRef = useRef(action);
	actionRef.current = action;
	const versionRef = useRef(data?.version ?? 1);
	useEffect(() => {
		if (typeof data?.version === "number") versionRef.current = data.version;
	}, [data?.version]);
	useEffect(() => {
		if (pendingPick !== null && data?.themeColor === pendingPick) setPendingPick(null);
	}, [data?.themeColor, pendingPick]);

	const active: ThemeColor = pendingPick ?? current.id;

	const choose = useCallback(
		(id: ThemeColor) => {
			if (busy) return;
			setBusy(true);
			setPendingPick(id);
			setNotice("正在保存…");
			void (async () => {
				for (let attempt = 0; attempt < 2; attempt++) {
					const hold = snapRef.current;
					const update = hold?.can.write?.update;
					if (update === undefined) {
						setBusy(false);
						setPendingPick(null);
						setNotice("当前账号无法修改主题色");
						return;
					}
					try {
						const result = await actionRef.current.overlap((ctx) =>
							update({ expectedVersion: versionRef.current, themeColor: id }, ctx),
						);
						if (result.kind === "done") {
							versionRef.current = result.value.version;
							setBusy(false);
							setNotice(`已保存：${themeColorOption(id).name}`);
							return;
						}
						if (attempt === 0 && /version conflict|currentVersion/i.test(result.error)) {
							const match = /currentVersion:\s*(\d+)/i.exec(result.error);
							if (match !== null) versionRef.current = Number(match[1]);
							await new Promise((resolve) => setTimeout(resolve, 150));
							continue;
						}
					} catch {
						// fall through to the error notice
					}
					setBusy(false);
					setPendingPick(null);
					setNotice("主题色没有保存成功，请再试一次");
					return;
				}
			})();
		},
		[busy],
	);

	if (data === undefined) {
		return (
			<div className={styles.page} data-roam-settings-theme-color="">
				<div className={styles.profileName}>主题色</div>
				<div className={styles.loadingLine}>正在读取主题色…</div>
			</div>
		);
	}

	return (
		<div className={styles.page} data-roam-settings-theme-color="">
			<div className={styles.profileName}>主题色</div>
			<p className={styles.hint}>
				用于编程界面的顶栏和外壳底色，浅色与深色外观都会自动适配；桌面壁纸、头像和图标布局不受影响。
			</p>
			<div className={styles.themeList} role="radiogroup" aria-label="主题色">
				{THEME_COLOR_OPTIONS.map((option) => {
					const selected = active === option.id;
					return (
						<button
							aria-checked={current.id === option.id}
							aria-label={option.name}
							className={styles.themeOption}
							data-selected={current.id === option.id ? "" : undefined}
							data-theme-color-option={option.id}
							disabled={busy}
							key={option.id}
							onClick={() => choose(option.id)}
							role="radio"
							style={
								{
									"--option-light": option.light,
									"--option-dark": option.dark,
									"--option-accent": option.accent,
								} as CSSProperties
							}
							type="button"
						>
							<span className={styles.themeSwatch} aria-hidden="true">
								<i />
							</span>
							<span className={styles.themeName}>{option.name}</span>
							{selected ? (
								<span className={styles.themeCheck} aria-hidden="true">
									✓
								</span>
							) : null}
						</button>
					);
				})}
			</div>
			<p className={styles.hint} data-roam-theme-color-status="" role="status">
				{notice || `当前主题色：${current.name}`}
			</p>
		</div>
	);
}

/* ---------- Startup metrics reporting setting ---------- */

type MetricsSettingsView = {
	readonly ok: boolean;
	readonly enabled: boolean;
	readonly consent: "unset" | "granted" | "denied";
	readonly pending: number;
};

type StartupMetricsBridge = {
	copyStartupLog?: () => Promise<unknown>;
	getStartupMetricsSettings?: () => Promise<unknown>;
	setStartupMetricsConsent?: (enabled: boolean) => Promise<unknown>;
};

function startupMetricsBridge(): StartupMetricsBridge | null {
	const holder = (globalThis as { RoamAndroid?: StartupMetricsBridge }).RoamAndroid;
	if (
		holder !== undefined &&
		typeof holder.getStartupMetricsSettings === "function" &&
		typeof holder.setStartupMetricsConsent === "function"
	)
		return holder;
	return null;
}

function parseMetricsResult(raw: unknown): MetricsSettingsView {
	const base = raw !== null && typeof raw === "object" ? (raw as Record<string, unknown>) : {};
	const inner =
		base.settings !== null && typeof base.settings === "object" ? (base.settings as Record<string, unknown>) : base;
	const ok = base.ok !== false && inner.ok !== false && base.error === undefined;
	const consentRaw =
		typeof inner.consent === "string" ? inner.consent : typeof base.consent === "string" ? base.consent : undefined;
	const enabledRaw =
		typeof inner.enabled === "boolean" ? inner.enabled : typeof base.enabled === "boolean" ? base.enabled : undefined;
	const enabled = enabledRaw ?? consentRaw === "granted";
	const consent: MetricsSettingsView["consent"] =
		consentRaw === "granted" || consentRaw === "denied" || consentRaw === "unset"
			? consentRaw
			: enabled
				? "granted"
				: "unset";
	const pendingRaw = typeof inner.pending === "number" ? inner.pending : base.pending;
	const pending = typeof pendingRaw === "number" && Number.isFinite(pendingRaw) && pendingRaw > 0 ? Math.floor(pendingRaw) : 0;
	return { ok, enabled, consent, pending };
}

/** The preferences-home row: the opt-in startup performance upload setting. */
function StartupReportRow({ href }: { readonly href: string }) {
	const Icon = useMemo(() => {
		function StartupReportIcon() {
			return (
				<svg aria-hidden="true" fill="none" height="20" viewBox="0 0 24 24" width="20">
					<path
						d="M4 19h16M6 16v-4M10 16V8M14 16v-6M18 16V5"
						stroke="currentColor"
						strokeLinecap="round"
						strokeWidth="1.8"
					/>
				</svg>
			);
		}
		return StartupReportIcon;
	}, []);
	return (
		<ChoiceRow
			data={{ "data-roam-settings-row": "startup-report" }}
			end={<ChevronRightIcon />}
			href={href}
			Icon={Icon}
			name="自动上报启动耗时"
			description="默认关闭；仅版本、启动类型、分段耗时和结果"
		/>
	);
}

/** Opt-in anonymous startup performance uploads, backed by the Android shell bridge (default off). */
function StartupReportPage() {
	const [loaded, setLoaded] = useState(false);
	const [available, setAvailable] = useState(true);
	const [enabled, setEnabled] = useState(false);
	const [consent, setConsent] = useState<MetricsSettingsView["consent"]>("unset");
	const [pending, setPending] = useState(0);
	const [busy, setBusy] = useState(false);
	const [notice, setNotice] = useState("");

	const load = useCallback(async () => {
		const bridge = startupMetricsBridge();
		if (bridge === null) {
			setAvailable(false);
			setLoaded(true);
			return;
		}
		try {
			const raw = await bridge.getStartupMetricsSettings?.();
			const parsed = parseMetricsResult(raw);
			setAvailable(parsed.ok);
			setEnabled(parsed.enabled);
			setConsent(parsed.consent);
			setPending(parsed.pending);
		} catch {
			setAvailable(false);
			setNotice("无法读取上报设置");
		} finally {
			setLoaded(true);
		}
	}, []);

	useEffect(() => {
		void load();
	}, [load]);

	const toggle = useCallback(async () => {
		if (busy || !available) return;
		const bridge = startupMetricsBridge();
		if (bridge === null) return;
		const next = !enabled;
		setBusy(true);
		setNotice("");
		try {
			const raw = await bridge.setStartupMetricsConsent?.(next);
			const parsed = parseMetricsResult(raw);
			if (!parsed.ok) {
				setNotice("设置没有保存成功，请再试一次");
				return;
			}
			setEnabled(parsed.enabled);
			setConsent(parsed.consent);
			setPending(parsed.pending);
			setNotice(
				parsed.enabled
					? "已开启自动上报，下次启动起会在后台上传匿名耗时记录"
					: "已关闭自动上报，并已清空待上传记录",
			);
		} catch {
			setNotice("设置没有保存成功，请再试一次");
		} finally {
			setBusy(false);
		}
	}, [available, busy, enabled]);

	const statusText = !loaded
		? "正在读取…"
		: !available
			? "仅 Roam 手机应用内可设置"
			: enabled
				? pending > 0
					? `已开启 · 待上传 ${pending} 条`
					: "已开启"
				: consent === "unset"
					? "已关闭（默认关闭，尚未同意）"
					: "已关闭";

	return (
		<div className={styles.page} data-roam-settings-startup-report="">
			<div className={styles.profileName}>自动上报启动耗时</div>
			<p className={styles.hint}>
				开启后，Roam 会在后台自动上传每次启动的匿名性能记录，用来改进启动速度。只包含：
			</p>
			<ul className={styles.reportList} data-roam-startup-report-scope="">
				<li>Roam 版本（版本号与 versionCode）</li>
				<li>启动类型（首次安装、升级、冷启动复用、热恢复）</li>
				<li>各阶段耗时（总耗时与各启动阶段毫秒数）</li>
				<li>启动结果（成功、失败、超时、被停止）</li>
			</ul>
			<p className={styles.hint}>
				不会上传聊天、文件、密钥、机型、系统版本、IP 地址、设备标识，也不包含任何自由文本或错误详情。
			</p>
			<div className={styles.switchRow}>
				<div className={styles.switchText}>
					<div className={styles.switchTitle}>自动上报启动耗时</div>
					<div className={styles.switchSub} data-roam-startup-report-status="" role="status">
						{statusText}
					</div>
				</div>
				<button
					aria-checked={enabled}
					aria-label="自动上报启动耗时"
					className={styles.switch}
					data-enabled={enabled ? "" : undefined}
					data-roam-startup-report-toggle=""
					disabled={busy || !available || !loaded}
					onClick={() => void toggle()}
					role="switch"
					type="button"
				>
					<span aria-hidden="true" />
				</button>
			</div>
			<p className={styles.hint}>
				默认关闭。打开即表示你同意自动上传；可随时在这里关闭。关闭会立即清空本机尚未上传的记录，之后不再发送；已上传的匿名统计无法撤回。
			</p>
			{startupMetricsBridge()?.copyStartupLog && (
				<button type="button" className={styles.switchRow} onClick={() => {
					void startupMetricsBridge()?.copyStartupLog?.().catch(() => setNotice("无法复制启动日志"));
				}}>
					复制启动日志
				</button>
			)}
			{notice ? (
				<p className={styles.hint} data-roam-startup-report-notice="" role="status">
					{notice}
				</p>
			) : null}
		</div>
	);
}

// Referenced for the section list's type (kept close to its consumer).
export type { PreferenceSection };
