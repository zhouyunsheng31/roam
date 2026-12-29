// The home plugin on the server: the seeded shared desktop state thing (`pi.home.state`) with its versioned update,
// and the install's default app (offered as Home at start; legacy `roam.desktop.app` defaults are migrated by the
// things store's offerDefaultApp patch in this runtime).

import {
	type Ctx,
	defineFacet,
	eq,
	evolveTable,
	type FacetHost,
	json,
	int,
	opt,
	method,
	obj,
	type PiRoamPrincipal,
	queries,
	query,
	sleep,
	type Static,
} from "@earendil-works/pi-roam/v1";
import { contribute } from "@earendil-works/pi-roam/v1";
import { OneThing, Things, thingServer } from "@earendil-works/pi-roam/v1/server";
import {
	DEFAULT_THEME_COLOR,
	Avatar,
	LauncherPages,
	ObservedApps,
	Theme,
	ThemeColor,
	Wallpaper,
	HomeObserve,
	HomeState,
	HomeStateId,
	HomeStateKind,
	HomeStateUpdate,
	INITIAL_HOME_STATE,
} from "./contract.ts";
import { InstantSync, PENDING_CHANGE_FIELDS, PENDING_POLL_MS } from "./instant-sync.ts";
import { applyObserve, applyUpdate, normalizeApps, normalizePages, normalizeWallpaper } from "./normalize.ts";
import { homePlugin } from "./plugin.ts";

export { applyObserve, applyUpdate, normalizeApps, normalizePages, normalizeWallpaper } from "./normalize.ts";

// Two incompatible version-1 histories shipped. Freeze both: never use the live HomeState
// as a historical schema. The server reads the existing catalog without changing it; Chord
// still checks the chosen history against the recorded table and migrates it to version 2.
const v1Fields = {
	version: int({ min: 1 }), theme: Theme, avatar: Avatar, wallpaper: Wallpaper,
	pages: LauncherPages, apps: ObservedApps,
};
const oldColorBuild = Reflect.get(globalThis, Symbol.for("roam.home.v1.color")) === true;
const storedV1 = oldColorBuild ? obj({ ...v1Fields, themeColor: opt(ThemeColor) }) : obj(v1Fields);
const RowsV1 = homePlugin.table("state", {
	version: 1,
	columns: { desktop: HomeStateId, state: json(storedV1, { version: 1 }) },
	key: ["desktop"],
});

const Rows = evolveTable(RowsV1, (table) => table.json("state", json(HomeState, {
	version: 2,
	migrate(old, from) {
		if (from !== 1 || old === null || typeof old !== "object" || Array.isArray(old)) {
			throw new Error(`Unsupported HomeState version ${from}`);
		}
		// Preserve the user revision (optimistic concurrency), layout and custom color. Chord
		// validates the result. Persist migrated cells once, not every time the desk is read.
		return { themeColor: DEFAULT_THEME_COLOR, ...old } as HomeState;
	},
})).rows(({ state }) => ({ state })));

/** The desktop state's values, and its writes. Server code of this plugin only: it checks no caller. */
export const HomeStore = homePlugin.local("state-store", {
	version: 1,
	params: {},
	members: {
		/** Desktop state `desktop`'s row (none: not seeded yet). */
		current: queries(HomeState, { ofDesktop: obj({ desktop: HomeStateId }) }),
		/** Writes `desktop`'s whole state (the seed's first value). */
		set: method(obj({ desktop: HomeStateId, state: HomeState })),
		/** Applies `update` to `desktop`'s state in one commit, with the version check (see `applyUpdate`). */
		update: method(obj({ desktop: HomeStateId, update: HomeStateUpdate }), HomeState),
		/** Replaces the observed app snapshot, with the same version check (see `applyObserve`). */
		observe: method(obj({ desktop: HomeStateId, observe: HomeObserve }), HomeState),
		/** Removes `desktop`'s row. Safe to repeat. */
		remove: method(obj({ desktop: HomeStateId })),
	},
});

