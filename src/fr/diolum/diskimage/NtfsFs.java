package fr.diolum.diskimage;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Read-only access to an NTFS volume (Windows NT 3.1 to Windows 11).
 *
 * Every file, including the volume's internal files, is described by a record of the MFT (Master File Table).
 * A record holds attributes: name, dates, contents ($DATA), directory indexes. An attribute that is too large
 * is "non-resident": the record then holds only the list of cluster runs that carry the data.
 */
public final class NtfsFs extends FileSystem {
    private static final int AT_STANDARD_INFORMATION = 0x10, AT_ATTRIBUTE_LIST = 0x20, AT_FILE_NAME = 0x30,
            AT_VOLUME_NAME = 0x60, AT_VOLUME_INFORMATION = 0x70, AT_DATA = 0x80, AT_INDEX_ROOT = 0x90,
            AT_INDEX_ALLOCATION = 0xA0, AT_BITMAP = 0xB0, AT_REPARSE_POINT = 0xC0, AT_END = 0xFFFFFFFF;
    private static final int ROOT = 5;
    private static final long REF_MASK = 0xFFFFFFFFFFFFL;
    /** Gap between the Windows date origin (1601) and the Unix one (1970), in seconds. */
    private static final long EPOCH_DIFF = 11644473600L;

    private final DiskImage img;
    private final long base, totalBytes;
    private final int sectorBytes, clusterBytes, recordBytes;
    private List<long[]> mftRuns;
    private long mftRecords;
    private String volumeLabel;
    private int major, minor, volumeFlags;
    private long used = -1;
    private final long serial;

    private final LinkedHashMap<Long, Rec> recCache = new LinkedHashMap<Long, Rec>(256, 0.75f, true) {
        private static final long serialVersionUID = 1L;

        @Override protected boolean removeEldestEntry(Map.Entry<Long, Rec> e) { return size() > 4096; }
    };

    /** An attribute; when non-resident, its runs are stored as {vcn, lcn, count}, lcn -1 = a hole. */
    static final class Attr {
        int type, flags, compUnit;
        String name = "";
        boolean resident;
        byte[] value;
        long startVcn, dataSize, initSize;
        List<long[]> runs = new ArrayList<long[]>();

        boolean compressed() { return !resident && (flags & 0x0001) != 0 && compUnit != 0; }

        boolean encrypted() { return (flags & 0x4000) != 0; }
    }

    /** An MFT record, with the attributes of its extension records. */
    static final class Rec {
        long num;
        int flags, seq;
        final List<Attr> attrs = new ArrayList<Attr>();

        boolean inUse() { return (flags & 1) != 0; }

        boolean isDir() { return (flags & 2) != 0; }

        Attr find(int type, String name) {
            for (Attr a : attrs) if (a.type == type && a.name.equals(name)) return a;
            return null;
        }
    }

    private NtfsFs(DiskImage img, long base, byte[] b) throws IOException {
        this.img = img;
        this.base = base;
        sectorBytes = Bin.u16(b, 11);
        int spc = Bin.u8(b, 13);
        clusterBytes = sectorBytes * (spc <= 0x80 ? spc : 1 << (256 - spc));
        totalBytes = Bin.u64(b, 40) * sectorBytes;
        int r = b[64];
        recordBytes = r > 0 ? r * clusterBytes : 1 << -r;
        if (clusterBytes <= 0 || clusterBytes > (2 << 20) || recordBytes < 256 || recordBytes > 65536)
            throw new IOException(Lang.t("secteur d'amorce NTFS invalide"));
        serial = Bin.u64(b, 72);
        long mftLcn = Bin.u64(b, 48);
        // The MFT describes itself: its record 0 gives the runs of the whole table.
        mftRuns = new ArrayList<long[]>();
        mftRuns.add(new long[] { 0, mftLcn, (recordBytes + clusterBytes - 1) / clusterBytes * 16L });
        Attr first = merged(parse(0, rawRecord(0), false), AT_DATA, "");
        if (first == null || first.resident) throw new IOException(Lang.t("MFT illisible"));
        mftRuns = first.runs;
        Rec mft = parse(0, rawRecord(0), true);
        Attr data = merged(mft, AT_DATA, "");
        if (data == null || data.resident) throw new IOException(Lang.t("MFT illisible"));
        mftRuns = data.runs;
        mftRecords = data.dataSize / recordBytes;
        recCache.clear();
        Rec vol = record(3);
        Attr name = vol.find(AT_VOLUME_NAME, "");
        if (name != null && name.resident) volumeLabel = new String(name.value, StandardCharsets.UTF_16LE);
        Attr info = vol.find(AT_VOLUME_INFORMATION, "");
        if (info != null && info.resident && info.value.length >= 12) {
            major = Bin.u8(info.value, 8);
            minor = Bin.u8(info.value, 9);
            volumeFlags = Bin.u16(info.value, 10);
        }
        Rec root = record(ROOT);
        if (!root.isDir()) throw new IOException(Lang.t("la racine NTFS n'est pas un dossier"));
    }

