#!/usr/bin/env python3
"""Apply Roam 0.2.3 boot optimizations (boot-023 fast23) to a payload staging root.

Runs AFTER boot-perf/apply_prewarm.py, hot-apply/apply_hot_apply.py and boot-022/apply_opt.py.
It only writes inside the staging root:
  opt/pi-roam/dist/main.js                     (idempotent hooks: fast23 loaders, worker prewarm env hook, pre-themeColor pi.home.state catalog repair)
  opt/pi-roam-cache/fast23/state.mjs           (verified metadata/hash state module)
  opt/pi-roam-cache/fast23/base_loader23.mjs   (fast base loader; fallback original buildBase)
  opt/pi-roam-cache/fast23/manifest.json       (compact base manifest + pack offsets)
  opt/pi-roam-cache/fast23/base.pack           (all 443 base outputs in one file)
  opt/pi-roam-cache/facet-cache-23.mjs         (fast FacetCache, same key/format)
  opt/pi-roam-cache/facets/**                  (new worker facet entries only; existing 80 stay byte-identical)

It never modifies node_modules, /opt/pi-roam sources, Android, APK or release artifacts.
"""
import argparse, hashlib, json, os, re, shutil, signal, socket, subprocess, sys, tempfile, time

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.dirname(HERE)
DEFAULT_PROOT = os.environ.get('ROAM_PROOT_X86') or os.path.join(os.environ.get('ROAM_DL', os.path.join(REPO, 'android/.cache/dl')), 'proot-x86_64-static')
DEFAULT_NODE = os.environ.get('NODE26') or os.environ.get('ROAM_NODE26') or shutil.which('node') or 'node'
DEFAULT_HOST_NM = os.environ.get('ROAM_HOST_NODE_MODULES') or os.path.join(REPO, 'native-home/runtime/pi-roam-1.12.0/node_modules')
MARK = '/* pi-roam-fast23-v1 */'
MARK_BASE = '/* pi-roam-base-cache-v1 */'
MARK_FACET = '/* pi-roam-facet-cache-opt-v1 */'

def die(msg):
    print('ERROR: ' + msg, file=sys.stderr)
    sys.exit(1)

def sha256_bytes(b):
    return hashlib.sha256(b).hexdigest()

def sha256_file(path):
    h = hashlib.sha256()
    with open(path, 'rb') as f:
        for b in iter(lambda: f.read(1 << 20), b''):
            h.update(b)
    return h.hexdigest()

def atomic_write(path, data, mode=0o644):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    tmp = path + '.fast23.tmp'
    if os.path.exists(tmp):
        os.remove(tmp)
    with open(tmp, 'wb') as f:
        f.write(data)
    os.chmod(tmp, mode)
    os.replace(tmp, path)

def check_node(node, path):
    r = subprocess.run([node, '--check', path], capture_output=True, text=True)
    if r.returncode != 0:
        die(f'{path} failed node --check: {r.stderr[-500:]}')

def patch_webview(s):
    # The sign-in page comes from a server plugin, not from the web bundle.
    # Adapt the final HTML before Chord computes the content length. Leave the
    # original auth flow and nonce intact. Only the Web surface serves adapted files.
    if '/* roam-legacy-webview-v1 */' in s:
        return s
    def read(name):
        with open(os.path.join(HERE, 'webview', name), encoding='utf-8') as f:
            return f.read()
    prelude = read('legacy.mjs').replace('__SHIM__', json.dumps(read('shim.js')))
    prelude = prelude.replace('__FALLBACK__', json.dumps(read('fallback.css')))
    routes = 'serve2=async request2=>building.file(request2.path,request2.provenance?.kind==="local"?null:request2.headers.get("accept-encoding"))'
    respond = 'return answerOf2(response2,incoming,'
    if s.count(routes) != 1 or s.count(respond) != 1:
        die('unexpected Pi Roam web route or HTTP response hook')
    s = s.replace(routes, 'serve2=async request2=>legacyChrome(request2)?legacyFile(request2,building):' + routes.split('=>', 1)[1])
    s = s.replace(respond, 'if(response2.kind==="html")response2={...response2,body:legacyHtml(request2,response2.body)};' + respond)
    return prelude + s

