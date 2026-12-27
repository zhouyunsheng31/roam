// The native-home side of the instant desktop contract (instant-start/CONTRACT.md §4): the Pi -> Android snapshot
// file `/root/.roam/instant-desktop.json` and the Android -> Pi pending file `/root/.roam/instant-pending.json`.
// Paths use the process HOME (in the Android PRoot guest HOME=/root; host verification sets a temporary HOME).
// File failures are swallowed: they must never break Home, Pi state or sessions.

import { mkdirSync, readFileSync, renameSync, statSync, unlinkSync, writeFileSync } from "node:fs";
import { homedir } from "node:os";
import { dirname, join } from "node:path";
import {
	AVATARS,
	DEFAULT_THEME_COLOR,
	type HomeState,
	type LauncherPages,
	type ThemeColor,
	type Wallpaper,
} from "./contract.ts";
import { desktopStateFingerprint } from "./fingerprint.ts";
import { normalizePages, normalizeWallpaper } from "./normalize.ts";

/** Android refuses pending files over 4.6 MB; the same limit applies when reading them on Pi. */
export const MAX_PENDING_BYTES = 4_600_000;
/** Pending files are read at most this often while Home is live (contract: 400–700ms stat). */
export const PENDING_POLL_MS = 500;

/** The launcher fields a local pending edit may change (themeColor and everything else are never touched). */
export const PENDING_CHANGE_FIELDS = ["avatar", "wallpaper", "pages"] as const;
export type PendingChangeField = (typeof PENDING_CHANGE_FIELDS)[number];

export type InstantPending = {
	readonly seq: number;
	readonly page?: number;
	readonly avatar: HomeState["avatar"];
	readonly wallpaper: Wallpaper;
	readonly pages: LauncherPages;
	/**
	 * Which fields the local edit actually changed (delta against the previous local save). Absent on older files:
	 * the legacy behavior replaces all three fields. When present only these fields are applied, so concurrent AI
	 * edits of other fields survive (different fields merge; the same field's latest user edit wins).
	 */
	readonly changed?: readonly PendingChangeField[];
};

export type InstantSnapshot = {
	readonly schema: 1;
	readonly version: number;
	readonly avatar: HomeState["avatar"];
	readonly wallpaper: Wallpaper;
	readonly pages: LauncherPages;
	readonly apps: HomeState["apps"];
	readonly themeColor: ThemeColor;
	readonly page: number;
	readonly appliedSeq: number;
	readonly updatedAt: number;
	readonly stateFingerprint: string;
};

export type PendingRead =
	| { readonly kind: "missing" }
	| { readonly kind: "unchanged" }
	| { readonly kind: "invalid"; readonly reason: string }
	| { readonly kind: "stale"; readonly pending: InstantPending }
	| { readonly kind: "apply"; readonly pending: InstantPending };

function isRecord(value: unknown): value is Record<string, unknown> {
	return typeof value === "object" && value !== null && !Array.isArray(value);
}

