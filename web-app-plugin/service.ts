// The runtime coordinator: reads config.json, owns the allocation ledger, binds one loopback gateway per app,
// probes upstream identity, writes registry.json for the Android host and answers the plugin page's status API.

import { createServer, request as httpRequest, type IncomingMessage, type Server, type ServerResponse } from "node:http";
import { watchFile, unwatchFile, promises as fsp } from "node:fs";
import type { Socket } from "node:net";
import path from "node:path";
import { randomBytes } from "node:crypto";
import {
	appOrigin,
	appConfigFromInput,
	defaultConfig,
	hostFromOctet,
	initialAppState,
	isValidId,
	MAX_APPS,
	parseConfig,
	parseState,
	serializeConfig,
	serializeState,
	serializeRegistry,
	HOST_MAX_OCTET,
	type AppAllocation,
	type AppConfig,
	type AppErrorView,
	type AppPhase,
	type AppStatusView,
	type NormalizedConfig,
	type RegistryApp,
	type StateFile,
	type StatusView,
} from "./config.ts";
import { proxyHttp, proxyUpgrade, type ProxyTarget } from "./proxy.ts";

export type ServiceOptions = {
	readonly dataDir: string;
	readonly getPiPort?: () => number | undefined;
	readonly log?: (message: string) => void;
};

type AppRuntime = {
	config: AppConfig;
	allocation: AppAllocation | null;
	origin: string | null;
	state: AppPhase;
	error: AppErrorView | null;
	verified: boolean;
	bound: boolean;
	server: Server | null;
	sockets: Set<Socket>;
	lastProbeAt: number | null;
	lastProbeOk: boolean | null;
	probeInFlight: Promise<void> | null;
	probeSeq: number;
	nextProbeAt: number;
	nextBindTryAt: number;
	fresh: boolean;
	closed: boolean;
};

class AllocError extends Error {
	readonly code: string;
	constructor(code: string, message: string) {
		super(message);
		this.code = code;
	}
}

function errorText(error: unknown): string {
	if (error instanceof Error) {
		const code = (error as NodeJS.ErrnoException).code;
		return code === undefined ? error.message : `${code}: ${error.message}`;
	}
	return String(error);
}

function escapeHtml(text: string): string {
	return text.replaceAll("&", "&amp;").replaceAll("<", "&lt;").replaceAll(">", "&gt;").replaceAll('"', "&quot;");
}

async function atomicWrite(file: string, text: string, mode = 0o600): Promise<void> {
	const tmp = `${file}.tmp-${process.pid}-${randomBytes(4).toString("hex")}`;
	await fsp.writeFile(tmp, text, { mode });
	try {
		await fsp.chmod(tmp, mode);
	} catch {
		// best effort
	}
	await fsp.rename(tmp, file);
}

function sameAppConfig(a: AppConfig, b: AppConfig): boolean {
	if (a.id !== b.id || a.title !== b.title || a.enabled !== b.enabled) return false;
	if (a.upstream.origin !== b.upstream.origin) return false;
	if ((a.verify === undefined) !== (b.verify === undefined)) return false;
	if (a.verify !== undefined && b.verify !== undefined) {
		if (a.verify.path !== b.verify.path || a.verify.contains !== b.verify.contains || a.verify.status !== b.verify.status) return false;
	}
	return true;
}

function isHtmlRequest(req: IncomingMessage): boolean {
	const method = (req.method ?? "GET").toUpperCase();
	if (method !== "GET" && method !== "HEAD") return false;
	const accept = String(req.headers.accept ?? "");
	if (accept.includes("text/html")) return true;
	const dest = String(req.headers["sec-fetch-dest"] ?? "");
	return dest === "document" || dest === "iframe" || dest === "frame";
}

export class AppsService {
	readonly baseDir: string;
	readonly configPath: string;
	readonly statePath: string;
	readonly registryPath: string;

	#options: ServiceOptions;
	#log: (message: string) => void;
	#stopped = true;
	#started = false;
	#state: StateFile = initialAppState();
	#config: NormalizedConfig = defaultConfig();
	#configError: string | null = null;
	#configErrors: string[] = [];
	#fatalError: string | null = null;
	#apps = new Map<string, AppRuntime>();
	#stateDirty = false;
	#opChain: Promise<unknown> = Promise.resolve();
	#registryChain: Promise<void> = Promise.resolve();
	#registrySig = "";
	#heartbeat: ReturnType<typeof setInterval> | undefined;
	#reconcileTimer: ReturnType<typeof setTimeout> | undefined;
	#configWatch = () => {
		if (this.#stopped) return;
		this.#scheduleReconcile();
	};

	constructor(options: ServiceOptions) {
		this.#options = options;
		this.#log = options.log ?? (() => {});
		this.baseDir = path.join(options.dataDir, "web-apps");
		this.configPath = path.join(this.baseDir, "config.json");
		this.statePath = path.join(this.baseDir, "state.json");
		this.registryPath = path.join(this.baseDir, "registry.json");
	}