/** Serves the store and the kind on `host`. */
export function serveHomeState(host: FacetHost<PiRoamPrincipal>, instantSync?: InstantSync): void {
	host.serve(HomeStore, (_params, self) => {
		const rows = self.table(Rows);
		return {
			current: self.queries(
				rows,
				{ map: ({ state }) => state },
				{
					ofDesktop: ({ desktop }: { desktop: HomeStateId }) =>
						query(Rows).where((row) => eq(row.desktop, desktop)),
				},
			),
			set: ({ desktop, state }, ctx) =>
				self.tx(async (tx) => {
					tx.put(rows, { desktop, state });
					return null;
				}, ctx),
			update: ({ desktop, update }, ctx) =>
				self.tx(async (tx) => {
					const current = (await tx.get(rows, { desktop }))?.state ?? INITIAL_HOME_STATE;
					const next = applyUpdate(current, update);
					tx.put(rows, { desktop, state: next });
					return next;
				}, ctx),
			observe: ({ desktop, observe }, ctx) =>
				self.tx(async (tx) => {
					const current = (await tx.get(rows, { desktop }))?.state ?? INITIAL_HOME_STATE;
					const next = applyObserve(current, observe);
					tx.put(rows, { desktop, state: next });
					return next;
				}, ctx),
			remove: ({ desktop }, ctx) =>
				self.tx(async (tx) => {
					tx.delete(rows, { desktop });
					return null;
				}, ctx),
		};
	});
	thingServer(host, HomeStateKind, {
		implement: ({ thing, self }) => {
			const store = self.get(HomeStore, {});
			const read = () => self.liveQuery(store.current.ofDesktop, { desktop: thing }, { first: 1 });
			/** The state as it is now: the stored row, or the first state until the seed's row is written. */
			const state = () => self.derive([read()], ([{ rows }]) => rows[0] ?? INITIAL_HOME_STATE);
			return {
				version: () => self.derive([state()], ([s]) => s.version),
				theme: () => self.derive([state()], ([s]) => s.theme),
				avatar: () => self.derive([state()], ([s]) => s.avatar),
				themeColor: () => self.derive([state()], ([s]) => s.themeColor ?? DEFAULT_THEME_COLOR),
				wallpaper: () => self.derive([state()], ([s]) => s.wallpaper),
				pages: () => self.derive([state()], ([s]) => s.pages),
				apps: () => self.derive([state()], ([s]) => s.apps),
				update: async (update, ctx) => {
					const next = await store.update({ desktop: thing, update }, ctx);
					instantSync?.recordState(next);
					return next;
				},
				observe: async (observe, ctx) => {
					const next = await store.observe({ desktop: thing, observe }, ctx);
					instantSync?.recordState(next);
					return next;
				},
			};
		},
		/** The seeded thing's first state, before the commit that makes it. */
		making: async ({ thing, input }, ctx) => {
			void input;
			await (await ctx.get(HomeStore, {})).set({ desktop: thing, state: INITIAL_HOME_STATE }, ctx);
			instantSync?.recordState(INITIAL_HOME_STATE);
		},
		/** Its row goes with it. Safe to repeat. */
		deleted: async (thing, ctx) => {
			await (await ctx.get(HomeStore, {})).remove({ desktop: thing }, ctx);
		},
	});
}

/** Whether a stored page list holds any placed icon (empty `[]` or all-empty pages mean no saved layout yet). */
function hasStoredLayout(pages: readonly (readonly (string | null)[])[]): boolean {
	return pages.some((page) => page.some((cell) => typeof cell === "string" && cell.length > 0));
}

/** Whether an update failure is the version-conflict error (pending application retries once with the fresh version). */
function isVersionConflict(error: unknown): boolean {
	const message = error instanceof Error ? error.message : String(error);
	return /version conflict|currentVersion/i.test(message);
}

/**
 * The instant-desktop data plane (instant-start/CONTRACT.md §4): mirrors the authoritative Pi desktop state into
 * `<HOME>/.roam/instant-desktop.json` and applies newer Android pending edits from `instant-pending.json` (avatar,
 * wallpaper and pages only; never themeColor, sessions, drafts or routes). Runs on the Pi server while the plugin is
 * live: bounds its reads to a 500ms stat and swallows every local file error.
 */
