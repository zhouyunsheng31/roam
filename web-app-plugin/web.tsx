// The plugin's page facet: a real Roam app (`roam.web-apps.app`) listing registered local web services.
// Opening an app is a plain same-tab link to its stable loopback origin; Android's host validates it against
// registry.json (see ANDROID.md), the old APK hands it to the system browser, and desktop browsers navigate to it.

import { defineFacet, Translations } from "@earendil-works/pi-roam/v1";
import { appView, homePath, PublicIcon } from "@earendil-works/pi-roam/v1/web";
import { messages } from "./messages.ts";
import { useChrome } from "@earendil-works/pi-roam/v1/web/chrome";
import { HomeApp } from "@earendil-works/pi-roam/v1/home";
import type { AppProps } from "@earendil-works/pi-roam/v1/web";
import { type FormEvent, useEffect, useState } from "react";
import {
	ADD_PATH,
	REFRESH_PATH,
	REMOVE_PATH,
	STATUS_PATH,
	TOGGLE_PATH,
	WebAppsApp,
	type AppStatusView,
	type StatusView,
} from "./contract.ts";
import styles from "./web-apps.module.css";

const SIGN_IN_KEY = "pi.sign-in";

function authHeaders(json: boolean): Record<string, string> {
	const headers: Record<string, string> = {};
	const token = typeof localStorage === "undefined" ? null : localStorage.getItem(SIGN_IN_KEY);
	if (token !== null && token !== "") headers.Authorization = `Bearer ${token}`;
	if (json) headers["Content-Type"] = "application/json";
	return headers;
}

async function api<T>(path: string, init?: { method?: string; body?: unknown }): Promise<T> {
	const response = await fetch(path, {
		method: init?.method ?? "GET",
		headers: authHeaders(init?.body !== undefined),
		body: init?.body === undefined ? undefined : JSON.stringify(init.body),
		cache: "no-store",
	});
	let data: unknown = undefined;
	try {
		data = await response.json();
	} catch {
		// non-JSON error body
	}
	if (!response.ok) {
		const record = data !== null && typeof data === "object" ? (data as Record<string, unknown>) : undefined;
		const message = typeof record?.error === "string" ? record.error : `请求失败（HTTP ${response.status}）`;
		throw new Error(message);
	}
	return data as T;
}

function StatusBadge({ app }: { readonly app: AppStatusView }) {
	const label =
		app.state === "ready" ? "可打开" : app.state === "disabled" ? "已停用" : app.state === "starting" ? "检测中" : "异常";
	const cls = app.state === "ready" ? `${styles.badge} ${styles.badgeReady}` : app.state === "error" ? `${styles.badge} ${styles.badgeError}` : styles.badge;
	return <span className={cls}>{label}</span>;
}

function AppCard({
	app,
	busy,
	onToggle,
	onRemove,
	onRefresh,
	confirmRemove,
	setConfirmRemove,
}: {
	readonly app: AppStatusView;
	readonly busy: boolean;
	readonly onToggle: (app: AppStatusView) => void;
	readonly onRemove: (app: AppStatusView) => void;
	readonly onRefresh: () => void;
	readonly confirmRemove: string | null;
	readonly setConfirmRemove: (id: string | null) => void;
}) {
	const confirming = confirmRemove === app.id;
	return (
		<li className={styles.card} data-web-app={app.id} data-web-app-state={app.state}>
			<div className={styles.cardHead}>
				<h2 className={styles.appTitle}>{app.title}</h2>
				<span className={styles.appId}>{app.id}</span>
				<StatusBadge app={app} />
			</div>
			<div className={styles.cardBody}>
				{app.origin !== null && (
					<div className={`${styles.line} ${styles.mono}`} data-web-app-origin>
						{app.origin}/
					</div>
				)}
				<div className={styles.line}>
					上游 <span className={styles.mono}>{app.upstream}</span>
					{app.verify === null ? " · 仅检查连通性" : ` · 校验 ${app.verify.path}${app.verify.contains === undefined ? "" : ` 含「${app.verify.contains}」`}`}
				</div>
				{app.error !== null && (
					<div className={styles.error} data-web-app-error>
						{app.error.message}
					</div>
				)}
				{app.state === "ready" && !app.verified && (
					<div className={styles.warn}>未配置身份标记（verify），只确认了端口上有 HTTP 响应；端口被别的服务占用时无法识别。</div>
				)}
				{app.openable && app.origin !== null && (
					<div className={styles.actions}>
						<a className={styles.open} href={`${app.origin}/`} data-web-app-open={app.id}>
							打开
						</a>
						<span className={styles.warn}>首次打开若未自动进入，请稍候或刷新</span>
					</div>
				)}
				<div className={styles.actions}>
					{!app.openable && app.state === "error" && (
						<button className={styles.smallButton} type="button" disabled={busy} onClick={onRefresh}>
							重新检测
						</button>
					)}
					<button
						className={styles.smallButton}
						type="button"
						disabled={busy}
						onClick={() => onToggle(app)}
						data-web-app-toggle={app.id}
					>
						{app.enabled ? "停用" : "启用"}
					</button>
					<button
						className={styles.smallButton}
						type="button"
						disabled={busy}
						onClick={() => {
							if (confirming) {
								setConfirmRemove(null);
								onRemove(app);
							} else {
								setConfirmRemove(app.id);
							}
						}}
						data-web-app-remove={app.id}
					>
						{confirming ? "确认移除（地址保留不复用）" : "移除"}
					</button>
					{confirming && (
						<button className={styles.smallButton} type="button" onClick={() => setConfirmRemove(null)}>
							取消
						</button>
					)}
				</div>
			</div>
		</li>
	);
}

