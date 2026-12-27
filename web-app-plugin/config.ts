// Configuration, persisted allocation state and the registry snapshot shared with the Android host.
// Pure data + validation only: no server, no sockets here, so it can be tested alone.

export const CONFIG_VERSION = 1;
export const STATE_VERSION = 1;
export const REGISTRY_VERSION = 1;

export const DEFAULT_PORT_MIN = 18700;
export const DEFAULT_PORT_MAX = 18799;
export const DEFAULT_PROBE_INTERVAL_MS = 5000;
export const MAX_APPS = 100;
export const HOST_MIN_OCTET = 2;
export const HOST_MAX_OCTET = 254;

const ID_PATTERN = /^[a-z0-9](?:[a-z0-9-]{0,30}[a-z0-9])?$/;

export type VerifyConfig = {
	readonly path: string;
	readonly contains?: string;
	readonly status?: number;
};

export type UpstreamConfig = {
	/** The normalized origin, e.g. `http://127.0.0.1:8000`. */
	readonly origin: string;
	readonly hostname: string;
	readonly port: number;
};

export type AppConfig = {
	readonly id: string;
	readonly title: string;
	readonly upstream: UpstreamConfig;
	readonly verify?: VerifyConfig;
	readonly enabled: boolean;
};

export type NormalizedConfig = {
	readonly version: 1;
	readonly portMin: number;
	readonly portMax: number;
	readonly probeIntervalMs: number;
	readonly apps: readonly AppConfig[];
};

export type AppAllocation = {
	readonly id: string;
	/** The dedicated loopback IPv4 address bound for this app, e.g. `127.0.0.2`. Never reused for another app. */
	readonly host: string;
	readonly port: number;
	readonly retired: boolean;
	readonly assignedAt: string;
	readonly retiredAt?: string;
};

export type StateFile = {
	readonly version: 1;
	/** The next unused last IPv4 octet (`127.0.0.<n>`); monotonically increases, never reused. */
	readonly nextHostOctet: number;
	readonly allocations: Readonly<Record<string, AppAllocation>>;
};

export type RegistryApp = {
	readonly id: string;
	readonly title: string;
	readonly origin: string;
	readonly host: string;
	readonly port: number;
	readonly state: "starting" | "ready" | "error" | "disabled";
	readonly openable: boolean;
	readonly error: { readonly code: string; readonly message: string } | null;
};

export type RegistryFile = {
	readonly version: 1;
	readonly updatedAt: string;
	readonly apps: readonly RegistryApp[];
};

export type AddAppInput = {
	readonly id: string;
	readonly title: string;
	readonly upstreamPort: number;
	readonly verifyPath?: string;
	readonly verifyContains?: string;
};

export function defaultConfig(): NormalizedConfig {
	return {
		version: CONFIG_VERSION,
		portMin: DEFAULT_PORT_MIN,
		portMax: DEFAULT_PORT_MAX,
		probeIntervalMs: DEFAULT_PROBE_INTERVAL_MS,
		apps: [],
	};
}

export function isValidId(id: string): boolean {
	return ID_PATTERN.test(id);
}

export function appOrigin(host: string, port: number): string {
	return `http://${host}:${port}`;
}

export function isLoopbackHostname(hostname: string): boolean {
	const h = hostname.toLowerCase();
	if (h === "localhost" || h === "::1" || h === "[::1]") return true;
	return /^127\.(?:25[0-5]|2[0-4]\d|1?\d?\d)\.(?:25[0-5]|2[0-4]\d|1?\d?\d)\.(?:25[0-5]|2[0-4]\d|1?\d?\d)$/.test(h);
}

function isRecord(value: unknown): value is Record<string, unknown> {
	return typeof value === "object" && value !== null && !Array.isArray(value);
}

function readInt(value: unknown, fallback: number): number {
	return typeof value === "number" && Number.isSafeInteger(value) ? value : fallback;
}

