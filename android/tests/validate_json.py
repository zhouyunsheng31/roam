import json, re, sys
work = sys.argv[1]
errors = []
def err(m): errors.append(m)

TOP_RUNTIME = {"schemaVersion","observedAt","ttlMs","platform","phase","proot","cwd","capabilities","permissions"}
r = json.load(open(f"{work}/runtime.json"))
if set(r.keys()) != TOP_RUNTIME: err(f"runtime keys {sorted(r.keys())}")
if r.get("schemaVersion") != 1: err("schemaVersion")
if r.get("ttlMs") != 15000: err("ttlMs")
if not re.match(r"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z$", r.get("observedAt","")): err("observedAt format")
if r.get("phase") not in {"booting","proot-starting","ready","degraded","stopping","error"}: err("phase")
p = r.get("platform", {})
if p.get("os") != "android" or not isinstance(p.get("apiLevel"), int): err("platform")
if set(p.keys()) - {"os","apiLevel","release","manufacturer","model","appVersion"}: err("platform keys")
pr = r.get("proot", {})
if pr.get("state") not in {"starting","running","stopped","error","stopping"}: err("proot.state")
if set(pr.keys()) - {"state","distro","rootfs","pid"}: err("proot keys")
if r.get("cwd") != "/root": err("cwd")
caps = r.get("capabilities")
if not isinstance(caps, list) or len(caps) > 32: err("capabilities")
for c in caps:
    if set(c.keys()) - {"id","available","detail"} or not isinstance(c.get("available"), bool): err("capability fields")
perm = r.get("permissions", {})
if set(perm.keys()) != {"granted","denied","boundaries"}: err("permissions keys")
for k, mx in (("granted",80),("denied",80),("boundaries",200)):
    v = perm.get(k)
    if not isinstance(v, list) or any(not isinstance(x,str) or len(x) > mx for x in v): err(f"permissions.{k}")
raw = open(f"{work}/runtime.json").read()
for bad in ("ownerUrl", "sign-in/owner", "logTail", "token", "http://", "https://", "PRIVATE KEY"):
    if bad in raw: err(f"forbidden runtime content: {bad}")
rd = json.load(open(f"{work}/runtime-degraded.json"))
if rd.get("phase") != "degraded" or rd.get("proot",{}).get("state") != "stopped": err("degraded")
if "SHOULD_NOT_APPEAR" in open(f"{work}/runtime-degraded.json").read(): err("detail leaked")

b = json.load(open(f"{work}/bridge.json"))
if "ownerUrl" in b or "logTail" in b or "token" in b: err("bridge secret fields")
if b.get("ownerLinkCaptured") is not True: err("bridge ownerLinkCaptured")
if b.get("httpReachable") is not True or b.get("httpStatus") != 200: err("bridge http")
st = b.get("startup")
if not isinstance(st, dict): err("bridge startup object")
else:
    allowed_st = {"kind","appUpdated","payloadUpdated","extracted","interactive","totalMs","preflightMs","extractMs","cleanupMs","envSyncMs","spawnMs","httpMs","webMs","interactiveMs","piExtractMs","piBackupMs","piApplyMs","instantMs","piHomeMs","handoffMs","codingInputMs","codingSendMs"}
    if set(st.keys()) != allowed_st: err(f"bridge startup keys {sorted(st.keys())}")
    if st.get("kind") not in {"unknown","first_install","update","cold_reuse","hot_resume"}: err("bridge startup kind")
    for k in allowed_st - {"kind","appUpdated","payloadUpdated","extracted","interactive"}:
        if not isinstance(st.get(k), int) or st.get(k) < -1: err(f"bridge startup {k}")
    for k in ("appUpdated","payloadUpdated","extracted","interactive"):
        if not isinstance(st.get(k), bool): err(f"bridge startup {k} type")
if "lastStartup" not in b:
    err("bridge lastStartup key missing")
else:
    ls = b.get("lastStartup")
    if ls is not None:
        if not isinstance(ls, dict) or set(ls.keys()) != allowed_st: err(f"bridge lastStartup keys {sorted(ls.keys())}")
        elif ls.get("kind") not in {"first_install","update","cold_reuse"}: err("bridge lastStartup kind")
        elif ls.get("interactive") is not True: err("bridge lastStartup not interactive")
rawb = open(f"{work}/bridge.json").read()
for bad in ("sign-in/owner", "http://", "https://", "token", "PRIVATE KEY"):
    if bad in rawb: err(f"forbidden bridge content: {bad}")

import os
backup_sample = f"{work}/backup-manifest-sample.json"
if os.path.exists(backup_sample):
    bm = json.load(open(backup_sample))
    if bm.get("schemaVersion") != 1: err("backup schemaVersion")
    if bm.get("complete") is not True: err("backup complete")
    if bm.get("autoRestore") is not False: err("backup autoRestore must be false")
    if bm.get("restorePolicy") != "manual-only": err("backup restorePolicy")
    if bm.get("sourceGuestPath") != "/opt/pi-roam/plugins": err("backup source path")
    if not str(bm.get("backupGuestPath", "")).startswith("/root/roam-backups/pi-roam-plugins/"):
        err("backup guest path")
    files = bm.get("files")
    if not isinstance(files, list) or not files: err("backup files list")
    else:
        for f in files:
            if not isinstance(f.get("path"), str) or f["path"].startswith("/") or ".." in f["path"].split("/"):
                err(f"backup unsafe file path {f.get('path')}")
            if not re.match(r"^[0-9a-f]{64}$", f.get("sha256", "")): err("backup file sha256")
            if not isinstance(f.get("bytes"), int) or f["bytes"] < 0: err("backup file bytes")
    skipped = bm.get("skippedSymlinks")
    if not isinstance(skipped, list) or not any(x.get("path") == "home/escape.ts" for x in skipped):
        err("backup skipped out-of-bound symlink recorded")
    print("BACKUP JSON CONTRACT: PASS")

ls_path = f"{work}/last-startup.json"
if os.path.exists(ls_path):
    lsj = json.load(open(ls_path))
    required = {"schema","completedAt","appVersion","clock","kind","appUpdated","payloadUpdated","extracted","interactive","totalMs","preflightMs","extractMs","cleanupMs","envSyncMs","spawnMs","httpMs","webMs","interactiveMs","piExtractMs","piBackupMs","piApplyMs","instantMs","piHomeMs","handoffMs","codingInputMs","codingSendMs"}
    if set(lsj.keys()) != required: err(f"last-startup keys {sorted(lsj.keys())}")
    if lsj.get("schema") != 1 or lsj.get("clock") != "monotonic": err("last-startup schema/clock")
    if lsj.get("kind") not in {"first_install","update","cold_reuse"} or lsj.get("interactive") is not True:
        err("last-startup kind/interactive")
    for k in required - {"schema","completedAt","appVersion","clock","kind","appUpdated","payloadUpdated","extracted","interactive"}:
        if not isinstance(lsj.get(k), int) or lsj.get(k) < -1: err(f"last-startup {k}")
    rawls = open(ls_path).read()
    for bad in ("sign-in/owner", "http://", "https://", "token", "PRIVATE KEY", "/root", "/data"):
        if bad in rawls: err(f"forbidden last-startup content: {bad}")

if errors:
    print("JSON CONTRACT: FAIL")
    for e in errors: print(" -", e)
    sys.exit(1)
print("JSON CONTRACT: PASS (runtime + degraded + bridge)")