    public static NtfsFs probe(DiskImage img, long base, long maxBytes) {
        try {
            if (base < 0 || base + 512 > img.size()) return null;
            byte[] b = img.read(base, 512);
            if (!Bin.latin1(b, 3, 8).equals("NTFS    ")) return null;
            int bps = Bin.u16(b, 11);
            if (bps != 512 && bps != 1024 && bps != 2048 && bps != 4096) return null;
            return new NtfsFs(img, base, b);
        } catch (IOException e) {
            return null;
        }
    }

    @Override boolean parallel() { return true; }

    @Override public String typeName() { return "NTFS"; }

    @Override public String label() { return volumeLabel == null || volumeLabel.isEmpty() ? null : volumeLabel; }

    @Override public String state() {
        return (volumeFlags & 1) != 0 ? Lang.t("à vérifier (non démonté proprement)") : Lang.t("propre");
    }

    /** True when the volume is marked for checking (dirty): Windows has not closed it cleanly. */
    boolean dirty() { return (volumeFlags & 1) != 0; }

    @Override public long usedBytes() {
        if (used >= 0) return used;
        used = 0;
        try {
            Rec bitmap = record(6);
            Attr a = merged(bitmap, AT_DATA, "");
            long clusters = totalBytes / clusterBytes, n = 0;
            byte[] buf = new byte[1 << 16];
            for (long pos = 0; pos < a.dataSize && pos * 8 < clusters; pos += buf.length) {
                int len = (int) Math.min(buf.length, a.dataSize - pos);
                readAttr(a, pos, buf, 0, len);
                for (int i = 0; i < len; i++) n += Integer.bitCount(buf[i] & 0xFF);
            }
            used = n * clusterBytes;
        } catch (IOException e) {
            used = 0;
        }
        return used;
    }

    @Override public DiskImage freeImage() { return img; }

    @Override public List<long[]> freeExtents() throws IOException {
        Attr a = merged(record(6), AT_DATA, "");
        long clusters = totalBytes / clusterBytes;
        List<long[]> out = new ArrayList<long[]>();
        byte[] buf = new byte[1 << 16];
        for (long pos = 0; pos < a.dataSize && pos * 8 < clusters; pos += buf.length) {
            int len = (int) Math.min(buf.length, a.dataSize - pos);
            readAttr(a, pos, buf, 0, len);
            for (int i = 0; i < len * 8; i++) {
                long c = pos * 8 + i;
                if (c >= clusters) break;
                if ((buf[i >> 3] & (1 << (i & 7))) == 0) addRun(out, base + c * clusterBytes, clusterBytes);
            }
        }
        return out;
    }

    @Override public List<String[]> info() {
        List<String[]> l = new ArrayList<String[]>();
        l.add(new String[] { Lang.t("Système de fichiers"), "NTFS" + (major > 0 ? " " + major + "." + minor : "") });
        l.add(new String[] { Lang.t("Taille"), Bin.size(totalBytes) + Lang.t(" (clusters de ") + clusterBytes + Lang.t(" octets)") });
        l.add(new String[] { Lang.t("Espace occupé"), Bin.size(usedBytes()) });
        if (label() != null) l.add(new String[] { Lang.t("Étiquette"), label() });
        l.add(new String[] { Lang.t("Fichiers dans la MFT"), String.valueOf(mftRecords) });
        l.add(new String[] { Lang.t("État"), state() });
        return l;
    }

    // ---------------------------------------------------------------- records

    private byte[] rawRecord(long n) throws IOException {
        byte[] b = new byte[recordBytes];
        readRuns(mftRuns, n * recordBytes, b, 0, recordBytes, Long.MAX_VALUE);
        return b;
    }

    /** Puts back the last two bytes of each sector, set aside in the fixup table. */
    private static boolean fixup(byte[] b, int off, int len, String magic) {
        if (!Bin.latin1(b, off, 4).equals(magic)) return false;
        int usa = Bin.u16(b, off + 4), count = Bin.u16(b, off + 6);
        if (count < 2 || usa + 2 * count > len) return false;
        int stride = len / (count - 1);
        int check = Bin.u16(b, off + usa);
        for (int i = 1; i < count; i++) {
            int pos = off + i * stride - 2;
            if (Bin.u16(b, pos) != check) return false;
            b[pos] = b[off + usa + 2 * i];
            b[pos + 1] = b[off + usa + 2 * i + 1];
        }
        return true;
    }

