// The home plugin on the server: the seeded shared desktop state thing (`pi.home.state`) with its versioned update,
// and the install's default app (offered as Home at start; legacy `roam.desktop.app` defaults are migrated by the
// things store's offerDefaultApp patch in this runtime).

import {
	defineFacet,
	eq,
	type FacetHost,
	invalid,
	json,
	method,
	obj,
	type PiRoamPrincipal,
	queries,
	query,
	type Static,
} from "@earendil-works/pi-roam/v1";
import { contribute } from "@earendil-works/pi-roam/v1";
import { Things, thingServer } from "@earendil-works/pi-roam/v1/server";
import {
	HomeObserve,
	HomeState,
	HomeStateId,
	HomeStateKind,
	HomeStateUpdate,
	INITIAL_HOME_STATE,
	type LauncherPage,
	type LauncherPages,
	type ObservedApps,
	type Wallpaper,
} from "./contract.ts";
import { homePlugin } from "./plugin.ts";

/** One row per desktop state thing: its whole state, versioned (a JSON column, schema-checked). */
const Rows = homePlugin.table("state", {
	version: 1,
	columns: {
		desktop: HomeStateId,
		state: json(HomeState, { version: 1 }),
	},
	key: ["desktop"],
});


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
export function serveHomeState(host: FacetHost<PiRoamPrincipal>): void {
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
				wallpaper: () => self.derive([state()], ([s]) => s.wallpaper),
				pages: () => self.derive([state()], ([s]) => s.pages),
				apps: () => self.derive([state()], ([s]) => s.apps),
				update: (update, ctx) => store.update({ desktop: thing, update }, ctx),
				observe: (observe, ctx) => store.observe({ desktop: thing, observe }, ctx),
			};
		},
		/** The seeded thing's first state, before the commit that makes it. */
		making: async ({ thing, input }, ctx) => {
			void input;
			await (await ctx.get(HomeStore, {})).set({ desktop: thing, state: INITIAL_HOME_STATE }, ctx);
		},
		/** Its row goes with it. Safe to repeat. */
		deleted: async (thing, ctx) => {
			await (await ctx.get(HomeStore, {})).remove({ desktop: thing }, ctx);
		},
	});
}

/** Cleans a wallpaper value; invalid data is refused, writing nothing. */
export function normalizeWallpaper(wallpaper: Static<typeof Wallpaper>): Static<typeof Wallpaper> {
	if (wallpaper.kind === "theme") return { kind: "theme" };
	if (wallpaper.kind === "preset") return { kind: "preset", id: wallpaper.id };
	const dataUrl = wallpaper.dataUrl.trim();
	if (!dataUrl.startsWith("data:image/") || dataUrl.length > 4_000_000) {
		throw invalid("args", "pi.home: wallpaper.dataUrl must be an image data URL under 4 MB");
	}
	const name = wallpaper.name?.trim().slice(0, 80);
	return name ? { kind: "custom", dataUrl, name } : { kind: "custom", dataUrl };
}

/** Cleans a sparse page layout: 16 cells per page, unique non-empty app ids, at most 12 pages. */
export function normalizePages(pages: readonly LauncherPage[]): LauncherPages {
	if (pages.length > 12) throw invalid("args", "pi.home: at most 12 desktop pages");
	const seen = new Set<string>();
	return pages.map((page) => {
		if (page.length > 16) throw invalid("args", "pi.home: a desktop page holds at most 16 cells");
		const cells: (string | null)[] = [];
		for (let i = 0; i < 16; i++) {
			const value = page[i] ?? null;
			if (value === null) {
				cells.push(null);
				continue;
			}
			const id = value.trim();
			if (id.length === 0) {
				cells.push(null);
				continue;
			}
			if (id.length > 256) throw invalid("args", "pi.home: an app id is at most 256 characters");
			if (seen.has(id)) {
				cells.push(null);
				continue;
			}
			seen.add(id);
			cells.push(id);
		}
		return cells;
	});
}

/** Cleans the observed app registry snapshot: non-empty ids and titles, unique ids, at most 64 entries. */
export function normalizeApps(apps: Static<typeof ObservedApps>): Static<typeof ObservedApps> {
	if (apps.length > 64) throw invalid("args", "pi.home: at most 64 observed apps");
	const seen = new Set<string>();
	const out: { id: string; title: string; listed: boolean }[] = [];
	for (const app of apps) {
		const id = app.id.trim();
		if (id.length === 0 || id.length > 256) throw invalid("args", "pi.home: an observed app id must be 1..256 characters");
		if (seen.has(id)) continue;
		seen.add(id);
		const title = app.title.trim().slice(0, 200) || id;
		out.push({ id, title, listed: app.listed });
	}
	return out;
}

/** Applies the page's registry observation with the same version check and one increment. */
export function applyObserve(
	current: Static<typeof HomeState>,
	observe: Static<typeof HomeObserve>,
): Static<typeof HomeState> {
	if (observe.expectedVersion !== current.version) {
		throw invalid(
			"args",
			`pi.home: version conflict: expected ${observe.expectedVersion}, currentVersion: ${current.version}`,
		);
	}
	return { ...current, apps: normalizeApps(observe.apps), version: current.version + 1 };
}

/**
 * Applies `update` to `current`: checks `expectedVersion`, normalizes what is given, increments `version` once and
 * returns the new state. Throws (writing nothing) on a version conflict or an invalid value.
 */
export function applyUpdate(
	current: Static<typeof HomeState>,
	update: Static<typeof HomeStateUpdate>,
): Static<typeof HomeState> {
	if (update.expectedVersion !== current.version) {
		throw invalid(
			"args",
			`pi.home: version conflict: expected ${update.expectedVersion}, currentVersion: ${current.version}`,
		);
	}
	const next: Static<typeof HomeState> = { ...current };
	if (update.theme !== undefined) next.theme = update.theme;
	if (update.avatar !== undefined) next.avatar = update.avatar;
	if (update.wallpaper !== undefined) next.wallpaper = normalizeWallpaper(update.wallpaper);
	if (update.pages !== undefined) next.pages = normalizePages(update.pages);
	next.version = current.version + 1;
	return next;
}

export default defineFacet((host) => {
	// One pass when it goes live: a pass that fails runs again after its backoff. The things-store patch replaces
	// a legacy `roam.desktop.app` default with Home, so an old installed desktop cannot keep the home page.
	contribute(host, homePlugin.id("default"), (self) => {
		self.onLive(async (ctx) => {
			await (await ctx.get(Things, {})).offerDefaultApp({ app: "pi.home.app" }, ctx);
		});
	});
	serveHomeState(host);
});

