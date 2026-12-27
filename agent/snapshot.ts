// Reads the runtime snapshot fresh on every request, validates it, and turns it into the read-only data object
// rendered in the `roam_environment` prompt section.
//
// Security/freshness rules:
// - Only whitelisted fields are copied; unknown keys (URLs, tokens, logs, auth, raw command output) never reach the prompt.
// - Missing/unreadable/invalid/stale/wrong-session snapshots contribute no field values, only a status and a short reason.
// - `observedAt` + `ttlMs` bound every snapshot; clock skew more than 5 s in the future is rejected too.
// - A snapshot carrying another Pi session's `sessionId` is ignored (no cross-session leakage).
// - All text is trimmed, whitespace-collapsed and length-bounded; rendering JSON-escapes markup characters.

import { readFile } from "node:fs/promises";
import { homedir } from "node:os";
import { join } from "node:path";
import { ROAM_RUNTIME_FILE_ENV, renderEnvironmentText } from "./prompt.ts";

/** Snapshot status shown to the model. Only `fresh` carries field values. */
export type SnapshotStatus = "fresh" | "missing" | "invalid" | "stale" | "wrong-session";

/** A bounded, normalized platform description. Unknown/absent fields stay out. */
export type PlatformInfo = {
	readonly os?: string;
	readonly apiLevel?: number;
	readonly release?: string;
	readonly manufacturer?: string;
	readonly model?: string;
	readonly appVersion?: string;
};

/** A bounded, normalized PRoot description. No logs or free-form diagnostics. */
export type ProotInfo = {
	readonly state: string;
	readonly distro?: string;
	readonly rootfs?: string;
	readonly pid?: number;
};

/** One capability flag. `detail` is a short static note, never logs or secrets. */
export type CapabilityInfo = {
	readonly id: string;
	readonly available: boolean;
	readonly detail?: string;
};

/** Permission facts and static boundary lines. No logs or secrets. */
export type PermissionsInfo = {
	readonly granted?: readonly string[];
	readonly denied?: readonly string[];
	readonly boundaries?: readonly string[];
};

/** Runtime snapshot as rendered: non-fresh statuses carry no field values. */
export type RuntimeObservation = {
	readonly status: SnapshotStatus;
	readonly observedAt?: string;
	readonly ttlMs?: number;
	readonly reason?: string;
	readonly platform?: PlatformInfo | null;
	readonly phase?: string | null;
	readonly proot?: ProotInfo | null;
	readonly cwd?: string | null;
	readonly capabilities?: readonly CapabilityInfo[] | null;
	readonly permissions?: PermissionsInfo | null;
	readonly missing?: readonly string[];
};

/** The complete per-request observation placed in the prompt. */
export type EnvironmentObservation = {
	readonly kind: "roam_runtime_observation";
	readonly session: {
		readonly id: string;
		readonly conversation: string;
	};
	readonly runtime: RuntimeObservation;
};

const SCHEMA_VERSION = 1;
const MAX_FILE_BYTES = 64 * 1024;
const MAX_FUTURE_SKEW_MS = 5_000;
const MIN_TTL_MS = 1_000;
const MAX_TTL_MS = 60_000;

type ReadResult = { readonly kind: "missing" } | { readonly kind: "invalid"; readonly reason: string } | { readonly kind: "ok"; readonly value: unknown };

type Envelope = {
	readonly raw: Record<string, unknown>;
	readonly observedAt: string;
	readonly ttlMs: number;
};

type EnvelopeResult =
	| { readonly status: "fresh"; readonly envelope: Envelope }
	| {
			readonly status: Exclude<SnapshotStatus, "fresh">;
			readonly observedAt?: string;
			readonly ttlMs?: number;
			readonly reason: string;
	  };

/** Default runtime state path on the machine running the Pi (PRoot on Android or this server). */
export function defaultRuntimePath(env: NodeJS.ProcessEnv = process.env): string {
	const home = env.HOME && env.HOME.length > 0 ? env.HOME : homedir();
	return join(home, ".local", "state", "roam", "runtime.json");
}

async function readJsonFile(path: string): Promise<ReadResult> {
	let text: string;
	try {
		text = await readFile(path, "utf8");
	} catch (error) {
		const code = (error as NodeJS.ErrnoException).code;
		if (code === "ENOENT" || code === "ENOTDIR") return { kind: "missing" };
		return { kind: "invalid", reason: "无法读取快照文件" };
	}
	if (Buffer.byteLength(text, "utf8") > MAX_FILE_BYTES) return { kind: "invalid", reason: "快照文件超过 64 KiB 上限" };
	try {
		return { kind: "ok", value: JSON.parse(text) };
	} catch {
		return { kind: "invalid", reason: "快照文件不是合法 JSON" };
	}
}

