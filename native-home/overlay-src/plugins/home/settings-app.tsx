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
	useLinkHref,
	useMe,
	useMessageText,
	useRegistry,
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
	type MouseEvent as ReactMouseEvent,
	type ReactNode,
	useCallback,
	useEffect,
	useMemo,
} from "react";
import { HomeApp, SettingsApp } from "./contract.ts";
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

// Referenced for the section list's type (kept close to its consumer).
export type { PreferenceSection };