def patch_home_state(s):
    """Normalize stores written before themeColor was added to HomeState.

    Those stores recorded the pi.home.state table at version 1 with the old
    schema fingerprint (column 413424621c199e39, table 3b5274e540b92f3a).
    The current schema only adds an optional themeColor field, so old rows stay
    valid; only Chord's recorded metadata needs to match the new definition.
    Rewriting the exact known old fingerprint keeps every other mismatch refused.
    """
    if '__repairHomeStateCatalog' in s:
        return s
    fn = (
        'async function __repairHomeStateCatalog(file){try{'
        'const {DatabaseSync}=await import("node:sqlite");const db=new DatabaseSync(file);'
        'try{const exists=db.prepare("SELECT name FROM sqlite_master WHERE type=? AND name=?").get("table","chord_tables");'
        'if(!exists)return;'
        'const row=db.prepare("SELECT definition FROM chord_tables WHERE name=?").get("pi.home.state-store:pi.home.state");'
        'if(!row)return;const def=JSON.parse(row.definition);const col=def&&def.columns&&def.columns.state;'
        'if(def.version===1&&col&&col.type==="json"&&col.version===1&&'
        'col.fingerprint==="413424621c199e39"&&def.fingerprint==="3b5274e540b92f3a"){'
        'col.fingerprint="e9d779dc8421f547";def.fingerprint="a02d042cb7ca8d77";'
        'db.prepare("UPDATE chord_tables SET definition=? WHERE name=?").run(JSON.stringify(def),"pi.home.state-store:pi.home.state");'
        'console.error("[home-repair] normalized old pi.home.state table definition")}'
        '}finally{db.close()}}catch(error){console.error("[home-repair] skipped: "+String(error&&error.message||error))}}'
    )
    a = 'async function startServer(options,context){'
    if s.count(a) != 1:
        die(f'startServer anchor count={s.count(a)} (expected 1)')
    s = s.replace(a, fn + a, 1)
    b = 'startStep("opening the store");let store=await openPrivateStore(storeFile,context);'
    if s.count(b) != 1:
        die(f'open store anchor count={s.count(b)} (expected 1)')
    s = s.replace(b, 'startStep("opening the store");await __repairHomeStateCatalog(storeFile);let store=await openPrivateStore(storeFile,context);', 1)
    return s

def patch_main(pi_root, node):
    main_path = os.path.join(pi_root, 'dist/main.js')
    s = open(main_path, encoding='utf-8').read()
    actions = []
    # The home state carries a locally resized wallpaper data URL (up to ~4M chars in the
    # shipped schema). Chord's default 1 MiB link frame cap closed the socket and silently
    # dropped the save, so the wallpaper reverted after leaving Home. Restore headroom
    # for this loopback-only link.
    old_payload = 'var DEFAULT_LINK_PAYLOAD=1024*1024'
    new_payload = 'var DEFAULT_LINK_PAYLOAD=8*1024*1024'
    if old_payload in s:
        s = s.replace(old_payload, new_payload, 1)
        actions.append('link-payload-8m')
    elif new_payload not in s:
        die('DEFAULT_LINK_PAYLOAD anchor missing in main.js')
    if MARK not in s:
        if MARK_BASE not in s or MARK_FACET not in s or 'pi-roam-facet-cache-v1' not in s:
            die('boot-022/hot-apply/prewarm markers missing in main.js; run the earlier staging steps first')
        # 1) base: try fast23 loader first, then the original boot-022 loader, then buildBase.
        anchor = 'fresh2=async()=>{try{let __bm=await import(REAL_ROOT+"-cache/base/loader.mjs")'
        if s.count(anchor) != 1:
            die(f'base fast loader anchor count={s.count(anchor)} (expected 1)')
        prefix = ('fresh2=async()=>{try{let __f23=await import(REAL_ROOT+"-cache/fast23/base_loader23.mjs"),'
                  '__fc23=await __f23.loadBase({entry:entry2,platform:this.#platform,prefix:this.#prefix,resolution:resolved2});'
                  'if(__fc23!==void 0)return __fc23}catch(__e23){if(process.env.PI_ROAM_BASE_CACHE_DEBUG==="1")'
                  'console.error("pi-roam: fast23 base off: "+String(__e23&&__e23.message||__e23))}'
                  'try{let __bm=await import(REAL_ROOT+"-cache/base/loader.mjs")')
        s = s.replace(anchor, prefix, 1)
        actions.append('base-fast23')
        # 2) facet cache: fast23 -> boot-022 opt -> original Chord.
        anchor_f = 'let __fc;try{__fc=await import(REAL_ROOT+"-cache/facet-cache-opt.mjs")'
        if s.count(anchor_f) != 1:
            die(f'facet fast loader anchor count={s.count(anchor_f)} (expected 1)')
        s = s.replace(anchor_f,
            'let __f23c;try{__f23c=await import(REAL_ROOT+"-cache/facet-cache-23.mjs")}catch(__e23){'
            'if(process.env.PI_ROAM_BASE_CACHE_DEBUG==="1")console.error("pi-roam: fast23 facet cache off: "+'
            'String(__e23&&__e23.message||__e23))}' + anchor_f, 1)
        anchor_fc = 'const {FacetCache}=__fc??await import("@earendil-works/chord/plugins");'
        if s.count(anchor_fc) != 1:
            die(f'FacetCache constructor anchor count={s.count(anchor_fc)} (expected 1)')
        s = s.replace(anchor_fc, 'const {FacetCache}=__f23c??__fc??await import("@earendil-works/chord/plugins");', 1)
        actions.append('facet-fast23')
        # 3) build-time worker prewarm hook (env-gated; no effect in normal runs).
        anchor_w = '(await plugins.scripts("server",context),startStep("loading the plugins"),plugins.load(host3,{kind:"server",core,modules:SERVER_MODULES},context))'
        if s.count(anchor_w) != 1:
            die(f'worker prewarm anchor count={s.count(anchor_w)} (expected 1)')
        s = s.replace(anchor_w,
            '(async()=>{await plugins.scripts("server",context),startStep("loading the plugins");'
            'let __l23=await plugins.load(host3,{kind:"server",core,modules:SERVER_MODULES},context);'
            'if(process.env.PI_ROAM_PREWARM_WORKER23==="1")await plugins.scripts("worker",context);return __l23})()', 1)
        actions.append('worker-prewarm-hook')
        s = s.replace(MARK_BASE, MARK_BASE + MARK, 1)
    else:
        # still verify the fast anchors exist
        for needle in ('fast23/base_loader23.mjs', 'facet-cache-23.mjs', 'PI_ROAM_PREWARM_WORKER23'):
            if needle not in s:
                die(f'fast23 marker present but hook missing: {needle}')
    s = patch_home_state(s)
    s = patch_webview(s)
    tmp = main_path + '.fast23-check.mjs'
    if os.path.exists(tmp):
        os.remove(tmp)
    with open(tmp, 'w', encoding='utf-8') as f:
        f.write(s)
    try:
        check_node(node, tmp)
    except SystemExit:
        os.remove(tmp)
        raise
    os.replace(tmp, main_path)
    return actions