function isRecord(value: unknown): value is Record<string, unknown> {
	return typeof value === "object" && value !== null && !Array.isArray(value);
}

function validateEnvelope(read: ReadResult, now: number, session: string): EnvelopeResult {
	if (read.kind === "missing") return { status: "missing", reason: "未提供快照文件" };
	if (read.kind === "invalid") return { status: "invalid", reason: read.reason };
	if (!isRecord(read.value)) return { status: "invalid", reason: "快照根节点不是 JSON 对象" };
	const raw = read.value;
	if (raw.schemaVersion !== SCHEMA_VERSION) return { status: "invalid", reason: "schemaVersion 不是 1" };
	if (typeof raw.observedAt !== "string") return { status: "invalid", reason: "observedAt 缺失或不是 ISO 时间字符串" };
	const observedMs = Date.parse(raw.observedAt);
	if (!Number.isFinite(observedMs)) return { status: "invalid", reason: "observedAt 不是可解析的时间" };
	const ttl = raw.ttlMs;
	if (typeof ttl !== "number" || !Number.isInteger(ttl) || ttl < MIN_TTL_MS || ttl > MAX_TTL_MS) {
		return { status: "invalid", reason: `ttlMs 必须是 ${MIN_TTL_MS} 到 ${MAX_TTL_MS} 之间的整数` };
	}
	const observedAt = new Date(observedMs).toISOString();
	const ageMs = now - observedMs;
	if (ageMs < -MAX_FUTURE_SKEW_MS) {
		return { status: "invalid", observedAt, ttlMs: ttl, reason: "observedAt 晚于当前时间超过 5 秒（时钟异常）" };
	}
	if (ageMs > ttl) {
		return { status: "stale", observedAt, ttlMs: ttl, reason: "快照已过期（超过 ttlMs）" };
	}
	if (typeof raw.sessionId === "string" && raw.sessionId.length > 0 && raw.sessionId !== session) {
		return { status: "wrong-session", observedAt, ttlMs: ttl, reason: "快照属于另一个 Pi 会话，未采用" };
	}
	if (raw.sessionId !== undefined && typeof raw.sessionId !== "string") {
		return { status: "invalid", observedAt, ttlMs: ttl, reason: "sessionId 不是字符串" };
	}
	return { status: "fresh", envelope: { raw, observedAt, ttlMs: ttl } };
}

function cleanString(value: unknown, max: number): string | undefined {
	if (typeof value !== "string") return undefined;
	const text = value.trim().replace(/\s+/g, " ");
	if (text.length === 0) return undefined;
	const chars = Array.from(text);
	return chars.length > max ? `${chars.slice(0, max).join("")}…` : text;
}

function cleanStringList(value: unknown, maxItems: number, maxLength: number): string[] | undefined {
	if (!Array.isArray(value)) return undefined;
	const out: string[] = [];
	for (const item of value) {
		const text = cleanString(item, maxLength);
		if (text === undefined) continue;
		out.push(text);
		if (out.length >= maxItems) break;
	}
	return out;
}

function normalizePlatform(value: unknown): PlatformInfo | null {
	if (!isRecord(value)) return null;
	const info: {
		os?: string;
		apiLevel?: number;
		release?: string;
		manufacturer?: string;
		model?: string;
		appVersion?: string;
	} = {};
	const os = cleanString(value.os, 40);
	if (os !== undefined) info.os = os;
	if (typeof value.apiLevel === "number" && Number.isInteger(value.apiLevel) && value.apiLevel >= 1 && value.apiLevel <= 10_000) {
		info.apiLevel = value.apiLevel;
	}
	const release = cleanString(value.release, 80);
	if (release !== undefined) info.release = release;
	const manufacturer = cleanString(value.manufacturer, 80);
	if (manufacturer !== undefined) info.manufacturer = manufacturer;
	const model = cleanString(value.model, 80);
	if (model !== undefined) info.model = model;
	const appVersion = cleanString(value.appVersion, 80);
	if (appVersion !== undefined) info.appVersion = appVersion;
	return Object.keys(info).length === 0 ? null : info;
}

function normalizeProot(value: unknown): ProotInfo | null {
	if (!isRecord(value)) return null;
	const state = cleanString(value.state, 32);
	if (state === undefined) return null;
	const info: { state: string; distro?: string; rootfs?: string; pid?: number } = { state };
	const distro = cleanString(value.distro, 80);
	if (distro !== undefined) info.distro = distro;
	const rootfs = cleanString(value.rootfs, 256);
	if (rootfs !== undefined) info.rootfs = rootfs;
	if (typeof value.pid === "number" && Number.isInteger(value.pid) && value.pid > 0) info.pid = value.pid;
	return info;
}

