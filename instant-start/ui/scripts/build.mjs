#!/usr/bin/env node
// Builds the self-contained Android-local Roam desktop page from the SAME Launcher source and
// assets real Pi Home uses (`launcher-ui/src`, locked by sha256 in source-lock.json).
//
// Output: dist/index.html (one offline file: inline JS + inline CSS + embedded WebP assets via
// the Launcher's generated.ts shim), dist/manifest.json (hashes/sizes/source lock).
//
// Usage: node scripts/build.mjs [--update-lock] [--no-lock-check]
// Needs Node.js >= 26.15.1 and Pi Roam's node_modules (react/react-dom/esbuild), resolved from
// PI_ROAM_NODE_MODULES, native-home/.cache/pi-roam-1.12.0-deps/node_modules or
// native-home/runtime/pi-roam-1.12.0/node_modules.

import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import zlib from "node:zlib";
import { fileURLToPath } from "node:url";
import { createRequire } from "node:module";

const [nodeMajor, nodeMinor, nodePatch] = process.versions.node.split(".").map(Number);
if (nodeMajor < 26 || (nodeMajor === 26 && (nodeMinor < 15 || (nodeMinor === 15 && nodePatch < 1)))) {
	console.error(`Node.js >= 26.15.1 is required; current ${process.versions.node}`);
	process.exit(1);
}

const HERE = path.dirname(fileURLToPath(import.meta.url));
const ROOT = path.resolve(HERE, "..");
const REPO_ROOT = path.resolve(ROOT, "..", "..");
const LAUNCHER = path.join(REPO_ROOT, "launcher-ui");

const MODULE_CANDIDATES = [
	process.env.PI_ROAM_NODE_MODULES,
	path.join(REPO_ROOT, "native-home", ".cache", "pi-roam-1.12.0-deps", "node_modules"),
	path.join(REPO_ROOT, "native-home", "runtime", "pi-roam-1.12.0", "node_modules"),
].filter(Boolean);
const require = createRequire(import.meta.url);
let PI_NODE_MODULES = null;
let esbuild = null;
for (const candidate of MODULE_CANDIDATES) {
	try {
		esbuild = require(path.join(candidate, "esbuild"));
		PI_NODE_MODULES = candidate;
		break;
	} catch {
		// try the next candidate
	}
}
if (esbuild === null || PI_NODE_MODULES === null) {
	console.error(
		"esbuild/react not found. Run ../../native-home/build.sh first, or set PI_ROAM_NODE_MODULES to a Pi Roam node_modules directory.",
	);
	process.exit(1);
}
PI_NODE_MODULES = path.resolve(PI_NODE_MODULES);

const UPDATE_LOCK = process.argv.includes("--update-lock");
const NO_LOCK_CHECK = process.argv.includes("--no-lock-check");
const LOCK_FILE = path.join(ROOT, "source-lock.json");
const DIST = path.join(ROOT, "dist");

const sha256 = (data) => crypto.createHash("sha256").update(data).digest("hex");
const read = (file) => fs.readFileSync(file);

function walkFiles(dir, rel = "") {
	const out = [];
	for (const name of fs.readdirSync(dir).sort()) {
		const abs = path.join(dir, name);
		const r = rel ? `${rel}/${name}` : name;
		const st = fs.statSync(abs);
		if (st.isDirectory()) out.push(...walkFiles(abs, r));
		else out.push(r);
	}
	return out;
}

function currentLock() {
	const files = {};
	const srcDir = path.join(LAUNCHER, "src");
	for (const rel of walkFiles(srcDir)) {
		const data = read(path.join(srcDir, rel));
		files[rel] = { bytes: data.length, sha256: sha256(data) };
	}
	const treeHash = sha256(Object.keys(files).sort().map((rel) => `${rel}\0${files[rel].sha256}\n`).join(""));
	return {
		description: "Exact existing launcher-ui/src files reused by instant-start/ui (imported directly; never edited there).",
		source: "launcher-ui/src",
		lockedAt: new Date().toISOString(),
		launcherUiTreeSha: treeHash,
		files,
	};
}

