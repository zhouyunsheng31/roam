// The plugin's server facet: hosts a host-lifetime AppsService (gateways, probes, registry file)
// and serves the authenticated status/config routes used by the plugin's own page.

import { contribute, defineFacet, forbidden, untilAborted, type PiRoamPrincipal } from "@earendil-works/pi-roam/v1";
import { Http, ServerRuntime, type HttpResponse } from "@earendil-works/pi-roam/v1/server";
import { ADD_PATH, REFRESH_PATH, REMOVE_PATH, STATUS_PATH, TOGGLE_PATH } from "./contract.ts";
import { webAppsPlugin } from "./plugin.ts";
import { AppsService } from "./service.ts";

export default defineFacet((host) => {
	let service: AppsService | undefined;

	contribute(host, webAppsPlugin.id("runtime"), (self) => {
		const runtime = self.registry(ServerRuntime);
		self.onLive(async (ctx) => {
			const svc = new AppsService({
				dataDir: runtime.value.dataDir,
				getPiPort: () => runtime.value.listening()?.port,
				log: (message) => {
					try {
						console.error(`[roam.web-apps] ${message}`);
					} catch {
						// ignore logging failures
					}
				},
			});
			service = svc;
			try {
				await svc.start();
				await untilAborted(ctx);
			} catch (error) {
				try {
					console.error(`[roam.web-apps] 服务运行失败：${error instanceof Error ? error.message : String(error)}`);
				} catch {
					// ignore
				}
			} finally {
				if (service === svc) service = undefined;
				await svc.stop().catch(() => {});
			}
		});
	});

	contribute(host, webAppsPlugin.id("routes"), (self) => {
		self.contribute(Http, {
			routes: {
				[`GET ${STATUS_PATH}`]: {
					handler: (_request, ctx) => {
						const denied = denyNonPerson(ctx.principal);
						if (denied !== undefined) return Promise.resolve(denied);
						const svc = service;
						if (svc === undefined) return Promise.resolve(errorJson(503, "服务正在启动"));
						return Promise.resolve({ kind: "json", value: svc.status() });
					},
				},
				[`POST ${REFRESH_PATH}`]: {
					handler: async (_request, ctx) => {
						const denied = denyNonPerson(ctx.principal);
						if (denied !== undefined) return denied;
						const svc = service;
						if (svc === undefined) return errorJson(503, "服务正在启动");
						try {
							const status = await svc.refresh();
							return { kind: "json", value: { ok: true, status } };
						} catch (error) {
							return errorJson(400, error instanceof Error ? error.message : String(error));
						}
					},
				},
				[`POST ${ADD_PATH}`]: {
					handler: async (request, ctx) => {
						const denied = denyNonPerson(ctx.principal);
						if (denied !== undefined) return denied;
						const svc = service;
						if (svc === undefined) return errorJson(503, "服务正在启动");
						try {
							const body = await request.json(65536);
							const status = await svc.addApp(body);
							return { kind: "json", value: { ok: true, status } };
						} catch (error) {
							return errorJson(400, error instanceof Error ? error.message : String(error));
						}
					},
				},
				[`POST ${REMOVE_PATH}`]: {
					handler: async (request, ctx) => {
						const denied = denyNonPerson(ctx.principal);
						if (denied !== undefined) return denied;
						const svc = service;
						if (svc === undefined) return errorJson(503, "服务正在启动");
						try {
							const body = await request.json(16384);
							const id = body !== null && typeof body === "object" && !Array.isArray(body) ? (body as Record<string, unknown>).id : undefined;
							const status = await svc.removeApp(id);
							return { kind: "json", value: { ok: true, status } };
						} catch (error) {
							return errorJson(400, error instanceof Error ? error.message : String(error));
						}
					},
				},
				[`POST ${TOGGLE_PATH}`]: {
					handler: async (request, ctx) => {
						const denied = denyNonPerson(ctx.principal);
						if (denied !== undefined) return denied;
						const svc = service;
						if (svc === undefined) return errorJson(503, "服务正在启动");
						try {
							const body = await request.json(16384);
							const record = body !== null && typeof body === "object" && !Array.isArray(body) ? (body as Record<string, unknown>) : {};
							const status = await svc.setEnabled(record.id, record.enabled);
							return { kind: "json", value: { ok: true, status } };
						} catch (error) {
							return errorJson(400, error instanceof Error ? error.message : String(error));
						}
					},
				},
			},
		});
	});
});

function denyNonPerson(principal: PiRoamPrincipal | undefined): HttpResponse | undefined {
	if (principal?.kind === "person") return undefined;
	throw forbidden("roam.web-apps: 只有已登录的人可以查看或修改本地 Web 应用");
}

function errorJson(status: number, message: string): HttpResponse {
	return { kind: "json", value: { ok: false, error: message }, status };
}
