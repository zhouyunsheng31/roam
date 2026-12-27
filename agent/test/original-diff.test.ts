// Compares a real request of an isolated original Pi Roam 1.12.0 instance (no plugins added) with the same real
// instance plus roam.environment. Both run in a real testServer with a real forked session worker and a
// loopback-only OpenAI-compatible capture provider. The enhanced system prompt must equal the original prompt
// with only the objective <roam_environment> section inserted (no identity, rules or instructions).

import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { createServer, type IncomingMessage } from "node:http";
import { mkdir, mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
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
const UUID_RE = /[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}/g;

type Captured = { readonly body: string; readonly json: any; readonly system: string };

let captureServer: ReturnType<typeof createServer>;
let capturePort = 0;
let captures: string[] = [];
let rootDir: string;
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
			captures.push(body);
			let model = "capture-1";
			try {
				model = JSON.parse(body).model ?? model;
			} catch {}
			const id = `chatcmpl-${captures.length}`;
			const created = Math.floor(Date.now() / 1000);
			res.writeHead(200, { "content-type": "text/event-stream", "cache-control": "no-cache", connection: "keep-alive" });
			const send = (value: unknown) => res.write(`data: ${JSON.stringify(value)}\n\n`);
			send({
				id,
				object: "chat.completion.chunk",
				created,
				model,
				choices: [{ index: 0, delta: { role: "assistant", content: "本地捕获回答" }, finish_reason: null }],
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
	rootDir = await mkdtemp(join(tmpdir(), "roam-original-diff-"));
	oldRuntimeEnv = process.env.ROAM_RUNTIME_FILE;
});

afterEach(async () => {
	try {
		await new Promise<void>((resolve) => captureServer?.close(() => resolve()));
	} finally {
		if (oldRuntimeEnv === undefined) delete process.env.ROAM_RUNTIME_FILE;
		else process.env.ROAM_RUNTIME_FILE = oldRuntimeEnv;
		await rm(rootDir, { recursive: true, force: true });
	}
});

function runtimeSnapshot(session: string, now: number) {
	return {
		schemaVersion: 1,
		observedAt: new Date(now - 500).toISOString(),
		ttlMs: 60_000,
		sessionId: session,
		platform: { os: "android", apiLevel: 35, release: "15", manufacturer: "Google", model: "Pixel 8", appVersion: "0.1.0" },
		phase: "ready",
		proot: { state: "running", distro: "ubuntu", rootfs: "/data/roam/rootfs", pid: 1234 },
		cwd: "/root",
		capabilities: [{ id: "shell", available: true, detail: "PRoot 内 bash" }],
		permissions: { granted: ["notifications"], denied: ["sms"], boundaries: ["命令只在 PRoot rootfs 内执行"] },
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

async function askOnce(clientHost: NonNullable<Awaited<ReturnType<TestServer["client"]>>>, session: SessionId, text: string): Promise<void> {
	await clientHost.root(async (ctx) => {
		const things = await ctx.get(ThingsList, { workspace: session, kind: AgentKind.name, from: "" });
		const [row] = (await until(things.list, (list) => list.rows.length > 0, within("agent row", ctx))).rows;
		const agent = await ctx.get(AgentKind.contract, { workspace: session, thing: idOf(AgentKind, row!)! });
		const main = (await until(agent.main, (key) => key !== null, within("main conversation", ctx)))!;
		const feed = await ctx.get(AgentConversation, { session, conversation: main });
		const read = withTicks(feed, "read")!;
		await withTicks(feed, "send")!.submit({ parts: [text], whenBusy: "steer", requestId: uuidv7() }, ctx);
		await until(
			read.view,
			(view: any) => (view?.entries?.filter((entry: any) => entry.kind === "pi.assistant").length ?? 0) >= 1,
			within("assistant answer", ctx),
		);
	}, context);
}

async function runInstance(label: string, plugins: string[]): Promise<Captured> {
	captures = [];
	const workDir = join(rootDir, label);
	const dataDir = join(workDir, "data");
	await mkdir(dataDir, { recursive: true });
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
	const runtimeFile = join(workDir, "runtime.json");
	process.env.ROAM_RUNTIME_FILE = runtimeFile;
	const t: TestServer = await testServer({ dataDir, plugins }, context);
	let client: NonNullable<Awaited<ReturnType<TestServer["client"]>>> | undefined;
	try {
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
				{ workspace: pi, name: "Roam", input: { model: { provider, model: "capture-1", thinking: "off" }, location: null }, by },
				ctx,
			);
			return sessionOf(workspace);
		}, context);
		client = await t.client(owner, context);
		await writeFile(runtimeFile, JSON.stringify(runtimeSnapshot(String(session), Date.now())));
		await askOnce(client, session, "第一轮：告诉我当前环境。");
		assert.equal(captures.length, 1, `${label}: one real HTTP request reached the local capture provider`);
		const body = captures[0]!;
		const json = JSON.parse(body);
		return { body, json, system: systemMessages(body) };
	} finally {
		if (client !== undefined) await client.close(context);
		await t.close(context);
	}
}

