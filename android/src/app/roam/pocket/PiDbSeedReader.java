package app.roam.pocket;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Read-only, dependency-free seed reader for the existing Pi desktop state
 * (upgrade first launch fallback when no instant mirror exists yet).
 *
 * Why not android.database.sqlite.SQLiteDatabase:
 *  - the table is STRICT WITHOUT ROWID (SQLite 3.37+); older Android system
 *    SQLite cannot parse STRICT, and CursorWindow cannot hold a >2 MB custom
 *    wallpaper state row;
 *  - Android's default DatabaseErrorHandler may delete a database it considers
 *    corrupt. This reader opens the database strictly read-only with
 *    RandomAccessFile("r") and never creates, writes, locks, checkpoints or
 *    deletes any database/WAL/SHM file.
 *
 * It parses the SQLite file format directly: page 1 sqlite_master to find the
 * root page of "pi.home.state-store:pi.home.state", then the b-tree records
 * (table or index b-tree; index for WITHOUT ROWID), assembling overflow pages
 * for large values, and overlaying the latest committed frames from the -wal
 * file if present (uncommitted trailing frames are ignored). Only the UTF-8
 * text `state` JSON of the newest row is returned; anything malformed yields
 * null so the caller falls back safely.
 */
public final class PiDbSeedReader implements InstantStateStore.SeedProvider {
    public static final String TABLE_NAME = "pi.home.state-store:pi.home.state";
    private static final int MAX_STATE_CHARS = 6_000_000;
    private static final int MAX_PAYLOAD_BYTES = 8_000_000;

    private final File homeDir;

    public PiDbSeedReader(File homeDir) {
        this.homeDir = homeDir;
    }

    public File dbFile() {
        return new File(new File(new File(new File(homeDir, ".pi"), "roam"), "server"), "store.sqlite");
    }

