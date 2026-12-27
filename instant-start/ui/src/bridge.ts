// Native bridge for the standalone desktop (instant-start/CONTRACT.md v1.1 §3.2).
//
// Only window.__RoamInstantNative (WebViewCompat.addWebMessageListener on the instant origin) is used.
// When it is absent (local Chromium testing / bridge-less fallback), every call silently degrades and
// is still recorded in the in-page outbox for verification. Full snapshots travel in saveStart /
// saveChunk / saveCommit pieces; no custom wallpaper data URL ever leaves via a small notification.

import type { PendingOpenRequest, SavedDesktop } from "./state.ts";

export type BridgeMessage = {
	readonly id?: string;
	readonly method: string;
	readonly params: Record<string, unknown>;
};

export type PublicWallpaper =
	| { readonly kind: "preset"; readonly id: "coast" | "paper" | "midnight" }
	| { readonly kind: "custom"; readonly description: "custom local image" };

export const MAX_CHUNK_CHARS = 24_000;
export const MAX_SNAPSHOT_CHARS = 4_500_000;
/** Snapshots above this size are sent in small yielding batches instead of one long main-thread burst. */
export const ASYNC_SNAPSHOT_MIN_CHARS = 100_000;
/** ≤12 chunks (~288KB) per macrotask keeps user input/taps responsive while a multi-MB snapshot is sent. */
export const CHUNKS_PER_TASK = 12;

type NativeBridgeLike = {
	postMessage?: (data: string) => void;
	onmessage?: ((event: { data?: string } | string) => void) | null;
};

type WindowWithBridge = Window & {
	__RoamInstantNative?: NativeBridgeLike;
	__roamInstantOutbox?: BridgeMessage[];
	__roamInstantLastReply?: unknown;
	__roamInstantLastSaveError?: string | null;
	__roamInstantReceive?: (text: string | object) => void;
};

let seq = 0;

function win(): WindowWithBridge | null {
	return typeof window === "undefined" ? null : (window as WindowWithBridge);
}

function emit(name: string, detail: unknown): void {
	try {
		win()?.dispatchEvent(new CustomEvent(name, { detail }));
	} catch {
		// ignore
	}
}

export function redactWallpaper(wallpaper: SavedDesktop["wallpaper"]): PublicWallpaper {
	if (wallpaper.kind === "custom") return { kind: "custom", description: "custom local image" };
	if (wallpaper.kind === "preset") return { kind: "preset", id: wallpaper.id };
	return { kind: "preset", id: "coast" };
}

type EventHandler = (message: Record<string, unknown>) => void;
let eventHandler: EventHandler | null = null;
let receiverInstalled = false;

function handleNativePayload(raw: unknown): void {
	let payload: unknown = raw;
	if (typeof raw === "string") {
		try {
			payload = JSON.parse(raw);
		} catch {
			return;
		}
	}
	if (payload === null || typeof payload !== "object" || Array.isArray(payload)) return;
	const record = payload as Record<string, unknown>;
	// Replies are {id, ok, ...}; events are {event, ...}. Never block the UI on either.
	if (typeof record.id === "string" && record.event === undefined) {
		const w = win();
		if (w !== null) w.__roamInstantLastReply = record;
		emit("roam:instant-reply", record);
		return;
	}
	if (typeof record.event === "string") {
		try {
			eventHandler?.(record);
		} catch {
			// ignore handler errors; UI must stay alive
		}
		emit("roam:instant-event", record);
	}
}

function ensureNativeReceiver(): void {
	const w = win();
	if (w === null) return;
	const native = w.__RoamInstantNative;
	if (native !== undefined && receiverInstalled) {
		try {
			native.onmessage = (event) => handleNativePayload(typeof event === "string" ? event : event?.data);
		} catch {
			// ignore
		}
	}
	if (w.__roamInstantReceive === undefined) {
		w.__roamInstantReceive = (text: string | object) => handleNativePayload(text);
	}
	if (!receiverInstalled) {
		receiverInstalled = true;
		if (native !== undefined) {
			try {
				native.onmessage = (event) => handleNativePayload(typeof event === "string" ? event : event?.data);
			} catch {
				// ignore
			}
		}
	}
}

