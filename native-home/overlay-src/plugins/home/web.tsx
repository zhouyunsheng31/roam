// The home plugin's web facet (target §21, "Home"): the home app (the phone desktop launcher), the Settings app
// (`pi.home.settings`, a real app drawing Pi's Settings face), its texts, Home's look for other pages (the components
// of `contract.web.ts`'s tokens), and the other plugins' parts of Home (`HomeParts`).

import { collectedByKey, defineFacet, Translations } from "@earendil-works/pi-roam/v1";
import { AppsIcon, appView, Components, SettingsIcon } from "@earendil-works/pi-roam/v1/web";
import { HomeApp, SettingsApp } from "./contract.ts";
import { HomeParts } from "./contract.web.ts";
import { HomeAppView, SettingsAppView } from "./home-app.tsx";
import { settingsRoute } from "./settings-route.ts";
import "./safe-area.module.css";
import { HOME_COMPONENTS } from "./home-components.ts";
import { messages } from "./messages.ts";

export default defineFacet((host, self) => {
	appView(self, {
		id: HomeApp,
		title: messages.message("app"),
		icon: AppsIcon,
		component: HomeAppView,
		// The desktop fills the screen and hides Pi's title bar (drawn like the phone's own home screen).
		chrome: "app",
	});
	appView(self, {
		id: SettingsApp,
		title: messages.message("settingsApp"),
		icon: SettingsIcon,
		component: SettingsAppView,
		route: settingsRoute,
		chrome: "app",
	});
	self.contribute(Translations, messages.translations);
	self.contribute(Components, HOME_COMPONENTS);
	host.serve(HomeParts, { compose: (table, { report }) => collectedByKey(table, (part) => part.part, report) });
});