def build_base_pack(staging_root, cache_root):
    base_dir = os.path.join(cache_root, 'base')
    orig_manifest_path = os.path.join(base_dir, 'manifest.json')
    if not os.path.isfile(orig_manifest_path):
        die(f'missing boot-022 base cache: {orig_manifest_path}')
    orig = json.load(open(orig_manifest_path, encoding='utf-8'))
    if orig.get('schema') != 1 or not isinstance(orig.get('outputs'), list):
        die('boot-022 base manifest schema unexpected')
    fast_dir = os.path.join(cache_root, 'fast23')
    os.makedirs(fast_dir, exist_ok=True)
    pack_path = os.path.join(fast_dir, 'base.pack')
    tmp_pack = pack_path + '.tmp'
    outputs = []
    offset = 0
    h = hashlib.sha256()
    with open(tmp_pack, 'wb') as out:
        for item in orig['outputs']:
            if len(item) != 5:
                die(f'base manifest output shape unexpected: {item!r:.120}')
            path, mime, rel, size, digest = item
            if not rel or rel.startswith('/') or '..' in rel.split('/'):
                die('bad base output rel path: ' + rel)
            fp = os.path.join(base_dir, 'files', rel)
            if not os.path.isfile(fp):
                die('missing base output file: ' + fp)
            data = open(fp, 'rb').read()
            if len(data) != size or hashlib.sha256(data).hexdigest() != digest:
                die('base output mismatch: ' + rel)
            out.write(data)
            h.update(data)
            outputs.append([path, mime, offset, size, digest])
            offset += size
    os.replace(tmp_pack, pack_path)
    pack_sha = h.hexdigest()
    fast = {
        'schema': orig['schema'],
        'meta': orig['meta'],
        'base': orig['base'],
        'tools': orig['tools'],
        'dirs': orig['dirs'],
        'packageJsons': orig['packageJsons'],
        'inputs': orig['inputs'],
        'outputs': outputs,
        'pack': {
            'path': '/opt/pi-roam-cache/fast23/base.pack',
            'bytes': offset,
            'sha256': pack_sha,
        },
    }
    manifest_path = os.path.join(fast_dir, 'manifest.json')
    atomic_write(manifest_path, json.dumps(fast, separators=(',', ':')).encode('utf-8'))
    return {
        'manifest': 'opt/pi-roam-cache/fast23/manifest.json',
        'manifestSha256': sha256_file(manifest_path),
        'pack': 'opt/pi-roam-cache/fast23/base.pack',
        'packSha256': pack_sha,
        'packBytes': offset,
        'outputs': len(outputs),
        'inputs': len(orig.get('inputs', [])),
        'dirs': len(orig.get('dirs', [])),
        'tools': len(orig.get('tools', [])),
        'packageJsons': len(orig.get('packageJsons', [])),
        'baseHash': orig.get('base', {}).get('hash'),
    }