/** Registers the UI event callback and installs window.__roamInstantReceive / onmessage. */
export function installNativeReceiver(handler: EventHandler): void {
	eventHandler = handler;
	ensureNativeReceiver();
}

/** Posts one JSON message to window.__RoamInstantNative + outbox; never throws. */
export function postInstantMessage(message: BridgeMessage): BridgeMessage {
	const w = win();
	if (w === null) return message;
	ensureNativeReceiver();
	if (!Array.isArray(w.__roamInstantOutbox)) w.__roamInstantOutbox = [];
	w.__roamInstantOutbox.push(message);
	if (w.__roamInstantOutbox.length > 4096) w.__roamInstantOutbox.splice(0, w.__roamInstantOutbox.length - 4096);
	const json = JSON.stringify(message);
	try {
		w.__RoamInstantNative?.postMessage?.(json);
	} catch {
		// bridge absent/half-attached must never break the desktop
	}
	emit("roam:instant-bridge", message);
	return message;
}

export function sendBridge(method: string, params: Record<string, unknown> = {}, id?: string): BridgeMessage {
	const message: BridgeMessage = id === undefined ? { method, params } : { id, method, params };
	return postInstantMessage(message);
}

export function nextMessageId(prefix: string): string {
	return `${prefix}-${++seq}-${Date.now()}`;
}

export function notifyReady(info: {
	readonly source: string;
	readonly pending: boolean;
	readonly appIds: readonly string[];
	readonly wallpaperKind: string;
	readonly hasCustomWallpaper: boolean;
}): void {
	sendBridge("instantReady", {
		source: info.source,
		pending: info.pending,
		appIds: [...info.appIds],
		wallpaperKind: info.wallpaperKind,
		hasCustomWallpaper: info.hasCustomWallpaper,
	});
	emit("roam:instant-ready", info);
}

/** Fired when the user taps an app/Dock and the handoff panel appears. */
export function notifyOpenRequest(request: PendingOpenRequest): void {
	emit("roam:open-app", request);
	sendBridge("requestOpen", {
		seq: request.seq,
		kind: request.kind,
		appId: request.appId,
		source: request.source,
		at: request.at,
	});
}

export function notifyCancelOpen(seq?: number): void {
	sendBridge("cancelOpen", seq === undefined ? {} : { seq });
}

export function notifyRetryPi(): void {
	sendBridge("retryPi", {});
}

export function notifyCopyDiagnostic(): void {
	sendBridge("copyDiagnostic", {});
}

/** Explicit user avatar pick (system launcher icon switch) — same method/params Pi Home uses. */
export function notifySetIcon(avatar: string): void {
	sendBridge("setIcon", { name: avatar });
}

/** Optional page-change notification (Android may also read data-roam-current-page directly). */
export function notifyPageChanged(page: number): void {
	sendBridge("pageChanged", { page });
}

/** Splits a JSON string into ≤24,000 UTF-16 code-unit chunks without splitting surrogate pairs. */
export function splitSnapshotChunks(json: string): Array<{ offset: number; data: string }> {
	const chunks: Array<{ offset: number; data: string }> = [];
	let offset = 0;
	while (offset < json.length) {
		let end = Math.min(json.length, offset + MAX_CHUNK_CHARS);
		if (end < json.length) {
			const code = json.charCodeAt(end - 1);
			// A high surrogate at the end means the next code unit completes a surrogate pair; keep it together.
			if (code >= 0xd800 && code <= 0xdbff) end -= 1;
			if (end <= offset) end = Math.min(json.length, offset + MAX_CHUNK_CHARS); // defensive
		}
		chunks.push({ offset, data: json.slice(offset, end) });
		offset = end;
	}
	return chunks;
}