function parseUpstream(raw: unknown, where: string): UpstreamConfig {
	if (typeof raw !== "string" || raw.trim() === "") throw new Error(`${where}：upstream 必须是字符串，例如 http://127.0.0.1:8000`);
	let url: URL;
	try {
		url = new URL(raw.trim());
	} catch {
		throw new Error(`${where}：upstream 不是合法 URL：${raw}`);
	}
	if (url.protocol !== "http:") throw new Error(`${where}：upstream 只支持本机 http://（实际 ${url.protocol}）`);
	if (url.username !== "" || url.password !== "") throw new Error(`${where}：upstream 不能带用户名或密码`);
	if (!isLoopbackHostname(url.hostname)) throw new Error(`${where}：upstream 必须是本机回环地址（127.0.0.1/localhost），不能转发到外网地址：${url.hostname}`);
	const port = url.port === "" ? 80 : Number(url.port);
	if (!Number.isSafeInteger(port) || port < 1 || port > 65535) throw new Error(`${where}：upstream 端口不合法`);
	if (url.pathname !== "/" && url.pathname !== "") throw new Error(`${where}：upstream 只接受源地址（不要带路径），例如 http://127.0.0.1:8000`);
	if (url.search !== "" || url.hash !== "") throw new Error(`${where}：upstream 不能带查询参数或片段`);
	const hostname = url.hostname === "localhost" ? "localhost" : url.hostname.replace(/^\[|\]$/g, "");
	return { origin: `http://${hostname}:${port}`, hostname, port };
}

function parseVerify(raw: unknown, where: string): VerifyConfig | undefined {
	if (raw === undefined || raw === null) return undefined;
	if (!isRecord(raw)) throw new Error(`${where}：verify 必须是对象`);
	const pathRaw = raw.path === undefined ? "/" : raw.path;
	if (typeof pathRaw !== "string" || !pathRaw.startsWith("/") || pathRaw.length > 512 || /[\s\r\n]/.test(pathRaw)) {
		throw new Error(`${where}：verify.path 必须是以 / 开头的本地路径`);
	}
	let contains: string | undefined;
	if (raw.contains !== undefined) {
		if (typeof raw.contains !== "string" || raw.contains.length === 0 || raw.contains.length > 200) {
			throw new Error(`${where}：verify.contains 必须是 1–200 字的文本`);
		}
		contains = raw.contains;
	}
	let status: number | undefined;
	if (raw.status !== undefined) {
		if (typeof raw.status !== "number" || !Number.isInteger(raw.status) || raw.status < 100 || raw.status > 599) {
			throw new Error(`${where}：verify.status 必须是 100–599 的状态码`);
		}
		status = raw.status;
	}
	return contains === undefined && status === undefined && raw.path === undefined ? { path: pathRaw } : { path: pathRaw, ...(contains === undefined ? {} : { contains }), ...(status === undefined ? {} : { status }) };
}

/** Parses apps entries; returns valid apps plus one message per invalid entry. */
export function parseApps(raw: unknown): { apps: AppConfig[]; errors: string[] } {
	const apps: AppConfig[] = [];
	const errors: string[] = [];
	if (raw === undefined || raw === null) return { apps, errors };
	if (!Array.isArray(raw)) {
		errors.push("apps 必须是数组");
		return { apps, errors };
	}
	const seen = new Set<string>();
	let index = 0;
	for (const item of raw) {
		const where = `apps[${index}]`;
		index += 1;
		try {
			if (!isRecord(item)) throw new Error(`${where} 必须是对象`);
			const id = typeof item.id === "string" ? item.id.trim() : "";
			if (!isValidId(id)) throw new Error(`${where}：id 只能是小写字母、数字和连字符（1–32 位，不以连字符开头/结尾）`);
			if (seen.has(id)) throw new Error(`${where}：id 重复：${id}`);
			const title = typeof item.title === "string" && item.title.trim() !== "" ? item.title.trim() : id;
			if (title.length > 80) throw new Error(`${where}：title 过长（最多 80 字）`);
			const upstream = parseUpstream(item.upstream, where);
			const verify = parseVerify(item.verify, where);
			const enabled = item.enabled === undefined ? true : item.enabled;
			if (typeof enabled !== "boolean") throw new Error(`${where}：enabled 必须是布尔值`);
			seen.add(id);
			apps.push({ id, title, upstream, ...(verify === undefined ? {} : { verify }), enabled });
		} catch (error) {
			errors.push(error instanceof Error ? error.message : String(error));
		}
	}
	if (apps.length > MAX_APPS) {
		errors.push(`应用数量超过上限 ${MAX_APPS}，多出的条目未加载`);
		apps.splice(MAX_APPS);
	}
	return { apps, errors };
}

