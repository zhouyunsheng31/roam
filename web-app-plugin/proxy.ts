// Reverse proxy for one registered local web app: forward-only on the app's dedicated loopback IP,
// preserving root paths, streaming (SSE/chunked), uploads and WebSocket upgrades.
// Cookie isolation is by host (each app has its own 127.0.0.x); this file only fixes host-bound attributes
// (Cookie Domain and absolute upstream URLs) so an ordinary local app works unchanged behind its gateway.

import { request as httpRequest, type IncomingMessage, type ServerResponse } from "node:http";
import { connect as netConnect, type Socket } from "node:net";

export type ProxyTarget = {
	readonly id: string;
	readonly title: string;
	readonly listenHost: string;
	readonly listenPort: number;
	readonly upstreamHost: string;
	readonly upstreamPort: number;
};

const HOP_BY_HOP_REQUEST = new Set([
	"connection",
	"keep-alive",
	"proxy-authenticate",
	"proxy-authorization",
	"proxy-connection",
	"te",
	"trailer",
	"transfer-encoding",
	"upgrade",
	"expect",
]);

const HOP_BY_HOP_RESPONSE = new Set([
	"connection",
	"keep-alive",
	"proxy-authenticate",
	"proxy-authorization",
	"proxy-connection",
	"te",
	"trailer",
	"transfer-encoding",
	"upgrade",
]);

export function appOriginOf(target: Pick<ProxyTarget, "listenHost" | "listenPort">): string {
	return `http://${target.listenHost}:${target.listenPort}`;
}

export function upstreamOriginOf(target: Pick<ProxyTarget, "upstreamHost" | "upstreamPort">): string {
	return `http://${target.upstreamHost}:${target.upstreamPort}`;
}

/** Whether URL `url` points at the app's upstream loopback service (either configured host or a loopback alias on that port). */
function isUpstreamUrl(url: URL, target: ProxyTarget): boolean {
	if (url.protocol !== "http:") return false;
	const port = url.port === "" ? 80 : Number(url.port);
	if (port !== target.upstreamPort) return false;
	const h = url.hostname.toLowerCase();
	const configured = target.upstreamHost.toLowerCase();
	if (h === configured) return true;
	if (configured === "127.0.0.1" && (h === "localhost" || h === "127.0.0.1")) return true;
	if (configured === "localhost" && (h === "localhost" || h === "127.0.0.1")) return true;
	return false;
}

/** Rewrites an absolute Location (or any URL header) from the upstream origin to the app origin; relative values stay as written. */
export function rewriteUpstreamUrl(value: string, target: ProxyTarget): string {
	const trimmed = value.trim();
	const absolute = /^https?:\/\//i.test(trimmed) || trimmed.startsWith("//");
	if (!absolute) return value;
	let url: URL;
	try {
		url = new URL(trimmed.startsWith("//") ? `http:${trimmed}` : trimmed);
	} catch {
		return value;
	}
	if (!isUpstreamUrl(url, target)) return value;
	url.protocol = "http:";
	url.host = `${target.listenHost}:${target.listenPort}`;
	return url.toString();
}

/**
 * Makes an upstream Set-Cookie work at the app's own host while keeping its name/value/path/expiry/SameSite:
 * any `Domain=` attribute is dropped so the cookie becomes host-only on `127.0.0.x`. Top-level opening
 * keeps SameSite=Lax/Strict working; no SameSite=None rewrite is done.
 */
export function rewriteSetCookie(value: string, _target?: ProxyTarget): string {
	const parts = value.split(";");
	const kept: string[] = [];
	for (const part of parts) {
		const trimmed = part.trim();
		if (trimmed === "") continue;
		if (/^domain\s*=/i.test(trimmed)) continue;
		kept.push(trimmed);
	}
	return kept.join("; ");
}

function setHeader(headers: Record<string, string | string[]>, name: string, value: string): void {
	const lower = name.toLowerCase();
	const existing = headers[lower];
	if (existing === undefined) {
		headers[lower] = value;
	} else if (lower === "cookie") {
		headers[lower] = `${Array.isArray(existing) ? existing.join("; ") : existing}; ${value}`;
	} else if (Array.isArray(existing)) {
		existing.push(value);
	} else {
		headers[lower] = `${existing}, ${value}`;
	}
}

/** Headers for the upstream request (Host/Origin/Referer rewritten so the upstream sees its own loopback origin). */
export function upstreamRequestHeaders(req: IncomingMessage, target: ProxyTarget): Record<string, string | string[]> {
	const appOrigin = appOriginOf(target);
	const upOrigin = upstreamOriginOf(target);
	const headers: Record<string, string | string[]> = {};
	const raw = req.rawHeaders;
	for (let i = 0; i + 1 < raw.length; i += 2) {
		const name = raw[i]!;
		const value = raw[i + 1]!;
		const lower = name.toLowerCase();
		if (HOP_BY_HOP_REQUEST.has(lower)) continue;
		if (lower === "host") {
			setHeader(headers, "host", `${target.upstreamHost}:${target.upstreamPort}`);
			continue;
		}
		if (lower === "origin") {
			const clean = value.trim();
			if (clean === appOrigin) setHeader(headers, "origin", upOrigin);
			else setHeader(headers, "origin", value);
			continue;
		}
		if (lower === "referer") {
			const clean = value.trim();
			if (clean === appOrigin || clean.startsWith(`${appOrigin}/`)) {
				setHeader(headers, "referer", `${upOrigin}${clean.slice(appOrigin.length) || "/"}`);
			} else {
				setHeader(headers, "referer", value);
			}
			continue;
		}
		setHeader(headers, lower, value);
	}
	if (headers["host"] === undefined) headers["host"] = `${target.upstreamHost}:${target.upstreamPort}`;
	return headers;
}

