// Strongest local proof: the real Pi Roam 1.12.0 server (built-in plugins + roam.environment), a real forked session
// worker, and a real OpenAI-compatible model provider speaking to a loopback-only capture server. No external network
// and no account are used. The capture server records the actual HTTP request body; the test asserts the real system
// prompt (top-level `messages` system content) carries only the neutral environment observation with fresh per-request data.

import assert from "node:assert/strict";
import { createServer, type IncomingMessage } from "node:http";
import { mkdir, mkdtemp, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { afterEach, beforeEach, it } from "node:test";
import { fileURLToPath } from "node:url";
import {
	BACKGROUND_CONTEXT as context,
	type SessionId,
	ThingsList,
	idOf,
	sessionOf,
	until,
	uuidv7,
	withTicks,
} from "@earendil-works/pi-roam/v1";
import { makeWorkspace, Things } from "@earendil-works/pi-roam/v1/server";
import { AgentConversation, AgentKind, SessionWorkspace } from "@earendil-works/pi-roam/v1/sessions";
import { owner as machineOwner, type PagePerson, type TestServer, testServer, within } from "@earendil-works/pi-roam/v1/testing";
import { ROAM_ENVIRONMENT_PREFACE } from "../prompt.ts";

const ROOT = fileURLToPath(new URL("../", import.meta.url));

type Captured = { readonly url: string; readonly body: string };

let t: TestServer;
let client: Awaited<ReturnType<TestServer["client"]>> | undefined;
let captureServer: ReturnType<typeof createServer>;
let capturePort = 0;
let captures: Captured[] = [];
let workDir: string;
let dataDir: string;
let snapshotDir: string;
let runtimeFile: string;
let oldRuntimeEnv: string | undefined;

function readBody(req: IncomingMessage): Promise<string> {
	return new Promise((resolve, reject) => {
		let body = "";
		req.setEncoding("utf8");
		req.on("data", (chunk) => (body += chunk));
		req.on("end", () => resolve(body));
		req.on("error", reject);
	});
}

beforeEach(async () => {
	captures = [];
	captureServer = createServer(async (req, res) => {
		const body = await readBody(req);
		if (req.method === "POST" && req.url?.includes("/chat/completions")) {
			captures.push({ url: req.url, body });
			let model = "capture-1";
			try {
				model = JSON.parse(body).model ?? model;
			} catch {}
			const id = `chatcmpl-${captures.length}`;
			const created = Math.floor(Date.now() / 1000);
			res.writeHead(200, {
				"content-type": "text/event-stream",
				"cache-control": "no-cache",
				connection: "keep-alive",
			});
			const send = (value: unknown) => res.write(`data: ${JSON.stringify(value)}\n\n`);
			send({
				id,
				object: "chat.completion.chunk",
				created,
				model,
				choices: [{ index: 0, delta: { role: "assistant", content: `本地捕获回答 ${captures.length}` }, finish_reason: null }],
			});
			send({
				id,
				object: "chat.completion.chunk",
				created,
				model,
				choices: [{ index: 0, delta: {}, finish_reason: "stop" }],
				usage: { prompt_tokens: 100, completion_tokens: 4, total_tokens: 104 },
			});
			res.write("data: [DONE]\n\n");
			res.end();
			return;
		}
		res.writeHead(404, { "content-type": "text/plain" });
		res.end("not a capture route");
	});
	await new Promise<void>((resolve) => captureServer.listen(0, "127.0.0.1", resolve));
	const address = captureServer.address();
	assert.ok(address !== null && typeof address === "object");
	capturePort = address.port;

	workDir = await mkdtemp(join(tmpdir(), "roam-real-provider-"));
	dataDir = join(workDir, "data");
	snapshotDir = join(workDir, "snapshots");
	await mkdir(dataDir, { recursive: true });
	await mkdir(snapshotDir, { recursive: true });
	runtimeFile = join(snapshotDir, "runtime.json");
	oldRuntimeEnv = process.env.ROAM_RUNTIME_FILE;
	process.env.ROAM_RUNTIME_FILE = runtimeFile;

	await writeFile(
		join(dataDir, "models.json"),
		JSON.stringify({
			providers: {
				capture: {
					baseUrl: `http://127.0.0.1:${capturePort}/v1`,
					api: "openai-completions",
					apiKey: "local-capture-key",
					models: [{ id: "capture-1" }],
				},
			},
		}),
	);
	await writeFile(runtimeFile, JSON.stringify(runtimeSnapshot()));
});

afterEach(async () => {
	try {
		if (client !== undefined) await client.close(context);
	} finally {
		try {
			await t?.close(context);
		} finally {
			await new Promise<void>((resolve) => captureServer?.close(() => resolve()));
			if (oldRuntimeEnv === undefined) delete process.env.ROAM_RUNTIME_FILE;
			else process.env.ROAM_RUNTIME_FILE = oldRuntimeEnv;
			await rm(workDir, { recursive: true, force: true });
		}
	}
});

function runtimeSnapshot(overrides: Record<string, unknown> = {}, now = Date.now()) {
	return {
		schemaVersion: 1,
		observedAt: new Date(now - 1000).toISOString(),
		ttlMs: 60_000,
		platform: {
			os: "android",
			apiLevel: 35,
			release: "15",
			manufacturer: "Google",
			model: "Pixel 8",
			appVersion: "0.1.0",
		},
		phase: "ready",
		proot: { state: "running", distro: "ubuntu", rootfs: "/data/roam/rootfs", pid: 1234 },
		cwd: "/root",
		capabilities: [{ id: "shell", available: true, detail: "PRoot 内 bash" }],
		permissions: {
			granted: ["notifications"],
			denied: ["sms"],
			boundaries: ["命令只在 PRoot rootfs 内执行"],
		},
		...overrides,
	};
}

function systemMessages(body: string): string {
	const parsed = JSON.parse(body) as { messages?: { role?: string; content?: unknown }[] };
	assert.ok(Array.isArray(parsed.messages), "captured request has messages");
	return parsed.messages
		.filter((m) => m.role === "system" || m.role === "developer")
		.map((m) => (typeof m.content === "string" ? m.content : JSON.stringify(m.content)))
		.join("\n");
}

async function ask(clientHost: NonNullable<typeof client>, session: SessionId, text: string, expectedAnswers: number): Promise<void> {
	await clientHost.root(async (ctx) => {
		const things = await ctx.get(ThingsList, { workspace: session, kind: AgentKind.name, from: "" });
		const [row] = (await until(things.list, (list) => list.rows.length > 0, within("agent row", ctx))).rows;
		const agent = await ctx.get(AgentKind.contract, { workspace: session, thing: idOf(AgentKind, row!)! });
		const main = (await until(agent.main, (key) => key !== null, within("main conversation", ctx)))!;
		const feed = await ctx.get(AgentConversation, { session, conversation: main });
		const read = withTicks(feed, "read")!;
		await until(
			read.view,
			(view: any) => (view?.entries?.filter((entry: any) => entry.kind === "pi.assistant").length ?? 0) >= expectedAnswers - 1,
			within("previous answer", ctx),
		);
		await withTicks(feed, "send")!.submit({ parts: [text], whenBusy: "steer", requestId: uuidv7() }, ctx);
		await until(
			read.view,
			(view: any) => (view?.entries?.filter((entry: any) => entry.kind === "pi.assistant").length ?? 0) >= expectedAnswers,
			within("new answer", ctx),
		);
	}, context);
}

it("carries only the neutral environment observation with fresh runtime data in the actual HTTP request system prompt of real Pi Roam", async () => {
	t = await testServer({ dataDir, plugins: [ROOT] }, context);
	const owner: PagePerson = await machineOwner(t, context);
	const pi = await t.host.root(async (ctx) => (await ctx.get(Things, {})).pi({}, ctx), context);
	const [providerRow] = await t.host.root(async (ctx) => {
		const list = await ctx.get(ThingsList, { workspace: pi, kind: "pi.providers.compatible", from: "" });
		return (await until(list.list, (value) => value.rows.length > 0, within("models.json provider", ctx))).rows;
	}, context);
	const provider = providerRow!.thing;
	const session = await t.host.root(async (ctx) => {
		const things = await ctx.get(Things, {});
		const by = { kind: "person", person: owner.person } as const;
		const { workspace } = await makeWorkspace(
			things,
			SessionWorkspace,
			{
				workspace: pi,
				name: "Roam",
				input: { model: { provider, model: "capture-1", thinking: "off" }, location: null },
				by,
			},
			ctx,
		);
		return sessionOf(workspace);
	}, context);
	client = await t.client(owner, context);

	// Include secret-looking unknown keys to prove the whitelist keeps them out of the actual HTTP request.
	await writeFile(
		runtimeFile,
		JSON.stringify(
			runtimeSnapshot({
				sessionId: String(session),
				ownerUrl: "OWNER_URL_MUST_NOT_LEAK",
				auth: "AUTH_TOKEN_MUST_NOT_LEAK",
				logs: "RAW_LOG_MUST_NOT_LEAK",
				wallpaper: { kind: "custom", dataUrl: "data:image/jpeg;base64,WALLPAPER_DATA_MUST_NOT_LEAK", name: "private.jpg" },
			}),
		),
	);
	await ask(client, session, "第一轮：告诉我当前环境。", 1);
	assert.equal(captures.length, 1, "one real HTTP request was made to the local capture provider");
	assert.equal(captures[0]!.url, "/v1/chat/completions");
	const firstSystem = systemMessages(captures[0]!.body);
	assert.equal(firstSystem.includes("<roam_identity>"), false, "no self-added identity/rules section");
	assert.ok(firstSystem.includes(ROAM_ENVIRONMENT_PREFACE), "neutral environment preface is in the actual HTTP system prompt");
	assert.match(firstSystem, /<roam_environment>/);
	assert.match(firstSystem, /"os": "android"/);
	assert.match(firstSystem, /"model": "Pixel 8"/);
	assert.match(firstSystem, /"phase": "ready"/);
	assert.match(firstSystem, /"state": "running"/);
	assert.match(firstSystem, /"cwd": "\/root"/);
	assert.match(firstSystem, /"id": "shell"/);
	assert.match(firstSystem, /"boundaries"/);
	assert.ok(firstSystem.includes(`"id": "${session}"`), "real session id reaches the prompt");
	assert.equal(firstSystem.includes("WALLPAPER_DATA_MUST_NOT_LEAK"), false);
	for (const forbidden of [
		"OWNER_URL_MUST_NOT_LEAK",
		"AUTH_TOKEN_MUST_NOT_LEAK",
		"RAW_LOG_MUST_NOT_LEAK",
		"WALLPAPER_DATA_MUST_NOT_LEAK",
		"private.jpg",
		"local-capture-key",
	]) {
		assert.equal(captures[0]!.body.includes(forbidden), false, `${forbidden} must not be in the HTTP request body`);
	}

	// Second real request after the snapshot file changed: new values appear, old values do not.
	await writeFile(
		runtimeFile,
		JSON.stringify(
			runtimeSnapshot({
				sessionId: String(session),
				platform: { os: "android", apiLevel: 36, release: "16", manufacturer: "Google", model: "Pixel 9", appVersion: "0.2.0" },
				phase: "proot-running",
				proot: { state: "stopped", distro: "alpine", pid: 5678, rootfs: "/data/roam/new-rootfs" },
				cwd: "/root/roam-next",
				capabilities: [{ id: "shell", available: false, detail: "PRoot 暂停" }],
				permissions: { granted: [], denied: ["sms"], boundaries: ["PRoot 暂停期间不能执行命令"] },
			}),
		),
	);
	await ask(client, session, "第二轮：现在呢？", 2);
	assert.equal(captures.length, 2, "a second real HTTP request was made");
	const secondSystem = systemMessages(captures[1]!.body);
	assert.match(secondSystem, /"model": "Pixel 9"/);
	assert.match(secondSystem, /"phase": "proot-running"/);
	assert.match(secondSystem, /"state": "stopped"/);
	assert.match(secondSystem, /"cwd": "\/root\/roam-next"/);
	assert.equal(secondSystem.includes("Pixel 8"), false, "old platform value is not in the next request");
	assert.equal(secondSystem.includes('"cwd": "/root"'), false, "old cwd is replaced");

	// Save sanitized proof for review (no keys, no auth headers, no owner URL).
	const evidenceDir = join(ROOT, "evidence");
	await mkdir(evidenceDir, { recursive: true });
	await writeFile(
		join(evidenceDir, "captured-system-prompt.txt"),
		`# Captured from real Pi Roam 1.12.0 server -> real worker -> OpenAI-compatible request to local capture provider\n` +
			`# Request 2 (latest snapshot values)\n\n${secondSystem}\n`,
	);
	await writeFile(
		join(evidenceDir, "capture-summary.json"),
		JSON.stringify(
			{
				piRoamVersion: "1.12.0",
				transport: "openai-completions to 127.0.0.1 loopback capture server (no external network)",
				requests: captures.length,
				systemPromptChars: secondSystem.length,
				prefacePresent: secondSystem.includes(ROAM_ENVIRONMENT_PREFACE),
				identitySectionAbsent: !secondSystem.includes("<roam_identity>"),
				sections: ["roam_environment"],
				freshValues: ["Pixel 9", "proot-running", "stopped", "/root/roam-next"],
				forbiddenValuesAbsent: [
					"OWNER_URL_MUST_NOT_LEAK",
					"AUTH_TOKEN_MUST_NOT_LEAK",
					"RAW_LOG_MUST_NOT_LEAK",
					"WALLPAPER_DATA_MUST_NOT_LEAK",
					"local-capture-key",
					"Pixel 8",
				],
			},
			null,
			2,
		),
	);
});