	get started(): boolean {
		return this.#started && !this.#stopped;
	}

	/** Starts watching config, loads ledger/config, binds gateways. Idempotent. */
	async start(): Promise<void> {
		if (this.#started) return;
		this.#started = true;
		this.#stopped = false;
		await fsp.mkdir(this.baseDir, { recursive: true, mode: 0o700 });
		// Fail closed in the host's registry until apps are actually bound and verified.
		await this.#writeRegistryNow();
		try {
			await this.#loadState();
		} catch (error) {
			this.#fatalError = `地址账本（${this.statePath}）无法读取或已损坏，已停止启动应用以避免复用 IP/Cookie：${errorText(error)}`;
			this.#log(this.#fatalError);
			await this.#writeRegistryNow();
			return;
		}
		await this.#loadConfigInitial();
		watchFile(this.configPath, { interval: 1000, persistent: false }, this.#configWatch);
		this.#heartbeat = setInterval(() => this.#heartbeatTick(), 1000);
		this.#heartbeat.unref?.();
		await this.enqueue(() => this.#reconcile());
	}

	async stop(): Promise<void> {
		if (!this.#started || this.#stopped) return;
		this.#stopped = true;
		if (this.#heartbeat !== undefined) clearInterval(this.#heartbeat);
		this.#heartbeat = undefined;
		if (this.#reconcileTimer !== undefined) clearTimeout(this.#reconcileTimer);
		this.#reconcileTimer = undefined;
		try {
			unwatchFile(this.configPath, this.#configWatch);
		} catch {
			// ignore
		}
		await this.enqueue(async () => {
			for (const app of this.#apps.values()) {
				app.closed = true;
				app.probeSeq += 1;
				await this.#stopServer(app);
			}
			this.#apps.clear();
		}).catch(() => {});
		await this.#writeRegistryNow();
		this.#started = false;
	}

	status(): StatusView {
		const order = new Map(this.#config.apps.map((app, index) => [app.id, index]));
		const apps: AppStatusView[] = [...this.#apps.values()]
			.filter((app) => order.has(app.config.id))
			.sort((a, b) => (order.get(a.config.id) ?? 0) - (order.get(b.config.id) ?? 0))
			.map((app) => this.#statusOf(app));
		return {
			ok: true,
			generatedAt: new Date().toISOString(),
			dataDir: this.#options.dataDir,
			baseDir: this.baseDir,
			configPath: this.configPath,
			statePath: this.statePath,
			registryPath: this.registryPath,
			portRange: { min: this.#config.portMin, max: this.#config.portMax },
			probeIntervalMs: this.#config.probeIntervalMs,
			fatalError: this.#fatalError,
			configError: this.#configError,
			configErrors: this.#configErrors,
			apps,
		};
	}

	async refresh(): Promise<StatusView> {
		await this.enqueue(async () => {
			if (this.#stopped || this.#fatalError !== null) return;
			await this.#reconcile();
			for (const app of this.#apps.values()) {
				if (app.closed || !app.config.enabled) continue;
				if (!app.bound) {
					await this.#startApp(app);
				} else {
					await this.#probeApp(app);
				}
			}
			await this.#writeRegistryNowIfChanged();
		});
		return this.status();
	}

	async addApp(input: unknown): Promise<StatusView> {
		const { app } = appConfigFromInput(input, this.#config.portMin, this.#config.portMax);
		await this.enqueue(async () => {
			if (this.#fatalError !== null) throw new Error(this.#fatalError);
			const current = await this.#readConfigForEdit();
			if (current.apps.length >= MAX_APPS) throw new Error(`应用数量已达上限 ${MAX_APPS}`);
			if (current.apps.some((one) => one.id === app.id)) throw new Error(`应用标识已存在：${app.id}`);
			const piPort = this.#options.getPiPort?.();
			if (piPort !== undefined && app.upstream.port === piPort) throw new Error(`上游端口 ${app.upstream.port} 是 Pi 自身端口，不能代理 Pi`);
			const next: NormalizedConfig = { ...current, apps: [...current.apps, app] };
			await atomicWrite(this.configPath, serializeConfig(next));
			await this.#reconcile();
			await this.#writeRegistryNowIfChanged();
		});
		return this.status();
	}

	async removeApp(id: unknown): Promise<StatusView> {
		if (typeof id !== "string" || !isValidId(id)) throw new Error("应用标识不合法");
		await this.enqueue(async () => {
			if (this.#fatalError !== null) throw new Error(this.#fatalError);
			const current = await this.#readConfigForEdit();
			if (!current.apps.some((one) => one.id === id)) throw new Error(`没有这个应用：${id}`);
			const next: NormalizedConfig = { ...current, apps: current.apps.filter((one) => one.id !== id) };
			await atomicWrite(this.configPath, serializeConfig(next));
			await this.#reconcile();
			await this.#writeRegistryNowIfChanged();
		});
		return this.status();
	}

	async setEnabled(id: unknown, enabled: unknown): Promise<StatusView> {
		if (typeof id !== "string" || !isValidId(id)) throw new Error("应用标识不合法");
		if (typeof enabled !== "boolean") throw new Error("enabled 必须是布尔值");
		await this.enqueue(async () => {
			if (this.#fatalError !== null) throw new Error(this.#fatalError);
			const current = await this.#readConfigForEdit();
			if (!current.apps.some((one) => one.id === id)) throw new Error(`没有这个应用：${id}`);
			const next: NormalizedConfig = {
				...current,
				apps: current.apps.map((one) => (one.id === id ? { ...one, enabled } : one)),
			};
			await atomicWrite(this.configPath, serializeConfig(next));
			await this.#reconcile();
			await this.#writeRegistryNowIfChanged();
		});
		return this.status();
	}

	// ---------- state / config loading ----------

	async #loadState(): Promise<void> {
		let text: string;
		try {
			text = await fsp.readFile(this.statePath, "utf8");
		} catch (error) {
			if ((error as NodeJS.ErrnoException).code === "ENOENT") {
				this.#state = initialAppState();
				return;
			}
			throw error;
		}
		this.#state = parseState(text);
	}

	async #loadConfigInitial(): Promise<void> {
		try {
			const text = await fsp.readFile(this.configPath, "utf8");
			const parsed = parseConfig(text);
			this.#config = parsed.config;
			this.#configError = null;
			this.#configErrors = parsed.errors;
		} catch (error) {
			if ((error as NodeJS.ErrnoException).code === "ENOENT") {
				this.#config = defaultConfig();
				this.#configError = null;
				this.#configErrors = [];
				try {
					await atomicWrite(this.configPath, serializeConfig(this.#config));
				} catch (writeError) {
					this.#log(`无法写入默认 config.json：${errorText(writeError)}`);
				}
			} else {
				this.#config = defaultConfig();
				this.#configError = errorText(error);
				this.#configErrors = [];
				this.#log(`config.json 无效：${this.#configError}`);
			}
		}
	}

	async #readConfigForEdit(): Promise<NormalizedConfig> {
		let text: string;
		try {
			text = await fsp.readFile(this.configPath, "utf8");
		} catch (error) {
			if ((error as NodeJS.ErrnoException).code === "ENOENT") return defaultConfig();
			throw error;
		}
		const parsed = parseConfig(text);
		if (parsed.errors.length > 0) throw new Error(`配置文件有错误，请先修正：${parsed.errors.join("；")}`);
		return parsed.config;
	}

	enqueue<T>(fn: () => Promise<T>): Promise<T> {
		const run = this.#opChain.then(fn, fn);
		this.#opChain = run.then(
			() => undefined,
			() => undefined,
		);
		return run;
	}

	#scheduleReconcile(): void {
		if (this.#reconcileTimer !== undefined) clearTimeout(this.#reconcileTimer);
		this.#reconcileTimer = setTimeout(() => {
			this.#reconcileTimer = undefined;
			void this.enqueue(() => this.#reconcile()).catch((error) => this.#log(`配置重载失败：${errorText(error)}`));
		}, 250);
		this.#reconcileTimer.unref?.();
	}

	// ---------- reconcile / allocation ----------

	async #reconcile(): Promise<void> {
		if (this.#stopped || this.#fatalError !== null) return;
		let nextConfig: NormalizedConfig;
		let nextErrors: string[] = [];
		try {
			const text = await fsp.readFile(this.configPath, "utf8");
			const parsed = parseConfig(text);
			nextConfig = parsed.config;
			nextErrors = parsed.errors;
		} catch (error) {
			if ((error as NodeJS.ErrnoException).code === "ENOENT") {
				nextConfig = defaultConfig();
				nextErrors = [];
			} else {
				// Keep currently running apps on a bad/half-written config; show the error.
				this.#configError = errorText(error);
				this.#log(`config.json 无效，保留正在运行的应用：${this.#configError}`);
				this.#writeRegistry();
				return;
			}
		}
		this.#config = nextConfig;
		this.#configError = null;
		this.#configErrors = nextErrors;
		if (nextErrors.length > 0) this.#log(`config.json 有 ${nextErrors.length} 个条目未加载：${nextErrors.join("；")}`);

		const desired = new Map(this.#config.apps.map((app) => [app.id, app]));

		// Remove apps no longer configured (their addresses stay reserved forever in the ledger).
		for (const [id, app] of [...this.#apps]) {
			if (desired.has(id)) continue;
			app.closed = true;
			app.probeSeq += 1;
			await this.#stopServer(app);
			if (app.allocation !== null) {
				const alloc = this.#state.allocations[id];
				if (alloc !== undefined && !alloc.retired) {
					this.#setAllocation({ ...alloc, retired: true, retiredAt: new Date().toISOString() });
					await this.#persistState();
				}
			}
			this.#apps.delete(id);
		}

		// Update existing apps.
		for (const app of this.#apps.values()) {
			const cfg = desired.get(app.config.id);
			if (cfg === undefined) continue;
			const changed = !sameAppConfig(app.config, cfg);
			app.config = cfg;
			if (!cfg.enabled) {
				await this.#stopServer(app);
				app.state = "disabled";
				app.error = null;
				app.origin = app.allocation === null ? null : appOrigin(app.allocation.host, app.allocation.port);
				app.verified = cfg.verify !== undefined;
				continue;
			}
			if (app.allocation === null) {
				try {
					await this.#ensureAllocation(app);
				} catch (error) {
					app.state = "error";
					app.error = {
						code: error instanceof AllocError ? error.code : "bind_failed",
						message: error instanceof Error ? error.message : String(error),
					};
					app.nextBindTryAt = Date.now() + Math.max(1000, this.#config.probeIntervalMs);
					continue;
				}
			}
			if (!app.bound) {
				await this.#startApp(app);
			} else if (changed) {
				app.state = "starting";
				app.error = null;
				app.verified = cfg.verify !== undefined;
				app.nextProbeAt = 0;
				void this.#probeApp(app).catch(() => {});
			}
		}

		// Start new apps.
		for (const cfg of this.#config.apps) {
			if (this.#apps.has(cfg.id)) continue;
			const app: AppRuntime = {
				config: cfg,
				allocation: null,
				origin: null,
				state: cfg.enabled ? "starting" : "disabled",
				error: null,
				verified: cfg.verify !== undefined,
				bound: false,
				server: null,
				sockets: new Set(),
				lastProbeAt: null,
				lastProbeOk: null,
				probeInFlight: null,
				probeSeq: 0,
				nextProbeAt: 0,
				nextBindTryAt: 0,
				fresh: false,
				closed: false,
			};
			this.#apps.set(cfg.id, app);
			if (!cfg.enabled) continue;
			try {
				await this.#ensureAllocation(app);
			} catch (error) {
				app.state = "error";
				app.error = {
					code: error instanceof AllocError ? error.code : "bind_failed",
					message: error instanceof Error ? error.message : String(error),
				};
				app.nextBindTryAt = Date.now() + Math.max(1000, this.#config.probeIntervalMs);
				continue;
			}
			await this.#startApp(app);
		}

		if (this.#stateDirty) await this.#persistState();
		this.#writeRegistry();
	}

	#setAllocation(allocation: AppAllocation): void {
		(this.#state.allocations as Record<string, AppAllocation>)[allocation.id] = allocation;
		this.#stateDirty = true;
	}

	async #persistState(): Promise<void> {
		this.#stateDirty = false;
		await atomicWrite(this.statePath, serializeState(this.#state));
	}

	#usedPorts(): Set<number> {
		const used = new Set<number>();
		for (const alloc of Object.values(this.#state.allocations)) used.add(alloc.port);
		for (const app of this.#config.apps) used.add(app.upstream.port);
		const piPort = this.#options.getPiPort?.();
		if (piPort !== undefined) used.add(piPort);
		return used;
	}

	#portCandidates(exclude: ReadonlySet<number> = new Set()): number[] {
		const used = this.#usedPorts();
		const out: number[] = [];
		for (let port = this.#config.portMin; port <= this.#config.portMax; port += 1) {
			if (used.has(port) || exclude.has(port)) continue;
			out.push(port);
		}
		return out;
	}

	async #ensureAllocation(app: AppRuntime): Promise<void> {
		const existing = this.#state.allocations[app.config.id];
		if (existing !== undefined) {
			let alloc = existing;
			if (alloc.retired) {
				const { retiredAt: _retiredAt, ...rest } = alloc;
				void _retiredAt;
				alloc = { ...rest, retired: false };
				this.#setAllocation(alloc);
				await this.#persistState();
			}
			app.allocation = alloc;
			app.origin = appOrigin(alloc.host, alloc.port);
			app.fresh = false;
			return;
		}
		const ports = this.#portCandidates();
		if (ports.length === 0) {
			throw new AllocError("no_port", `端口范围 ${this.#config.portMin}–${this.#config.portMax} 内没有可用端口（包含已保留的地址）；请扩大 portMin/portMax 或移除不再使用的应用配置。`);
		}
		const octet = this.#state.nextHostOctet;
		if (octet > HOST_MAX_OCTET) {
			throw new AllocError("no_address", "可用回环地址已用完（127.0.0.2–127.0.0.254 均已分配并保留，地址不会复用给别的应用）。");
		}
		const alloc: AppAllocation = {
			id: app.config.id,
			host: hostFromOctet(octet),
			port: ports[0]!,
			retired: false,
			assignedAt: new Date().toISOString(),
		};
		this.#state = {
			...this.#state,
			nextHostOctet: octet + 1,
			allocations: { ...this.#state.allocations, [alloc.id]: alloc },
		};
		app.allocation = alloc;
		app.origin = appOrigin(alloc.host, alloc.port);
		app.fresh = true;
		await this.#persistState();
	}

	async #rotateFreshPort(app: AppRuntime, tried: ReadonlySet<number>): Promise<boolean> {
		const alloc = app.allocation;
		if (alloc === null) return false;
		const candidates = this.#portCandidates(new Set([...tried, alloc.port]));
		const port = candidates[0];
		if (port === undefined) return false;
		const next: AppAllocation = { ...alloc, port };
		app.allocation = next;
		app.origin = appOrigin(next.host, next.port);
		this.#setAllocation(next);
		await this.#persistState();
		return true;
	}

	// ---------- listeners and upstream probes ----------

	#targetOf(app: AppRuntime): ProxyTarget {
		const alloc = app.allocation!;
		return {
			id: app.config.id,
			title: app.config.title,
			listenHost: alloc.host,
			listenPort: alloc.port,
			upstreamHost: app.config.upstream.hostname,
			upstreamPort: app.config.upstream.port,
		};
	}

	async #startApp(app: AppRuntime): Promise<void> {
		if (app.closed || this.#stopped || !app.config.enabled) return;
		if (app.bound && app.server !== null) return;
		if (app.allocation === null) {
			try {
				await this.#ensureAllocation(app);
			} catch (error) {
				app.state = "error";
				app.error = {
					code: error instanceof AllocError ? error.code : "bind_failed",
					message: error instanceof Error ? error.message : String(error),
				};
				app.nextBindTryAt = Date.now() + Math.max(1000, this.#config.probeIntervalMs);
				this.#writeRegistry();
				return;
			}
		}
		const tried = new Set<number>();
		for (let attempt = 0; attempt < 80; attempt += 1) {
			const alloc = app.allocation!;
			const server = createServer((req, res) => {
				void this.#handleRequest(app, req, res).catch((error) => {
					this.#log(`请求处理失败（${app.config.id}）：${errorText(error)}`);
					if (!res.headersSent) this.#sendError(app, req, res, 500, `内部错误：${errorText(error)}`);
					else res.destroy();
				});
			});
			server.on("upgrade", (req, socket, head) => {
				void this.#handleUpgrade(app, req, socket as Socket, head).catch(() => socket.destroy());
			});
			server.on("connection", (socket: Socket) => {
				app.sockets.add(socket);
				socket.on("close", () => app.sockets.delete(socket));
				try {
					socket.setNoDelay(true);
				} catch {
					// ignore
				}
			});
			server.on("clientError", (_error, socket) => {
				try {
					socket.end("HTTP/1.1 400 Bad Request\r\nConnection: close\r\nContent-Length: 0\r\n\r\n");
				} catch {
					// ignore
				}
			});
			try {
				await new Promise<void>((resolve, reject) => {
					let settled = false;
					const onError = (error: NodeJS.ErrnoException) => {
						if (settled) return;
						settled = true;
						server.removeListener("listening", onListening);
						reject(error);
					};
					const onListening = () => {
						if (settled) return;
						settled = true;
						server.removeListener("error", onError);
						resolve();
					};
					server.once("error", onError);
					server.once("listening", onListening);
					server.listen({ host: alloc.host, port: alloc.port, exclusive: true });
				});
				server.on("error", (error) => this.#log(`网关 ${alloc.host}:${alloc.port} 错误：${errorText(error)}`));
				app.server = server;
				app.bound = true;
				app.state = "starting";
				app.error = null;
				app.origin = appOrigin(alloc.host, alloc.port);
				app.nextProbeAt = 0;
				app.nextProbeAt = 0;
				try {
					await this.#probeApp(app);
				} catch {
					// probe records its own failure state
				}
				this.#writeRegistry();
				return;
			} catch (error) {
				try {
					server.close();
				} catch {
					// ignore
				}
				const code = (error as NodeJS.ErrnoException).code;
				if (code === "EADDRINUSE" && app.fresh) {
					tried.add(alloc.port);
					const rotated = await this.#rotateFreshPort(app, tried);
					if (rotated) continue;
				}
				app.bound = false;
				app.server = null;
				app.origin = appOrigin(alloc.host, alloc.port);
				if (code === "EADDRINUSE" || code === "EACCES") {
					app.state = "error";
					app.error = {
						code: "port_in_use",
						message: `访问地址 ${alloc.host}:${alloc.port} 已被其他程序占用，无法启动「${app.config.title}」。没有改用其他地址（避免丢失存储或把旧 Cookie 串给别的应用），也不会把请求转给占用该地址的服务。请释放该地址后点“重新检测”。`,
					};
				} else {
					app.state = "error";
					app.error = { code: "bind_failed", message: `无法绑定访问地址 ${alloc.host}:${alloc.port}：${errorText(error)}` };
				}
				app.nextBindTryAt = Date.now() + Math.max(1000, this.#config.probeIntervalMs);
				this.#writeRegistry();
				return;
			}
		}
	}

	async #stopServer(app: AppRuntime): Promise<void> {
		const server = app.server;
		app.server = null;
		app.bound = false;
		if (server === null) return;
		for (const socket of app.sockets) {
			try {
				socket.destroy();
			} catch {
				// ignore
			}
		}
		app.sockets.clear();
		await new Promise<void>((resolve) => {
			let done = false;
			const finish = () => {
				if (done) return;
				done = true;
				resolve();
			};
			try {
				server.close(() => finish());
			} catch {
				finish();
			}
			try {
				(server as Server & { closeAllConnections?: () => void }).closeAllConnections?.();
			} catch {
				// ignore
			}
			const timer = setTimeout(finish, 1500);
			timer.unref?.();
		});
	}

	#probeHttp(config: AppConfig): Promise<{ status: number; body: string }> {
		const verify = config.verify;
		return new Promise((resolve, reject) => {
			let settled = false;
			const done = (fn: () => void) => {
				if (settled) return;
				settled = true;
				clearTimeout(timer);
				fn();
			};
			const req = httpRequest(
				{
					host: config.upstream.hostname,
					port: config.upstream.port,
					method: "GET",
					path: verify?.path ?? "/",
					headers: {
						Host: `${config.upstream.hostname}:${config.upstream.port}`,
						Accept: "*/*",
						"User-Agent": "RoamWebAppsProbe/1.0",
						Connection: "close",
					},
				},
				(res) => {
					const chunks: Buffer[] = [];
					let size = 0;
					res.on("data", (chunk: Buffer) => {
						if (size >= 131072) return;
						const take = Math.min(chunk.length, 131072 - size);
						chunks.push(chunk.subarray(0, take));
						size += take;
					});
					res.on("end", () => {
						done(() => resolve({ status: res.statusCode ?? 0, body: Buffer.concat(chunks).toString("utf8") }));
					});
					res.on("error", (error) => done(() => reject(error)));
					res.on("aborted", () => done(() => reject(new Error("PROBE_ABORTED"))));
				},
			);
			const timer = setTimeout(() => {
				req.destroy(new Error("PROBE_TIMEOUT"));
			}, 2500);
			timer.unref?.();
			req.on("error", (error) => done(() => reject(error)));
			req.end();
		});
	}

	async #probeApp(app: AppRuntime): Promise<void> {
		if (app.closed || this.#stopped || !app.config.enabled || !app.bound) return;
		if (app.probeInFlight !== null) return app.probeInFlight;
		const seq = ++app.probeSeq;
		const config = app.config;
		const run = (async () => {
			let nextState: AppPhase = "error";
			let nextError: AppErrorView | null = null;
			let nextOk = false;
			try {
				const result = await this.#probeHttp(config);
				const verify = config.verify;
				if (verify !== undefined) {
					const statusOk = verify.status !== undefined ? result.status === verify.status : result.status >= 200 && result.status < 400;
					if (!statusOk) {
						nextError = {
							code: "upstream_mismatch",
							message: `端口 ${config.upstream.port} 返回 HTTP ${result.status}${verify.status !== undefined ? `，不是预期的 ${verify.status}` : "，不像已登记的服务"}。可能被别的服务占用，已拒绝转发，避免误连。`,
						};
					} else if (verify.contains !== undefined && !result.body.includes(verify.contains)) {
						nextError = {
							code: "upstream_mismatch",
							message: `端口 ${config.upstream.port} 上运行的不是「${config.title}」（响应中未找到身份标记）。可能被别的服务占用，已拒绝转发，避免误连。`,
						};
					} else {
						nextState = "ready";
						nextOk = true;
					}
				} else {
					// Connectivity only: any HTTP response means a service answers there; no identity guarantee.
					nextState = "ready";
					nextOk = true;
				}
			} catch (error) {
				nextError = {
					code: "upstream_down",
					message: `服务未启动或无法连接：${config.upstream.origin}（${errorText(error)}）。启动服务后会自动重试。`,
				};
			}
			if (app.closed || this.#stopped || app.probeSeq !== seq || app.config !== config) return;
			app.state = nextState;
			app.error = nextError;
			app.lastProbeOk = nextOk;
			app.lastProbeAt = Date.now();
			app.verified = config.verify !== undefined;
			app.nextProbeAt = Date.now() + this.#config.probeIntervalMs;
			this.#writeRegistry();
		})();
		app.probeInFlight = run;
		try {
			await run;
		} finally {
			if (app.probeInFlight === run) app.probeInFlight = null;
		}
	}

	#heartbeatTick(): void {
		if (this.#stopped || this.#fatalError !== null) return;
		const now = Date.now();
		for (const app of this.#apps.values()) {
			if (app.closed || !app.config.enabled) continue;
			if (!app.bound) {
				if (now < app.nextBindTryAt) continue;
				app.nextBindTryAt = now + Math.max(1000, this.#config.probeIntervalMs);
				const id = app.config.id;
				void this.enqueue(async () => {
					if (this.#stopped || app.closed || !this.#apps.has(id) || app.bound) return;
					await this.#startApp(app);
				}).catch(() => {});
				continue;
			}
			if (now >= app.nextProbeAt && app.probeInFlight === null) {
				void this.#probeApp(app).catch(() => {});
			}
		}
	}

	// ---------- requests ----------

	isOpenable(app: AppRuntime): boolean {
		return app.allocation !== null && app.bound && app.state === "ready";
	}

	#expectedHost(app: AppRuntime): string {
		const alloc = app.allocation!;
		return `${alloc.host}:${alloc.port}`.toLowerCase();
	}

	async #handleRequest(app: AppRuntime, req: IncomingMessage, res: ServerResponse): Promise<void> {
		if (app.closed || this.#stopped || app.allocation === null) {
			this.#sendError(app, req, res, 503, "应用网关未运行");
			return;
		}
		const host = String(req.headers.host ?? "").toLowerCase();
		if (host !== this.#expectedHost(app)) {
			res.writeHead(421, { "Content-Type": "text/plain; charset=utf-8", "Cache-Control": "no-store" });
			res.end(`Misdirected Request: this gateway only serves ${this.#expectedHost(app)}\n`);
			return;
		}
		// Identity check before forwarding: when the app has a verify marker, EVERY request (HTML, API, Service Worker
		// update check, upload, ...) is preceded by a fresh probe of the upstream port. Concurrent requests share one
		// in-flight probe. This closes the window where a foreign service took the upstream port after the last
		// periodic probe and got the app's cookies/requests (the 58/62 regression case).
		if (app.config.verify !== undefined || app.state !== "ready") {
			if (app.bound && !this.#stopped) await this.#probeApp(app).catch(() => {});
			if (app.state !== "ready") {
				this.#sendError(app, req, res, 503);
				return;
			}
		}
		const target = this.#targetOf(app);
		proxyHttp(target, req, res, {
			onUpstreamError: (error) => {
				app.state = "error";
				app.error = {
					code: "upstream_down",
					message: `服务未启动或无法连接：${app.config.upstream.origin}（${errorText(error)}）。启动服务后会自动重试。`,
				};
				app.lastProbeOk = false;
				app.lastProbeAt = Date.now();
				app.nextProbeAt = Date.now() + Math.max(1000, this.#config.probeIntervalMs);
				this.#writeRegistry();
				if (!res.headersSent) this.#sendError(app, req, res, 502);
				else res.destroy();
			},
		});
	}

	async #handleUpgrade(app: AppRuntime, req: IncomingMessage, socket: Socket, head: Buffer): Promise<void> {
		if (app.closed || this.#stopped || app.allocation === null) {
			socket.end("HTTP/1.1 503 Service Unavailable\r\nConnection: close\r\nContent-Length: 0\r\n\r\n");
			return;
		}
		const host = String(req.headers.host ?? "").toLowerCase();
		if (host !== this.#expectedHost(app)) {
			socket.end("HTTP/1.1 421 Misdirected Request\r\nConnection: close\r\nContent-Length: 0\r\n\r\n");
			return;
		}
		if (app.config.verify !== undefined || app.state !== "ready") {
			if (app.bound && !this.#stopped) await this.#probeApp(app).catch(() => {});
		}
		if (app.state !== "ready") {
			socket.end("HTTP/1.1 503 Service Unavailable\r\nConnection: close\r\nContent-Length: 0\r\n\r\n");
			return;
		}
		proxyUpgrade(this.#targetOf(app), req, socket, head);
	}

	#sendError(app: AppRuntime, req: IncomingMessage, res: ServerResponse, status: number, override?: string): void {
		if (res.headersSent) {
			res.destroy();
			return;
		}
		const appError = app.error;
		const code = appError?.code ?? (app.state === "disabled" ? "disabled" : app.state === "starting" ? "starting" : "unavailable");
		const message =
			override ??
			appError?.message ??
			(app.state === "disabled"
				? "这个应用已停用。"
				: app.state === "starting"
					? "正在检测服务，请稍候…"
					: "应用暂时不可用。");
		if (isHtmlRequest(req)) {
			const title = escapeHtml(app.config.title);
			const alloc = app.allocation;
			const origin = alloc === null ? "" : appOrigin(alloc.host, alloc.port);
			const html = `<!doctype html>
<html lang="zh-CN"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
${status === 503 ? '<meta http-equiv="refresh" content="3">' : ""}
<title>${title} · ${escapeHtml(code)}</title>
<style>
:root{color-scheme:light dark}
body{margin:0;min-height:100vh;display:grid;place-items:center;background:#101216;color:#eef1f5;font:16px/1.55 system-ui,-apple-system,"Segoe UI",sans-serif}
main{box-sizing:border-box;width:min(92vw,30rem);padding:28px 24px;border:1px solid #2b303b;border-radius:18px;background:#171a21}
.badge{font-size:12px;letter-spacing:.06em;color:#8d98aa;margin-bottom:10px}
h1{margin:0 0 12px;font-size:21px;line-height:1.3}
p{margin:0 0 14px;color:#d5dbe5;white-space:pre-wrap;word-break:break-word}
code{font:13px/1.5 ui-monospace,SFMono-Regular,Menlo,monospace;color:#9fb4d0;word-break:break-all}
.meta{border-top:1px solid #2b303b;margin-top:18px;padding-top:12px;font-size:12px;color:#8d98aa}
@media(prefers-color-scheme:light){body{background:#f4f5f7;color:#181b21}main{background:#fff;border-color:#dfe3ea}.badge,.meta{color:#6b7280}p{color:#333a45}code{color:#345}
</style></head>
<body><main><div class="badge">Roam · 本地 Web 应用 · ${escapeHtml(code)}</div>
<h1>${title}</h1><p>${escapeHtml(message)}</p>
${origin === "" ? "" : `<div class="meta">访问地址 <code>${escapeHtml(origin)}</code></div>`}
</main></body></html>`;
			res.writeHead(status, {
				"Content-Type": "text/html; charset=utf-8",
				"Cache-Control": "no-store",
				"Content-Security-Policy": "default-src 'none'; style-src 'unsafe-inline'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'",
			});
			res.end(html);
			return;
		}
		const body = JSON.stringify({ ok: false, app: app.config.id, error: { code, message } });
		res.writeHead(status, {
			"Content-Type": "application/json; charset=utf-8",
			"Cache-Control": "no-store",
		});
		res.end(body);
	}

	// ---------- registry (shared with Android host) ----------

	#registryApps(): RegistryApp[] {
		const order = new Map(this.#config.apps.map((app, index) => [app.id, index]));
		return [...this.#apps.values()]
			.filter((app) => app.allocation !== null && order.has(app.config.id))
			.sort((a, b) => (order.get(a.config.id) ?? 0) - (order.get(b.config.id) ?? 0))
			.map((app) => {
				const alloc = app.allocation!;
				return {
					id: app.config.id,
					title: app.config.title,
					origin: appOrigin(alloc.host, alloc.port),
					host: alloc.host,
					port: alloc.port,
					state: app.state,
					openable: this.isOpenable(app),
					error: app.error === null ? null : { ...app.error },
				};
			});
	}

	#writeRegistry(): void {
		if (this.#stopped) return;
		const apps = this.#registryApps();
		const sig = JSON.stringify({ apps, fatal: this.#fatalError });
		if (sig === this.#registrySig) return;
		this.#registrySig = sig;
		const text = serializeRegistry({ version: 1, updatedAt: new Date().toISOString(), apps });
		this.#registryChain = this.#registryChain
			.then(() => atomicWrite(this.registryPath, text))
			.catch((error) => this.#log(`无法写 registry.json：${errorText(error)}`));
	}

	async #writeRegistryNowIfChanged(): Promise<void> {
		this.#writeRegistry();
		await this.#registryChain;
	}

	/** Writes an empty (fail-closed) registry and waits for the write. */
	async #writeRegistryNow(): Promise<void> {
		const empty = serializeRegistry({ version: 1, updatedAt: new Date().toISOString(), apps: [] });
		this.#registrySig = "";
		this.#registryChain = this.#registryChain
			.then(() => atomicWrite(this.registryPath, empty))
			.catch((error) => this.#log(`无法写 registry.json：${errorText(error)}`));
		await this.#registryChain;
	}

	#statusOf(app: AppRuntime): AppStatusView {
		const alloc = app.allocation;
		return {
			id: app.config.id,
			title: app.config.title,
			state: app.state,
			openable: this.isOpenable(app),
			enabled: app.config.enabled,
			origin: alloc === null ? null : appOrigin(alloc.host, alloc.port),
			host: alloc?.host ?? null,
			port: alloc?.port ?? null,
			upstream: app.config.upstream.origin,
			verify: app.config.verify ?? null,
			verified: app.verified,
			error: app.error === null ? null : { ...app.error },
			lastProbeAt: app.lastProbeAt,
			lastProbeOk: app.lastProbeOk,
		};
	}
}