/** Validates one pending file object (schema, seq, avatar, wallpaper, pages). Throws when it is not usable. */
export function parsePending(value: unknown): InstantPending {
	if (!isRecord(value)) throw new Error("pending is not an object");
	if (value.schema !== 1) throw new Error("pending schema must be 1");
	const seq = value.seq;
	if (typeof seq !== "number" || !Number.isInteger(seq) || seq < 1) throw new Error("pending seq is not a positive integer");
	const state = value.state;
	if (!isRecord(state)) throw new Error("pending state is not an object");
	if (state.schema !== undefined && state.schema !== 1) throw new Error("pending state schema must be 1");
	const avatar = state.avatar;
	if (typeof avatar !== "string" || !(AVATARS as readonly string[]).includes(avatar)) {
		throw new Error("pending avatar is invalid");
	}
	if (!isRecord(state.wallpaper)) throw new Error("pending wallpaper is not an object");
	// normalizeWallpaper validates the shape, the preset id / image data URL and its 4 MB limit.
	const wallpaper = normalizeWallpaper(state.wallpaper as unknown as Wallpaper);
	if (!Array.isArray(state.pages)) throw new Error("pending pages is not an array");
	for (const page of state.pages) {
		if (!Array.isArray(page)) throw new Error("pending page is not an array");
		for (const cell of page) {
			if (cell !== null && typeof cell !== "string") throw new Error("pending page cell is not a string or null");
		}
	}
	const pages = normalizePages(state.pages as readonly (string | null)[][]);
	let page: number | undefined;
	if (value.page !== undefined) {
		if (typeof value.page !== "number" || !Number.isInteger(value.page) || value.page < 0) {
			throw new Error("pending page is not a non-negative integer");
		}
		page = value.page;
	}
	let changed: PendingChangeField[] | undefined;
	if (value.changed !== undefined) {
		if (!Array.isArray(value.changed) || value.changed.length === 0) {
			throw new Error("pending changed must be a non-empty array");
		}
		const seen = new Set<string>();
		changed = [];
		for (const field of value.changed) {
			if (typeof field !== "string" || !(PENDING_CHANGE_FIELDS as readonly string[]).includes(field)) {
				throw new Error("pending changed has an unknown field");
			}
			if (seen.has(field)) throw new Error("pending changed repeats a field");
			seen.add(field);
			changed.push(field as PendingChangeField);
		}
	}
	return {
		seq,
		...(page === undefined ? {} : { page }),
		avatar: avatar as HomeState["avatar"],
		wallpaper,
		pages,
		...(changed === undefined ? {} : { changed }),
	};
}

/** Builds the snapshot object Pi writes for Android (raw values; local private file only). */
export function buildSnapshot(
	state: HomeState,
	appliedSeq: number,
	page: number,
	now = Date.now(),
): InstantSnapshot {
	return {
		schema: 1,
		version: state.version,
		avatar: state.avatar,
		wallpaper: state.wallpaper,
		pages: state.pages,
		apps: state.apps,
		themeColor: state.themeColor ?? DEFAULT_THEME_COLOR,
		page: Number.isInteger(page) && page >= 0 ? page : 0,
		appliedSeq: Number.isInteger(appliedSeq) && appliedSeq >= 0 ? appliedSeq : 0,
		updatedAt: now,
		stateFingerprint: desktopStateFingerprint(state.avatar, state.wallpaper, state.pages),
	};
}

function writeAtomic(file: string, text: string): void {
	mkdirSync(dirname(file), { recursive: true });
	const tmp = `${file}.tmp-${process.pid}-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`;
	try {
		writeFileSync(tmp, text, { encoding: "utf8", mode: 0o600 });
		renameSync(tmp, file);
	} catch (error) {
		try {
			unlinkSync(tmp);
		} catch {
			// tmp may not exist
		}
		throw error;
	}
}

/**
 * Per-process sync state: the snapshot signature last written, the last applied pending seq and the pending file
 * stat fingerprint last inspected. The appliedSeq seed comes from the existing snapshot file (or 0).
 */
export class InstantSync {
	readonly dir: string;
	readonly snapshotFile: string;
	readonly pendingFile: string;
	appliedSeq = 0;
	page = 0;
	private lastSignature = "";
	private lastSeenKey = "";
	private snapshotExists = false;

	constructor(options: { readonly dir?: string } = {}) {
		this.dir = options.dir ?? join(homedir(), ".roam");
		this.snapshotFile = join(this.dir, "instant-desktop.json");
		this.pendingFile = join(this.dir, "instant-pending.json");
		this.loadSnapshotMeta();
	}

