// The maker of the plugin's names: every name this plugin declares starts with `roam.web-apps`.
// A module of its own that imports nothing of the plugin's, so every file declaring a name imports it without a cycle.

import { plugin } from "@earendil-works/pi-roam/v1";

export const webAppsPlugin = plugin("roam.webapps");