function WebAppsView(_props: AppProps<undefined>) {
	useChrome(false);
	const [status, setStatus] = useState<StatusView | null>(null);
	const [loadError, setLoadError] = useState<string | null>(null);
	const [busy, setBusy] = useState(false);
	const [formError, setFormError] = useState<string | null>(null);
	const [confirmRemove, setConfirmRemove] = useState<string | null>(null);
	const [localPage, setLocalPage] = useState(true);
	const [id, setId] = useState("");
	const [title, setTitle] = useState("");
	const [port, setPort] = useState("");
	const [verifyPath, setVerifyPath] = useState("/");
	const [verifyContains, setVerifyContains] = useState("");

	useEffect(() => {
		const host = window.location.hostname;
		setLocalPage(host === "127.0.0.1" || host === "localhost" || host === "::1" || host === "[::1]");
	}, []);

	useEffect(() => {
		let alive = true;
		let inFlight = false;
		const load = async () => {
			if (inFlight) return;
			inFlight = true;
			try {
				const next = await api<StatusView>(STATUS_PATH);
				if (!alive) return;
				setStatus(next);
				setLoadError(null);
			} catch (error) {
				if (!alive) return;
				setLoadError(error instanceof Error ? error.message : String(error));
			} finally {
				inFlight = false;
			}
		};
		void load();
		const timer = window.setInterval(() => void load(), 2500);
		return () => {
			alive = false;
			window.clearInterval(timer);
		};
	}, []);

	const applyResult = (result: { readonly ok?: boolean; readonly status?: StatusView }) => {
		if (result.status !== undefined) setStatus(result.status);
	};

	const run = async (work: () => Promise<{ readonly ok?: boolean; readonly status?: StatusView }>) => {
		setBusy(true);
		try {
			applyResult(await work());
			setLoadError(null);
			return true;
		} catch (error) {
			setLoadError(error instanceof Error ? error.message : String(error));
			return false;
		} finally {
			setBusy(false);
		}
	};

	const refresh = () => {
		void run(() => api<{ ok: true; status: StatusView }>(REFRESH_PATH, { method: "POST" }));
	};

	const onToggle = (app: AppStatusView) => {
		setConfirmRemove(null);
		void run(() => api<{ ok: true; status: StatusView }>(TOGGLE_PATH, { method: "POST", body: { id: app.id, enabled: !app.enabled } }));
	};

	const onRemove = (app: AppStatusView) => {
		void run(() => api<{ ok: true; status: StatusView }>(REMOVE_PATH, { method: "POST", body: { id: app.id } }));
	};

	const onAdd = async (event: FormEvent<HTMLFormElement>) => {
		event.preventDefault();
		setFormError(null);
		const portNumber = Number(port);
		if (!Number.isInteger(portNumber)) {
			setFormError("上游端口必须是整数");
			return;
		}
		const ok = await run(() =>
			api<{ ok: true; status: StatusView }>(ADD_PATH, {
				method: "POST",
				body: {
					id: id.trim(),
					title: title.trim(),
					upstreamPort: portNumber,
					verifyPath: verifyPath.trim(),
					verifyContains: verifyContains.trim(),
				},
			}),
		);
		if (ok) {
			setId("");
			setTitle("");
			setPort("");
			setVerifyPath("/");
			setVerifyContains("");
		}
	};

	const backHref = homePath([], HomeApp);

	return (
		<div className={styles.root} data-web-apps-app>
			<div className={styles.shell}>
				<header className={styles.top}>
					<a className={styles.back} href={backHref} data-web-apps-back>
						‹ 桌面
					</a>
					<h1 className={styles.title}>本地 Web 应用</h1>
					<button className={styles.refresh} type="button" disabled={busy} onClick={refresh} data-web-apps-refresh>
						{busy ? "检测中…" : "重新检测"}
					</button>
				</header>
				<p className={styles.lead}>
					每个应用有自己稳定的本机地址（独立回环 IP），同名 Cookie、登录状态和 <code>/api</code> 路径互不串用。打开会进入系统浏览器（旧版壳）或 Roam 的独立应用页（新版壳），应用无法取得 Pi 的权限。
				</p>

				{!localPage && (
					<div className={`${styles.notice} ${styles.errorNotice}`} data-web-apps-remote-warning>
						当前 Pi 页面不是通过本机 127.0.0.1 打开的（例如公网地址或远程访问），本地 Web 应用入口已隐藏：127.0.0.x 地址只在这一台设备上有效。
					</div>
				)}
				{loadError !== null && (
					<div className={`${styles.notice} ${styles.errorNotice}`} data-web-apps-load-error>
						{loadError}
					</div>
				)}
				{status?.fatalError != null && (
					<div className={`${styles.notice} ${styles.errorNotice}`} data-web-apps-fatal>
						{status.fatalError}
					</div>
				)}
				{status?.configError != null && (
					<div className={`${styles.notice} ${styles.errorNotice}`} data-web-apps-config-error>
						配置文件有误：{status.configError}
					</div>
				)}
				{status !== null && status.configErrors.length > 0 && (
					<div className={`${styles.notice} ${styles.errorNotice}`} data-web-apps-entry-errors>
						以下配置条目未加载：{"\n"}
						{status.configErrors.join("\n")}
					</div>
				)}

				{!localPage ? null : status === null ? (
					<div className={styles.empty}>{loadError === null ? "正在读取应用列表…" : "暂时无法读取应用列表"}</div>
				) : status.apps.length === 0 ? (
					<div className={styles.empty} data-web-apps-empty>
						还没有注册本地 Web 应用。在下方填写应用名称和它在本机监听的端口（例如 SillyTavern 的 8000），保存后会为它分配稳定地址。
					</div>
				) : (
					<ul className={styles.list}>
						{status.apps.map((app) => (
							<AppCard
								key={app.id}
								app={app}
								busy={busy}
								onToggle={onToggle}
								onRemove={onRemove}
								onRefresh={refresh}
								confirmRemove={confirmRemove}
								setConfirmRemove={setConfirmRemove}
							/>
						))}
					</ul>
				)}

				{localPage && status !== null && (
					<form className={styles.form} onSubmit={(event) => void onAdd(event)} data-web-apps-form>
						<h2 className={styles.formTitle}>注册本地 Web 应用</h2>
						<div className={styles.fields}>
							<label className={styles.label}>
								标识（小写字母/数字/-）
								<input className={styles.input} value={id} onChange={(event) => setId(event.target.value)} placeholder="tavern" required data-web-apps-input-id />
							</label>
							<label className={styles.label}>
								显示名称
								<input className={styles.input} value={title} onChange={(event) => setTitle(event.target.value)} placeholder="SillyTavern" data-web-apps-input-title />
							</label>
							<label className={styles.label}>
								上游端口（127.0.0.1）
								<input className={styles.input} value={port} onChange={(event) => setPort(event.target.value)} placeholder="8000" inputMode="numeric" required data-web-apps-input-port />
							</label>
							<label className={styles.label}>
								身份校验路径（可留空）
								<input className={styles.input} value={verifyPath} onChange={(event) => setVerifyPath(event.target.value)} placeholder="/" data-web-apps-input-verify-path />
							</label>
							<label className={styles.label}>
								身份标记文本（可留空）
								<input className={styles.input} value={verifyContains} onChange={(event) => setVerifyContains(event.target.value)} placeholder="SillyTavern" data-web-apps-input-verify-contains />
							</label>
						</div>
						{formError !== null && <div className={styles.formError}>{formError}</div>}
						<button className={styles.submit} type="submit" disabled={busy} data-web-apps-submit>
							注册应用
						</button>
						<div className={styles.foot}>
							填入「身份校验路径/标记」后，端口被别的服务占用会明确报错并拒绝转发；留空则只检查连通性。应用密码或登录方式仍由应用自己管理；重启后是否免登录取决于应用是否签发持久 Cookie（带 Max-Age/Expires），仅会话 Cookie 可能在关闭浏览器或重启后被清除。
						</div>
					</form>
				)}

				{status !== null && (
					<div className={styles.foot} data-web-apps-paths>
						配置文件：<span className={styles.mono}>{status.configPath}</span>
						<br />
						登记快照：<span className={styles.mono}>{status.registryPath}</span>
					</div>
				)}
			</div>
		</div>
	);
}

export default defineFacet((_host, self) => {
	appView(self, {
		id: WebAppsApp,
		title: messages.message("appTitle"),
		icon: PublicIcon,
		component: WebAppsView,
		chrome: "app",
	});
	self.contribute(Translations, messages.translations);
});