    @Override
    public String providePiHomeStateJson() {
        try {
            return readSeed(dbFile());
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Public for host tests: read seed JSON from an explicit store.sqlite path (read-only). */
    public static String readSeed(File db) {
        if (db == null || !db.isFile() || db.length() < 512) return null;
        try {
            return new Reader(db).run();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static final class Reader {
        final File dbFile;
        final RandomAccessFile db;
        final RandomAccessFile wal;
        final Map<Integer, Long> walPages = new HashMap<Integer, Long>();
        final int pageSize;
        final int usable;
        final int reserved;
        final int encoding;

        Reader(File dbFile) throws IOException {
            this.dbFile = dbFile;
            RandomAccessFile d = new RandomAccessFile(dbFile, "r");
            RandomAccessFile w = null;
            int ps;
            int rs;
            int res;
            int enc;
            try {
                byte[] h = new byte[100];
                d.readFully(h);
                if (!startsWith(h, "SQLite format 3\0")) throw new IOException("not sqlite");
                ps = ((h[16] & 0xff) << 8) | (h[17] & 0xff);
                if (ps == 1) ps = 65536;
                if (ps < 512 || ps > 65536 || (ps & (ps - 1)) != 0) throw new IOException("bad page size");
                res = h[20] & 0xff;
                usable = ps - res;
                if (usable < 480) throw new IOException("bad usable size");
                enc = ((h[56] & 0xff) << 24) | ((h[57] & 0xff) << 16) | ((h[58] & 0xff) << 8) | (h[59] & 0xff);
                if (enc == 0) enc = 1;
                if (enc != 1) throw new IOException("unsupported sqlite encoding");
            } catch (IOException e) {
                try { d.close(); } catch (IOException ignored) {}
                throw e;
            }
            this.db = d;
            this.pageSize = ps;
            this.reserved = res;
            this.encoding = enc;
            try {
                File walFile = new File(dbFile.getPath() + "-wal");
                if (walFile.isFile() && walFile.length() >= 32) {
                    w = new RandomAccessFile(walFile, "r");
                    if (!parseWal(w, walFile.length())) {
                        w.close();
                        w = null;
                        walPages.clear();
                    }
                }
            } catch (Throwable walErr) {
                if (w != null) try { w.close(); } catch (IOException ignored) {}
                w = null;
                walPages.clear();
            }
            this.wal = w;
        }

        void close() {
            try { db.close(); } catch (IOException ignored) {}
            if (wal != null) try { wal.close(); } catch (IOException ignored) {}
        }

        boolean parseWal(RandomAccessFile w, long len) throws IOException {
            byte[] h = new byte[32];
            w.seek(0);
            w.readFully(h);
            int magic = be32(h, 0);
            if (magic != 0x377f0682 && magic != 0x377f0683) return false;
            int version = be32(h, 4);
            if (version != 3007000) return false;
            int wps = be32(h, 8);
            if (wps != pageSize) return false;
            boolean bigEndianWords = (magic & 1) == 1; // magic LSB 1 -> big-endian checksum words
            int[] hchk = walChecksum(h, 0, 24, 0, 0, bigEndianWords);
            if (hchk[0] != be32(h, 24) || hchk[1] != be32(h, 28)) return false; // corrupted WAL header -> ignore WAL
            byte[] salts = new byte[8];
            System.arraycopy(h, 16, salts, 0, 8);
            Map<Integer, Long> pending = new HashMap<Integer, Long>();
            long pos = 32;
            long frameSize = 24L + pageSize;
            byte[] pageBuf = new byte[pageSize];
            while (pos + frameSize <= len) {
                byte[] fh = new byte[24];
                w.seek(pos);
                w.readFully(fh);
                for (int i = 0; i < 8; i++) {
                    if (fh[8 + i] != salts[i]) return true;
                }
                int pgno = be32(fh, 0);
                int dbSize = be32(fh, 4);
                if (pgno <= 0) return true;
                w.seek(pos + 24);
                w.readFully(pageBuf);
                int[] chk = walChecksum(fh, 0, 8, hchk[0], hchk[1], bigEndianWords);
                chk = walChecksum(pageBuf, 0, pageSize, chk[0], chk[1], bigEndianWords);
                if (chk[0] != be32(fh, 16) || chk[1] != be32(fh, 20)) {
                    // Checksum mismatch or torn frame: stop at the last fully valid committed transaction.
                    return true;
                }
                hchk = chk;
                pending.put(pgno, pos + 24);
                if (dbSize > 0) {
                    walPages.putAll(pending);
                    pending.clear();
                }
                pos += frameSize;
            }
            // Trailing uncommitted or truncated frames are intentionally ignored.
            return true;
        }

        /** SQLite WAL checksum (same rolling s0/s1 algorithm; words read in the magic's endianness). */
        static int[] walChecksum(byte[] data, int off, int len, int s0, int s1, boolean bigEndian) {
            for (int i = 0; i + 8 <= len; i += 8) {
                int x0;
                int x1;
                if (bigEndian) {
                    x0 = be32(data, off + i);
                    x1 = be32(data, off + i + 4);
                } else {
                    x0 = le32(data, off + i);
                    x1 = le32(data, off + i + 4);
                }
                s0 += x0 + s1;
                s1 += x1 + s0;
            }
            return new int[]{s0, s1};
        }

        String run() throws IOException {
            try {
                long root = findTableRoot();
                if (root <= 0) return null;
                List<String> states = new ArrayList<String>();
                List<long[]> seqs = new ArrayList<long[]>();
                Set<Integer> visited = new HashSet<Integer>();
                walkTree((int) root, visited, states, seqs, 0);
                if (states.isEmpty()) return null;
                int best = 0;
                long bestSeq = Long.MIN_VALUE;
                for (int i = 0; i < states.size(); i++) {
                    long s = seqs.get(i)[0];
                    if (s >= bestSeq) { bestSeq = s; best = i; }
                }
                String chosen = states.get(best);
                if (chosen == null || chosen.isEmpty() || chosen.length() > MAX_STATE_CHARS) return null;
                return chosen;
            } finally {
                close();
            }
        }

        long findTableRoot() throws IOException {
            List<Object[]> rows = new ArrayList<Object[]>();
            Set<Integer> visited = new HashSet<Integer>();
            walkSchemaPage(1, visited, rows, 0);
            for (Object[] cols : rows) {
                if (cols.length < 5) continue;
                String type = cols[0] instanceof String ? (String) cols[0] : null;
                String name = cols[1] instanceof String ? (String) cols[1] : null;
                if ("table".equals(type) && TABLE_NAME.equals(name)) {
                    Object rp = cols[3];
                    if (rp instanceof Long) return (Long) rp;
                }
            }
            return -1;
        }

        void walkSchemaPage(int pgno, Set<Integer> visited, List<Object[]> rows, int depth) throws IOException {
            if (depth > 32 || pgno <= 0 || !visited.add(pgno)) return;
            byte[] page = readPage(pgno);
            int base = pgno == 1 ? 100 : 0;
            int type = page[base] & 0xff;
            int cells = be16(page, base + 3);
            if (type == 0x0d) { // leaf table
                for (int i = 0; i < cells; i++) {
                    int off = be16(page, base + 8 + i * 2);
                    Object[] rec = decodeTableLeafCell(page, off, pgno);
                    if (rec != null) rows.add(rec);
                }
            } else if (type == 0x05) { // interior table
                for (int i = 0; i < cells; i++) {
                    int off = be16(page, base + 12 + i * 2);
                    int child = be32(page, off);
                    walkSchemaPage(child, visited, rows, depth + 1);
                }
                int right = be32(page, base + 8);
                walkSchemaPage(right, visited, rows, depth + 1);
            }
        }

        Object[] decodeTableLeafCell(byte[] page, int off, int pgno) throws IOException {
            int[] p = new int[]{off};
            long payloadSize = readVarint(page, p);
            if (payloadSize < 0 || payloadSize > MAX_PAYLOAD_BYTES) return null;
            readVarint(page, p); // rowid
            byte[] payload = readPayload(page, p[0], (int) payloadSize, true);
            return decodeRecord(payload);
        }

        void walkTree(int pgno, Set<Integer> visited, List<String> states, List<long[]> seqs, int depth) throws IOException {
            if (depth > 32 || pgno <= 0 || !visited.add(pgno)) return;
            byte[] page = readPage(pgno);
            int base = pgno == 1 ? 100 : 0;
            int type = page[base] & 0xff;
            int cells = be16(page, base + 3);
            if (type == 0x0a) { // leaf index (WITHOUT ROWID table)
                for (int i = 0; i < cells; i++) {
                    int off = be16(page, base + 8 + i * 2);
                    Object[] rec = decodeIndexCell(page, off, false);
                    if (rec != null) collectState(rec, states, seqs);
                }
            } else if (type == 0x02) { // interior index
                for (int i = 0; i < cells; i++) {
                    int off = be16(page, base + 12 + i * 2);
                    int child = be32(page, off);
                    Object[] rec = decodeIndexCell(page, off + 4, true);
                    if (rec != null) collectState(rec, states, seqs);
                    walkTree(child, visited, states, seqs, depth + 1);
                }
                int right = be32(page, base + 8);
                walkTree(right, visited, states, seqs, depth + 1);
            } else if (type == 0x0d) { // regular rowid table fallback
                for (int i = 0; i < cells; i++) {
                    int off = be16(page, base + 8 + i * 2);
                    Object[] rec = decodeTableLeafCell(page, off, pgno);
                    if (rec != null) collectState(rec, states, seqs);
                }
            } else if (type == 0x05) { // interior table fallback
                for (int i = 0; i < cells; i++) {
                    int off = be16(page, base + 12 + i * 2);
                    int child = be32(page, off);
                    walkTree(child, visited, states, seqs, depth + 1);
                }
                int right = be32(page, base + 8);
                walkTree(right, visited, states, seqs, depth + 1);
            }
        }

        Object[] decodeIndexCell(byte[] page, int off, boolean hasChildPrefix) throws IOException {
            int[] p = new int[]{off};
            long payloadSize = readVarint(page, p);
            if (payloadSize < 0 || payloadSize > MAX_PAYLOAD_BYTES) return null;
            byte[] payload = readPayload(page, p[0], (int) payloadSize, false);
            return decodeRecord(payload);
        }

        void collectState(Object[] rec, List<String> states, List<long[]> seqs) {
            if (rec == null || rec.length < 2) return;
            String state = null;
            long seq = Long.MIN_VALUE;
            for (Object v : rec) {
                if (v instanceof String) {
                    String str = (String) v;
                    if (str.startsWith("{") && (state == null || str.length() > state.length())) state = str;
                } else if (v instanceof Long) {
                    long n = (Long) v;
                    if (n > seq) seq = n;
                }
            }
            if (state == null || state.isEmpty()) return;
            states.add(state);
            seqs.add(new long[]{seq == Long.MIN_VALUE ? 0L : seq});
        }

        /** Reads the payload bytes (local part + overflow chain) from the page at p[0]. */
        byte[] readPayload(byte[] page, int start, int payloadSize, boolean tableLeaf) throws IOException {
            int maxLocal;
            int minLocal;
            if (tableLeaf) {
                maxLocal = usable - 35;
                minLocal = ((usable - 12) * 32 / 255) - 23;
            } else {
                maxLocal = ((usable - 12) * 64 / 255) - 23;
                minLocal = ((usable - 12) * 32 / 255) - 23;
            }
            if (minLocal < 0) minLocal = 0;
            int local;
            if (payloadSize <= maxLocal) {
                local = payloadSize;
            } else {
                int surplus = (payloadSize - minLocal) % (usable - 4);
                local = minLocal + surplus;
                if (local > maxLocal) local = minLocal;
            }
            if (local < 0 || local > payloadSize || start + local > page.length) throw new IOException("bad payload bounds");
            byte[] out = new byte[payloadSize];
            System.arraycopy(page, start, out, 0, local);
            int done = local;
            if (done < payloadSize) {
                if (start + local + 4 > page.length) throw new IOException("missing overflow pointer");
                int next = be32(page, start + local);
                int guard = 0;
                while (done < payloadSize && next > 0) {
                    if (++guard > 100000) throw new IOException("overflow loop");
                    byte[] op = readPage(next);
                    int chunk = Math.min(payloadSize - done, usable - 4);
                    if (chunk <= 0) throw new IOException("bad overflow");
                    System.arraycopy(op, 4, out, done, chunk);
                    done += chunk;
                    next = be32(op, 0);
                }
                if (done != payloadSize) throw new IOException("incomplete overflow payload");
            }
            return out;
        }

        Object[] decodeRecord(byte[] payload) {
            try {
                int[] p = new int[]{0};
                long headerSize = readVarint(payload, p);
                if (headerSize < 1 || headerSize > payload.length) return null;
                int headerEnd = (int) headerSize;
                List<Long> types = new ArrayList<Long>();
                while (p[0] < headerEnd) {
                    long st = readVarint(payload, p);
                    types.add(st);
                }
                if (p[0] != headerEnd) return null;
                Object[] values = new Object[types.size()];
                int dataPos = headerEnd;
                for (int i = 0; i < types.size(); i++) {
                    long st = types.get(i);
                    int len = serialTypeLength(st);
                    if (len < 0 || dataPos + len > payload.length) return null;
                    if (st == 0 || st == 10 || st == 11) {
                        values[i] = null;
                    } else if (st >= 1 && st <= 6) {
                        long v = 0;
                        for (int k = 0; k < len; k++) v = (v << 8) | (payload[dataPos + k] & 0xff);
                        // sign extend
                        if (len < 8) {
                            long signBit = 1L << (len * 8 - 1);
                            if ((v & signBit) != 0) v |= (-1L << (len * 8));
                        }
                        values[i] = Long.valueOf(v);
                    } else if (st == 7) {
                        long bits = 0;
                        for (int k = 0; k < 8; k++) bits = (bits << 8) | (payload[dataPos + k] & 0xff);
                        values[i] = Double.valueOf(Double.longBitsToDouble(bits));
                    } else if (st == 8) {
                        values[i] = Long.valueOf(0);
                    } else if (st == 9) {
                        values[i] = Long.valueOf(1);
                    } else if (st >= 12 && (st % 2 == 0)) {
                        byte[] blob = new byte[len];
                        System.arraycopy(payload, dataPos, blob, 0, len);
                        values[i] = blob;
                    } else if (st >= 13 && (st % 2 == 1)) {
                        values[i] = new String(payload, dataPos, len, StandardCharsets.UTF_8);
                    } else {
                        values[i] = null;
                    }
                    dataPos += len;
                }
                return values;
            } catch (Throwable ignored) {
                return null;
            }
        }

        static int serialTypeLength(long st) {
            if (st < 0) return -1;
            if (st == 0 || st == 8 || st == 9) return 0;
            if (st == 1) return 1;
            if (st == 2) return 2;
            if (st == 3) return 3;
            if (st == 4) return 4;
            if (st == 5) return 6;
            if (st == 6 || st == 7) return 8;
            if (st == 10 || st == 11) return 0;
            if (st >= 12) return (int) ((st - 12) / 2);
            return -1;
        }

        byte[] readPage(int pgno) throws IOException {
            if (pgno <= 0) throw new IOException("bad page number");
            byte[] buf = new byte[pageSize];
            Long off = walPages.get(pgno);
            if (off != null && wal != null) {
                wal.seek(off);
                wal.readFully(buf);
                return buf;
            }
            long pos = (long) (pgno - 1) * pageSize;
            if (pos + pageSize > db.length()) throw new IOException("page past eof");
            db.seek(pos);
            db.readFully(buf);
            return buf;
        }
    }

    // ---- big-endian / varint helpers ----

    static long readVarint(byte[] b, int[] p) {
        long v = 0;
        for (int i = 0; i < 8; i++) {
            if (p[0] >= b.length) throw new IllegalArgumentException("varint eof");
            int c = b[p[0]++] & 0xff;
            v = (v << 7) | (c & 0x7f);
            if ((c & 0x80) == 0) return v;
        }
        if (p[0] >= b.length) throw new IllegalArgumentException("varint eof");
        int c = b[p[0]++] & 0xff;
        v = (v << 8) | c;
        return v;
    }

    static int be16(byte[] b, int off) {
        return ((b[off] & 0xff) << 8) | (b[off + 1] & 0xff);
    }

    static int le32(byte[] b, int off) {
        return (b[off] & 0xff) | ((b[off + 1] & 0xff) << 8)
                | ((b[off + 2] & 0xff) << 16) | ((b[off + 3] & 0xff) << 24);
    }

    static int be32(byte[] b, int off) {
        return ((b[off] & 0xff) << 24) | ((b[off + 1] & 0xff) << 16)
                | ((b[off + 2] & 0xff) << 8) | (b[off + 3] & 0xff);
    }

    static boolean startsWith(byte[] b, String magic) {
        byte[] m = magic.getBytes(StandardCharsets.US_ASCII);
        if (b.length < m.length) return false;
        for (int i = 0; i < m.length; i++) if (b[i] != m[i]) return false;
        return true;
    }
}