    Rec record(long n) throws IOException {
        synchronized (recCache) {
            Rec r = recCache.get(n);
            if (r != null) return r;
        }
        if (n < 0 || (mftRecords > 0 && n >= mftRecords)) throw new IOException(Lang.t("enregistrement MFT invalide (") + n + ")");
        Rec r = parse(n, rawRecord(n), true);
        synchronized (recCache) {
            recCache.put(n, r);
        }
        return r;
    }

    private Rec parse(long n, byte[] b, boolean followList) throws IOException {
        if (!fixup(b, 0, b.length, "FILE")) throw new IOException(Lang.t("enregistrement MFT ") + n + Lang.t(" endommagé"));
        Rec r = new Rec();
        r.num = n;
        r.seq = Bin.u16(b, 16);
        r.flags = Bin.u16(b, 22);
        int p = Bin.u16(b, 20);
        while (p + 16 <= b.length) {
            int type = Bin.i32(b, p);
            long len = Bin.u32(b, p + 4);
            if (type == AT_END || len < 16 || p + len > b.length) break;
            Attr a = new Attr();
            a.type = type;
            a.resident = b[p + 8] == 0;
            int nameLen = Bin.u8(b, p + 9), nameOff = Bin.u16(b, p + 10);
            a.flags = Bin.u16(b, p + 12);
            if (nameLen > 0) a.name = new String(b, p + nameOff, nameLen * 2, StandardCharsets.UTF_16LE);
            if (a.resident) {
                int vlen = (int) Bin.u32(b, p + 16), voff = Bin.u16(b, p + 20);
                if (voff + vlen > len) throw new IOException(Lang.t("attribut invalide dans l'enregistrement ") + n);
                a.value = Arrays.copyOfRange(b, p + voff, p + voff + vlen);
                a.dataSize = a.initSize = vlen;
            } else {
                a.startVcn = Bin.u64(b, p + 16);
                a.compUnit = Bin.u16(b, p + 34);
                a.dataSize = Bin.u64(b, p + 48);
                a.initSize = Bin.u64(b, p + 56);
                a.runs = runs(b, p + Bin.u16(b, p + 32), (int) (p + len), a.startVcn);
            }
            r.attrs.add(a);
            p += (int) len;
        }
        Attr list = r.find(AT_ATTRIBUTE_LIST, "");
        if (followList && list != null) {
            // Attributes that do not fit in the record live in extension
            // records, whose numbers the attribute list gives.
            byte[] v = attrBytes(list, 1 << 20);
            Set<Long> ext = new HashSet<Long>();
            for (int q = 0; q + 26 <= v.length; ) {
                int elen = Bin.u16(v, q + 4);
                if (elen < 26) break;
                long ref = Bin.u64(v, q + 16) & REF_MASK;
                if (ref != n) ext.add(ref);
                q += elen;
            }
            for (long e : ext) {
                Rec x = parse(e, rawRecord(e), false);
                for (Attr a : x.attrs) if (a.type != AT_ATTRIBUTE_LIST) r.attrs.add(a);
            }
        }
        return r;
    }

    /** Decodes a run list: variable-length length and offset, offset relative to the previous run. */
    private static List<long[]> runs(byte[] b, int p, int end, long vcn) {
        List<long[]> l = new ArrayList<long[]>();
        long lcn = 0;
        while (p < end && b[p] != 0) {
            int h = Bin.u8(b, p++), ls = h & 15, os = h >> 4;
            if (ls == 0 || ls > 8 || os > 8 || p + ls + os > end) break;
            long count = 0;
            for (int i = 0; i < ls; i++) count |= (long) Bin.u8(b, p + i) << (8 * i);
            p += ls;
            if (os == 0) {
                l.add(new long[] { vcn, -1, count });
            } else {
                long d = 0;
                for (int i = 0; i < os; i++) d |= (long) Bin.u8(b, p + i) << (8 * i);
                if ((b[p + os - 1] & 0x80) != 0 && os < 8) d -= 1L << (8 * os);
                p += os;
                lcn += d;
                l.add(new long[] { vcn, lcn, count });
            }
            vcn += count;
        }
        return l;
    }

