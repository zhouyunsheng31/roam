#!/usr/bin/env node
// Verifies the module bundles in a browser with only React as an external dependency (no Node built-ins,
// no Pi Roam imports, no external network/assets) and reports its minified+gzipped size.
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { createRequire } from "node:module";
import zlib from "node:zlib";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const ROOT = path.resolve(HERE, "..");
const require = createRequire(import.meta.url);
const NODE_MODULES_CANDIDATES = [
	process.env.PI_ROAM_NODE_MODULES,
	path.join(ROOT, "node_modules"),
].filter(Boolean);
let esbuild;
for (const candidate of NODE_MODULES_CANDIDATES) {
	try {
		esbuild = require(path.join(candidate, "esbuild"));
		break;
	} catch {}
}
if (!esbuild) {
	try { esbuild = require("esbuild"); } catch {}
}
if (!esbuild) {
	console.error("esbuild not found. Run `npm install` in launcher-ui or set PI_ROAM_NODE_MODULES to a Pi Roam node_modules directory.");
	process.exit(1);
}

const outFile = "/tmp/roam-launcher-module-check.mjs";
const result = await esbuild.build({
	entryPoints: [path.join(ROOT, "src", "index.tsx")],
	bundle: true,
	format: "esm",
	platform: "browser",
	target: ["chrome100", "safari15"],
	jsx: "automatic",
	nodePaths: NODE_MODULES_CANDIDATES,
	external: ["react", "react/jsx-runtime", "react-dom"],
	define: { "process.env.NODE_ENV": '"production"' },
	minify: true,
	write: false,
	metafile: true,
	logLevel: "silent",
});
const code = result.outputFiles[0].text;
fs.writeFileSync(outFile, code);
const imports = Object.keys(result.metafile.inputs).concat(
	[...code.matchAll(/(?:from\s+|import\s*\()["']([^"']+)["']/g)].map((m) => m[1]),
);
const bad = imports.filter((name) => name.startsWith("node:") || name.startsWith("@earendil-works") || name.startsWith("fs") || name.startsWith("path"));
const externals = result.metafile.outputs[Object.keys(result.metafile.outputs)[0]].imports.map((item) => item.path);
const size = Buffer.byteLength(code);
const gzip = zlib.gzipSync(code).length;
fs.unlinkSync(outFile);
if (bad.length > 0) {
	console.error("FAIL forbidden imports in module bundle:", bad);
	process.exit(1);
}
const allowed = new Set(["react", "react/jsx-runtime", "react-dom"]);
const badExternal = externals.filter((name) => !allowed.has(name));
if (badExternal.length > 0) {
	console.error("FAIL unexpected external imports:", badExternal);
	process.exit(1);
}
console.log(`PASS module bundles for browser (React external only): ${(size / 1024).toFixed(0)} KiB minified, ${(gzip / 1024).toFixed(0)} KiB gzip; externals=${externals.join(",") || "none"}`);