function normalizeCapabilities(value: unknown): CapabilityInfo[] | null {
	if (!Array.isArray(value)) return null;
	const out: CapabilityInfo[] = [];
	for (const item of value) {
		if (!isRecord(item)) continue;
		const id = cleanString(item.id, 64);
		if (id === undefined || typeof item.available !== "boolean") continue;
		const capability: { id: string; available: boolean; detail?: string } = { id, available: item.available };
		const detail = cleanString(item.detail, 160);
		if (detail !== undefined) capability.detail = detail;
		out.push(capability);
		if (out.length >= 32) break;
	}
	return out;
}

function normalizePermissions(value: unknown): PermissionsInfo | null {
	if (!isRecord(value)) return null;
	const info: { granted?: string[]; denied?: string[]; boundaries?: string[] } = {};
	const granted = cleanStringList(value.granted, 32, 80);
	if (granted !== undefined) info.granted = granted;
	const denied = cleanStringList(value.denied, 32, 80);
	if (denied !== undefined) info.denied = denied;
	const boundaries = cleanStringList(value.boundaries, 32, 200);
	if (boundaries !== undefined) info.boundaries = boundaries;
	return Object.keys(info).length === 0 ? null : info;
}

function normalizeRuntime(raw: Record<string, unknown>): {
	platform: PlatformInfo | null;
	phase: string | null;
	proot: ProotInfo | null;
	cwd: string | null;
	capabilities: CapabilityInfo[] | null;
	permissions: PermissionsInfo | null;
	missing: string[];
} {
	const platform = normalizePlatform(raw.platform);
	const phase = cleanString(raw.phase, 64) ?? null;
	const proot = normalizeProot(raw.proot);
	const cwdRaw = cleanString(raw.cwd, 512);
	const cwd = cwdRaw !== undefined && cwdRaw.startsWith("/") ? cwdRaw : null;
	const capabilities = normalizeCapabilities(raw.capabilities);
	const permissions = normalizePermissions(raw.permissions);
	const missing: string[] = [];
	if (platform === null) missing.push("platform");
	if (phase === null) missing.push("phase");
	if (proot === null) missing.push("proot");
	if (cwd === null) missing.push("cwd");
	if (capabilities === null) missing.push("capabilities");
	if (permissions === null) missing.push("permissions");
	return { platform, phase, proot, cwd, capabilities, permissions, missing };
}

async function observeRuntime(path: string, now: number, session: string): Promise<RuntimeObservation> {
	const read = await readJsonFile(path);
	const checked = validateEnvelope(read, now, session);
	if (checked.status !== "fresh") {
		return {
			status: checked.status,
			...(checked.observedAt === undefined ? {} : { observedAt: checked.observedAt }),
			...(checked.ttlMs === undefined ? {} : { ttlMs: checked.ttlMs }),
			reason: checked.reason,
		};
	}
	const { raw, observedAt, ttlMs } = checked.envelope;
	const fields = normalizeRuntime(raw);
	return {
		status: "fresh",
		observedAt,
		ttlMs,
		platform: fields.platform,
		phase: fields.phase,
		proot: fields.proot,
		cwd: fields.cwd,
		capabilities: fields.capabilities,
		permissions: fields.permissions,
		missing: fields.missing,
	};
}

/**
 * Reads the runtime snapshot fresh (never cached) and returns the observation for one request.
 * `runtimeFile` overrides the environment variable for tests.
 */
export async function observeEnvironment(options: {
	readonly session: string;
	readonly conversation: string;
	readonly now?: number;
	readonly runtimeFile?: string;
	readonly env?: NodeJS.ProcessEnv;
}): Promise<EnvironmentObservation> {
	const env = options.env ?? process.env;
	const now = options.now ?? Date.now();
	const runtimePath = options.runtimeFile ?? (env[ROAM_RUNTIME_FILE_ENV] || defaultRuntimePath(env));
	const runtime = await observeRuntime(runtimePath, now, options.session);
	return {
		kind: "roam_runtime_observation",
		session: {
			id: options.session,
			conversation: options.conversation,
		},
		runtime,
	};
}

/** Convenience for callers that only need the section text. */
export async function observeAndRender(options: Parameters<typeof observeEnvironment>[0]): Promise<string> {
	return renderEnvironmentText(await observeEnvironment(options));
}