    /** Gathers the pieces of a non-resident attribute spread over several records. */
    private static Attr merged(Rec r, int type, String name) {
        List<Attr> parts = new ArrayList<Attr>();
        for (Attr a : r.attrs) if (a.type == type && a.name.equals(name)) parts.add(a);
        if (parts.isEmpty()) return null;
        if (parts.size() == 1 || parts.get(0).resident) return parts.get(0);
        Collections.sort(parts, new Comparator<Attr>() {
            @Override public int compare(Attr x, Attr y) { return Long.compare(x.startVcn, y.startVcn); }
        });
        Attr m = new Attr();
        Attr first = parts.get(0);
        m.type = type;
        m.name = name;
        m.flags = first.flags;
        m.compUnit = first.compUnit;
        m.dataSize = first.dataSize;
        m.initSize = first.initSize;
        for (Attr a : parts) m.runs.addAll(a.runs);
        return m;
    }

    // ---------------------------------------------------------------- reading the data

    /** Reads len bytes at position pos of contents described by runs. Past limit, zeros. */
    private void readRuns(List<long[]> runs, long pos, byte[] buf, int off, int len, long limit) throws IOException {
        while (len > 0) {
            int n = len;
            if (pos >= limit) {
                Arrays.fill(buf, off, off + len, (byte) 0);
                return;
            }
            n = (int) Math.min(n, limit - pos);
            long vcn = pos / clusterBytes;
            long[] run = null;
            for (long[] r : runs) {
                if (vcn >= r[0] && vcn < r[0] + r[2]) {
                    run = r;
                    break;
                }
            }
            if (run == null) {
                long next = Long.MAX_VALUE;
                for (long[] r : runs) if (r[0] > vcn) next = Math.min(next, r[0]);
                long gap = next == Long.MAX_VALUE ? n : next * clusterBytes - pos;
                n = (int) Math.min(n, gap);
                Arrays.fill(buf, off, off + n, (byte) 0);
            } else {
                long runEnd = (run[0] + run[2]) * clusterBytes;
                n = (int) Math.min(n, runEnd - pos);
                if (run[1] < 0) Arrays.fill(buf, off, off + n, (byte) 0);
                else img.read(base + run[1] * clusterBytes + (pos - run[0] * clusterBytes), buf, off, n);
            }
            pos += n;
            off += n;
            len -= n;
        }
    }

    private void readAttr(Attr a, long pos, byte[] buf, int off, int len) throws IOException {
        if (a.resident) {
            int n = (int) Math.max(0, Math.min(len, a.value.length - pos));
            if (n > 0) System.arraycopy(a.value, (int) pos, buf, off, n);
            Arrays.fill(buf, off + Math.max(n, 0), off + len, (byte) 0);
        } else {
            readRuns(a.runs, pos, buf, off, len, a.initSize);
        }
    }

    private byte[] attrBytes(Attr a, int max) throws IOException {
        if (a.resident) return a.value;
        byte[] b = new byte[(int) Math.min(a.dataSize, max)];
        readAttr(a, 0, b, 0, b.length);
        return b;
    }

    /** Copies the contents of a $DATA attribute, compressed or not. */
    private void copyAttr(Attr a, OutputStream out, long max) throws IOException {
        if (a.encrypted()) throw new IOException(Lang.t("fichier chiffré par Windows (EFS), contenu illisible"));
        long total = Math.min(a.dataSize, max);
        if (a.resident) {
            out.write(a.value, 0, (int) Math.min(total, a.value.length));
            return;
        }
        if (a.compressed()) {
            copyCompressed(a, out, total);
            return;
        }
        byte[] buf = buffer(total);
        for (long pos = 0; pos < total; ) {
            int n = (int) Math.min(buf.length, total - pos);
            if (!before(out, n)) {
                readRuns(a.runs, pos, buf, 0, n, a.initSize);
                out.write(buf, 0, n);
            }
            pos += n;
        }
    }

    /**
     * A compressed file: the contents are split into units of 16 clusters. A unit whose clusters are all
     * allocated is stored as is, a unit with no cluster is empty, and a partially allocated unit holds data
     * compressed with LZNT1.
     */
    private void copyCompressed(Attr a, OutputStream out, long total) throws IOException {
        int unitClusters = 1 << a.compUnit, unitBytes = unitClusters * clusterBytes;
        byte[] raw = new byte[unitBytes], plain = new byte[unitBytes];
        for (long u = 0; u * unitBytes < total; u++) {
            if (before(out, Math.min(unitBytes, total - u * unitBytes))) continue;
            long vcn0 = u * unitClusters;
            int allocated = 0;
            List<long[]> pieces = new ArrayList<long[]>();
            for (long[] r : a.runs) {
                long s = Math.max(r[0], vcn0), e = Math.min(r[0] + r[2], vcn0 + unitClusters);
                if (s >= e || r[1] < 0) continue;
                pieces.add(new long[] { r[1] + (s - r[0]), e - s, s });
                allocated += (int) (e - s);
            }
            int n = (int) Math.min(unitBytes, total - u * unitBytes);
            if (allocated == unitClusters) {
                readRuns(a.runs, u * unitBytes, plain, 0, n, a.initSize);
            } else if (allocated == 0) {
                Arrays.fill(plain, 0, n, (byte) 0);
            } else {
                Collections.sort(pieces, new Comparator<long[]>() {
                    @Override public int compare(long[] x, long[] y) { return Long.compare(x[2], y[2]); }
                });
                int p = 0;
                for (long[] pc : pieces) {
                    img.read(base + pc[0] * clusterBytes, raw, p, (int) (pc[1] * clusterBytes));
                    p += (int) (pc[1] * clusterBytes);
                }
                Arrays.fill(plain, (byte) 0);
                lznt1(raw, p, plain);
            }
            out.write(plain, 0, n);
        }
    }

