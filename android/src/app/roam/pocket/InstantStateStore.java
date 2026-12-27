package app.roam.pocket;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Android-side local persistence + Pi sync files for the instant desktop.
 *
 * Files (all inside the app's private files dir):
 *  - instant/desktop-state.json     local authoritative copy + page/themeColor metadata
 *  - home/.roam/instant-pending.json   (guest /root/.roam/instant-pending.json) edits for Pi to apply
 *  - home/.roam/instant-desktop.json   (guest /root/.roam/instant-desktop.json) Pi snapshot written by native-home
 *
 * Pure Java on top of MiniJson so host JVM tests exercise the exact logic.
 */
public final class InstantStateStore {
    public interface SeedProvider { String providePiHomeStateJson(); }
    public interface Clock { long now(); }

    public static final int MAX_SNAPSHOT_CHARS = 4_600_000;
    public static final int MAX_WALLPAPER_DATA_URL = 4_000_000;
    private static final int MAX_PAGES = 12;
    private static final int PAGE_CELLS = 16;
    private static final int MAX_APPS = 64;
    private static final String[] AVATARS = {"roam", "orange", "blue"};
    private static final String[] PRESETS = {"coast", "paper", "midnight"};
    private static final String[] THEME_COLORS = {"coast", "jade", "sakura", "iris", "apricot", "coral"};
    public static final String DEFAULT_THEME_COLOR = "coast";
    public static final String CODING_APP = "pi.coding.app";
    public static final String SETTINGS_APP = "pi.home.settings";

    public static final class SaveResult {
        public final boolean ok;
        public final String error;
        public final int seq;
        public final boolean changed;
        SaveResult(boolean ok, String error, int seq, boolean changed) {
            this.ok = ok; this.error = error; this.seq = seq; this.changed = changed;
        }
    }

    public static final class BootPayload {
        public final String json;
        /** Non-null only when a large custom wallpaper was split out to /wallpaper.dataurl. */
        public final String splitWallpaperDataUrl;
        BootPayload(String json, String splitWallpaperDataUrl) {
            this.json = json;
            this.splitWallpaperDataUrl = splitWallpaperDataUrl;
        }
    }

    private final File localFile;
    private final File pendingFile;
    private final File snapshotFile;
    private final SeedProvider seedProvider;
    private final Clock clock;

    private boolean loaded = false;
    private Map<String, Object> state = null;
    private List<Object> apps = new ArrayList<Object>();
    private int localSeq = 0;
    private int appliedSeq = 0;
    private int lastPiVersion = 0;
    private int page = 0;
    private String themeColor = DEFAULT_THEME_COLOR;
    private long savedAtMs = 0L;
    private final java.util.List<String> dirtyFields = new java.util.ArrayList<String>();
    private Map<String, Object> lastSaveState = null; // last state seen from the instant UI (delta baseline)
    private String snapshotSig = "";

    public InstantStateStore(File filesDir, SeedProvider seedProvider) {
        this(filesDir, seedProvider, new Clock() {
            @Override public long now() { return System.currentTimeMillis(); }
        });
    }

    public InstantStateStore(File filesDir, SeedProvider seedProvider, Clock clock) {
        File instantDir = new File(filesDir, "instant");
        this.localFile = new File(instantDir, "desktop-state.json");
        File roamDir = new File(new File(filesDir, "home"), ".roam");
        this.pendingFile = new File(roamDir, "instant-pending.json");
        this.snapshotFile = new File(roamDir, "instant-desktop.json");
        this.seedProvider = seedProvider;
        this.clock = clock;
    }

    // ------------------------------------------------------------------ load

    public synchronized void load() {
        if (loaded) return;
        loaded = true;
        Map<String, Object> local = readLocal();
        Map<String, Object> snap = readSnapshot();
        if (local != null) {
            applyLocal(local);
            if (localSeq <= appliedSeq) dirtyFields.clear();
            if (snap != null) {
                boolean pending = localSeq > appliedSeq;
                boolean snapAppliedAll = snapAppliedSeq(snap) >= localSeq;
                int snapVersion = snapVersion(snap);
                if (snapAppliedAll || (!pending && snapVersion >= lastPiVersion)) {
                    int keepPage = page;
                    adoptSnapshot(snap, keepPage);
                    if (snapAppliedAll && appliedSeq > localSeq) localSeq = appliedSeq;
                    writeLocal();
                }
            }
        } else if (snap != null) {
            adoptSnapshot(snap, snapPage(snap));
            localSeq = appliedSeq;
            writeLocal();
        } else if (seedProvider != null) {
            String seedJson = null;
            try { seedJson = seedProvider.providePiHomeStateJson(); } catch (Throwable ignored) {}
            Map<String, Object> seed = null;
            if (seedJson != null && seedJson.length() <= 6_000_000) {
                try { seed = MiniJson.parseObject(seedJson); } catch (Throwable ignored) {}
            }
            if (seed != null) {
                Map<String, Object> normalized = normalizeState(seed);
                if (normalized != null) {
                    state = normalized;
                    List<Object> seedApps = normalizeApps(seed.get("apps"));
                    apps = seedApps.isEmpty() ? defaultApps() : seedApps;
                    lastPiVersion = Math.max(0, MiniJson.intOf(seed.get("version"), 0));
                    String tc = MiniJson.asString(seed.get("themeColor"));
                    themeColor = validThemeColor(tc) ? tc : DEFAULT_THEME_COLOR;
                    localSeq = 0;
                    appliedSeq = 0;
                    page = 0;
                    savedAtMs = clock.now();
                    writeLocal();
                }
            }
        }
        if (state == null) {
            if (apps == null || apps.isEmpty()) apps = defaultApps();
            if (savedAtMs <= 0) savedAtMs = clock.now();
            if (!validThemeColor(themeColor)) themeColor = DEFAULT_THEME_COLOR;
        }
        if (lastSaveState == null && state != null) lastSaveState = deepCopyMap(state);
    }

    /** Called when the instant page (re)loads with a fresh injected boot state (new UI delta baseline). */
    public synchronized void resetUiBaseline() {
        if (!loaded) load();
        lastSaveState = state == null ? null : deepCopyMap(state);
    }

    private void applyLocal(Map<String, Object> o) {
        state = normalizeState(o.get("state"));
        apps = normalizeApps(o.get("apps"));
        if (apps.isEmpty()) apps = defaultApps();
        localSeq = Math.max(0, MiniJson.intOf(o.get("localSeq"), 0));
        appliedSeq = Math.max(0, MiniJson.intOf(o.get("appliedSeq"), 0));
        lastPiVersion = Math.max(0, MiniJson.intOf(o.get("lastPiVersion"), 0));
        page = clampPage(MiniJson.intOf(o.get("page"), 0));
        String tc = MiniJson.asString(o.get("themeColor"));
        themeColor = validThemeColor(tc) ? tc : DEFAULT_THEME_COLOR;
        savedAtMs = Math.max(0L, longOf(o.get("savedAt"), 0L));
        dirtyFields.clear();
        java.util.List<Object> rawDirty = MiniJson.asArray(o.get("dirty"));
        if (rawDirty != null) {
            for (String f : new String[]{"avatar", "wallpaper", "pages"}) {
                if (rawDirty.contains(f)) dirtyFields.add(f);
            }
        }
        if (localSeq > appliedSeq && dirtyFields.isEmpty()) {
            dirtyFields.add("avatar");
            dirtyFields.add("wallpaper");
            dirtyFields.add("pages");
        }
    }

    private void adoptSnapshot(Map<String, Object> snap, int keepPage) {
        state = normalizeState(snap);
        apps = normalizeApps(snap.get("apps"));
        if (apps.isEmpty()) apps = defaultApps();
        lastPiVersion = Math.max(0, snapVersion(snap));
        appliedSeq = Math.max(0, snapAppliedSeq(snap));
        page = clampPage(keepPage);
        String tc = MiniJson.asString(snap.get("themeColor"));
        if (validThemeColor(tc)) themeColor = tc;
        savedAtMs = Math.max(savedAtMs, longOf(snap.get("updatedAt"), 0L));
        dirtyFields.clear();
    }

    // ------------------------------------------------------------------ mutations

    public synchronized SaveResult saveSnapshot(String json) {
        return saveSnapshot(json, false);
    }

    /**
     * @param protectSplitWallpaper true while the instant page booted with the split
     *  /wallpaper.dataurl channel and never fetched it successfully: a default-looking
     *  wallpaper in an incoming snapshot must not overwrite the stored custom wallpaper.
     */
    public synchronized SaveResult saveSnapshot(String json, boolean protectSplitWallpaper) {
        if (!loaded) load();
        if (json == null || json.length() > MAX_SNAPSHOT_CHARS) {
            return new SaveResult(false, "snapshot-too-large", localSeq, false);
        }
        Map<String, Object> raw;
        try { raw = MiniJson.parseObject(json); }
        catch (Throwable t) { return new SaveResult(false, "invalid-json", localSeq, false); }
        boolean omitFlag = Boolean.TRUE.equals(raw.get("omitWallpaper"));
        boolean omitMerged = false;
        Map<String, Object> stateRaw = MiniJson.asObject(raw.get("state"));
        if (stateRaw == null) {
            if (raw.containsKey("avatar") && raw.containsKey("pages")
                    && (raw.containsKey("wallpaper") || omitFlag)) {
                LinkedHashMap<String, Object> st = new LinkedHashMap<String, Object>();
                st.put("avatar", raw.get("avatar"));
                if (raw.get("wallpaper") instanceof Map) {
                    st.put("wallpaper", raw.get("wallpaper"));
                } else if (omitFlag) {
                    if (state == null || !(state.get("wallpaper") instanceof Map)) {
                        return new SaveResult(false, "omit-wallpaper-unavailable", localSeq, false);
                    }
                    st.put("wallpaper", state.get("wallpaper"));
                    omitMerged = true;
                }
                st.put("pages", raw.get("pages"));
                stateRaw = st;
            }
        } else if (omitFlag && !(stateRaw.get("wallpaper") instanceof Map)) {
            if (state == null || !(state.get("wallpaper") instanceof Map)) {
                return new SaveResult(false, "omit-wallpaper-unavailable", localSeq, false);
            }
            LinkedHashMap<String, Object> st = new LinkedHashMap<String, Object>(stateRaw);
            st.put("wallpaper", state.get("wallpaper"));
            stateRaw = st;
            omitMerged = true;
        }
        Map<String, Object> normalized = normalizeState(stateRaw);
        if (normalized == null) return new SaveResult(false, "missing-state", localSeq, false);

        boolean protectWallpaper = false;
        if (protectSplitWallpaper && !omitMerged && state != null) {
            Map<String, Object> storedWall = MiniJson.asObject(state.get("wallpaper"));
            String storedUrl = storedWall == null ? null : MiniJson.asString(storedWall.get("dataUrl"));
            boolean storedLarge = storedWall != null && "custom".equals(MiniJson.asString(storedWall.get("kind")))
                    && storedUrl != null && storedUrl.length() > InstantPage.SPLIT_WALLPAPER_MIN_CHARS
                    && storedUrl.length() <= InstantPage.SPLIT_WALLPAPER_MAX_CHARS;
            if (storedLarge
                    && !MiniJson.stringify(normalized.get("wallpaper")).equals(MiniJson.stringify(storedWall))) {
                normalized.put("wallpaper", storedWall);
                protectWallpaper = true;
            }
        }

        List<Object> nextApps = normalizeApps(raw.get("apps"));
        String tcRaw = MiniJson.asString(raw.get("themeColor"));
        if (tcRaw == null && stateRaw != null) tcRaw = MiniJson.asString(stateRaw.get("themeColor"));
        int nextPage = -1;
        Long pageVal = miniLong(raw.get("page"));
        if (pageVal != null) nextPage = clampPage((int) Math.max(0, Math.min(MAX_PAGES - 1, pageVal)));

        // A launcher-created snapshot is marked pending:false when it is only the
        // in-memory default/echo (no user edit); user commits set pending:true. Never write a
        // pending edit from a pending:false echo (fresh install / unreadable old DB case).
        boolean noEditEcho = Boolean.FALSE.equals(raw.get("pending"));

        java.util.List<String> justChanged = new java.util.ArrayList<String>();
        boolean baselineSynthetic = false;
        Map<String, Object> baseline = lastSaveState != null ? lastSaveState : state;
        if (baseline == null) {
            // No local state yet: compare against the Launcher's canonical default desktop for
            // the app list so a first single-field edit (e.g. avatar only) cannot mark the
            // default wallpaper/pages as changed and overwrite real Pi data on merge.
            baseline = defaultStateForApps(nextApps.isEmpty() ? apps : nextApps);
            baselineSynthetic = true;
        }
        List<Object> renderApps = nextApps.isEmpty() ? apps : nextApps;
        if (renderApps == null || renderApps.isEmpty()) renderApps = defaultApps();
        for (String field : new String[]{"avatar", "wallpaper", "pages"}) {
            if ("wallpaper".equals(field) && (omitMerged || protectWallpaper)) continue;
            if ("pages".equals(field)) {
                // Compare the *rendered* layouts (Launcher reconciles raw Pi pages such as []
                // into the packed default page for the real app list). A Pi state with pages=[]
                // renders exactly like the default packed page, so a light snapshot echoing
                // that rendered layout must not be treated as a user pages edit.
                {
                    Object bp = baseline.get("pages");
                    List<Object> br = renderPagesForApps(bp, renderApps);
                    List<Object> nr = renderPagesForApps(normalized.get("pages"), renderApps);
                    if (!MiniJson.stringify(br).equals(MiniJson.stringify(nr))) {
                        justChanged.add("pages");
                    } else if (!baselineSynthetic && bp instanceof List) {
                        // Semantically unchanged: keep Pi's raw pages shape in the local state
                        // so the desktop fingerprint stays identical to Pi's original state.
                        normalized.put("pages", deepCopyList(MiniJson.asArray(bp)));
                    }
                }
                continue;
            }
            if (!MiniJson.stringify(baseline.get(field)).equals(MiniJson.stringify(normalized.get(field)))) {
                justChanged.add(field);
            }
        }
        if (noEditEcho) {
            justChanged.clear();
            if (state != null) {
                // Existing local/Pi state: an unchanged boot echo must not touch anything.
                return new SaveResult(true, null, localSeq, false);
            }
        }
        if (!noEditEcho && state == null && justChanged.isEmpty()) {
            // First action ended on the default values (or default echo without pending flag):
            // adopt it as the local baseline without writing any pending edit.
            state = normalized;
            dirtyFields.clear();
            apps = nextApps.isEmpty() ? apps : nextApps;
            if (apps == null || apps.isEmpty()) apps = defaultApps();
            if (validThemeColor(tcRaw)) themeColor = tcRaw;
            if (nextPage >= 0) page = nextPage;
            savedAtMs = clock.now();
            lastSaveState = deepCopyMap(normalized);
            writeLocal();
            return new SaveResult(true, null, localSeq, false);
        }
        if (noEditEcho && state == null) {
            // Fresh install / unreadable old DB: adopt the UI default as the local baseline only.
            state = normalized;
            dirtyFields.clear();
            apps = nextApps.isEmpty() ? apps : nextApps;
            if (apps == null || apps.isEmpty()) apps = defaultApps();
            if (validThemeColor(tcRaw)) themeColor = tcRaw;
            if (nextPage >= 0) page = nextPage;
            savedAtMs = clock.now();
            lastSaveState = deepCopyMap(normalized);
            writeLocal();
            return new SaveResult(true, null, localSeq, false);
        }
        boolean changed = !justChanged.isEmpty();
        boolean metaChanged = false;

        if (changed) {
            state = normalized;
            for (String f : justChanged) {
                if (!dirtyFields.contains(f)) dirtyFields.add(f);
            }
            // Canonical field order in the pending file.
            java.util.List<String> ordered = new java.util.ArrayList<String>();
            for (String f : new String[]{"avatar", "wallpaper", "pages"}) {
                if (dirtyFields.contains(f)) ordered.add(f);
            }
            dirtyFields.clear();
            dirtyFields.addAll(ordered);
            localSeq = localSeq + 1;
            savedAtMs = clock.now();
            apps = nextApps.isEmpty() ? apps : nextApps;
            if (apps == null || apps.isEmpty()) apps = defaultApps();
            if (validThemeColor(tcRaw)) themeColor = tcRaw;
            if (nextPage >= 0) page = nextPage;
            lastSaveState = deepCopyMap(normalized);
            writeLocal();
            writePending();
            return new SaveResult(true, null, localSeq, true);
        }
        // Same desktop fields: metadata only, no new pending revision.
        if (!nextApps.isEmpty() && !sameJson(nextApps, apps)) { apps = nextApps; metaChanged = true; }
        if (validThemeColor(tcRaw) && !tcRaw.equals(themeColor)) { themeColor = tcRaw; metaChanged = true; }
        if (nextPage >= 0 && nextPage != page) { page = nextPage; metaChanged = true; }
        if (metaChanged) writeLocal();
        lastSaveState = deepCopyMap(normalized);
        return new SaveResult(true, null, localSeq, false);
    }

    public synchronized boolean setPage(int p) {
        if (!loaded) load();
        int clamped = clampPage(p);
        if (clamped == page) return false;
        page = clamped;
        writeLocal();
        return true;
    }

    public synchronized boolean setThemeColor(String tc) {
        if (!loaded) load();
        if (!validThemeColor(tc) || tc.equals(themeColor)) return false;
        themeColor = tc;
        writeLocal();
        return true;
    }

    /** Adopt a newer Pi snapshot after takeover/fallback; keeps local page and never drops unsynced edits. */
    public synchronized boolean reloadFromPiSnapshot() {
        if (!loaded) load();
        Map<String, Object> snap = readSnapshot();
        if (snap == null) return false;
        int snapApplied = snapAppliedSeq(snap);
        int snapVersion = snapVersion(snap);
        boolean pending = localSeq > appliedSeq;
        if (snapApplied >= localSeq) {
            int keepPage = page;
            adoptSnapshot(snap, keepPage);
            if (snapApplied > localSeq) localSeq = snapApplied;
            appliedSeq = snapApplied;
            writeLocal();
            return true;
        }
        if (!pending && snapVersion >= lastPiVersion && state != null) {
            // Local has no unsynced desktop edits; snapshot may carry newer server state (agent/themeColor).
            int keepPage = page;
            adoptSnapshot(snap, keepPage);
            writeLocal();
            return true;
        }
        return false;
    }

    /** Cheap main-thread check (file metadata only) whether the Pi snapshot file changed on disk. */
    public synchronized boolean snapshotChangedOnDisk() {
        return !fileSignature(snapshotFile).equals(snapshotSig);
    }

    public synchronized java.util.List<String> getDirtyFieldsCopy() {
        if (!loaded) load();
        return new java.util.ArrayList<String>(dirtyFields);
    }

    private static String fileSignature(File f) {
        if (f == null || !f.isFile()) return "none";
        return f.length() + ":" + f.lastModified();
    }

    // ------------------------------------------------------------------ getters

    public synchronized Map<String, Object> getStateCopy() {
        if (!loaded) load();
        return state == null ? null : deepCopyMap(state);
    }

    public synchronized List<Object> getAppsCopy() {
        if (!loaded) load();
        List<Object> copy = new ArrayList<Object>();
        for (Object o : apps) copy.add(deepCopyMap(MiniJson.asObject(o)));
        return copy;
    }

    public synchronized String currentFingerprint() {
        if (!loaded) load();
        return state == null ? null : InstantFingerprint.compute(state);
    }

    public synchronized int getLocalSeq() { if (!loaded) load(); return localSeq; }
    public synchronized int getAppliedSeq() { if (!loaded) load(); return appliedSeq; }
    public synchronized int getLastPiVersion() { if (!loaded) load(); return lastPiVersion; }
    public synchronized int getPage() { if (!loaded) load(); return page; }
    public synchronized String getThemeColor() { if (!loaded) load(); return themeColor; }
    public synchronized boolean isPending() { if (!loaded) load(); return state != null && localSeq > appliedSeq; }
    public synchronized long getSavedAtMs() { if (!loaded) load(); return savedAtMs; }

    /** Current custom wallpaper data URL (no copy) for the split /wallpaper.dataurl channel, or null. */
    public synchronized String getWallpaperDataUrl() {
        if (!loaded) load();
        if (state == null) return null;
        Map<String, Object> w = MiniJson.asObject(state.get("wallpaper"));
        if (w == null || !"custom".equals(MiniJson.asString(w.get("kind")))) return null;
        String url = MiniJson.asString(w.get("dataUrl"));
        if (url == null || url.isEmpty() || url.length() > SPLIT_MAX_GUARD()) return null;
        return url;
    }

    private static int SPLIT_MAX_GUARD() {
        return InstantPage.SPLIT_WALLPAPER_MAX_CHARS;
    }

    public synchronized String bootJson(String statusJson) {
        return buildBootPayload(statusJson).json;
    }

    /**
     * Boot JSON + optional split custom-wallpaper data URL. Large custom wallpapers
     * (100k..4M chars) are served from same-origin /wallpaper.dataurl instead of being
     * embedded in the multi-MB HTML; the page fetches it synchronously via XHR before
     * the main script runs, so the first frame still paints the exact wallpaper.
     */
    public synchronized BootPayload buildBootPayload(String statusJson) {
        if (!loaded) load();
        String splitDataUrl = null;
        Map<String, Object> desktop = new LinkedHashMap<String, Object>();
        if (state != null) {
            Map<String, Object> injected = new LinkedHashMap<String, Object>();
            injected.put("schema", 1L);
            injected.put("theme", "A");
            injected.put("avatar", MiniJson.asString(state.get("avatar")));
            injected.put("themeColor", themeColor);
            Map<String, Object> wall = MiniJson.asObject(state.get("wallpaper"));
            String url = wall == null ? null : MiniJson.asString(wall.get("dataUrl"));
            boolean split = wall != null && "custom".equals(MiniJson.asString(wall.get("kind")))
                    && url != null && url.length() > InstantPage.SPLIT_WALLPAPER_MIN_CHARS
                    && url.length() <= InstantPage.SPLIT_WALLPAPER_MAX_CHARS;
            if (split) {
                splitDataUrl = url;
                LinkedHashMap<String, Object> light = new LinkedHashMap<String, Object>();
                light.put("kind", "custom");
                String name = MiniJson.asString(wall.get("name"));
                if (name != null && !name.isEmpty()) light.put("name", name);
                injected.put("wallpaper", light);
                desktop.put("wallpaperUrl", InstantPage.WALLPAPER_PATH);
            } else {
                injected.put("wallpaper", wall);
            }
            injected.put("pages", state.get("pages"));
            desktop.put("state", injected);
        } else {
            desktop.put("state", null);
        }
        desktop.put("apps", deepCopyApps(apps));
        desktop.put("version", (long) lastPiVersion);
        desktop.put("savedAt", savedAtMs);
        desktop.put("page", (long) page);
        desktop.put("themeColor", themeColor);
        desktop.put("pending", isPending());
        // Optional collaboration flags: don't echo the unchanged boot snapshot back; allow
        // tiny omitWallpaper bridge snapshots for unchanged large custom wallpapers.
        desktop.put("echoSnapshot", Boolean.FALSE);
        desktop.put("lightSnapshots", Boolean.TRUE);

        Map<String, Object> boot = new LinkedHashMap<String, Object>();
        boot.put("schema", 1L);
        boot.put("desktop", desktop);
        Object status = null;
        if (statusJson != null) {
            try { status = MiniJson.parseObject(statusJson); } catch (Throwable ignored) {}
        }
        if (status == null) {
            Map<String, Object> def = new LinkedHashMap<String, Object>();
            def.put("phase", "BOOTING");
            def.put("piReady", Boolean.FALSE);
            def.put("failed", Boolean.FALSE);
            def.put("extractPercent", 0L);
            status = def;
        }
        boot.put("status", status);
        return new BootPayload(MiniJson.stringify(boot), splitDataUrl);
    }

    /** Debug/testing access to the pending payload without touching disk timing. */
    public synchronized String pendingJsonForTests() {
        if (!loaded) load();
        return buildPendingJson();
    }

    // ------------------------------------------------------------------ files

    private void writeLocal() {
        try {
            Map<String, Object> o = new LinkedHashMap<String, Object>();
            o.put("schema", 1L);
            o.put("localSeq", (long) localSeq);
            o.put("appliedSeq", (long) appliedSeq);
            o.put("lastPiVersion", (long) lastPiVersion);
            o.put("page", (long) page);
            o.put("themeColor", themeColor);
            o.put("savedAt", savedAtMs);
            o.put("state", state == null ? null : deepCopyMap(state));
            o.put("apps", deepCopyApps(apps));
            o.put("dirty", new ArrayList<Object>(dirtyFields));
            writeTextAtomic(localFile, MiniJson.stringify(o));
        } catch (Throwable ignored) {}
    }

    private void writePending() {
        try {
            writeTextAtomic(pendingFile, buildPendingJson());
        } catch (Throwable ignored) {}
    }

    private String buildPendingJson() {
        Map<String, Object> o = new LinkedHashMap<String, Object>();
        o.put("schema", 1L);
        o.put("seq", (long) localSeq);
        o.put("baseVersion", (long) lastPiVersion);
        o.put("savedAt", savedAtMs);
        o.put("page", (long) page);
        o.put("changed", new ArrayList<Object>(dirtyFields));
        o.put("state", state == null ? null : deepCopyMap(state));
        return MiniJson.stringify(o);
    }

    private Map<String, Object> readLocal() {
        try {
            String text = readTextLimited(localFile, MAX_SNAPSHOT_CHARS + 200_000);
            if (text == null || text.isEmpty()) return null;
            Map<String, Object> o = MiniJson.parseObject(text);
            return MiniJson.intOf(o.get("schema"), 0) == 1 ? o : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private Map<String, Object> readSnapshot() {
        try {
            snapshotSig = fileSignature(snapshotFile);
            String text = readTextLimited(snapshotFile, MAX_SNAPSHOT_CHARS);
            if (text == null || text.isEmpty()) return null;
            Map<String, Object> o = MiniJson.parseObject(text);
            if (MiniJson.intOf(o.get("schema"), 0) != 1) return null;
            if (normalizeState(o) == null) return null;
            return o;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int snapVersion(Map<String, Object> snap) {
        return Math.max(0, MiniJson.intOf(snap.get("version"), 0));
    }

    private static int snapAppliedSeq(Map<String, Object> snap) {
        return Math.max(0, MiniJson.intOf(snap.get("appliedSeq"), 0));
    }

    private static int snapPage(Map<String, Object> snap) {
        return clampPage(MiniJson.intOf(snap.get("page"), 0));
    }

    private static String readTextLimited(File file, int maxChars) {
        if (file == null || !file.isFile()) return null;
        if (file.length() > maxChars * 3L) return null;
        FileInputStream in = null;
        try {
            in = new FileInputStream(file);
            ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(file.length(), 1 << 20));
            byte[] buf = new byte[65536];
            int total = 0;
            int r;
            while ((r = in.read(buf)) >= 0) {
                total += r;
                if (total > maxChars * 3L) return null;
                out.write(buf, 0, r);
            }
            String s = new String(out.toByteArray(), StandardCharsets.UTF_8);
            return s.length() > maxChars ? null : s;
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (in != null) try { in.close(); } catch (IOException ignored) {}
        }
    }

    private static void writeTextAtomic(File file, String text) throws IOException {
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs() && !parent.isDirectory()) {
            throw new IOException("cannot create dir");
        }
        File tmp = new File(parent, file.getName() + ".tmp-" + System.nanoTime());
        FileOutputStream out = null;
        try {
            out = new FileOutputStream(tmp);
            out.write(text.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
            out.close();
            out = null;
            try {
                Files.move(tmp.toPath(), file.toPath(),
                        StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            if (out != null) try { out.close(); } catch (IOException ignored) {}
            if (tmp.exists()) try { tmp.delete(); } catch (Throwable ignored) {}
        }
    }

    // ------------------------------------------------------------------ normalization

    public static Map<String, Object> normalizeState(Object rawValue) {
        Map<String, Object> raw = MiniJson.asObject(rawValue);
        if (raw == null) return null;
        if (!raw.containsKey("avatar") && !raw.containsKey("wallpaper") && !raw.containsKey("pages")) return null;
        Object pagesValue = raw.get("pages");
        if (!(pagesValue instanceof List)) return null;

        String avatar = MiniJson.asString(raw.get("avatar"));
        if (!contains(AVATARS, avatar)) avatar = "roam";

        Map<String, Object> wall = normalizeWallpaper(raw.get("wallpaper"));

        List<Object> pages = new ArrayList<Object>();
        List<String> seen = new ArrayList<String>();
        List<Object> rawPages = MiniJson.asArray(pagesValue);
        int pageCount = Math.min(MAX_PAGES, rawPages == null ? 0 : rawPages.size());
        for (int p = 0; p < pageCount; p++) {
            List<Object> pageList = new ArrayList<Object>(PAGE_CELLS);
            List<Object> rawPage = MiniJson.asArray(rawPages.get(p));
            for (int i = 0; i < PAGE_CELLS; i++) {
                String cell = null;
                if (rawPage != null && i < rawPage.size()) {
                    String cand = MiniJson.asString(rawPage.get(i));
                    if (cand != null) cand = cand.trim();
                    if (cand != null && !cand.isEmpty() && cand.length() <= 256 && !seen.contains(cand)) {
                        seen.add(cand);
                        cell = cand;
                    }
                }
                pageList.add(cell);
            }
            pages.add(pageList);
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("schema", 1L);
        out.put("theme", "A");
        out.put("avatar", avatar);
        out.put("wallpaper", wall);
        out.put("pages", pages);
        return out;
    }

    private static Map<String, Object> normalizeWallpaper(Object value) {
        Map<String, Object> w = MiniJson.asObject(value);
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        if (w != null) {
            String kind = MiniJson.asString(w.get("kind"));
            if ("preset".equals(kind)) {
                String id = MiniJson.asString(w.get("id"));
                if (contains(PRESETS, id)) {
                    out.put("kind", "preset");
                    out.put("id", id);
                    return out;
                }
            } else if ("custom".equals(kind)) {
                String dataUrl = MiniJson.asString(w.get("dataUrl"));
                if (dataUrl != null) dataUrl = dataUrl.trim();
                if (dataUrl != null && dataUrl.startsWith("data:image/")
                        && dataUrl.length() <= MAX_WALLPAPER_DATA_URL) {
                    out.put("kind", "custom");
                    out.put("dataUrl", dataUrl);
                    String name = MiniJson.asString(w.get("name"));
                    if (name != null) name = name.trim();
                    if (name != null && !name.isEmpty()) {
                        out.put("name", name.length() > 80 ? name.substring(0, 80) : name);
                    }
                    return out;
                }
            }
        }
        out.put("kind", "preset");
        out.put("id", "coast");
        return out;
    }

    public static List<Object> normalizeApps(Object value) {
        List<Object> out = new ArrayList<Object>();
        List<Object> raw = MiniJson.asArray(value);
        if (raw == null) return out;
        List<String> seen = new ArrayList<String>();
        for (Object item : raw) {
            Map<String, Object> a = MiniJson.asObject(item);
            if (a == null) continue;
            String id = MiniJson.asString(a.get("id"));
            if (id == null) continue;
            id = id.trim();
            if (id.isEmpty() || id.length() > 256) continue;
            if ("pi.home.app".equals(id) || "roam.desktop.app".equals(id)) continue;
            if (seen.contains(id)) continue;
            seen.add(id);
            String title = MiniJson.asString(a.get("title"));
            if (title == null) title = "";
            title = title.trim();
            if (title.isEmpty()) title = id;
            if (title.length() > 200) title = title.substring(0, 200);
            boolean listed = !(a.get("listed") instanceof Boolean) || Boolean.TRUE.equals(a.get("listed"));
            Map<String, Object> entry = new LinkedHashMap<String, Object>();
            entry.put("id", id);
            entry.put("title", title);
            entry.put("listed", Boolean.valueOf(listed));
            out.add(entry);
            if (out.size() >= MAX_APPS) break;
        }
        return out;
    }

    /** Mirrors launcher-ui reconcilePages(raw pages, resolved app ids) for delta comparison. */
    public static List<Object> renderPagesForApps(Object pagesValue, List<Object> appList) {
        List<String> appIds = orderedLauncherAppIds(appList);
        List<String> valid = appIds;
        List<Object> pages = new ArrayList<Object>();
        List<String> seen = new ArrayList<String>();
        List<Object> rawPages = MiniJson.asArray(pagesValue);
        if (rawPages != null) {
            int limit = Math.min(MAX_PAGES, rawPages.size());
            for (int p = 0; p < limit; p++) {
                List<Object> page = new ArrayList<Object>(PAGE_CELLS);
                for (int i = 0; i < PAGE_CELLS; i++) page.add(null);
                List<Object> rp = MiniJson.asArray(rawPages.get(p));
                if (rp != null) {
                    for (int i = 0; i < PAGE_CELLS && i < rp.size(); i++) {
                        String id = MiniJson.asString(rp.get(i));
                        if (id == null) continue;
                        id = id.trim();
                        if (id.isEmpty() || !valid.contains(id) || seen.contains(id)) continue;
                        seen.add(id);
                        page.set(i, id);
                    }
                }
                pages.add(page);
            }
        }
        if (pages.isEmpty()) {
            List<Object> empty = new ArrayList<Object>(PAGE_CELLS);
            for (int i = 0; i < PAGE_CELLS; i++) empty.add(null);
            pages.add(empty);
        }
        for (String id : appIds) {
            if (seen.contains(id)) continue;
            seen.add(id);
            boolean placed = false;
            for (Object pageObj : pages) {
                List<Object> page = MiniJson.asArray(pageObj);
                if (page == null) continue;
                int slot = -1;
                for (int i = 0; i < PAGE_CELLS; i++) {
                    if (page.get(i) == null) { slot = i; break; }
                }
                if (slot >= 0 && pages.size() <= MAX_PAGES) {
                    page.set(slot, id);
                    placed = true;
                    break;
                }
            }
            if (!placed && pages.size() < MAX_PAGES) {
                List<Object> np = new ArrayList<Object>(PAGE_CELLS);
                for (int i = 0; i < PAGE_CELLS; i++) np.add(null);
                np.set(0, id);
                pages.add(np);
            }
        }
        List<Object> nonEmpty = new ArrayList<Object>();
        for (Object pageObj : pages) {
            List<Object> page = MiniJson.asArray(pageObj);
            boolean any = false;
            if (page != null) {
                for (Object v : page) if (v != null) { any = true; break; }
            }
            if (any) nonEmpty.add(pageObj);
        }
        if (nonEmpty.isEmpty()) {
            List<Object> empty = new ArrayList<Object>(PAGE_CELLS);
            for (int i = 0; i < PAGE_CELLS; i++) empty.add(null);
            nonEmpty.add(empty);
        }
        if (nonEmpty.size() > MAX_PAGES) nonEmpty = new ArrayList<Object>(nonEmpty.subList(0, MAX_PAGES));
        return nonEmpty;
    }

    /** Canonical Launcher default desktop for the given observed app list (no local state yet). */
    public static Map<String, Object> defaultStateForApps(List<Object> appList) {
        List<Object> pages = new ArrayList<Object>();
        List<Object> page = new ArrayList<Object>(PAGE_CELLS);
        for (int i = 0; i < PAGE_CELLS; i++) page.add(null);
        int slot = 0;
        for (String id : orderedLauncherAppIds(appList)) {
            if (slot >= PAGE_CELLS) {
                pages.add(page);
                page = new ArrayList<Object>(PAGE_CELLS);
                for (int i = 0; i < PAGE_CELLS; i++) page.add(null);
                slot = 0;
            }
            page.set(slot++, id);
        }
        pages.add(page);
        Map<String, Object> wall = new LinkedHashMap<String, Object>();
        wall.put("kind", "preset");
        wall.put("id", "coast");
        Map<String, Object> st = new LinkedHashMap<String, Object>();
        st.put("schema", 1L);
        st.put("theme", "A");
        st.put("avatar", "roam");
        st.put("wallpaper", wall);
        st.put("pages", pages);
        return st;
    }

    /** Mirrors launcher app list order: Coding, Settings, then other listed apps in registry order. */
    private static List<String> orderedLauncherAppIds(List<Object> appList) {
        List<String> ids = new ArrayList<String>();
        List<long[]> orders = new ArrayList<long[]>();
        List<String> seen = new ArrayList<String>();
        List<Object> list = appList == null ? new ArrayList<Object>() : appList;
        for (int index = 0; index < list.size(); index++) {
            Map<String, Object> a = MiniJson.asObject(list.get(index));
            if (a == null) continue;
            String id = MiniJson.asString(a.get("id"));
            if (id == null) continue;
            id = id.trim();
            if (id.isEmpty() || id.length() > 256 || seen.contains(id)) continue;
            seen.add(id);
            boolean listed = !(a.get("listed") instanceof Boolean) || Boolean.TRUE.equals(a.get("listed"));
            if (!listed || "pi.home.app".equals(id) || "roam.desktop.app".equals(id)) continue;
            int order = CODING_APP.equals(id) ? 0 : (SETTINGS_APP.equals(id) ? 1 : 50 + index);
            ids.add(id);
            orders.add(new long[]{order});
            if (ids.size() >= MAX_APPS) break;
        }
        if (!ids.contains(CODING_APP)) { ids.add(CODING_APP); orders.add(new long[]{0}); }
        if (!ids.contains(SETTINGS_APP)) { ids.add(SETTINGS_APP); orders.add(new long[]{1}); }
        // Stable insertion sort by order.
        for (int i = 1; i < ids.size(); i++) {
            String id = ids.get(i);
            long ord = orders.get(i)[0];
            int j = i - 1;
            while (j >= 0 && orders.get(j)[0] > ord) {
                ids.set(j + 1, ids.get(j));
                orders.set(j + 1, orders.get(j));
                j--;
            }
            ids.set(j + 1, id);
            orders.set(j + 1, new long[]{ord});
        }
        return ids;
    }

    public static List<Object> defaultApps() {
        List<Object> out = new ArrayList<Object>();
        Map<String, Object> coding = new LinkedHashMap<String, Object>();
        coding.put("id", CODING_APP);
        coding.put("title", "编程");
        coding.put("listed", Boolean.TRUE);
        out.add(coding);
        Map<String, Object> settings = new LinkedHashMap<String, Object>();
        settings.put("id", SETTINGS_APP);
        settings.put("title", "设置");
        settings.put("listed", Boolean.TRUE);
        out.add(settings);
        return out;
    }

    // ------------------------------------------------------------------ helpers

    private static boolean contains(String[] arr, String value) {
        if (value == null) return false;
        for (String s : arr) if (s.equals(value)) return true;
        return false;
    }

    public static boolean validThemeColor(String value) {
        return contains(THEME_COLORS, value);
    }

    private static int clampPage(int p) {
        if (p < 0) return 0;
        if (p > MAX_PAGES - 1) return MAX_PAGES - 1;
        return p;
    }

    private static long longOf(Object v, long fallback) {
        Long l = miniLong(v);
        return l == null ? fallback : l;
    }

    private static Long miniLong(Object v) {
        if (v instanceof Long) return (Long) v;
        if (v instanceof Integer) return ((Integer) v).longValue();
        if (v instanceof Double) {
            double d = (Double) v;
            if (!Double.isNaN(d) && !Double.isInfinite(d)) return (long) d;
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> deepCopyMap(Map<String, Object> in) {
        if (in == null) return null;
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        for (Map.Entry<String, Object> e : in.entrySet()) {
            Object v = e.getValue();
            if (v instanceof Map) out.put(e.getKey(), deepCopyMap((Map<String, Object>) v));
            else if (v instanceof List) out.put(e.getKey(), deepCopyList((List<Object>) v));
            else out.put(e.getKey(), v);
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> deepCopyList(List<Object> in) {
        if (in == null) return null;
        List<Object> out = new ArrayList<Object>(in.size());
        for (Object v : in) {
            if (v instanceof Map) out.add(deepCopyMap((Map<String, Object>) v));
            else if (v instanceof List) out.add(deepCopyList((List<Object>) v));
            else out.add(v);
        }
        return out;
    }

    private static List<Object> deepCopyApps(List<Object> in) {
        List<Object> out = new ArrayList<Object>();
        if (in == null) return out;
        for (Object o : in) out.add(deepCopyMap(MiniJson.asObject(o)));
        return out;
    }

    private static boolean sameJson(List<Object> a, List<Object> b) {
        return MiniJson.stringify(a).equals(MiniJson.stringify(b));
    }
}
