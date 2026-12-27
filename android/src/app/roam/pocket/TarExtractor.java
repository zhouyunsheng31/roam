package app.roam.pocket;

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPInputStream;

/**
 * Streaming tar.gz extractor for the bundled Linux rootfs payload.
 *
 * Pure Java (no Android classes) so it is exercised by host JVM tests.
 * Supports ustar, GNU long names/links and PAX path/linkpath/size records,
 * symlinks and hardlinks (copied if the filesystem refuses links), rejects
 * path traversal and symlink-parent writes, and applies executable bits.
 *
 * Hot-path note (0.2.1 startup): every tar entry used to run two
 * getCanonicalPath() calls, extra exists/isDirectory/isSymbolicLink stats and
 * three chmod calls. The canonicalize calls alone walked every path component
 * of 41k files. Paths are now validated lexically once (normalizeTarPath) and
 * the extractor tracks which directories/symlinks it created, so only real
 * directory creation and one chmod for executable files hit the filesystem.
 */
public final class TarExtractor {
    private static final int BLOCK = 512;
    private static final int INPUT_BUFFER = 64 * 1024;

    public interface ProgressListener {
        void onProgress(long bytesRead, int filesExtracted);
    }

    public interface CancelCheck {
        boolean isCancelled();
    }

    public static final class ExtractResult {
        public final int files;
        public final int symlinks;
        public final long bytesRead;

        ExtractResult(int files, int symlinks, long bytesRead) {
            this.files = files;
            this.symlinks = symlinks;
            this.bytesRead = bytesRead;
        }
    }

    private static final class PaxValues {
        String path;
        String linkPath;
        Long size;
    }

    /** What the extractor itself has created under destDir (all rel paths normalized). */
    private static final class DestState {
        final File destDir;
        final Set<String> dirs = new HashSet<String>();
        final Set<String> symlinks = new HashSet<String>();
        final Set<String> files = new HashSet<String>();

        DestState(File destDir) throws IOException {
            this.destDir = destDir;
            Path dp = destDir.toPath();
            if (Files.isSymbolicLink(dp)) {
                throw new IOException("extract destination is a symlink");
            }
            if (!destDir.exists() && !destDir.mkdirs() && !destDir.isDirectory()) {
                throw new IOException("cannot create extract dir");
            }
            if (!destDir.isDirectory()) throw new IOException("extract destination is not a directory");
            // The fast path tracks only entries created by this extraction and
            // does not re-canonicalize every path: require a new/empty directory
            // so no pre-existing symlink or conflicting file can be present.
            String[] existing = destDir.list();
            if (existing == null) throw new IOException("cannot list extract destination");
            if (existing.length != 0) {
                throw new IOException("extract destination is not empty");
            }
        }

        boolean knownNonDir(String rel) {
            return symlinks.contains(rel) || files.contains(rel);
        }

        /** Create parent components of rel as real directories, never through a symlink. */
        void ensureParent(String rel) throws IOException {
            int slash = rel.lastIndexOf('/');
            if (slash <= 0) return;
            String parent = rel.substring(0, slash);
            if (dirs.contains(parent)) return;
            int idx = 0;
            while (true) {
                int next = parent.indexOf('/', idx);
                String part = next < 0 ? parent.substring(idx) : parent.substring(idx, next);
                String cur = next < 0 ? parent : parent.substring(0, next);
                if (dirs.contains(cur)) {
                    if (next < 0) break;
                    idx = next + 1;
                    continue;
                }
                if (knownNonDir(cur)) {
                    throw new IOException("non-directory parent in tar: " + cur);
                }
                Path p = new File(destDir, cur).toPath();
                if (Files.isSymbolicLink(p)) {
                    throw new IOException("refusing write through pre-existing symlink parent: " + cur);
                }
                if (!Files.isDirectory(p)) {
                    File d = p.toFile();
                    if (!d.mkdir() && !d.isDirectory()) {
                        throw new IOException("cannot create directory in rootfs: " + cur);
                    }
                }
                dirs.add(cur);
                if (next < 0) break;
                idx = next + 1;
            }
        }
    }

    private static final class Reader {
        private final InputStream in;
        private final byte[] buf = new byte[INPUT_BUFFER];
        private final CancelCheck cancel;
        long bytesRead = 0;