    /** LZNT1 decompression, in 4 KB blocks. */
    static void lznt1(byte[] in, int inLen, byte[] out) throws IOException {
        int ip = 0, op = 0;
        while (ip + 2 <= inLen && op < out.length) {
            int h = Bin.u16(in, ip);
            if (h == 0) break;
            int size = (h & 0x0FFF) + 3, end = Math.min(ip + size, inLen), chunkStart = op;
            ip += 2;
            if ((h & 0x8000) == 0) {
                int n = Math.min(Math.min(4096, end - ip), out.length - op);
                System.arraycopy(in, ip, out, op, n);
                op += 4096;
                ip = end;
                continue;
            }
            while (ip < end && op < out.length && op - chunkStart < 4096) {
                int flags = Bin.u8(in, ip++);
                for (int bit = 0; bit < 8 && ip < end && op < out.length && op - chunkStart < 4096; bit++) {
                    if ((flags & (1 << bit)) == 0) {
                        out[op++] = in[ip++];
                    } else {
                        if (ip + 2 > end) throw new IOException(Lang.t("données compressées NTFS endommagées"));
                        int token = Bin.u16(in, ip);
                        ip += 2;
                        int lg = 0;
                        for (int i = op - chunkStart - 1; i >= 0x10; i >>= 1) lg++;
                        int length = (token & (0xFFF >> lg)) + 3, offset = (token >> (12 - lg)) + 1;
                        int from = op - offset;
                        if (from < chunkStart) throw new IOException(Lang.t("données compressées NTFS endommagées"));
                        for (int i = 0; i < length && op < out.length; i++) out[op++] = out[from + i];
                    }
                }
            }
            op = chunkStart + 4096;
            ip = end;
        }
    }

    // ---------------------------------------------------------------- files and folders

    /** What the browser keeps of a file: its record. */
    private static final class Node {
        final Rec rec;

        Node(Rec rec) { this.rec = rec; }
    }

    private static long time(long filetime) { return filetime <= 0 ? 0 : filetime / 10000000L - EPOCH_DIFF; }

    private Entry entry(String path, String name, Rec r) {
        char type = r.isDir() ? 'd' : '-';
        long size = 0, mtime = 0;
        String link = null;
        Attr si = r.find(AT_STANDARD_INFORMATION, "");
        if (si != null && si.resident && si.value.length >= 16) mtime = time(Bin.u64(si.value, 8));
        Attr data = merged(r, AT_DATA, "");
        if (data != null && !r.isDir()) size = data.dataSize;
        Attr rp = r.find(AT_REPARSE_POINT, "");
        if (rp != null && rp.resident && rp.value.length >= 8) {
            long tag = Bin.u32(rp.value, 0);
            // Symbolic link (0xA000000C) and junction (0xA0000003): the target is a Windows path name.
            if (tag == 0xA000000CL || tag == 0xA0000003L) {
                type = 'l';
                link = reparseTarget(rp.value, tag == 0xA000000CL);
                // A relative path is written with forward slashes so it can be followed inside the volume.
                if (!link.startsWith("\\") && !link.matches("^[A-Za-z]:.*")) link = link.replace('\\', '/');
                size = 0;
            } else if (tag == 0xA000001DL && rp.value.length > 12) {
                // Items made by Linux inside Windows (WSL): the target of a link is written in UTF-8.
                type = 'l';
                link = new String(rp.value, 12, rp.value.length - 12, StandardCharsets.UTF_8);
                size = 0;
            } else if (tag >= 0x80000023L && tag <= 0x80000026L) {
                type = "spcb".charAt((int) (tag - 0x80000023L));
            }
        }
        return new Entry(this, name, path, type, size, mtime, -1, 0, 0, 0, r.num, link, -1, new Node(r));
    }