def install_modules(cache_root):
    src_dir = os.path.join(HERE, 'modules')
    fast_dir = os.path.join(cache_root, 'fast23')
    os.makedirs(fast_dir, exist_ok=True)
    mapping = {
        os.path.join(src_dir, 'state.mjs'): os.path.join(fast_dir, 'state.mjs'),
        os.path.join(src_dir, 'base_loader23.mjs'): os.path.join(fast_dir, 'base_loader23.mjs'),
        os.path.join(src_dir, 'facet_cache23.mjs'): os.path.join(cache_root, 'facet-cache-23.mjs'),
    }
    for src, dst in mapping.items():
        atomic_write(dst, open(src, 'rb').read())

def free_port():
    s = socket.socket(); s.bind(('127.0.0.1', 0)); p = s.getsockname()[1]; s.close(); return p

def facet_inventory(cache_root):
    fdir = os.path.join(cache_root, 'facets')
    out = {}
    for root, _, names in os.walk(fdir):
        for n in names:
            p = os.path.join(root, n)
            out[os.path.relpath(p, fdir)] = sha256_file(p)
    return out

WORKER_FILES = ('worker.ts', 'worker.tsx', 'worker.js', 'worker.mjs')

def expected_worker_plugins(staging_root):
    names = []
    pdir = os.path.join(staging_root, 'opt/pi-roam/plugins')
    if os.path.isdir(pdir):
        for n in sorted(os.listdir(pdir)):
            d = os.path.join(pdir, n)
            if os.path.isdir(d) and any(os.path.isfile(os.path.join(d, f)) for f in WORKER_FILES):
                names.append('pi:' + n)
    edir = os.path.join(staging_root, 'opt/roam-extras/plugins')
    if os.path.isdir(edir):
        for n in sorted(os.listdir(edir)):
            d = os.path.join(edir, n)
            if os.path.isdir(d) and os.path.isfile(os.path.join(d, 'plugin.json')) and any(os.path.isfile(os.path.join(d, f)) for f in WORKER_FILES):
                names.append('extra:' + n)
    return names

