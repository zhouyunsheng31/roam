// The plugin's texts shown through Roam's message system (app title in the registry / launcher).

import { webAppsPlugin } from "./plugin.ts";

export const messages = webAppsPlugin.messages({
	en: {
		appTitle: "Local Web Apps",
	},
	"zh-Hans": {
		appTitle: "本地 Web 应用",
	},
});