    private static String reparseTarget(byte[] v, boolean symlink) {
        try {
            int b = 8, subOff = Bin.u16(v, b), subLen = Bin.u16(v, b + 2), prOff = Bin.u16(v, b + 4),
                    prLen = Bin.u16(v, b + 6);
            int pathStart = b + 8 + (symlink ? 4 : 0);
            String print = new String(v, pathStart + prOff, prLen, StandardCharsets.UTF_16LE);
            if (!print.isEmpty()) return print;
            return new String(v, pathStart + subOff, subLen, StandardCharsets.UTF_16LE);
        } catch (RuntimeException e) {
            return "?";
        }
    }

    @Override public Entry root() throws IOException { return entry("/", "", record(ROOT)); }

    /** A directory index entry: record number and name. */
    private static final class IndexEntry {
        final long ref;
        final int seq;
        final String name;

        IndexEntry(long ref, int seq, String name) {
            this.ref = ref;
            this.seq = seq;
            this.name = name;
        }
    }

    /** Reads the entries of an index node ($INDEX_ROOT or an INDX block) starting from the node header. */
    private static void indexNode(byte[] b, int node, int limit, List<IndexEntry> out) {
        int p = node + (int) Bin.u32(b, node), end = Math.min(limit, node + (int) Bin.u32(b, node + 4));
        while (p + 16 <= end) {
            int elen = Bin.u16(b, p + 8), clen = Bin.u16(b, p + 10);
            long flags = Bin.u32(b, p + 12);
            if (elen < 16 || p + elen > end) break;
            if ((flags & 2) == 0 && clen >= 66 && p + 16 + clen <= end) {
                int f = p + 16, nlen = Bin.u8(b, f + 64), ns = Bin.u8(b, f + 65);
                // Namespace 2: the MS-DOS short name that duplicates a long name, to be ignored.
                if (ns != 2 && f + 66 + 2 * nlen <= end) {
                    long ref = Bin.u64(b, p);
                    out.add(new IndexEntry(ref & REF_MASK, (int) (ref >>> 48),
                            new String(b, f + 66, 2 * nlen, StandardCharsets.UTF_16LE)));
                }
            }
            if ((flags & 2) != 0) break;
            p += elen;
        }
    }

    private List<IndexEntry> index(Rec dir) throws IOException {
        List<IndexEntry> l = new ArrayList<IndexEntry>();
        Attr root = dir.find(AT_INDEX_ROOT, "$I30");
        if (root == null || !root.resident || root.value.length < 32) return l;
        int blockSize = (int) Bin.u32(root.value, 8);
        indexNode(root.value, 16, root.value.length, l);
        Attr alloc = merged(dir, AT_INDEX_ALLOCATION, "$I30");
        if (alloc == null || blockSize < 512 || blockSize > 65536) return l;
        Attr bm = merged(dir, AT_BITMAP, "$I30");
        byte[] bitmap = bm == null ? null : attrBytes(bm, 1 << 22);
        long blocks = alloc.dataSize / blockSize;
        byte[] b = new byte[blockSize];
        for (long i = 0; i < blocks; i++) {
            if (bitmap != null && (i >> 3 >= bitmap.length || (bitmap[(int) (i >> 3)] & (1 << (i & 7))) == 0)) continue;
            readAttr(alloc, i * blockSize, b, 0, blockSize);
            if (!fixup(b, 0, blockSize, "INDX")) continue;
            indexNode(b, 24, blockSize, l);
        }
        return l;
    }

    @Override public List<Entry> list(Entry dir) throws IOException {
        if (!(dir.handle instanceof Node)) throw new IOException(Lang.t("dossier illisible : ") + dir.path);
        Rec r = ((Node) dir.handle).rec;
        List<Entry> l = new ArrayList<Entry>();
        Set<String> seen = new HashSet<String>();
        for (IndexEntry e : index(r)) {
            if (e.ref == r.num) continue;
            if (r.num == ROOT && e.ref < 16) continue;   // the volume's internal files: $MFT, $Bitmap...
            if (!seen.add(e.ref + "/" + e.name)) continue;
            Rec c;
            try {
                c = record(e.ref);
            } catch (IOException ex) {
                l.add(new Entry(this, e.name, dir.childPath(e.name), '?', 0, 0, -1, 0, 0, 0, e.ref, null, -1, null));
                continue;
            }
            if (!c.inUse() || (e.seq != 0 && c.seq != e.seq)) continue;
            l.add(entry(dir.childPath(e.name), e.name, c));
        }
        return l;
    }