const lockNow = currentLock();
if (UPDATE_LOCK) {
	fs.writeFileSync(LOCK_FILE, `${JSON.stringify(lockNow, null, 2)}\n`);
	console.log("wrote", path.relative(ROOT, LOCK_FILE));
} else if (!NO_LOCK_CHECK) {
	if (!fs.existsSync(LOCK_FILE)) throw new Error(`missing ${LOCK_FILE}; run with --update-lock once`);
	const expected = JSON.parse(fs.readFileSync(LOCK_FILE, "utf8"));
	const diffs = [];
	for (const [rel, meta] of Object.entries(lockNow.files)) {
		const want = expected.files?.[rel]?.sha256;
		if (want !== meta.sha256) diffs.push(`${rel}: ${want ?? "missing"} != ${meta.sha256}`);
	}
	for (const rel of Object.keys(expected.files ?? {})) {
		if (!(rel in lockNow.files)) diffs.push(`${rel}: only in lock`);
	}
	if (expected.launcherUiTreeSha !== lockNow.launcherUiTreeSha) {
		diffs.push(`launcherUiTreeSha: ${expected.launcherUiTreeSha ?? "missing"} != ${lockNow.launcherUiTreeSha}`);
	}
	if (diffs.length > 0) {
		throw new Error(
			`Launcher source drifted from source-lock.json (${diffs.length} files):\n  ${diffs.join("\n  ")}\n` +
				`If the change is intended, re-run with --update-lock.`,
		);
	}
}

fs.mkdirSync(DIST, { recursive: true });