def collect_legacy_webviews(port, log_path, tmp, cache_root, args, host_nm):
    """Prepare the old-WebView asset cache at build time. Raw public assets are
    fetched from the staging server with a modern UA; the transforms run in a
    host-side Node process (esbuild outside PRoot), so the device never compiles
    scripts/styles at startup and the staging step stays fast."""
    import urllib.request
    import re
    base = f'http://127.0.0.1:{port}'
    ua_new = 'Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36'
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    def fetch(path, timeout=30):
        req = urllib.request.Request(base + path, headers={'User-Agent': ua_new})
        with opener.open(req, timeout=timeout) as r:
            return r.read()
    html = fetch('/').decode('utf-8', 'replace')
    urls = sorted(set(re.findall(r'(?:src|href)="(/_chord/web/[^"?]+\.(?:js|css))(?:\?[^"]*)?"', html)))
    if not urls:
        raise RuntimeError('legacy webview prewarm: no page assets found')
    raw_dir = os.path.join(tmp, 'raw-assets')
    os.makedirs(raw_dir, exist_ok=True)
    items = []
    for i, u in enumerate(urls):
        data = fetch(u)
        fn = os.path.join(raw_dir, '%03d.bin' % i)
        with open(fn, 'wb') as f:
            f.write(data)
        items.append({'path': u, 'file': fn, 'css': u.endswith('.css')})
    # Extract inline scripts exactly as the old-UA page handler will see them.
    run_texts = []
    def scan_run(m):
        try:
            for t in json.loads(m.group(1)):
                run_texts.append(t)
        except Exception:
            pass
    for m in re.finditer(r'^run\((\[.*\])\);$', html, re.M):
        scan_run(m)
    inline = list(run_texts)
    owner = re.search(r'http://127\.0\.0\.1:%d/(_pi-roam/sign-in/owner/?#\S+)' % port,
                      open(log_path, encoding='utf-8', errors='replace').read())
    if owner:
        try:
            sign_html = fetch('/' + owner.group(1).lstrip('/')).decode('utf-8', 'replace')
            for m in re.finditer(r'<script nonce="[^"]+">([\s\S]*?)</script>', sign_html):
                inline.append(m.group(1))
        except Exception:
            pass
    src_dir = os.path.join(tmp, 'legacy-src')
    out_dir = os.path.join(tmp, 'legacy-out')
    os.makedirs(src_dir, exist_ok=True)
    os.makedirs(out_dir, exist_ok=True)
    legacy_src = open(os.path.join(HERE, 'webview', 'legacy.mjs'), encoding='utf-8').read()
    fallback = open(os.path.join(HERE, 'webview', 'fallback.css'), encoding='utf-8').read()
    legacy_src = legacy_src.replace('__SHIM__', json.dumps(open(os.path.join(HERE, 'webview', 'shim.js'), encoding='utf-8').read()))
    legacy_src = legacy_src.replace('__FALLBACK__', json.dumps(fallback))
    esb_url = 'file://' + os.path.join(os.path.realpath(host_nm), 'esbuild', 'lib', 'main.js')
    legacy_src = legacy_src.replace("from 'esbuild'", 'from ' + json.dumps(esb_url))
    legacy_extra = """
export async function legacyTransform({ path, css, input }) {
  if (css) {
    const key = legacyKey(path, 'css3', input);
    let bytes = Buffer.from((await lowerRoamJS(input, {...legacyOptions, loader: 'css'})).code);
    bytes = Buffer.from(legacyStyle(bytes.toString()) + (path.includes('/base.') ? FALLBACK_CSS : ' '));
    return { key, bytes };
  }
  const key = legacyKey(path, 'js', input);
  const bytes = Buffer.from((await lowerRoamJS(input, {...legacyOptions, loader: 'js'})).code);
  return { key, bytes };
}
export function legacyInlineForTest(js) {
  return { key: legacyKey('inline-v1\0', js), text: legacyInline(js) };
}
""".replace('FALLBACK_CSS', json.dumps(fallback))
    open(os.path.join(src_dir, 'legacy-worker.mjs'), 'w', encoding='utf-8').write(legacy_src + legacy_extra)
    worker_js = os.path.join(src_dir, 'warm.mjs')
    open(worker_js, 'w', encoding='utf-8').write(r"""
import { legacyTransform, legacyInlineForTest } from './legacy-worker.mjs';
import fs from 'node:fs';
import path from 'node:path';
const out = process.argv[2];
const input = JSON.parse(fs.readFileSync(process.argv[3], 'utf8'));
const written = [];
for (const item of input.assets) {
  const data = fs.readFileSync(item.file);
  const res = await legacyTransform({ path: item.path, css: item.css, input: data });
  fs.writeFileSync(path.join(out, res.key), res.bytes);
  written.push({ key: res.key, bytes: res.bytes.length, path: item.path });
}
for (const js of input.inline) {
  const res = legacyInlineForTest(js);
  fs.writeFileSync(path.join(out, res.key), res.text);
  written.push({ key: res.key, bytes: Buffer.byteLength(res.text), path: 'inline' });
}
fs.writeFileSync(process.argv[4], JSON.stringify(written));
""")
    manifest_in = {'assets': items, 'inline': inline}
    open(os.path.join(src_dir, 'in.json'), 'w', encoding='utf-8').write(json.dumps(manifest_in))
    proc = subprocess.run([args.node, worker_js, out_dir, os.path.join(src_dir, 'in.json'), os.path.join(tmp, 'legacy-manifest.json')],
                          env={'PATH': os.environ.get('PATH', '/usr/bin:/bin'), 'HOME': tmp},
                          stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, timeout=args.timeout)
    if proc.returncode != 0:
        raise RuntimeError('legacy webview asset transform failed: ' + (proc.stderr or proc.stdout)[-600:])
    written = json.load(open(os.path.join(tmp, 'legacy-manifest.json')))
    dest = os.path.join(cache_root, 'webview-11')
    if os.path.isdir(dest):
        shutil.rmtree(dest)
    os.makedirs(dest)
    total = 0
    for name in sorted(os.listdir(out_dir)):
        if not re.fullmatch(r'[0-9a-f]{64}', name):
            continue
        data = open(os.path.join(out_dir, name), 'rb').read()
        for bad in (b'/tmp/', b'rb23-worker', b'/root/.pots/', b'owner/#'):
            if bad in data:
                raise RuntimeError('legacy webview cache contains suspicious content: ' + name)
        open(os.path.join(dest, name), 'wb').write(data)
        total += len(data)
    keys = {x['key'] for x in written}
    got = set(os.listdir(dest))
    if keys != got or len(written) < len(items):
        raise RuntimeError('legacy webview cache incomplete: expected %d got %d written %d' % (len(keys), len(got), len(written)))
    return {'assets': len(urls), 'inline': len(inline), 'files': len(got), 'bytes': total}