        Reader(InputStream in, CancelCheck cancel) {
            this.in = in;
            this.cancel = cancel;
        }

        private void checkCancel() throws IOException {
            if (cancel != null && cancel.isCancelled()) {
                throw new IOException("extract-cancelled");
            }
        }

        int read(byte[] b, int off, int len) throws IOException {
            checkCancel();
            int n = in.read(b, off, len);
            if (n > 0) bytesRead += n;
            return n;
        }

        boolean readBlock(byte[] block) throws IOException {
            int off = 0;
            while (off < BLOCK) {
                int n = read(block, off, BLOCK - off);
                if (n < 0) {
                    if (off == 0) return false;
                    throw new EOFException("truncated tar header");
                }
                off += n;
            }
            return true;
        }

        byte[] readPayload(long size) throws IOException {
            if (size < 0 || size > 64L * 1024 * 1024) {
                throw new IOException("tar metadata too large");
            }
            byte[] data = new byte[(int) size];
            int off = 0;
            while (off < data.length) {
                int n = read(data, off, data.length - off);
                if (n < 0) throw new EOFException("truncated tar payload");
                off += n;
            }
            skipPadding(size);
            return data;
        }

        void skip(long size) throws IOException {
            long remaining = size;
            while (remaining > 0) {
                int want = (int) Math.min(buf.length, remaining);
                int n = read(buf, 0, want);
                if (n < 0) throw new EOFException("truncated tar data");
                remaining -= n;
            }
            skipPadding(size);
        }

        private void skipPadding(long size) throws IOException {
            long pad = (BLOCK - (size % BLOCK)) % BLOCK;
            if (pad == 0) return;
            int off = 0;
            while (off < pad) {
                int n = read(buf, 0, (int) pad - off);
                if (n < 0) throw new EOFException("truncated tar padding");
                if (off == 0 && n < pad) {
                    // fall through; rare small padding, read the rest
                }
                off += n;
            }
        }

        void copyTo(OutputStream out, long size) throws IOException {
            long remaining = size;
            while (remaining > 0) {
                int want = (int) Math.min(buf.length, remaining);
                int n = read(buf, 0, want);
                if (n < 0) throw new EOFException("truncated tar file data");
                out.write(buf, 0, n);
                remaining -= n;
                checkCancel();
            }
            skipPadding(size);
        }
    }

    private TarExtractor() {}

    public static ExtractResult extractGzip(InputStream gzInput, File destDir,
                                            ProgressListener listener, CancelCheck cancel) throws IOException {
        GZIPInputStream gzip = new GZIPInputStream(gzInput, INPUT_BUFFER);
        try {
            return extractTar(gzip, destDir, listener, cancel, null);
        } finally {
            try { gzip.close(); } catch (IOException ignored) {}
        }
    }

    /**
     * Extract only the selected paths (relative, normalized) from a tar.gz and stop
     * reading as soon as every wanted path was seen. Payload builds place the small
     * Pi upgrade set at the start of the tar so upgrades do not scan/write the whole
     * rootfs and no duplicate archive is shipped in the APK.
     */
    public static ExtractResult extractSelectedGzip(InputStream gzInput, File destDir,
                                                    Set<String> wantedPaths,
                                                    ProgressListener listener, CancelCheck cancel) throws IOException {
        Set<String> wanted = new HashSet<String>();
        if (wantedPaths != null) {
            for (String p : wantedPaths) {
                String n = normalizeTarPath(p);
                if (n != null) wanted.add(n);
            }
        }
        if (wanted.isEmpty()) throw new IOException("no selected tar paths requested");
        GZIPInputStream gzip = new GZIPInputStream(gzInput, INPUT_BUFFER);
        try {
            return extractTar(gzip, destDir, listener, cancel, wanted);
        } finally {
            try { gzip.close(); } catch (IOException ignored) {}
        }
    }

    public static ExtractResult extractTar(InputStream tarInput, File destDir,
                                           ProgressListener listener, CancelCheck cancel) throws IOException {
        return extractTar(tarInput, destDir, listener, cancel, null);
    }

