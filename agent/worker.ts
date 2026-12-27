// The worker facet: contributes one always-installed extension with the per-request environment observation.
// It adds no identity or rules: only `roam_environment`, rendered fresh from the runtime snapshot and the real
// Pi Roam session and conversation ids. Values are escaped data; missing/stale/wrong-session snapshots contribute
// no field values.

import { contribute, defineFacet } from "@earendil-works/pi-roam/v1";
import { defineExtension, section, WorkerRuntime } from "@earendil-works/pi-roam/v1/worker";
import { HarnessPlugins } from "@earendil-works/pi-roam/v1/worker/harness";
import { roamEnvironmentPlugin } from "./plugin.ts";
import { ROAM_ENVIRONMENT_KEY, renderEnvironmentText } from "./prompt.ts";
import { observeEnvironment } from "./snapshot.ts";

export default defineFacet((host) => {
	contribute(host, roamEnvironmentPlugin.id("environment-prompt"), (part) => {
		const runtime = part.registry(WorkerRuntime);
		const session = String(runtime.value.session);
		part.contribute(HarnessPlugins, [
			defineExtension({
				name: roamEnvironmentPlugin.id("agent"),
				sections: [
					section(ROAM_ENVIRONMENT_KEY, async ({ conversationId }) =>
						renderEnvironmentText(
							await observeEnvironment({
								session,
								conversation: String(conversationId),
							}),
						),
					),
				],
			}),
		]);
	});
});