def prewarm_workers(staging_root, cache_root, args):
    fdir = os.path.join(cache_root, 'facets')
    before = facet_inventory(cache_root)
    existing_kinds = count_kinds(fdir)
    expected = expected_worker_plugins(staging_root)
    expected_n = len(expected)
    if (existing_kinds.get('worker', 0) >= expected_n and args.skip_worker_if_present
            and os.path.isdir(os.path.join(cache_root, 'webview-11'))):
        print(f'[fast23] worker facets already present: {existing_kinds.get("worker",0)}/{expected_n}')
        return {'skipped': True, 'before': len(before), 'counts': existing_kinds, 'expectedWorkers': expected_n}
    node_dir = os.path.dirname(args.node)
    nm_candidates = [args.host_node_modules]
    host_nm = next((os.path.realpath(c) for c in nm_candidates if c and os.path.isdir(c)), '')
    if not os.path.isfile(args.proot):
        die('proot missing: ' + args.proot)
    if not host_nm:
        die('host x64 node_modules missing (tried: %s)' % ', '.join(nm_candidates))
    tmp = tempfile.mkdtemp(prefix='rb23-worker-')
    try:
        for d in ['home/.pi/roam/plugins', 'tmp', 'proot-tmp']:
            os.makedirs(os.path.join(tmp, d), exist_ok=True)
        extras = os.path.join(staging_root, 'opt/roam-extras/plugins')
        if os.path.isdir(extras):
            for n in sorted(os.listdir(extras)):
                src = os.path.join(extras, n)
                if os.path.isdir(src) and os.path.isfile(os.path.join(src, 'plugin.json')):
                    shutil.copytree(src, os.path.join(tmp, 'home/.pi/roam/plugins', n))
        port = free_port()
        log_path = os.path.join(tmp, 'worker-prewarm.log')
        cmd = [args.proot, '-0', '--link2symlink', '--kill-on-exit', '-r', '/',
               '-b', os.path.join(staging_root, 'opt/pi-roam') + ':/opt/pi-roam',
               '-b', host_nm + ':/opt/pi-roam/node_modules',
               '-b', cache_root + ':/opt/pi-roam-cache',
               '-b', node_dir + ':/opt/node/bin',
               '-b', os.path.join(tmp, 'home') + ':/root',
               '-b', os.path.join(tmp, 'tmp') + ':/tmp',
               '-b', os.path.join(tmp, 'proot-tmp') + ':/tmp/proot-tmp',
               '-w', '/root', '/usr/bin/env', '-i',
               'HOME=/root',
               'PATH=/opt/node/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin',
               'TERM=dumb', 'LANG=C.UTF-8', 'LC_ALL=C.UTF-8', 'USER=root', 'LOGNAME=root',
               'TMPDIR=/tmp',
               'XDG_CONFIG_HOME=/root/.config', 'XDG_DATA_HOME=/root/.local/share',
               'XDG_STATE_HOME=/root/.local/state', 'XDG_CACHE_HOME=/root/.cache',
               'PROOT_TMP_DIR=/tmp/proot-tmp',
               'PI_ROAM_PREWARM_WORKER23=1',
               'PI_ROAM_BASE_CACHE_DEBUG=1',
               'PI_ROAM_FAST23_DEBUG=0',
               '/opt/node/bin/node', '/opt/pi-roam/dist/pi-roam.js',
               '--dir', '/root/.pi/roam', '--port', str(port), 'server']
        env = {'PATH': '/usr/bin:/bin', 'HOME': tmp, 'TMPDIR': tmp,
               'PROOT_TMP_DIR': os.path.join(tmp, 'proot-tmp')}
        lf = open(log_path, 'wb')
        t0 = time.monotonic()
        proc = subprocess.Popen(cmd, env=env, stdout=lf, stderr=subprocess.STDOUT, start_new_session=True)
        ready = False
        try:
            while time.monotonic() - t0 < args.timeout:
                if proc.poll() is not None:
                    break
                try:
                    log_now = open(log_path, encoding='utf-8', errors='replace').read()
                except Exception:
                    log_now = ''
                if 'Pi Roam on' in log_now:
                    ready = True
                if ready:
                    break
                time.sleep(0.05)
            legacy = None
            if ready:
                legacy = collect_legacy_webviews(port, log_path, tmp, cache_root, args, host_nm)
                print('[fast23] legacy webview assets: ' + json.dumps(legacy), flush=True)
        finally:
            try: os.killpg(proc.pid, signal.SIGTERM)
            except Exception: pass
            time.sleep(0.3)
            try: os.killpg(proc.pid, signal.SIGKILL)
            except Exception: pass
            lf.close()
        log = open(log_path, encoding='utf-8', errors='replace').read()
        boot_ms = round((time.monotonic() - t0) * 1000)
        if not ready:
            print(log[-4000:], file=sys.stderr)
            die(f'worker prewarm failed (rc={proc.poll()}, {boot_ms} ms)')
        if 'worker.prewarm' in log and 'error' in log.lower():
            pass
        # Verify cache content and that pre-existing entries were not rewritten.
        after = facet_inventory(cache_root)
        changed = sorted(k for k in before if after.get(k) != before[k])
        added = sorted(k for k in after if k not in before)
        kinds = count_kinds(fdir)
        bad_inputs = []
        suspicious = []
        for rel in added:
            data = open(os.path.join(fdir, rel), 'rb').read()
            tokens = (b'/tmp/', b'rb23-worker', b'owner/#', os.fsencode(args.node),
                      os.fsencode(host_nm), os.fsencode(staging_root))
            for token in tokens:
                if token in data:
                    suspicious.append(rel)
                    break
            try:
                j = json.loads(data)
                for inp in j.get('inputs', []):
                    f = str(inp.get('file', ''))
                    if not (f.startswith('/opt/pi-roam/') or f.startswith('/root/.pi/roam/plugins/')):
                        bad_inputs.append(f)
            except Exception:
                bad_inputs.append('unparsable:' + rel)
        if changed:
            die(f'worker prewarm modified existing facet cache entries: {changed[:5]}')
        if bad_inputs:
            die(f'worker prewarm cache inputs outside allowed roots: {bad_inputs[:5]}')
        if suspicious:
            die(f'worker prewarm cache contains suspicious temp paths: {suspicious[:5]}')
        if kinds.get('worker', 0) < expected_n or len(added) < 1:
            print(log[-4000:], file=sys.stderr)
            die(f'worker prewarm incomplete: worker={kinds.get("worker",0)} expected={expected_n} ({expected})')
        return {
            'skipped': False, 'before': len(before), 'after': len(after),
            'added': added, 'changed': changed, 'counts': kinds,
            'expectedWorkers': expected_n, 'workerPlugins': expected,
            'bootMs': boot_ms, 'workerFirstBuildLog': [l for l in log.splitlines() if l.startswith('[facet-cache')][-8:],
            'legacyWebview': legacy,
        }
    finally:
        shutil.rmtree(tmp, ignore_errors=True)