    private static ExtractResult extractTar(InputStream tarInput, File destDir,
                                            ProgressListener listener, CancelCheck cancel,
                                            Set<String> wanted) throws IOException {
        DestState dest = new DestState(destDir);
        BufferedInputStream bin = new BufferedInputStream(tarInput, INPUT_BUFFER);
        Reader r = new Reader(bin, cancel);
        byte[] header = new byte[BLOCK];
        Map<String, String> globalPax = new HashMap<String, String>();
        PaxValues pax = new PaxValues();
        String longName = null;
        String longLink = null;
        int files = 0;
        int symlinkCount = 0;
        long lastReport = 0;
        List<String[]> deferredLinks = new ArrayList<String[]>();
        Set<String> found = wanted == null ? null : new HashSet<String>();

        while (true) {
            if (!r.readBlock(header)) break;
            if (isZeroBlock(header)) break;
            verifyChecksum(header);

            char type = (char) (header[156] & 0xFF);
            long size = parseNumber(header, 124, 12);
            int mode = (int) parseNumber(header, 100, 8);

            if (type == 'x' || type == 'g' || type == 'L' || type == 'K') {
                long metaSize = size;
                if (pax.size != null && (type == 'x' || type == 'g')) metaSize = pax.size;
                byte[] data = r.readPayload(metaSize);
                if (type == 'x') {
                    parsePax(data, pax);
                } else if (type == 'g') {
                    PaxValues tmp = new PaxValues();
                    parsePax(data, tmp);
                    if (tmp.path != null) globalPax.put("path", tmp.path);
                    if (tmp.linkPath != null) globalPax.put("linkpath", tmp.linkPath);
                } else if (type == 'L') {
                    longName = cString(data, 0, data.length);
                } else {
                    longLink = cString(data, 0, data.length);
                }
                continue;
            }

            String name = parseName(header);
            if (longName != null) name = longName;
            if (globalPax.containsKey("path")) name = globalPax.get("path");
            if (pax.path != null) name = pax.path;

            String linkName = cString(header, 157, 100);
            if (longLink != null) linkName = longLink;
            if (globalPax.containsKey("linkpath")) linkName = globalPax.get("linkpath");
            if (pax.linkPath != null) linkName = pax.linkPath;

            long dataSize = size;
            if (pax.size != null) dataSize = pax.size;

            longName = null;
            longLink = null;
            pax = new PaxValues();

            if (name == null || name.length() == 0) {
                if (dataSize > 0) r.skip(dataSize);
                continue;
            }

            // Normalize and validate entry path before touching the filesystem.
            String rel = normalizeTarPath(name);
            if (rel == null) {
                if (dataSize > 0) r.skip(dataSize);
                continue;
            }
            if (wanted != null && !wanted.contains(rel)) {
                if (dataSize > 0) r.skip(dataSize);
                continue;
            }

            if (type == '5') {
                if (dest.knownNonDir(rel)) {
                    throw new IOException("tar directory collides with file: " + rel);
                }
                dest.ensureParent(rel);
                File d = new File(destDir, rel);
                if (!dest.dirs.contains(rel)) {
                    Path dp = d.toPath();
                    if (Files.isSymbolicLink(dp)) {
                        throw new IOException("refusing directory through symlink: " + rel);
                    }
                    if (!Files.isDirectory(dp) && !d.mkdir() && !d.isDirectory()) {
                        throw new IOException("cannot create directory in rootfs: " + rel);
                    }
                    dest.dirs.add(rel);
                }
                // Match the previous extractor's owner rwx directory permissions
                // (umask on Android may otherwise make created dirs 0700).
                d.setExecutable(true, true);
                d.setReadable(true, true);
                d.setWritable(true, true);
                if (dataSize > 0) r.skip(dataSize);
                files++;
            } else if (type == '0' || type == 0) {
                dest.ensureParent(rel);
                File target = new File(destDir, rel);
                if (dest.dirs.contains(rel) || target.isDirectory()) {
                    throw new IOException("tar file collides with directory: " + rel);
                }
                if (dest.knownNonDir(rel)) {
                    // Replace an earlier duplicate entry without following a symlink
                    // or mutating the inode behind an earlier hardlink.
                    Files.deleteIfExists(target.toPath());
                }
                boolean hadExec = dest.files.contains(rel);
                dest.symlinks.remove(rel);
                FileOutputStream out = new FileOutputStream(target, false);
                try {
                    r.copyTo(out, dataSize);
                } finally {
                    out.close();
                }
                boolean exec = (mode & 0111) != 0;
                if (exec) {
                    target.setExecutable(true, true);
                } else if (hadExec) {
                    target.setExecutable(false, true);
                }
                dest.files.add(rel);
                files++;
            } else if (type == '2') {
                if (linkName == null || linkName.length() == 0 || linkName.indexOf('\0') >= 0) {
                    throw new IOException("invalid symlink target");
                }
                dest.ensureParent(rel);
                if (dest.dirs.contains(rel)) {
                    throw new IOException("tar symlink collides with directory: " + rel);
                }
                File target = new File(destDir, rel);
                Path targetPath = target.toPath();
                if (dest.knownNonDir(rel)) Files.deleteIfExists(targetPath);
                try {
                    Files.createSymbolicLink(targetPath, Paths.get(linkName));
                } catch (UnsupportedOperationException e) {
                    throw new IOException("symlinks unsupported by filesystem");
                }
                dest.symlinks.add(rel);
                dest.files.remove(rel);
                symlinkCount++;
                files++;
                if (dataSize > 0) r.skip(dataSize);
            } else if (type == '1') {
                if (linkName == null || linkName.length() == 0) throw new IOException("missing hardlink target");
                String linkRel = normalizeTarPath(linkName);
                if (linkRel == null) throw new IOException("invalid hardlink target");
                boolean sourceReady = dest.files.contains(linkRel)
                        && !dest.symlinks.contains(linkRel);
                if (!sourceReady) {
                    // GNU tar may list a hardlink before its target: resolve after the loop.
                    deferredLinks.add(new String[]{rel, linkRel, String.valueOf(mode)});
                } else {
                    createHardlink(dest, rel, linkRel, mode);
                    files++;
                }
                if (dataSize > 0) r.skip(dataSize);
            } else {
                if (wanted != null) {
                    if (dataSize > 0) r.skip(dataSize);
                    found.add(rel);
                    if (found.size() >= wanted.size()) break;
                    continue;
                }
                // Device nodes, fifos, unknown metadata: not usable in an app sandbox.
                if (dataSize > 0) r.skip(dataSize);
            }

            if (wanted != null) {
                found.add(rel);
                if (found.size() >= wanted.size()) break;
            }
            if (listener != null && (files % 64 == 0 || r.bytesRead - lastReport >= 1024 * 1024)) {
                lastReport = r.bytesRead;
                listener.onProgress(r.bytesRead, files);
            }
        }
        if (!deferredLinks.isEmpty()) {
            List<String[]> pending = deferredLinks;
            for (int pass = 0; pass < 8 && !pending.isEmpty(); pass++) {
                List<String[]> next = new ArrayList<String[]>();
                for (String[] item : pending) {
                    if (!dest.files.contains(item[1]) || dest.symlinks.contains(item[1])) {
                        next.add(item);
                    } else {
                        createHardlink(dest, item[0], item[1], Integer.parseInt(item[2]));
                        files++;
                    }
                }
                if (next.size() == pending.size()) break;
                pending = next;
            }
            if (!pending.isEmpty()) throw new IOException("hardlink target missing");
        }
        if (listener != null) listener.onProgress(r.bytesRead, files);
        return new ExtractResult(files, symlinkCount, r.bytesRead);
    }