function collectResponseHeaders(upstreamRes: IncomingMessage, target: ProxyTarget): { status: number; statusMessage: string | undefined; headers: Record<string, string | string[]> } {
	const out: Record<string, string | string[]> = {};
	const raw = upstreamRes.rawHeaders;
	for (let i = 0; i + 1 < raw.length; i += 2) {
		const name = raw[i]!;
		const value = raw[i + 1]!;
		const lower = name.toLowerCase();
		if (HOP_BY_HOP_RESPONSE.has(lower)) continue;
		switch (lower) {
			case "set-cookie": {
				const rewritten = rewriteSetCookie(value, target);
				if (rewritten === "") continue;
				const prev = out[lower];
				if (prev === undefined) out[lower] = [rewritten];
				else if (Array.isArray(prev)) prev.push(rewritten);
				else out[lower] = [prev, rewritten];
				continue;
			}
			case "location":
			case "content-location": {
				const rewritten = rewriteUpstreamUrl(value, target);
				setHeader(out, name, rewritten);
				continue;
			}
			case "access-control-allow-origin": {
				const up = upstreamOriginOf(target);
				setHeader(out, name, value.trim() === up ? appOriginOf(target) : value);
				continue;
			}
			default:
				setHeader(out, name, value);
		}
	}
	return { status: upstreamRes.statusCode ?? 502, statusMessage: upstreamRes.statusMessage, headers: out };
}

export type ProxyHooks = {
	/** Called when the upstream connection fails before response headers were sent. */
	readonly onUpstreamError?: (error: Error) => void;
};

/** Forwards an HTTP request to the app's upstream, streaming both ways. */
export function proxyHttp(target: ProxyTarget, req: IncomingMessage, res: ServerResponse, hooks: ProxyHooks = {}): void {
	let responded = false;
	let upstreamRes: IncomingMessage | undefined;
	const upstreamReq = httpRequest({
		host: target.upstreamHost,
		port: target.upstreamPort,
		method: req.method,
		path: req.url,
		headers: upstreamRequestHeaders(req, target),
	});
	upstreamReq.on("response", (incoming) => {
		upstreamRes = incoming;
		responded = true;
		const { status, statusMessage, headers } = collectResponseHeaders(incoming, target);
		res.writeHead(status, statusMessage, headers);
		res.flushHeaders();
		try {
			res.socket?.setNoDelay(true);
		} catch {
			// no socket (tests)
		}
		incoming.on("error", () => {
			res.destroy();
		});
		res.on("close", () => {
			if (!incoming.complete) upstreamReq.destroy();
		});
		incoming.pipe(res);
	});
	upstreamReq.on("error", (error) => {
		if (responded) {
			res.destroy();
			return;
		}
		try {
			req.unpipe(upstreamReq);
			req.resume();
		} catch {
			// ignore
		}
		hooks.onUpstreamError?.(error instanceof Error ? error : new Error(String(error)));
	});
	req.on("error", () => upstreamReq.destroy());
	req.on("aborted", () => upstreamReq.destroy());
	res.on("close", () => {
		if (!responded || !upstreamRes?.complete) upstreamReq.destroy();
	});
	req.pipe(upstreamReq);
}

/** Raw handshake headers for a WebSocket upgrade: keep Connection/Upgrade/Sec-WebSocket-*; rewrite Host/Origin/Referer. */
export function upgradeRequestText(req: IncomingMessage, target: ProxyTarget): string {
	const appOrigin = appOriginOf(target);
	const upOrigin = upstreamOriginOf(target);
	const lines: string[] = [`${req.method ?? "GET"} ${req.url ?? "/"} HTTP/1.1`];
	const raw = req.rawHeaders;
	for (let i = 0; i + 1 < raw.length; i += 2) {
		const name = raw[i]!;
		const value = raw[i + 1]!;
		const lower = name.toLowerCase();
		if (lower === "proxy-connection" || lower === "proxy-authorization" || lower === "proxy-authenticate") continue;
		if (lower === "host") {
			lines.push(`Host: ${target.upstreamHost}:${target.upstreamPort}`);
			continue;
		}
		if (lower === "origin") {
			lines.push(`Origin: ${value.trim() === appOrigin ? upOrigin : value}`);
			continue;
		}
		if (lower === "referer") {
			const clean = value.trim();
			const rewritten = clean === appOrigin || clean.startsWith(`${appOrigin}/`) ? `${upOrigin}${clean.slice(appOrigin.length) || "/"}` : value;
			lines.push(`Referer: ${rewritten}`);
			continue;
		}
		lines.push(`${name}: ${value}`);
	}
	return `${lines.join("\r\n")}\r\n\r\n`;
}

/** Forwards a WebSocket upgrade to the upstream over a raw socket, piping bytes both ways. */
export function proxyUpgrade(target: ProxyTarget, req: IncomingMessage, clientSocket: Socket, head: Buffer): void {
	const upstream = netConnect({ host: target.upstreamHost, port: target.upstreamPort });
	let connected = false;
	const destroy = () => {
		clientSocket.destroy();
		upstream.destroy();
	};
	upstream.setNoDelay(true);
	upstream.on("connect", () => {
		connected = true;
		upstream.write(upgradeRequestText(req, target));
		if (head.length > 0) upstream.write(head);
		upstream.pipe(clientSocket);
		clientSocket.pipe(upstream);
	});
	upstream.on("error", () => {
		if (!connected) {
			try {
				clientSocket.write("HTTP/1.1 502 Bad Gateway\r\nConnection: close\r\nContent-Length: 0\r\n\r\n");
			} catch {
				// ignore
			}
		}
		destroy();
	});
	clientSocket.on("error", destroy);
	clientSocket.on("close", destroy);
	upstream.on("close", () => clientSocket.destroy());
}