    @Override public void copy(Entry file, OutputStream out, long max) throws IOException {
        if (!file.isFile() || !(file.handle instanceof Node)) throw new IOException(Lang.t("ce n'est pas un fichier : ") + file.path);
        Rec r = ((Node) file.handle).rec;
        Attr data = merged(r, AT_DATA, "");
        if (data == null) return;
        Attr rp = r.find(AT_REPARSE_POINT, "");
        if (rp != null && rp.resident && rp.value.length >= 8 && data.dataSize > 0) {
            long tag = Bin.u32(rp.value, 0);
            if (tag == Wof.TAG) {
                copyWof(r, rp.value, data.dataSize, out, max);
                return;
            }
            // Contents kept elsewhere: without this check the file would come out filled with zeros.
            if (empty(data)) {
                if (tag == 0x80000013L) throw new IOException(Lang.t("fichier dédupliqué par Windows Server, contenu rangé dans le magasin de déduplication"));
                if ((tag & 0xFFFF0FFFL) == 0x9000001AL) throw new IOException(Lang.t("fichier OneDrive resté en ligne, contenu absent du disque"));
            }
        }
        copyAttr(data, out, max);
    }

    // ---------------------------------------------------------------- deleted files

    /** Name and parent folder of a record: {name, parent number, parent sequence number}, or null. */
    private static Object[] nameOf(Rec r) {
        Object[] best = null;
        for (Attr a : r.attrs) {
            if (a.type != AT_FILE_NAME || !a.resident || a.value.length < 68) continue;
            int len = Bin.u8(a.value, 64), space = Bin.u8(a.value, 65);
            if (66 + 2 * len > a.value.length || len == 0) continue;
            long ref = Bin.u64(a.value, 0);
            Object[] n = { new String(a.value, 66, 2 * len, StandardCharsets.UTF_16LE), ref & REF_MASK, (int) (ref >>> 48) };
            // Namespace 2 is the short MS-DOS name.
            if (space != 2) return n;
            best = n;
        }
        return best;
    }

    private String folder(long num, int seq, Map<Long, String> known, int depth) {
        if (num == ROOT) return "";
        long key = num << 16 | seq;
        String p = known.get(key);
        if (p != null) return p;
        p = "/" + Lang.t("dossier inconnu ") + num;
        try {
            Rec r = parse(num, rawRecord(num), false);
            // A folder deleted since then has a sequence number one higher; any other gap means the record was reused.
            boolean same = r.isDir() && (r.seq == seq || (!r.inUse() && r.seq == (seq + 1 & 0xFFFF)));
            Object[] n = same && depth < 64 ? nameOf(r) : null;
            if (n != null) p = folder((Long) n[1], (Integer) n[2], known, depth + 1) + "/" + n[0];
        } catch (IOException e) {
            // the folder is not known any more
        }
        known.put(key, p);
        return p;
    }

    /** Goes through the whole MFT: a deleted file keeps its record, its name and the list of its clusters. */
    @Override List<Deleted.Item> deleted(Extractor.Monitor m) throws IOException {
        List<Deleted.Item> out = new ArrayList<Deleted.Item>();
        Map<Long, String> known = new java.util.HashMap<Long, String>();
        int many = Math.max(1, (1 << 20) / recordBytes);
        byte[] all = new byte[many * recordBytes], b = new byte[recordBytes];
        for (long from = 0; from < mftRecords; from += many) {
            if (m != null) {
                if (m.cancelled()) break;
                m.progress(out.size(), from, Lang.t("Lecture de la MFT"));
            }
            int count = (int) Math.min(many, mftRecords - from);
            try {
                readRuns(mftRuns, from * recordBytes, all, 0, count * recordBytes, Long.MAX_VALUE);
            } catch (IOException e) {
                continue;
            }
            for (int i = 0; i < count; i++) {
                int o = i * recordBytes;
                long num = from + i;
                if (num < 24 || all[o] != 'F' || (all[o + 22] & 3) != 0 || Bin.u64(all, o + 32) != 0) continue;
                System.arraycopy(all, o, b, 0, recordBytes);
                try {
                    Deleted.Item d = deleted(num, b, known);
                    if (d != null) out.add(d);
                } catch (IOException | RuntimeException e) {
                    // a record partly overwritten: nothing to get from it
                }
            }
        }
        return out;
    }