    private static void createHardlink(DestState dest, String rel, String linkRel, int mode)
            throws IOException {
        dest.ensureParent(rel);
        if (dest.dirs.contains(rel)) {
            throw new IOException("tar hardlink collides with directory: " + rel);
        }
        File source = new File(dest.destDir, linkRel);
        File target = new File(dest.destDir, rel);
        Path tp = target.toPath();
        if (dest.knownNonDir(rel)) Files.deleteIfExists(tp);
        try {
            Files.createLink(tp, source.toPath());
        } catch (IOException e) {
            Files.copy(source.toPath(), tp, StandardCopyOption.REPLACE_EXISTING);
        }
        if ((mode & 0111) != 0) target.setExecutable(true, true);
        dest.symlinks.remove(rel);
        dest.files.add(rel);
    }

    private static boolean isZeroBlock(byte[] block) {
        for (int i = 0; i < BLOCK; i++) if (block[i] != 0) return false;
        return true;
    }

    private static void verifyChecksum(byte[] header) throws IOException {
        long expected = parseNumber(header, 148, 8);
        long sum = 0;
        for (int i = 0; i < BLOCK; i++) {
            if (i >= 148 && i < 156) sum += ' '; else sum += (header[i] & 0xFF);
        }
        if (expected != sum) throw new IOException("tar header checksum mismatch");
    }