/** Parses a config file. Root-level problems throw; per-app problems are returned in `errors`. */
export function parseConfig(text: string): { config: NormalizedConfig; errors: string[] } {
	let raw: unknown;
	try {
		raw = JSON.parse(text.replace(/^\uFEFF/, ""));
	} catch (error) {
		throw new Error(`config.json 不是合法 JSON：${error instanceof Error ? error.message : String(error)}`);
	}
	if (!isRecord(raw)) throw new Error("config.json 顶层必须是对象");
	if (raw.version !== undefined && raw.version !== CONFIG_VERSION) throw new Error(`config.json 不支持的 version：${String(raw.version)}`);
	const portMin = readInt(raw.portMin, DEFAULT_PORT_MIN);
	const portMax = readInt(raw.portMax, DEFAULT_PORT_MAX);
	if (portMin < 1024 || portMin > 65535) throw new Error("portMin 必须在 1024–65535");
	if (portMax < portMin || portMax > 65535) throw new Error("portMax 必须不小于 portMin 且在 1024–65535");
	if (portMax - portMin + 1 > 500) throw new Error("portMin–portMax 范围不能超过 500 个端口");
	const probeIntervalMs = readInt(raw.probeIntervalMs, DEFAULT_PROBE_INTERVAL_MS);
	if (probeIntervalMs < 500 || probeIntervalMs > 60000) throw new Error("probeIntervalMs 必须在 500–60000");
	const parsed = parseApps(raw.apps);
	return {
		config: { version: CONFIG_VERSION, portMin, portMax, probeIntervalMs, apps: parsed.apps },
		errors: parsed.errors,
	};
}

export function serializeConfig(config: NormalizedConfig): string {
	const apps = config.apps.map((app) => ({
		id: app.id,
		title: app.title,
		upstream: app.upstream.origin,
		...(app.verify === undefined ? {} : { verify: app.verify }),
		enabled: app.enabled,
	}));
	return `${JSON.stringify(
		{
			version: CONFIG_VERSION,
			portMin: config.portMin,
			portMax: config.portMax,
			probeIntervalMs: config.probeIntervalMs,
			apps,
		},
		null,
		"\t",
	)}\n`;
}

export function initialAppState(): StateFile {
	return { version: STATE_VERSION, nextHostOctet: HOST_MIN_OCTET, allocations: {} };
}

export function hostFromOctet(octet: number): string {
	return `127.0.0.${octet}`;
}

export function parseHostOctet(host: string): number | undefined {
	const match = /^127\.0\.0\.(\d{1,3})$/.exec(host);
	if (match === null) return undefined;
	const octet = Number(match[1]);
	if (!Number.isSafeInteger(octet) || octet < HOST_MIN_OCTET || octet > HOST_MAX_OCTET) return undefined;
	if (String(octet) !== match[1]) return undefined;
	return octet;
}

