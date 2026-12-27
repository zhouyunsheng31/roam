// The Roam home plugin on a session's worker: the shared desktop state in every request's prompt
// (`roam_desktop_state`) and the agents' tools to read and update it (`pi__home__state__get` /
// `pi__home__state__update`). Tool descriptions state only what each tool does and what its parameters mean.
// Public agent state and update parameters exclude the legacy stored theme (avatar, wallpaper, layout only).

import { defineFacet, int, obj, type Static, withTicks } from "@earendil-works/pi-roam/v1";
import { chord } from "@earendil-works/pi-roam/v1/worker";
import type { PromptSection } from "@earendil-works/pi-roam/v1/worker";
import {
	answered,
	defineTool,
	getThingWith,
	type HeldThing,
	thingHarness,
	thingTools,
} from "@earendil-works/pi-roam/v1/worker/harness";
import {
	HomeStateAgentFields,
	HomeStateId,
	HomeStateKind,
	HomeStatePublic,
	publicHomeState,
} from "./contract.ts";
import { renderHomePrompt } from "./prompt.ts";

export default defineFacet((_host, self) => {
	thingHarness(self, HomeStateKind, (things) => ({
		prompt: [desktopPrompt(things)],
	}));
	thingTools(self, HomeStateKind, {
		description: "Roam home desktop: the person's shared phone home screen (avatar, wallpaper, app layout).",
		tools: () => [getState(), updateState()],
	});
});

/** The prompt section: rendered before each request, reading the held state's live reference. */
function desktopPrompt(things: readonly HeldThing<typeof HomeStateKind>[]): PromptSection {
	return {
		key: "roam_desktop_state",
		render: () => {
			const held = things.at(-1);
			if (held === undefined) return undefined;
			const read = withTicks(held.ref, "read");
			if (read === undefined) return undefined;
			const state = publicHomeState({
				version: read.version.value,
				theme: read.theme.value as "A" | "B" | "C",
				avatar: read.avatar.value as Static<typeof HomeStatePublic>["avatar"],
				themeColor: read.themeColor.value as Static<typeof HomeStatePublic>["themeColor"],
				wallpaper: read.wallpaper.value as Static<typeof HomeStatePublic>["wallpaper"],
				pages: read.pages.value as Static<typeof HomeStatePublic>["pages"],
				apps: read.apps.value as Static<typeof HomeStatePublic>["apps"],
			});
			return renderHomePrompt(held.thing, state);
		},
	};
}

const THING_NOTE =
	"`thing`: id of the shared `pi.home.state` thing, as shown in the `Roam desktop state` section of your prompt.";

/** `pi__home__state__get`: reads the whole state. */
function getState() {
	return defineTool({
		name: "get",
		description: `Reads the shared Roam desktop state (version, avatar, theme color, wallpaper, app layout pages). ${THING_NOTE} Answers \`{ state }\`.`,
		parameters: obj({ thing: HomeStateId }),
		structuredOutputSchema: obj({ state: HomeStatePublic }),
		replay: "safe",
		execute: async ({ thing }, _api, context) =>
			answered({
				state: await chord(async (ctx) => {
					const read = await getThingWith(HomeStateKind, thing, "read", ctx);
					return publicHomeState({
						version: read.version.value,
						theme: read.theme.value,
						avatar: read.avatar.value,
						themeColor: read.themeColor.value,
						wallpaper: read.wallpaper.value,
						pages: read.pages.value,
						apps: read.apps.value,
					});
				}, context),
			}),
	});
}

/** `pi__home__state__update`: versioned change of avatar, wallpaper or layout. */
function updateState() {
	return defineTool({
		name: "update",
		description:
			`Updates the shared Roam desktop state. ${THING_NOTE} \`expectedVersion\`: the version the update is based on; if it ` +
			"is not the current version the update is refused with the current version and writes nothing. Omitted fields keep " +
			"their current values: `avatar` (\"roam\" | \"orange\" | \"blue\"), `wallpaper` " +
			"({\"kind\":\"theme\"} default wallpaper | {\"kind\":\"preset\",\"id\":\"coast\"|\"paper\"|\"midnight\"} | a local image), " +
			"`pages` (the whole list: at most 12 pages, each 16 cells of app id or null). Answers `{ state }` with the new version.",
		parameters: obj({
			thing: HomeStateId,
			expectedVersion: int({ min: 1 }),
			...HomeStateAgentFields,
		}),
		structuredOutputSchema: obj({ state: HomeStatePublic }),
		execute: async ({ thing, ...update }, _api, context) =>
			answered({
				state: await chord(
					async (ctx) => publicHomeState(await (await getThingWith(HomeStateKind, thing, "write", ctx)).update(update, ctx)),
					context,
				),
			}),
	});
}