    private Deleted.Item deleted(long num, byte[] raw, Map<Long, String> known) throws IOException {
        Rec r = parse(num, raw, false);
        Attr list = r.find(AT_ATTRIBUTE_LIST, "");
        if (list != null) {
            byte[] v = attrBytes(list, 1 << 20);
            Set<Long> more = new HashSet<Long>();
            for (int q = 0; q + 26 <= v.length; q += Math.max(26, Bin.u16(v, q + 4))) more.add(Bin.u64(v, q + 16) & REF_MASK);
            more.remove(num);
            for (long e : more) {
                byte[] x = rawRecord(e);
                // The extension record must still belong to this file.
                if ((x[22] & 1) != 0 || (Bin.u64(x, 32) & REF_MASK) != num) return null;
                for (Attr a : parse(e, x, false).attrs) if (a.type != AT_ATTRIBUTE_LIST) r.attrs.add(a);
            }
        }
        Object[] n = nameOf(r);
        final Attr data = merged(r, AT_DATA, "");
        if (n == null || data == null || data.dataSize <= 0 || data.encrypted()) return null;
        final Rec rec = r;
        final Attr rp = r.find(AT_REPARSE_POINT, "");
        final boolean packed = rp != null && rp.resident && rp.value.length >= 8 && Bin.u32(rp.value, 0) == Wof.TAG;
        Deleted.Item d = new Deleted.Item() {
            @Override void copy(OutputStream out, long max) throws IOException {
                if (packed) copyWof(rec, rp.value, data.dataSize, out, max);
                else copyAttr(data, out, max);
            }
        };
        d.name = (String) n[0];
        d.folder = folder((Long) n[1], (Integer) n[2], known, 0);
        d.size = data.dataSize;
        Attr si = r.find(AT_STANDARD_INFORMATION, "");
        if (si != null && si.resident && si.value.length >= 16) d.mtime = time(Bin.u64(si.value, 8));
        Attr on = packed ? merged(r, AT_DATA, Wof.STREAM) : data;
        if (on != null && !on.resident) {
            long max = totalBytes / clusterBytes;
            for (long[] run : on.runs) {
                if (run[1] < 0) continue;
                if (run[1] + run[2] > max) return null;
                d.where.add(new long[] { base + run[1] * clusterBytes, run[2] * clusterBytes });
            }
            if (d.where.isEmpty()) return null;
        }
        return d;
    }

    @Override byte[] read(Entry file, long pos, int n) throws IOException {
        Rec r = file.handle instanceof Node ? ((Node) file.handle).rec : null;
        Attr data = r == null ? null : merged(r, AT_DATA, "");
        if (data == null || data.compressed() || data.encrypted() || r.find(AT_REPARSE_POINT, "") != null) return super.read(file, pos, n);
        byte[] b = new byte[n];
        int k = (int) Math.max(0, Math.min(n, data.dataSize - pos));
        if (k > 0) readAttr(data, pos, b, 0, k);
        return b;
    }

    @Override String uuid() { return serial == 0 ? null : String.format("%016X", serial); }

    @Override long length() { return totalBytes; }

    /** True when no cluster holds the data. */
    private static boolean empty(Attr a) {
        if (a.resident) return false;
        for (long[] r : a.runs) if (r[1] >= 0) return false;
        return true;
    }

    /**
     * A file compressed by Windows ("Compact OS"): a table gives the position of each chunk after the first, in 4 or 8
     * bytes depending on the size of the file, then the chunks follow. A chunk that did not shrink is stored as is.
     */
    private void copyWof(Rec r, byte[] reparse, long size, OutputStream out, long max) throws IOException {
        int method = Wof.algorithm(reparse);
        if (method < 0) throw new IOException(Lang.t("contenu rangé dans une image WIM de Windows (WIMBoot), non pris en charge"));
        Attr c = merged(r, AT_DATA, Wof.STREAM);
        if (c == null) throw new IOException(Lang.t("fichier compressé par Windows : données compressées introuvables"));
        int chunk = Wof.chunkSize(method), width = size > 0xFFFFFFFFL ? 8 : 4;
        long chunks = (size + chunk - 1) / chunk, start = (chunks - 1) * width, body = c.dataSize - start, total = Math.min(size, max);
        byte[] in = new byte[chunk], table = new byte[1 << 16];
        long tableAt = -1, from = 0;
        for (long i = 0; i < chunks && i * chunk < total; i++) {
            long to = body;
            if (i < chunks - 1) {
                long at = i * width;
                if (tableAt < 0 || at >= tableAt + table.length) {
                    tableAt = at / table.length * table.length;
                    readAttr(c, tableAt, table, 0, (int) Math.min(table.length, start - tableAt));
                }
                to = width == 4 ? Bin.u32(table, (int) (at - tableAt)) : Bin.u64(table, (int) (at - tableAt));
            }
            int plain = (int) Math.min(chunk, size - i * chunk);
            if (to <= from || to - from > plain || to > body) throw new IOException(Lang.t("données compressées par Windows endommagées"));
            int n = (int) (to - from);
            if (before(out, Math.min(plain, total - i * chunk))) {
                from = to;
                continue;
            }
            readAttr(c, start + from, in, 0, n);
            byte[] d = n == plain ? in : Wof.decode(method, in, n, plain);
            out.write(d, 0, (int) Math.min(plain, total - i * chunk));
            from = to;
        }
    }
}