function normalize(text: string): string {
	return text
		.replace(UUID_RE, "<uuid>")
		.replace(/\/tmp\/[^\s`"')]+/g, "<tmp-path>")
		.replace(/observedAt": "[^"]+"/g, 'observedAt": "<time>"')
		.replace(/@@ROAM_ENV@@/g, "");
}

function stripEnvironmentSection(system: string): string {
	const match = /\n*<roam_environment>\n([\s\S]*?)\n<\/roam_environment>\n*/.exec(system);
	assert.ok(match, "enhanced prompt carries the roam_environment section");
	return system.replace(match[0], "\n\n").replace(/\n{3,}/g, "\n\n");
}

it("isolated original Pi Roam 1.12.0 request differs only by the objective environment section", async () => {
	const original = await runInstance("original", []);
	const enhanced = await runInstance("enhanced", [ROOT]);

	// Tools and non-system request fields stay exactly those of original Pi Roam: roam.environment adds no tools.
	assert.deepEqual(enhanced.json.tools ?? null, original.json.tools ?? null);
	assert.equal(enhanced.system.includes("<roam_identity>"), false, "no self-added identity section");
	const envMatch = /\n*<roam_environment>\n([\s\S]*?)\n<\/roam_environment>/.exec(enhanced.system);
	assert.ok(envMatch, "enhanced prompt has <roam_environment>");
	const envText = envMatch[1]!;
	assert.equal(envText.startsWith(ROAM_ENVIRONMENT_PREFACE), true);
	const envJson = JSON.parse(envText.slice(envText.indexOf("{"), envText.lastIndexOf("}") + 1));
	assert.deepEqual(Object.keys(envJson).sort(), ["kind", "runtime", "session"]);
	assert.equal("readOnlyData" in envJson, false);
	assert.equal("desktop" in envJson, false);
	assert.equal(envJson.runtime.status, "fresh");
	assert.equal(envJson.runtime.proot.state, "running");
	assert.equal(envJson.runtime.cwd, "/root");
	assert.equal(envJson.session.id.length > 0, true);
	assert.doesNotMatch(envText, /你是|协作规则|不要|禁止|必须|应当|应该|绝不|不得|请(?!求)|指令|只把|为准|确保|记得|expectedVersion|pi__home__state|Updating/);

	// Removing only the inserted section must give the original Pi Roam system prompt (dynamic ids/paths normalized).
	const baseline = normalize(original.system);
	const withoutAdded = normalize(stripEnvironmentSection(enhanced.system));
	if (baseline !== withoutAdded) {
		const tmp = join(rootDir, "cmp");
		await mkdir(tmp, { recursive: true });
		const a = join(tmp, "original.txt");
		const b = join(tmp, "enhanced-minus-env.txt");
		await writeFile(a, baseline);
		await writeFile(b, withoutAdded);
		const diff = spawnSync("diff", ["-u", a, b], { encoding: "utf8" }).stdout;
		assert.fail(`non-environment prompt changed; diff:\n${diff}`);
	}

	// Evidence: the exact normalized diff is only the added environment block.
	const evidenceDir = join(ROOT, "evidence");
	await mkdir(evidenceDir, { recursive: true });
	const evA = join(rootDir, "original.txt");
	const evB = join(rootDir, "roam-environment.txt");
	await writeFile(evA, baseline);
	await writeFile(evB, normalize(enhanced.system));
	const diff = spawnSync(
		"diff",
		["-u", "--label", "original-pi-roam-1.12.0", "--label", "pi-roam-1.12.0+roam.environment", evA, evB],
		{ encoding: "utf8" },
	).stdout;
	assert.match(diff, /^\+<roam_environment>$/m);
	await writeFile(join(evidenceDir, "original-vs-environment.diff"), diff);
	await writeFile(join(evidenceDir, "original-system-prompt.txt"), original.system);
	await writeFile(join(evidenceDir, "original-diff-summary.json"), JSON.stringify({
		piRoamVersion: "1.12.0",
		originalInstance: "isolated testServer with no added plugins (built-in plugins only)",
		enhancedInstance: "same original Pi Roam 1.12.0 + agent (roam.environment)",
		requests: 2,
		toolsUnchanged: true,
		addedSections: ["roam_environment"],
		identitySectionAbsent: true,
		nonEnvironmentPromptEqualAfterNormalization: true,
		diffFile: "evidence/original-vs-environment.diff",
	}, null, 2) + "\n");
});