/** Parses and strictly validates the allocation ledger; corruption throws (never reset it: that could reuse an IP). */
export function parseState(text: string): StateFile {
	let raw: unknown;
	try {
		raw = JSON.parse(text.replace(/^\uFEFF/, ""));
	} catch (error) {
		throw new Error(`state.json 不是合法 JSON：${error instanceof Error ? error.message : String(error)}`);
	}
	if (!isRecord(raw)) throw new Error("state.json 顶层必须是对象");
	if (raw.version !== STATE_VERSION) throw new Error(`state.json 不支持的 version：${String(raw.version)}`);
	const allocationsRaw = raw.allocations;
	if (!isRecord(allocationsRaw)) throw new Error("state.json 缺少 allocations 对象");
	const allocations: Record<string, AppAllocation> = {};
	const usedHosts = new Set<string>();
	const usedPorts = new Set<number>();
	let maxOctet = HOST_MIN_OCTET - 1;
	for (const [id, value] of Object.entries(allocationsRaw)) {
		if (!isValidId(id)) throw new Error(`state.json 含非法应用 id：${id}`);
		if (!isRecord(value)) throw new Error(`state.json 的分配 ${id} 不是对象`);
		const host = typeof value.host === "string" ? value.host : "";
		const octet = parseHostOctet(host);
		if (octet === undefined) throw new Error(`state.json 的分配 ${id} 主机不合法：${String(value.host)}（必须是 127.0.0.2–127.0.0.254）`);
		const port = typeof value.port === "number" && Number.isInteger(value.port) && value.port >= 1024 && value.port <= 65535 ? value.port : NaN;
		if (!Number.isInteger(port)) throw new Error(`state.json 的分配 ${id} 端口不合法`);
		if (usedHosts.has(host)) throw new Error(`state.json 中主机 ${host} 被重复分配`);
		if (usedPorts.has(port)) throw new Error(`state.json 中端口 ${port} 被重复分配`);
		usedHosts.add(host);
		usedPorts.add(port);
		maxOctet = Math.max(maxOctet, octet);
		const retired = value.retired === true;
		if (value.retired !== undefined && typeof value.retired !== "boolean") throw new Error(`state.json 的分配 ${id}.retired 必须是布尔值`);
		const assignedAt = typeof value.assignedAt === "string" ? value.assignedAt : new Date(0).toISOString();
		const retiredAt = typeof value.retiredAt === "string" ? value.retiredAt : undefined;
		allocations[id] = { id, host, port, retired, assignedAt, ...(retiredAt === undefined ? {} : { retiredAt }) };
	}
	const rawNext = typeof raw.nextHostOctet === "number" && Number.isInteger(raw.nextHostOctet) ? raw.nextHostOctet : HOST_MIN_OCTET;
	const nextHostOctet = Math.max(HOST_MIN_OCTET, rawNext, maxOctet + 1);
	return { version: STATE_VERSION, nextHostOctet, allocations };
}

export function serializeState(state: StateFile): string {
	return `${JSON.stringify(state, null, "\t")}\n`;
}

export function serializeRegistry(registry: RegistryFile): string {
	return `${JSON.stringify(registry, null, "\t")}\n`;
}

/** Builds an app config from the page's add form (all values checked here). */
export function appConfigFromInput(input: unknown, _portMin: number, _portMax: number): { app: AppConfig; verifyPath?: string; verifyContains?: string } {
	if (!isRecord(input)) throw new Error("请求必须是对象");
	const id = typeof input.id === "string" ? input.id.trim() : "";
	if (!isValidId(id)) throw new Error("应用标识 id 只能用小写字母、数字和连字符（1–32 位，不以连字符开头/结尾）");
	const titleRaw = typeof input.title === "string" ? input.title.trim() : "";
	const title = titleRaw === "" ? id : titleRaw;
	if (title.length > 80) throw new Error("应用名称最多 80 字");
	const port = typeof input.upstreamPort === "number" && Number.isInteger(input.upstreamPort) ? input.upstreamPort : Number(input.upstreamPort);
	if (!Number.isInteger(port) || port < 1024 || port > 65535) throw new Error("上游端口必须是 1024–65535 的整数");
	const verifyPathRaw = typeof input.verifyPath === "string" ? input.verifyPath.trim() : "";
	const verifyContainsRaw = typeof input.verifyContains === "string" ? input.verifyContains.trim() : "";
	let verify: VerifyConfig | undefined;
	if (verifyPathRaw !== "" || verifyContainsRaw !== "") {
		const path = verifyPathRaw === "" ? "/" : verifyPathRaw;
		if (!path.startsWith("/") || path.length > 512 || /[\s\r\n]/.test(path)) throw new Error("校验路径必须以 / 开头且不含空白");
		if (verifyContainsRaw.length > 200) throw new Error("身份标记最多 200 字");
		verify = { path, ...(verifyContainsRaw === "" ? {} : { contains: verifyContainsRaw }) };
	}
	const upstream: UpstreamConfig = { origin: `http://127.0.0.1:${port}`, hostname: "127.0.0.1", port };
	return {
		app: { id, title, upstream, ...(verify === undefined ? {} : { verify }), enabled: true },
		...(verify?.path === undefined ? {} : { verifyPath: verify.path }),
		...(verify?.contains === undefined ? {} : { verifyContains: verify.contains }),
	};
}
