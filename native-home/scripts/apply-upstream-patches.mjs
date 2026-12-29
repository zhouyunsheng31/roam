#!/usr/bin/env node
// Apply the Roam-specific changes to the pinned official @earendil-works/pi-roam 1.12.0 dist files.
// The upstream compiled bundles (and their embedded provider credentials/constants) are not redistributed
// in this repository; they are downloaded from npm (SHA-256 pinned by build.sh) and patched here.
// Usage: node scripts/apply-upstream-patches.mjs <unpacked-pi-roam-root>
import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";

const rootArg = process.argv[2];
if (!rootArg) {
  console.error("usage: node scripts/apply-upstream-patches.mjs <pi-roam-root>");
  process.exit(2);
}
const root = path.resolve(rootArg);
const sha256 = (bytes) => crypto.createHash("sha256").update(bytes).digest("hex");
// Both layouts were once shipped as v1. Select a history, never rewrite Chord's catalog.
// Place this in the native-home overlay so desktop and Android run the same migration.
async function __selectHomeHistory(file) {
  const key = Symbol.for("roam.home.v1.color");
  globalThis[key] = false;
  const { existsSync } = await import("node:fs");
  if (!existsSync(file)) return;
  const { DatabaseSync } = await import("node:sqlite");
  const db = new DatabaseSync(file, { readOnly: true });
  try {
    if (!db.prepare("SELECT 1 FROM sqlite_master WHERE type=? AND name=?").get("table", "chord_tables")) return;
    const row = db.prepare("SELECT definition FROM chord_tables WHERE name=?").get("pi.home.state-store:pi.home.state");
    if (!row) return;
    const def = JSON.parse(row.definition);
    const col = def.columns?.state;
    if (def.version === 1 && col?.type === "json" && col.version === 1 &&
        col.fingerprint === "e9d779dc8421f547" && def.fingerprint === "a02d042cb7ca8d77") globalThis[key] = true;
  } finally {
    db.close();
  }
}

const PATCHES = [
  {
    "file": "dist/main.js",
    "inputSha256": "3680079958714c0c25c137c608d682ba5028e6bec0cb918979e4a0f3557890c6",
    "outputSha256": "521141c60bf20b2da47b25f8f9c6f41367a1ff98409b4049e6a1afeb0d9fa7fa",
    "edits": [
      {
        "from": "async function startServer(options,context){",
        "to": `${__selectHomeHistory.toString()}\nasync function startServer(options,context){`
      },
      {
        "from": 'startStep("opening the store");let store=await openPrivateStore(storeFile,context);',
        "to": 'startStep("opening the store");await __selectHomeHistory(storeFile);let store=await openPrivateStore(storeFile,context);'
      },
      {
        "from": "(await tx.get(t.home,{mark:HOME2})===void 0&&tx.put(t.home,{mark:HOME2,app}),null)",
        "to": "{let row=await tx.get(t.home,{mark:HOME2});(row===void 0||row.app===\"roam.desktop.app\")&&tx.put(t.home,{mark:HOME2,app});return null}"
      }
    ]
  },
  {
    "file": "dist/src/things/store.js",
    "inputSha256": "7e79ba342bc1e4a529341148eda88e13644ec3f62489e10c25b3394fb9378dcb",
    "outputSha256": "bba9b956883627a22bc993a03f16ec94293bb087c82d57cad42e64d6b698f332",
    "edits": [
      {
        "from": "if ((await tx.get(t.home, { mark: HOME })) === undefined",
        "to": "const row = await tx.get(t.home, { mark: HOME });\n                // A new Pi takes the offered app; the old Roam desktop app's default is migrated to the offered app.\n                if (row === undefined || row.app === \"roam.desktop.app\""
      }
    ]
  },
  {
    "file": "dist/src/things/app-order.js",
    "inputSha256": "abab1274cfc6ebb7d70895e233e2045b8290a0ca3777a80309337a5f77dd6807",
    "outputSha256": "967718f4bf72f696e5b5c22c6f2fa23a94cf282c6637f207327af67fea751ef5",
    "edits": [
      {
        "from": "const app = byId(installDefault) ?? apps.first;",
        "to": "const app = byId(installDefault) ?? byId(\"pi.home.app\") ?? apps.first;"
      }
    ]
  }
];

for (const patch of PATCHES) {
  const file = path.join(root, patch.file);
  if (!fs.existsSync(file)) {
    console.error(`missing upstream file: ${patch.file}`);
    process.exit(1);
  }
  const original = fs.readFileSync(file);
  const got = sha256(original);
  if (got === patch.outputSha256) {
    console.log(`[patch] ${patch.file}: already patched`);
    continue;
  }
  if (got !== patch.inputSha256) {
    console.error(`[patch] ${patch.file}: unexpected upstream SHA-256 ${got}`);
    process.exit(1);
  }
  let text = original.toString("utf8");
  for (const edit of patch.edits) {
    const count = text.split(edit.from).length - 1;
    if (count !== 1) {
      console.error(`[patch] ${patch.file}: anchor count=${count} (expected 1)`);
      process.exit(1);
    }
    text = text.replace(edit.from, () => edit.to);
  }
  const result = Buffer.from(text, "utf8");
  const outSha = sha256(result);
  if (outSha !== patch.outputSha256) {
    console.error(`[patch] ${patch.file}: result SHA-256 ${outSha} != expected ${patch.outputSha256}`);
    process.exit(1);
  }
  const tmp = `${file}.roam-patch.tmp`;
  fs.writeFileSync(tmp, result);
  fs.renameSync(tmp, file);
  console.log(`[patch] ${patch.file}: patched -> ${outSha}`);
}