async function instantSyncLoop(ctx: Ctx<PiRoamPrincipal>, sync: InstantSync): Promise<void> {
	const one = await ctx.get(OneThing, { kind: HomeStateKind.name });
	const store = await ctx.get(HomeStore, {});
	try {
		while (!(ctx.abortSignal?.aborted ?? false)) {
			try {
				const desktop = one.thing.value;
				if (desktop !== "") {
					const page = await store.current.ofDesktop.page({ desktop }, 1, ctx);
					const current = page.items[0];
					if (current !== undefined) {
						const read = sync.inspectPending();
						if (read.kind === "apply") {
							let applied = false;
							for (let attempt = 0; attempt < 2 && !applied; attempt++) {
								const latest =
									attempt === 0
										? current
										: (await store.current.ofDesktop.page({ desktop }, 1, ctx)).items[0];
								if (latest === undefined) break;
								try {
									// Legacy pending files (no `changed`) replace all three fields. Newer files name the
									// fields the local edit changed: other fields keep Pi's current value, so a local
									// drag merges with an AI wallpaper change; the same field's latest user edit wins.
									const changed = read.pending.changed ?? PENDING_CHANGE_FIELDS;
									const update: {
										expectedVersion: number;
										avatar?: Static<typeof HomeState>["avatar"];
										wallpaper?: Static<typeof HomeState>["wallpaper"];
										pages?: Static<typeof HomeState>["pages"];
									} = { expectedVersion: latest.version };
									if (changed.includes("avatar")) update.avatar = read.pending.avatar;
									if (changed.includes("wallpaper")) update.wallpaper = read.pending.wallpaper;
									if (changed.includes("pages")) {
										update.pages = read.pending.pages;
									} else if (!hasStoredLayout(latest.pages) && hasStoredLayout(read.pending.pages)) {
										// Cold install: Pi has never saved a layout (pages=[]), and the pending file only
										// names a wallpaper/avatar change though its full state carries the real rendered
										// layout (the instant Launcher's default/custom slots). Adopt that layout once so
										// HomeState, the snapshot and the rendered DOM agree; a Pi layout that already
										// holds user icons is never replaced when pages is not a locally changed field.
										update.pages = read.pending.pages;
									}
									const next = await store.update({ desktop, update }, ctx);
									sync.recordState(next, {
										seq: read.pending.seq,
										...(read.pending.page === undefined ? {} : { page: read.pending.page }),
									});
									// Do not mark the pending file seen here: Android may replace it with a newer seq while
									// this update commits. The next 500ms pass sees the same seq as stale (≤ appliedSeq) or
									// picks up the newer file; nothing newer is ever skipped.
									applied = true;
								} catch (error) {
									// One retry with a fresh version; other failures wait for the next pass.
									if (attempt === 1 || !isVersionConflict(error)) break;
								}
							}
						} else {
							// No pending to apply: keep the snapshot aligned with the authoritative state (first pass,
							// ignored/invalid pending file, or a state change made without the update hook).
							sync.ensureSnapshot(current);
						}
					}
				}
			} catch {
				// A transient store/query error: try again on the next pass.
			}
			await sleep(PENDING_POLL_MS, ctx);
		}
	} finally {
		try {
			(one as { release?: () => void }).release?.();
		} catch {
			// ignore
		}
		try {
			(store as { release?: () => void }).release?.();
		} catch {
			// ignore
		}
	}
}

export default defineFacet((host) => {
	const instantSync = new InstantSync();
	// One pass when it goes live: a pass that fails runs again after its backoff. The things-store patch replaces
	// a legacy `roam.desktop.app` default with Home, so an old installed desktop cannot keep the home page.
	contribute(host, homePlugin.id("default"), (self) => {
		self.onLive(async (ctx) => {
			await (await ctx.get(Things, {})).offerDefaultApp({ app: "pi.home.app" }, ctx);
		});
	});
	// The instant-desktop mirror and pending applier (only when Home is live).
	contribute(host, homePlugin.id("instant-sync"), (self) => {
		self.onLive(async (ctx) => {
			try {
				await instantSyncLoop(ctx, instantSync);
			} catch {
				// Context aborted (reload/stop) or the loop failed: the mirror is best-effort and never breaks Pi.
			}
		});
	});
	serveHomeState(host, instantSync);
});