    private static String parseName(byte[] header) {
        String name = cString(header, 0, 100);
        // POSIX ustar prefix field
        if (header[257] == 'u' && header[258] == 's' && header[259] == 't' && header[260] == 'a'
                && header[261] == 'r') {
            String prefix = cString(header, 345, 155);
            if (prefix.length() > 0) return prefix + "/" + name;
        }
        return name;
    }

    private static String cString(byte[] data, int off, int len) {
        int end = off;
        int max = Math.min(data.length, off + len);
        while (end < max && data[end] != 0) end++;
        return new String(data, off, end - off, StandardCharsets.UTF_8);
    }

    private static long parseNumber(byte[] data, int off, int len) throws IOException {
        if (len > 0 && (data[off] & 0x80) != 0) {
            // GNU base-256 encoding (positive values only are expected in an app payload).
            long value = data[off] & 0x7F;
            for (int i = 1; i < len; i++) {
                value = (value << 8) | (data[off + i] & 0xFF);
            }
            return value;
        }
        long value = 0;
        int i = off;
        int end = off + len;
        while (i < end && (data[i] == ' ' || data[i] == 0)) i++;
        boolean any = false;
        while (i < end) {
            byte b = data[i];
            if (b == 0 || b == ' ') break;
            if (b < '0' || b > '7') throw new IOException("bad tar number");
            value = (value << 3) + (b - '0');
            any = true;
            i++;
        }
        return any ? value : 0;
    }

    private static void parsePax(byte[] data, PaxValues out) {
        int pos = 0;
        while (pos < data.length) {
            int sp = pos;
            while (sp < data.length && data[sp] != ' ') sp++;
            if (sp >= data.length) break;
            int recordLen;
            try {
                recordLen = Integer.parseInt(new String(data, pos, sp - pos, StandardCharsets.US_ASCII));
            } catch (NumberFormatException e) {
                break;
            }
            if (recordLen <= 0 || pos + recordLen > data.length) break;
            int lineEnd = pos + recordLen;
            int eq = sp + 1;
            while (eq < lineEnd && data[eq] != '=') eq++;
            if (eq >= lineEnd) break;
            String key = new String(data, sp + 1, eq - (sp + 1), StandardCharsets.UTF_8);
            int valEnd = lineEnd;
            if (valEnd > eq + 1 && data[valEnd - 1] == '\n') valEnd--;
            String val = new String(data, eq + 1, valEnd - (eq + 1), StandardCharsets.UTF_8);
            if ("path".equals(key)) out.path = val;
            else if ("linkpath".equals(key)) out.linkPath = val;
            else if ("size".equals(key)) {
                try { out.size = Long.parseLong(val.trim()); } catch (NumberFormatException ignored) {}
            }
            pos = lineEnd;
        }
    }

    /** Returns a safe relative path with '/' separators, or null when unsafe/empty. */
    static String normalizeTarPath(String raw) {
        if (raw == null) return null;
        String s = raw.replace('\\', '/');
        while (s.startsWith("./")) s = s.substring(2);
        while (s.startsWith("/")) s = s.substring(1);
        if (s.length() == 0 || s.equals(".")) return null;
        String[] parts = s.split("/");
        StringBuilder out = new StringBuilder();
        for (String part : parts) {
            if (part.length() == 0 || part.equals(".")) continue;
            if (part.equals("..")) return null;
            if (part.indexOf('\0') >= 0) return null;
            if (out.length() > 0) out.append('/');
            out.append(part);
        }
        if (out.length() == 0) return null;
        return out.toString();
    }
}