	private loadSnapshotMeta(): void {
		try {
			const raw = JSON.parse(readFileSync(this.snapshotFile, "utf8")) as unknown;
			if (!isRecord(raw) || raw.schema !== 1) return;
			if (typeof raw.appliedSeq === "number" && Number.isInteger(raw.appliedSeq) && raw.appliedSeq >= 0) {
				this.appliedSeq = raw.appliedSeq;
			}
			if (typeof raw.page === "number" && Number.isInteger(raw.page) && raw.page >= 0) this.page = raw.page;
			this.snapshotExists = true;
		} catch {
			// No snapshot yet (or unreadable): start from seq 0 / page 0.
		}
	}

	/** The page carried by the latest applied pending (page is local navigation only; never a Pi state field). */
	setPage(page: number): void {
		if (Number.isInteger(page) && page >= 0) this.page = page;
	}

	/**
	 * Writes the snapshot for `state` (appliedSeq/page as currently held) when its content changed. Synchronous and
	 * atomic; any error is swallowed so Home is never broken by the local mirror.
	 */
	recordState(state: HomeState, options: { readonly seq?: number; readonly page?: number; readonly force?: boolean } = {}): boolean {
		if (options.seq !== undefined && Number.isInteger(options.seq) && options.seq >= 0) this.appliedSeq = options.seq;
		if (options.page !== undefined) this.setPage(options.page);
		const snapshot = buildSnapshot(state, this.appliedSeq, this.page);
		const signature = JSON.stringify([
			snapshot.version,
			snapshot.avatar,
			snapshot.wallpaper,
			snapshot.pages,
			snapshot.apps,
			snapshot.themeColor,
			snapshot.page,
			snapshot.appliedSeq,
			snapshot.stateFingerprint,
		]);
		if (!options.force && this.snapshotExists && signature === this.lastSignature) return false;
		try {
			writeAtomic(this.snapshotFile, `${JSON.stringify(snapshot)}\n`);
			this.lastSignature = signature;
			this.snapshotExists = true;
			return true;
		} catch {
			return false;
		}
	}

	/** Writes a snapshot only when the file is missing or stale relative to the last state recorded in memory. */
	ensureSnapshot(state: HomeState): void {
		try {
			this.snapshotExists = statSync(this.snapshotFile).isFile();
		} catch {
			this.snapshotExists = false;
		}
		this.recordState(state);
	}

	/**
	 * Stats the pending file and reads it only when its (inode, mtime, size) changed since the last look. Invalid
	 * and stale files are marked seen so they are not re-read in a loop; applicable files are left unseen until the
	 * caller commits them (markPendingSeen) or decides to skip them.
	 */
	inspectPending(): PendingRead {
		let stat;
		try {
			stat = statSync(this.pendingFile);
		} catch {
			this.lastSeenKey = "";
			return { kind: "missing" };
		}
		const key = `${stat.ino}:${stat.mtimeMs}:${stat.size}`;
		if (key === this.lastSeenKey) return { kind: "unchanged" };
		if (stat.size > MAX_PENDING_BYTES) {
			this.lastSeenKey = key;
			return { kind: "invalid", reason: "pending file exceeds 4.6 MB" };
		}
		let raw: unknown;
		try {
			raw = JSON.parse(readFileSync(this.pendingFile, "utf8"));
		} catch {
			this.lastSeenKey = key;
			return { kind: "invalid", reason: "pending file is not valid JSON" };
		}
		let pending: InstantPending;
		try {
			pending = parsePending(raw);
		} catch (error) {
			this.lastSeenKey = key;
			return { kind: "invalid", reason: error instanceof Error ? error.message : "invalid pending" };
		}
		if (pending.seq <= this.appliedSeq) {
			this.lastSeenKey = key;
			return { kind: "stale", pending };
		}
		return { kind: "apply", pending };
	}

	/** Marks the current pending file stat as handled (called after a successful apply or a deliberate skip). */
	markPendingSeen(): void {
		try {
			const stat = statSync(this.pendingFile);
			this.lastSeenKey = `${stat.ino}:${stat.mtimeMs}:${stat.size}`;
		} catch {
			this.lastSeenKey = "";
		}
	}
}