/**
 * Sends one full snapshot via the contract's chunked saveStart/saveChunk/saveCommit sequence.
 * Returns metadata for tests; on failure to fit the contract limit, records the error without throwing.
 */
type SnapshotJob = {
	id: string;
	json: string;
	chunks: Array<{ offset: number; data: string }>;
	next: number;
	started: boolean;
};
const snapshotQueue: SnapshotJob[] = [];
let snapshotPumpActive = false;

function stepSnapshotPump(): void {
	const job = snapshotQueue[0];
	if (job === undefined) {
		snapshotPumpActive = false;
		return;
	}
	if (!job.started) {
		job.started = true;
		postInstantMessage({ id: job.id, method: "saveStart", params: { totalChars: job.json.length } });
	}
	let sent = 0;
	while (job.next < job.chunks.length && sent < CHUNKS_PER_TASK) {
		const chunk = job.chunks[job.next++];
		postInstantMessage({ method: "saveChunk", params: { offset: chunk.offset, data: chunk.data } });
		sent++;
	}
	if (job.next >= job.chunks.length) {
		postInstantMessage({ id: job.id, method: "saveCommit", params: { totalChars: job.json.length } });
		snapshotQueue.shift();
	}
	if (snapshotQueue.length > 0) window.setTimeout(stepSnapshotPump, 0);
	else snapshotPumpActive = false;
}

function enqueueSnapshot(json: string, id: string): void {
	snapshotQueue.push({ id, json, chunks: splitSnapshotChunks(json), next: 0, started: false });
	if (!snapshotPumpActive) {
		snapshotPumpActive = true;
		window.setTimeout(stepSnapshotPump, 0);
	}
}

/**
 * Sends one snapshot with the contract's saveStart/saveChunk/saveCommit protocol. Small snapshots (and any
 * call while a multi-MB job is already pumping) are sent synchronously immediately; large snapshots
 * (>100k chars, e.g. custom wallpapers) are pumped in ≤12-chunk tasks so the main thread stays responsive
 * and a real tap/gesture can be handled between batches. Order is strictly serialized (Android has one
 * snapshot buffer), so a later save never interleaves chunks with an in-flight one.
 */
export function sendSnapshot(
	snapshot: SavedDesktop,
	prebuiltJson?: string,
): { id: string; totalChars: number; chunks: number; ok: boolean; queued: boolean } {
	const json = prebuiltJson ?? JSON.stringify(snapshot);
	const id = nextMessageId("snap");
	const totalChars = json.length;
	if (totalChars > MAX_SNAPSHOT_CHARS) {
		const w = win();
		if (w !== null) w.__roamInstantLastSaveError = `snapshot exceeds ${MAX_SNAPSHOT_CHARS} chars (${totalChars})`;
		emit("roam:instant-save-error", { totalChars });
		return { id, totalChars, chunks: 0, ok: false, queued: false };
	}
	const chunks = splitSnapshotChunks(json);
	if (totalChars >= ASYNC_SNAPSHOT_MIN_CHARS || snapshotPumpActive || snapshotQueue.length > 0) {
		enqueueSnapshot(json, id);
		return { id, totalChars, chunks: chunks.length, ok: true, queued: true };
	}
	postInstantMessage({ id, method: "saveStart", params: { totalChars } });
	for (const chunk of chunks) {
		postInstantMessage({ method: "saveChunk", params: { offset: chunk.offset, data: chunk.data } });
	}
	postInstantMessage({ id, method: "saveCommit", params: { totalChars } });
	return { id, totalChars, chunks: chunks.length, ok: true, queued: false };
}

export function getOutbox(): BridgeMessage[] {
	const w = win();
	return Array.isArray(w?.__roamInstantOutbox) ? [...w!.__roamInstantOutbox!] : [];
}

export function getLastReply(): unknown {
	return win()?.__roamInstantLastReply ?? null;
}