def count_kinds(fdir):
    kinds = {}
    for root, _, names in os.walk(fdir):
        for n in names:
            if not n.endswith('.json'):
                continue
            try:
                j = json.load(open(os.path.join(root, n), encoding='utf-8'))
                k = j.get('facet') or j.get('kind') or '?'
                kinds[k] = kinds.get(k, 0) + 1
            except Exception:
                kinds['bad'] = kinds.get('bad', 0) + 1
    return kinds

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--staging-root', required=True)
    ap.add_argument('--summary-out', default=None)
    ap.add_argument('--proot', default=DEFAULT_PROOT)
    ap.add_argument('--node', default=DEFAULT_NODE)
    ap.add_argument('--host-node-modules', default=DEFAULT_HOST_NM)
    ap.add_argument('--timeout', type=int, default=240)
    ap.add_argument('--no-worker-prewarm', action='store_true')
    ap.add_argument('--skip-worker-if-present', action='store_true', default=True)
    args = ap.parse_args()
    st = os.path.abspath(args.staging_root)
    if st in ('/', '/opt', '/opt/pi-roam', '/opt/pi-roam-cache'):
        die('refusing unsafe staging root: ' + st)
    pi_root = os.path.join(st, 'opt/pi-roam')
    cache_root = os.path.join(st, 'opt/pi-roam-cache')
    if not os.path.isfile(os.path.join(pi_root, 'package.json')):
        die(f'no Pi Roam at {pi_root}')
    ver = json.load(open(os.path.join(pi_root, 'package.json')))['version']
    if ver != '1.12.0':
        die(f'Pi Roam version {ver}, expected 1.12.0')
    if not os.path.isfile(os.path.join(cache_root, 'base/manifest.json')):
        die('boot-022 base cache missing; apply boot-perf/hot-apply/boot-022 first')
    if not os.path.isfile(args.node):
        die('node missing: ' + args.node)
    main_path = os.path.join(pi_root, 'dist/main.js')
    main_before = sha256_file(main_path)
    actions = patch_main(pi_root, args.node)
    main_after = sha256_file(main_path)
    print(f'[fast23] main.js: {",".join(actions) if actions else "already-patched"}')
    install_modules(cache_root)
    base_info = build_base_pack(st, cache_root)
    print(f'[fast23] base pack: {base_info["packBytes"]} bytes, {base_info["outputs"]} outputs, sha={base_info["packSha256"][:16]}')
    worker = {'skipped': True, 'reason': '--no-worker-prewarm'} if args.no_worker_prewarm else prewarm_workers(st, cache_root, args)
    print(f'[fast23] worker facets: {json.dumps({k: worker.get(k) for k in ("skipped", "before", "after", "counts", "added") if k in worker}, ensure_ascii=False)[:500]}')
    # Validate installed modules with node --check.
    for p in (os.path.join(cache_root, 'fast23/state.mjs'),
              os.path.join(cache_root, 'fast23/base_loader23.mjs'),
              os.path.join(cache_root, 'facet-cache-23.mjs')):
        check_node(args.node, p)
    files = []
    def add_file(rel):
        p = os.path.join(st, rel)
        if os.path.isfile(p):
            files.append({'path': rel, 'bytes': os.path.getsize(p), 'sha256': sha256_file(p)})
    add_file('opt/pi-roam/dist/main.js')
    add_file('opt/pi-roam-cache/fast23/state.mjs')
    add_file('opt/pi-roam-cache/fast23/base_loader23.mjs')
    add_file('opt/pi-roam-cache/fast23/manifest.json')
    add_file('opt/pi-roam-cache/fast23/base.pack')
    add_file('opt/pi-roam-cache/facet-cache-23.mjs')
    if not worker.get('skipped'):
        for rel in worker.get('added', []):
            add_file(os.path.join('opt/pi-roam-cache/facets', rel))
    legacy_dir = os.path.join(cache_root, 'webview-11')
    legacy_summary = []
    if os.path.isdir(legacy_dir):
        for name in sorted(os.listdir(legacy_dir)):
            if len(name) == 64 and all(c in '0123456789abcdef' for c in name) and os.path.isfile(os.path.join(legacy_dir, name)):
                rel = 'opt/pi-roam-cache/webview-11/' + name
                legacy_summary.append({'path': rel, 'bytes': os.path.getsize(os.path.join(legacy_dir, name)), 'sha256': sha256_file(os.path.join(legacy_dir, name))})
    files.extend(legacy_summary)
    # Files that are NOT already covered by finalOverlayFiles (dist/main.js) or the
    # facet cache scan (31 new worker entries under opt/pi-roam-cache/facets).
    # These 5 are the only extra payload-plan files a ledger/piUpdate integration must add.
    plan_paths = [
        'opt/pi-roam-cache/fast23/state.mjs',
        'opt/pi-roam-cache/fast23/base_loader23.mjs',
        'opt/pi-roam-cache/fast23/manifest.json',
        'opt/pi-roam-cache/fast23/base.pack',
        'opt/pi-roam-cache/facet-cache-23.mjs',
    ]
    plan_files = []
    for rel in plan_paths:
        p = os.path.join(st, rel)
        if not os.path.isfile(p):
            die('missing fast23 plan file: ' + rel)
        plan_files.append({'path': rel, 'bytes': os.path.getsize(p), 'sha256': sha256_file(p)})
    summary = {
        'schema': 1,
        'applied': True,
        'planFiles': plan_files,
        'planFileCount': len(plan_files),
        'planTotalBytes': sum(f['bytes'] for f in plan_files),
        'mainJs': {
            'sourceSha256': main_before,
            'finalSha256': main_after,
            'actions': actions,
            'markers': {
                'prewarm': 'pi-roam-facet-cache-v1' in open(main_path, encoding='utf-8').read(),
                'baseCache': 'pi-roam-base-cache-v1' in open(main_path, encoding='utf-8').read(),
                'facetOpt': 'pi-roam-facet-cache-opt-v1' in open(main_path, encoding='utf-8').read(),
                'fast23': MARK in open(main_path, encoding='utf-8').read(),
            },
        },
        'base': base_info,
        'worker': worker,
        'files': files,
        'fileCount': len(files),
        'totalBytes': sum(f['bytes'] for f in files),
    }
    if args.summary_out:
        os.makedirs(os.path.dirname(os.path.abspath(args.summary_out)), exist_ok=True)
        json.dump(summary, open(args.summary_out, 'w', encoding='utf-8'), ensure_ascii=False, indent=1)
    print(json.dumps({k: summary[k] for k in ('schema', 'applied', 'fileCount', 'totalBytes')}, ensure_ascii=False))

if __name__ == '__main__':
    main()