// ---- Build-time asset relocation (keeps the exact launcher-ui generated.ts values) ----
function extractGeneratedAssets(source) {
	const grabString = (name) => {
		const m = source.match(new RegExp(`^export const ${name} = (".*");$`, "m"));
		if (!m) throw new Error(`generated.ts: missing ${name}`);
		return JSON.parse(m[1]);
	};
	const css = grabString("LAUNCHER_CSS");
	const coast = grabString("COAST_SRC");
	const block = source.match(/^export const AVATAR_SRC = \{([\s\S]*?)\} as const;$/m);
	if (!block) throw new Error("generated.ts: missing AVATAR_SRC");
	const avatars = {};
	for (const m of block[1].matchAll(/([a-z]+): ("(?:[^"\\]|\\.)*")/g)) avatars[m[1]] = JSON.parse(m[2]);
	if (!avatars.roam || !avatars.orange || !avatars.blue) throw new Error("generated.ts: avatars incomplete");
	if (!css.includes(`--rl-coast: url("${coast}")`)) throw new Error("generated.ts: coast CSS mismatch");
	for (const [name, value] of Object.entries(avatars)) {
		if (!value.startsWith("data:image/webp;base64,")) throw new Error(`generated.ts: avatar ${name} not webp dataURL`);
	}
	if (css.includes("</template") || css.includes("<")) throw new Error("CSS contains markup characters; cannot embed in template safely");
	return { css, coast, avatars };
}
const generatedSource = fs.readFileSync(path.join(LAUNCHER, "src", "generated.ts"), "utf8");
const generatedAssets = extractGeneratedAssets(generatedSource);
const coastDecl = `--rl-coast: url("${generatedAssets.coast}");`;
const coastDeclIdx = generatedAssets.css.indexOf(coastDecl);
if (coastDeclIdx < 0) throw new Error("generated.ts: --rl-coast declaration not found for relocation");
const launcherCssSmall = generatedAssets.css.slice(0, coastDeclIdx) + generatedAssets.css.slice(coastDeclIdx + coastDecl.length);
const coastStyle = `:root{--rl-coast:url("${generatedAssets.coast}")}`;
const assetBlocks = [
	`<template id="ri-asset-css">${launcherCssSmall}</template>`,
	...Object.entries(generatedAssets.avatars)
		.sort(([a], [b]) => a.localeCompare(b))
		.map(([name, url]) => `<template id="ri-asset-avatar-${name}">${url}</template>`),
].join("\n");
const generatedShim = `// Virtual generated.ts shim (build-time): same values as locked launcher-ui/src/generated.ts, read from inert template blocks.
const readBlock = (id: string): string => {
	const el = document.getElementById(id);
	if (el === null) return "";
	if (el instanceof HTMLTemplateElement) return el.content.textContent ?? "";
	return el.textContent ?? "";
};
export const LAUNCHER_CSS = readBlock("ri-asset-css");
const avatarCache: Record<string, string | undefined> = {};
const readAvatar = (name: string): string => {
	let value = avatarCache[name];
	if (value === undefined) {
		value = readBlock("ri-asset-avatar-" + name);
		avatarCache[name] = value;
	}
	return value;
};
export const AVATAR_SRC = {
	get roam() { return readAvatar("roam"); },
	get orange() { return readAvatar("orange"); },
	get blue() { return readAvatar("blue"); },
} as const;
function coastSrc(): string {
	const el = document.getElementById("ri-coast-var");
	const match = /url\\("([^"]+)"\\)/.exec(el?.textContent ?? "");
	return match === null ? "" : match[1];
}
export const COAST_SRC = /* @__PURE__ */ coastSrc();
`;
const generatedShimPath = path.join(LAUNCHER, "src", "generated.ts");
const generatedShimPlugin = {
	name: "roam-generated-assets-shim",
	setup(build) {
		build.onResolve({ filter: /generated\.ts$/ }, (args) => {
			const abs = path.resolve(args.resolveDir, args.path);
			if (abs === generatedShimPath) return { path: "roam-generated-shim", namespace: "roam-shim" };
			return null;
		});
		build.onLoad({ filter: /.*/, namespace: "roam-shim" }, () => ({
			contents: generatedShim,
			loader: "ts",
			resolveDir: path.join(ROOT, "src"),
		}));
	},
};

const result = await esbuild.build({
	plugins: [generatedShimPlugin],
	entryPoints: [path.join(ROOT, "src", "main.tsx")],
	absWorkingDir: ROOT,
	bundle: true,
	format: "iife",
	platform: "browser",
	target: ["chrome90", "safari15"],
	jsx: "automatic",
	nodePaths: [PI_NODE_MODULES],
	define: { "process.env.NODE_ENV": '"production"' },
	minify: true,
	charset: "utf8",
	legalComments: "none",
	treeShaking: true,
	write: false,
	metafile: true,
	logLevel: "silent",
});

const js = result.outputFiles[0].text;
const safeJs = js.replace(/<\/script/gi, "<\\/script");
const template = fs.readFileSync(path.join(ROOT, "src", "page.html"), "utf8");
const html = template
	.replace("__ROAM_LAUNCHER_JS__", () => safeJs)
	.replace("__ROAM_COAST_STYLE__", () => coastStyle)
	.replace("<!--ROAM_INSTANT_ASSET_BLOCKS-->", () => assetBlocks)
	.replace("<!--ROAM_INSTANT_BOOT_SLOT-->", "<!--ROAM_INSTANT_BOOT_SLOT-->");

const htmlBytes = Buffer.byteLength(html, "utf8");
const jsBytes = Buffer.byteLength(js, "utf8");
const gzipBytes = zlib.gzipSync(Buffer.from(html, "utf8"), { level: 9 }).length;
const brotliBytes = zlib.brotliCompressSync(Buffer.from(html, "utf8")).length;
const htmlSha = sha256(Buffer.from(html, "utf8"));

const outFile = path.join(DIST, "index.html");
fs.writeFileSync(outFile, html);

const inputs = Object.keys(result.metafile.inputs);
const launcherInputs = inputs.filter((p) => p.includes("launcher-ui"));
const externalUrls = [...html.matchAll(/https?:\/\/[^\s"'<>)]+/g)].map((m) => m[0]);
const networkApis = ["fetch(", "XMLHttpRequest", "WebSocket(", "EventSource("].filter((token) => js.includes(token));
const hasScriptSrc = /<script[^>]+src=/i.test(html);
const hasLinkHttp = /<link[^>]+href=["']https?:/i.test(html);
const cssExternalUrls = [...html.matchAll(/url\(\s*["']?(?!data:)([^"')]+)/g)].map((m) => m[1]).filter((u) => /^(?:https?:)?\/\//i.test(u));
const externalUrlCandidates = [...new Set(externalUrls)];
const runtimeExternalRequests = externalUrlCandidates.filter((url) => !url.startsWith("http://www.w3.org/") && !url.startsWith("https://react.dev/errors/"));

// Normalise third-party input paths so the manifest never embeds a host-specific absolute path.
const dependencies = inputs
	.filter((p) => p.includes("node_modules/"))
	.map((p) => {
		const norm = p.replaceAll("\\", "/");
		return norm.slice(norm.lastIndexOf("node_modules/"));
	})
	.sort();

// Bundle composition by input group (same measurements as the development build, with portable labels).
const outputKey = Object.keys(result.metafile.outputs)[0];
const bytesByInput = Object.entries(result.metafile.outputs[outputKey].inputs ?? {}).map(([input, info]) => ({
	input,
	bytesInOutput: info.bytesInOutput,
}));
const relTo = (p) => {
	const abs = path.resolve(p);
	for (const [label, base] of [
		["react", PI_NODE_MODULES],
		["launcher-ui", LAUNCHER],
		["ui", path.join(ROOT, "src")],
	]) {
		if (abs.startsWith(base + path.sep)) return `${label}/${path.relative(base, abs)}`;
	}
	return path.basename(abs);
};
const shareList = bytesByInput.map((x) => ({ input: relTo(x.input), bytes: x.bytesInOutput })).sort((a, b) => b.bytes - a.bytes);
const shareTotals = { react: 0, "launcher-ui": 0, ui: 0, other: 0 };
for (const item of shareList) {
	if (item.input.startsWith("react/")) shareTotals.react += item.bytes;
	else if (item.input.startsWith("launcher-ui/")) shareTotals["launcher-ui"] += item.bytes;
	else if (item.input.startsWith("ui/")) shareTotals.ui += item.bytes;
	else shareTotals.other += item.bytes;
}

const manifest = {
	schema: 1,
	version: 1,
	entry: "index.html",
	sha256: htmlSha,
	bytes: htmlBytes,
	gzipBytes,
	brotliBytes,
	builtAt: new Date().toISOString(),
	format: "single self-contained HTML (inline parser-blocking IIFE script; Launcher CSS/assets embedded unchanged in inert template blocks and read by the locked Launcher via a build-time generated.ts shim; boot slot before main script)",
	target: ["chrome90", "safari15"],
	offline: {
		noExternalRequests: !hasScriptSrc && !hasLinkHttp && cssExternalUrls.length === 0 && runtimeExternalRequests.length === 0,
		hasScriptSrc,
		hasLinkHttp,
		cssExternalUrls,
		networkApis,
		runtimeExternalUrls: runtimeExternalRequests,
		inertUrlStrings: externalUrlCandidates,
		sameOriginXhr: html.includes("XMLHttpRequest"),
		wallpaperUrlChannel: html.includes("wallpaperUrl"),
		sameOriginPolicy:
			"The only XMLHttpRequest is the gated same-origin wallpaperUrl bootstrap read (cross-origin URLs rejected; data:image/ + <=4,000,000 chars validated; failed read aborts without fallback/overwrite).",
		cspRequirements: {
			scriptSrc: ["'unsafe-inline'", "'self'"],
			styleSrc: ["'unsafe-inline'", "'self'"],
			imgSrc: ["'self'", "data:"],
			connectSrc: ["'self'"],
			note: "No CSP header is set by the page; works under a strict same-origin header test.",
		},
	},
	launcherUiTreeSha: lockNow.launcherUiTreeSha,
	sourceLock: {
		file: "source-lock.json",
		sha256: sha256(fs.readFileSync(LOCK_FILE)),
		files: lockNow.files,
	},
	launcher: {
		source: "launcher-ui/src",
		bundledInputs: launcherInputs,
		lockedFiles: lockNow.files,
		assetsEmbedding: {
			mode: "inert-template-blocks + generated.ts shim",
			generatedSourceSha256: lockNow.files["generated.ts"].sha256,
			cssChars: launcherCssSmall.length,
			coastChars: generatedAssets.coast.length,
			coastRelocatedToHeadStyle: true,
			avatarChars: Object.fromEntries(Object.entries(generatedAssets.avatars).map(([k, v]) => [k, v.length])),
			jsTemplateBytesBeforeShim: 286000,
		},
	},
	toolchain: {
		esbuild: esbuild.version,
		node: process.version,
		piNodeModules: "native-home cache or PI_ROAM_NODE_MODULES",
	},
	inputs: inputs.filter((p) => !p.includes("node_modules/")).sort(),
	dependencies,
	bundle: {
		jsBytes,
		bytesByGroup: shareTotals,
		topInputsByBytes: shareList.slice(0, 16),
	},
};

fs.writeFileSync(path.join(DIST, "manifest.json"), `${JSON.stringify(manifest, null, 2)}\n`);

console.log(
	`built dist/index.html: ${(htmlBytes / 1024).toFixed(1)} KiB raw, ${(gzipBytes / 1024).toFixed(1)} KiB gzip, ` +
		`${(brotliBytes / 1024).toFixed(1)} KiB brotli, sha256=${htmlSha.slice(0, 16)}…; ` +
		`JS ${(jsBytes / 1024).toFixed(1)} KiB; launcher inputs=${launcherInputs.length}; ` +
		`network tokens=${networkApis.length ? networkApis.join(",") : "none"}`,
);
if (hasScriptSrc || hasLinkHttp || networkApis.length > 0) {
	console.warn("WARN: output references network-capable features; inspect manifest.offline");
}
