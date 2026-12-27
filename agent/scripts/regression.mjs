// One-command regression for the roam.environment Pi Roam plugin.
// Usage: node scripts/regression.mjs [--check-only | --tests-only]
// Environment:
//   NODE26: Node.js >= 26.15.1 binary (default: current node)
//   PI_ROAM_ROOT: unpacked @earendil-works/pi-roam 1.12.0 root (default: agent/node_modules or ../native-home/runtime/pi-roam-1.12.0)

import { spawnSync } from "node:child_process";
import { existsSync, lstatSync, mkdirSync, readFileSync, readlinkSync, symlinkSync, unlinkSync } from "node:fs";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const root = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const checkOnly = process.argv.includes("--check-only");
const testsOnly = process.argv.includes("--tests-only");

function node26() {
	const candidates = [process.env.NODE26, process.execPath].filter(Boolean);
	for (const candidate of candidates) {
		const run = spawnSync(candidate, ["-p", "process.versions.node"], { encoding: "utf8" });
		if (run.status !== 0) continue;
		const [major, minor, patch] = run.stdout.trim().split(".").map(Number);
		if (major > 26 || (major === 26 && (minor > 15 || (minor === 15 && patch >= 1)))) return candidate;
	}
	throw new Error("Node.js >= 26.15.1 is required (set NODE26)");
}

const node = node26();
const piRoamCandidates = [
	process.env.PI_ROAM_ROOT,
	join(root, "node_modules", "@earendil-works", "pi-roam"),
	join(root, "..", "native-home", "runtime", "pi-roam-1.12.0"),
].filter(Boolean);
const piRoam = piRoamCandidates.find((candidate) => existsSync(join(candidate, "package.json")) && existsSync(join(candidate, "dist", "pi-roam.js")));
if (!piRoam) throw new Error("Pi Roam 1.12.0 not found; build native-home or install devDependencies / set PI_ROAM_ROOT");
const piRoamVersion = JSON.parse(readFileSync(join(piRoam, "package.json"), "utf8")).version;
if (piRoamVersion !== "1.12.0") throw new Error(`Pi Roam 1.12.0 required, found ${piRoamVersion} at ${piRoam}`);

// Keep the local symlink inside this repository only.
const linkDir = join(root, "node_modules", "@earendil-works");
const linkPath = join(linkDir, "pi-roam");
mkdirSync(linkDir, { recursive: true });
try {
	if (lstatSync(linkPath).isSymbolicLink() && readlinkSync(linkPath) !== piRoam) unlinkSync(linkPath);
} catch {}
if (!existsSync(linkPath)) symlinkSync(piRoam, linkPath, "dir");

function run(args, options = {}) {
	const result = spawnSync(node, args, { cwd: root, stdio: "inherit", ...options });
	if (result.status !== 0) process.exit(result.status ?? 1);
}

const piRoamCli = join(piRoam, "dist", "pi-roam.js");
if (!existsSync(piRoamCli)) throw new Error(`pi-roam CLI not found at ${piRoamCli}`);

if (!testsOnly) {
	console.log(`\n[1] pi-roam plugin check (${piRoam})`);
	run([piRoamCli, "plugin", "check", "."]);
}

if (!checkOnly) {
	console.log("\n[2] unit + real Pi Roam harness + real HTTP capture + original-instance diff tests");
	const tests = ["test/snapshot.test.ts", "test/harness.test.ts", "test/real-provider.test.ts", "test/original-diff.test.ts"];
	run(["--disable-warning=ExperimentalWarning", "--test", "--test-concurrency=1", "--test-timeout=180000", ...tests]);
	for (const summaryName of ["capture-summary.json", "original-diff-summary.json"]) {
		const summaryPath = join(root, "evidence", summaryName);
		if (existsSync(summaryPath)) {
			console.log(`\n[3] ${summaryName}`);
			console.log(readFileSync(summaryPath, "utf8"));
		}
	}
}
