package fr.diolum.diskimage;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** A DOS partition in FAT12, FAT16 or FAT32, long names included: reading and editing. */
public final class FatFs extends FileSystem {
    private final DiskImage img;
    private final long base;
    private final int bps, clusterBytes, rootEntries, bits, nfats, fsinfo;
    private final long fatPos, rootPos, dataPos, clusters, rootCluster, totalBytes, spf;
    private long nextFree = 2;
    private String volumeLabel;

    private FatFs(DiskImage img, long base, byte[] b) {
        this.img = img;
        this.base = base;
        bps = Bin.u16(b, 11);
        int spc = Bin.u8(b, 13), reserved = Bin.u16(b, 14);
        nfats = Bin.u8(b, 16);
        rootEntries = Bin.u16(b, 17);
        long total = Bin.u16(b, 19) != 0 ? Bin.u16(b, 19) : Bin.u32(b, 32);
        spf = Bin.u16(b, 22) != 0 ? Bin.u16(b, 22) : Bin.u32(b, 36);
        long rootSectors = (rootEntries * 32L + bps - 1) / bps;
        long firstData = reserved + nfats * spf + rootSectors;
        clusterBytes = spc * bps;
        clusters = spc == 0 ? 0 : (total - firstData) / spc;
        bits = clusters < 4085 ? 12 : clusters < 65525 ? 16 : 32;
        fatPos = base + (long) reserved * bps;
        rootPos = base + (reserved + nfats * spf) * bps;
        dataPos = base + firstData * bps;
        rootCluster = bits == 32 ? Bin.u32(b, 44) : 0;
        fsinfo = bits == 32 ? Bin.u16(b, 48) : 0;
        totalBytes = total * bps;
        int lab = bits == 32 ? 71 : 43, sig = bits == 32 ? 66 : 38;
        if (Bin.u8(b, sig) == 0x29) volumeLabel = Bin.latin1(b, lab, 11).trim();
        serial = Bin.u32(b, sig + 1);
    }

    private final long serial;

    @Override String uuid() { return String.format("%04X-%04X", serial >>> 16, serial & 0xFFFF); }

    @Override long length() { return totalBytes; }

    public static FatFs probe(DiskImage img, long base, long maxBytes) {
        try {
            if (base < 0 || base + 512 > img.size()) return null;
            byte[] b = img.read(base, 512);
            if (Bin.u16(b, 510) != 0xAA55) return null;
            int bps = Bin.u16(b, 11), spc = Bin.u8(b, 13), nfats = Bin.u8(b, 16);
            if (bps != 512 && bps != 1024 && bps != 2048 && bps != 4096) return null;
            if (spc == 0 || (spc & (spc - 1)) != 0 || nfats < 1 || nfats > 2 || Bin.u16(b, 14) == 0) return null;
            if (!Bin.latin1(b, 54, 3).equals("FAT") && !Bin.latin1(b, 82, 5).equals("FAT32")) return null;
            FatFs fs = new FatFs(img, base, b);
            return fs.clusters > 0 ? fs : null;
        } catch (IOException e) {
            return null;
        }
    }

    @Override boolean parallel() { return true; }

    @Override public String typeName() { return "FAT" + bits; }

    @Override public String label() {
        // The root folder's "volume label" entry takes precedence over the copy in the boot sector.
        try {
            byte[] d = dirBytes(root());
            for (int p = 0; p + 32 <= d.length && d[p] != 0; p += 32) {
                int attr = Bin.u8(d, p + 11);
                if (Bin.u8(d, p) != 0xE5 && attr != 0x0F && (attr & 0x08) != 0) return Bin.latin1(d, p, 11).trim();
            }
        } catch (IOException e) {
            // keep the label from the boot sector
        }
        return volumeLabel == null || volumeLabel.isEmpty() || volumeLabel.equals("NO NAME") ? null : volumeLabel;
    }

    @Override public long usedBytes() { return 0; }

    @Override public List<String[]> info() {
        List<String[]> l = new ArrayList<String[]>();
        l.add(new String[] { Lang.t("Système de fichiers"), typeName() });
        l.add(new String[] { Lang.t("Taille"), Bin.size(totalBytes) });
        return l;
    }

    private long next(long cluster) throws IOException {
        if (bits == 12) {
            int v = Bin.u16(img.read(fatPos + cluster * 3 / 2, 2), 0);
            v = (cluster & 1) != 0 ? v >> 4 : v & 0xFFF;
            return v >= 0xFF8 ? -1 : v;
        }
        if (bits == 16) {
            int v = Bin.u16(img.read(fatPos + cluster * 2, 2), 0);
            return v >= 0xFFF8 ? -1 : v;
        }
        long v = Bin.u32(img.read(fatPos + cluster * 4, 4), 0) & 0x0FFFFFFF;
        return v >= 0x0FFFFFF8 ? -1 : v;
    }

    private void copyChain(long cluster, long size, OutputStream out) throws IOException {
        int most = Math.max(1, (1 << 20) / clusterBytes);
        byte[] buf = new byte[(int) Math.min((long) most * clusterBytes, Math.max(size, 1))];
        long left = size, guard = clusters + 2;
        while (left > 0 && cluster >= 2 && cluster < clusters + 2 && guard-- > 0) {
            // Clusters that follow one another on the disk are read in one go.
            long first = cluster;
            int run = 1;
            cluster = next(cluster);
            while (cluster == first + run && run < most && (long) run * clusterBytes < left && cluster < clusters + 2 && guard-- > 0) {
                run++;
                cluster = next(cluster);
            }
            int n = (int) Math.min(left, (long) run * clusterBytes);
            if (!before(out, n)) {
                img.read(dataPos + (first - 2) * clusterBytes, buf, 0, n);
                out.write(buf, 0, n);
            }
            left -= n;
        }
        if (left > 0) throw new IOException(Lang.t("chaîne de clusters interrompue"));
    }

    /** Contents of a folder and where its pieces sit on the disk. */
    private final class Dir {
        long first, last;
        boolean fixed;
        int unit;
        final List<Long> pos = new ArrayList<Long>();
        byte[] data;

        long slot(int i) { return pos.get(i * 32 / unit) + (i * 32) % unit; }

        int slots() { return data.length / 32; }
    }

    private Dir dir(Entry d) throws IOException {
        long cluster = ((long[]) d.handle)[0];
        Dir r = new Dir();
        if (cluster == 0 && bits != 32) {
            r.fixed = true;
            r.unit = rootEntries * 32;
            r.pos.add(rootPos);
            r.data = img.read(rootPos, r.unit);
            return r;
        }
        if (cluster == 0) cluster = rootCluster;
        r.unit = clusterBytes;
        r.first = cluster;
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        long guard = clusters + 2;
        byte[] buf = new byte[clusterBytes];
        while (cluster >= 2 && cluster < clusters + 2 && guard-- > 0 && b.size() < (16 << 20)) {
            long p = dataPos + (cluster - 2) * clusterBytes;
            img.read(p, buf, 0, clusterBytes);
            b.write(buf, 0, clusterBytes);
            r.pos.add(p);
            r.last = cluster;
            cluster = next(cluster);
        }
        r.data = b.toByteArray();
        return r;
    }

    private byte[] dirBytes(Entry d) throws IOException { return dir(d).data; }

    @Override public Entry root() {
        return new Entry(this, "", "/", 'd', 0, 0, -1, 0, 0, 1, 0, null, -1, new long[] { 0, 0, -1, -1 });
    }

    @Override public List<Entry> list(Entry dir) throws IOException {
        byte[] d = dirBytes(dir);
        List<Entry> l = new ArrayList<Entry>();
        String[] parts = new String[64];
        boolean lfn = false;
        int lfnStart = -1;
        for (int p = 0; p + 32 <= d.length; p += 32) {
            int first = Bin.u8(d, p), attr = Bin.u8(d, p + 11);
            if (first == 0) break;
            if (first == 0xE5) {
                lfn = false;
                continue;
            }
            if (attr == 0x0F) {
                // Long-name fragment: 13 UTF-16 characters, numbered from the end of the name.
                int seq = first & 0x3F;
                if ((first & 0x40) != 0) {
                    parts = new String[64];
                    lfn = true;
                    lfnStart = p / 32;
                }
                if (seq >= 1 && seq < 64) {
                    byte[] u = new byte[26];
                    System.arraycopy(d, p + 1, u, 0, 10);
                    System.arraycopy(d, p + 14, u, 10, 12);
                    System.arraycopy(d, p + 28, u, 22, 4);
                    String s = new String(u, StandardCharsets.UTF_16LE);
                    int end = s.indexOf('\0');
                    parts[seq] = end >= 0 ? s.substring(0, end) : s;
                }
                continue;
            }
            if ((attr & 0x08) != 0) {
                lfn = false;
                continue;
            }
            String name = null;
            int firstSlot = lfn ? lfnStart : p / 32;
            if (lfn) {
                StringBuilder sb = new StringBuilder();
                for (int i = 1; i < 64 && parts[i] != null; i++) sb.append(parts[i]);
                if (sb.length() > 0) name = sb.toString();
            }
            lfn = false;
            if (name == null) {
                int flags = Bin.u8(d, p + 12);
                String stem = Bin.latin1(d, p, 8).trim(), ext = Bin.latin1(d, p + 8, 3).trim();
                if (first == 0x05) stem = (char) 0xE5 + stem.substring(1);
                if ((flags & 0x08) != 0) stem = stem.toLowerCase();
                if ((flags & 0x10) != 0) ext = ext.toLowerCase();
                name = ext.isEmpty() ? stem : stem + "." + ext;
            }
            if (name.equals(".") || name.equals("..") || name.isEmpty()) continue;
            long cluster = Bin.u16(d, p + 26) | (bits == 32 ? (long) Bin.u16(d, p + 20) << 16 : 0);
            long size = Bin.u32(d, p + 28);
            int time = Bin.u16(d, p + 22), date = Bin.u16(d, p + 24);
            long mtime = date(date, time);
            boolean isDir = (attr & 0x10) != 0;
            l.add(new Entry(this, name, dir.childPath(name), isDir ? 'd' : '-', isDir ? 0 : size, mtime, -1, 0, 0, 1,
                    cluster, null, -1, new long[] { cluster, size, firstSlot, p / 32 }));
        }
        return l;
    }

    @Override public void copy(Entry file, OutputStream out, long max) throws IOException {
        if (!file.isFile()) throw new IOException(Lang.t("ce n'est pas un fichier : ") + file.path);
        long[] h = (long[]) file.handle;
        copyChain(h[0], Math.min(h[1], max), out);
    }

    // ---------------------------------------------------------------- deleted files

    /**
     * Goes through the folders, deleted ones included. Deleting a file replaces the first byte of its name and frees its
     * clusters, whose order is lost: they are supposed to follow one another, skipping those in use.
     */
    @Override List<Deleted.Item> deleted(Extractor.Monitor m) throws IOException {
        List<Deleted.Item> out = new ArrayList<Deleted.Item>();
        deleted("", dirBytes(root()), 0, out, new java.util.HashSet<Long>(), m, 0);
        return out;
    }

    private void deleted(String path, byte[] d, long near, List<Deleted.Item> out, java.util.Set<Long> seen, Extractor.Monitor m, int depth) throws IOException {
        if (depth > 40) return;
        if (m != null) {
            if (m.cancelled()) return;
            m.progress(out.size(), 0, path.isEmpty() ? "/" : path);
        }
        for (int p = 0; p + 32 <= d.length; p += 32) {
            int first = Bin.u8(d, p), attr = Bin.u8(d, p + 11);
            if (first == 0) break;
            if ((attr & 0x3F) == 0x0F || (attr & 0x08) != 0 || first == '.' || (attr & 0xC0) != 0) continue;
            boolean gone = first == 0xE5, isDir = (attr & 0x10) != 0;
            String name = oldName(d, p);
            if (name == null) continue;
            long cluster = Bin.u16(d, p + 26) | (bits == 32 ? (long) Bin.u16(d, p + 20) << 16 : 0), size = Bin.u32(d, p + 28);
            // Windows erases the high half of the first cluster number on FAT32: it is close to that of the folder.
            if (gone && bits == 32 && cluster >>> 16 == 0 && clusters > 65536) cluster = high(cluster, near, isDir, size);
            if (cluster < 2 || cluster >= clusters + 2) continue;
            if (isDir) {
                if (!seen.add(cluster)) continue;
                byte[] in;
                if (gone) {
                    in = img.read(dataPos + (cluster - 2) * clusterBytes, clusterBytes);
                    // A folder starts with "." whose cluster is its own; otherwise something else has taken the place.
                    if (in[0] != '.' || in[1] != ' ' || (Bin.u16(in, 26) | (bits == 32 ? (long) Bin.u16(in, 20) << 16 : 0)) != cluster) continue;
                } else {
                    in = dirBytes(new Entry(this, "", "/", 'd', 0, 0, -1, 0, 0, 1, 0, null, -1, new long[] { cluster, 0, -1, -1 }));
                }
                deleted(path + "/" + name, in, cluster, out, seen, m, depth + 1);
                continue;
            }
            if (!gone && depth == 0) continue;
            if (!gone && next(cluster) != 0) continue;   // a file that is still there
            if (size == 0) continue;
            Deleted.Item i = guess(cluster, size);
            if (i == null) continue;
            i.name = name;
            i.folder = path.isEmpty() ? "/" : path;
            i.size = size;
            i.mtime = date(Bin.u16(d, p + 24), Bin.u16(d, p + 22));
            out.add(i);
        }
    }

    private static long date(int date, int time) {
        if (date == 0) return 0;
        Calendar c = Calendar.getInstance();
        c.clear();
        c.set(1980 + (date >> 9), ((date >> 5) & 15) - 1, date & 31, time >> 11, (time >> 5) & 63, (time & 31) * 2);
        return c.getTimeInMillis() / 1000;
    }

    /** The name of a deleted entry: the long one from the entries before it, if they go with it, or the short one. */
    private static String oldName(byte[] d, int p) {
        StringBuilder s = new StringBuilder();
        int sum = -1;
        for (int q = p - 32; q >= 0 && (Bin.u8(d, q + 11) & 0x3F) == 0x0F && s.length() < 260; q -= 32) {
            if (sum < 0) sum = Bin.u8(d, q + 13);
            else if (sum != Bin.u8(d, q + 13)) break;
            byte[] u = new byte[26];
            System.arraycopy(d, q + 1, u, 0, 10);
            System.arraycopy(d, q + 14, u, 10, 12);
            System.arraycopy(d, q + 28, u, 22, 4);
            String t = new String(u, StandardCharsets.UTF_16LE);
            int end = t.indexOf('\0');
            s.append(end >= 0 ? t.substring(0, end) : t);
            if (end >= 0 || (d[q] & 0x40) != 0 && Bin.u8(d, q) != 0xE5) break;
        }
        // The checksum of the short name, kept with the long one, gives back the first character that was erased.
        int first = Bin.u8(d, p), lost = -1;
        if (sum >= 0) {
            for (int c = first == 0xE5 ? 0x21 : first; c <= (first == 0xE5 ? 0xFF : first) && lost < 0; c++) {
                int x = c;
                for (int k = 1; k < 11; k++) x = ((x & 1) << 7 | x >> 1) + Bin.u8(d, p + k) & 0xFF;
                if (x == sum) lost = c;
            }
            if (lost < 0) s.setLength(0);
        }
        for (int k = 0; k < s.length(); k++) if (s.charAt(k) < 32) return null;
        if (s.length() > 0) return s.toString();
        String stem = Bin.latin1(d, p + 1, 7), ext = Bin.latin1(d, p + 8, 3).trim();
        char c = first == 0xE5 ? lost > 0 ? (char) lost : '_' : first == 5 ? (char) 0xE5 : (char) first;
        stem = (c + stem).trim();
        for (char x : (stem + ext).toCharArray()) if (x < 32) return null;
        int flags = Bin.u8(d, p + 12);
        if ((flags & 0x08) != 0) stem = stem.toLowerCase(java.util.Locale.ROOT);
        if ((flags & 0x10) != 0) ext = ext.toLowerCase(java.util.Locale.ROOT);
        return ext.isEmpty() ? stem : stem + "." + ext;
    }

    /** The full first cluster of a deleted FAT32 entry whose high half was erased: the free candidate nearest to the folder. */
    private long high(long low, long near, boolean isDir, long size) throws IOException {
        long from = near >>> 16, most = clusters + 1 >>> 16;
        long best = low;
        for (long k = 0; k <= Math.min(most, 64); k++) {
            for (long h : k == 0 ? new long[] { from } : new long[] { from + k, from - k }) {
                long c = h << 16 | low;
                if (h < 0 || c < 2 || c >= clusters + 2 || next(c) != 0) continue;
                byte[] b = img.read(dataPos + (c - 2) * clusterBytes, 512);
                if (isDir ? b[0] == '.' && b[1] == ' ' && Bin.u16(b, 26) == low && Bin.u16(b, 20) == h : Carver.known(b)) return c;
                if (best == low && h == from) best = c;
            }
        }
        return best;
    }

    private Deleted.Item guess(long cluster, long size) throws IOException {
        if (next(cluster) != 0) return null;
        final List<long[]> runs = new ArrayList<long[]>();
        long need = (size + clusterBytes - 1) / clusterBytes, c = cluster;
        boolean straight = true;
        for (; need > 0 && c < clusters + 2; c++) {
            if (next(c) != 0) {
                straight = false;
                continue;
            }
            addRun(runs, dataPos + (c - 2) * clusterBytes, clusterBytes);
            need--;
        }
        if (need > 0) return null;
        final long total = size;
        Deleted.Item i = new Deleted.Item() {
            @Override void copy(OutputStream out, long max) throws IOException {
                long left = Math.min(total, max);
                byte[] buf = buffer(left);
                for (long[] r : runs) {
                    for (long p = 0; p < r[1] && left > 0;) {
                        int n = (int) Math.min(Math.min(buf.length, left), r[1] - p);
                        img.read(r[0] + p, buf, 0, n);
                        out.write(buf, 0, n);
                        p += n;
                        left -= n;
                    }
                }
            }
        };
        i.where.addAll(runs);
        i.guessed = !straight;
        return i;
    }

    // ---------------------------------------------------------------- editing

    @Override public String editRefusal() { return null; }

    @Override public long freeBytes() {
        try {
            long n = 0;
            for (long c = 2; c < clusters + 2; c++) if (raw(c) == 0) n++;
            return n * clusterBytes;
        } catch (IOException e) {
            return -1;
        }
    }

    @Override public DiskImage freeImage() { return img; }

    @Override public java.util.List<long[]> freeExtents() throws IOException {
        java.util.List<long[]> out = new java.util.ArrayList<long[]>();
        long bytes = Math.min(spf * bps, (clusters + 2) * (bits == 12 ? 2 : bits / 8) + 4);
        byte[] fat = img.read(fatPos, (int) Math.min(bytes, Integer.MAX_VALUE - 16));
        for (long c = 2; c < clusters + 2; c++) {
            long v;
            int o = (int) (bits == 12 ? c + c / 2 : c * (bits / 8));
            if (o + (bits == 32 ? 4 : 2) > fat.length) break;
            if (bits == 12) {
                int x = Bin.u16(fat, o);
                v = (c & 1) != 0 ? x >> 4 : x & 0xFFF;
            } else if (bits == 16) v = Bin.u16(fat, o);
            else v = Bin.u32(fat, o) & 0x0FFFFFFF;
            if (v == 0) addRun(out, dataPos + (c - 2) * clusterBytes, clusterBytes);
        }
        return out;
    }

    private long fatEntryPos(long c, int copy) { return fatPos + copy * spf * bps + (bits == 12 ? c + c / 2 : c * (bits / 8)); }

    /** Raw FAT value for a cluster. */
    private long raw(long c) throws IOException {
        if (bits == 12) {
            int v = Bin.u16(img.read(fatEntryPos(c, 0), 2), 0);
            return (c & 1) != 0 ? v >> 4 : v & 0xFFF;
        }
        if (bits == 16) return Bin.u16(img.read(fatEntryPos(c, 0), 2), 0);
        return Bin.u32(img.read(fatEntryPos(c, 0), 4), 0) & 0x0FFFFFFF;
    }

    /** Writes a FAT value, into each of the copies. */
    private void set(long c, long v) throws IOException {
        for (int i = 0; i < nfats; i++) {
            long p = fatEntryPos(c, i);
            if (bits == 12) {
                int old = Bin.u16(img.read(p, 2), 0);
                int nv = (c & 1) != 0 ? (old & 0x000F) | (int) (v << 4) : (old & 0xF000) | (int) (v & 0xFFF);
                img.write(p, new byte[] { (byte) nv, (byte) (nv >> 8) }, 0, 2);
            } else if (bits == 16) {
                img.write(p, new byte[] { (byte) v, (byte) (v >> 8) }, 0, 2);
            } else {
                long old = Bin.u32(img.read(p, 4), 0) & 0xF0000000L;
                long nv = old | (v & 0x0FFFFFFF);
                img.write(p, new byte[] { (byte) nv, (byte) (nv >> 8), (byte) (nv >> 16), (byte) (nv >> 24) }, 0, 4);
            }
        }
    }

    private long eoc() { return bits == 12 ? 0xFFF : bits == 16 ? 0xFFFF : 0x0FFFFFFF; }

    /** Keeps the free-cluster count in the FSInfo sector up to date (FAT32). */
    private void fsinfo(long delta) throws IOException {
        if (bits != 32 || fsinfo == 0 || fsinfo == 0xFFFF) return;
        long p = base + (long) fsinfo * bps;
        byte[] b = img.read(p, 512);
        if (Bin.i32(b, 0) != 0x41615252 || Bin.i32(b, 484) != 0x61417272) return;
        long free = Bin.u32(b, 488);
        if (free != 0xFFFFFFFFL) free += delta;
        byte[] w = { (byte) free, (byte) (free >> 8), (byte) (free >> 16), (byte) (free >> 24),
                (byte) nextFree, (byte) (nextFree >> 8), (byte) (nextFree >> 16), (byte) (nextFree >> 24) };
        img.write(p + 488, w, 0, 8);
    }

    /** Reserves n free clusters and chains them together. */
    private List<Long> allocate(long n) throws IOException {
        List<Long> out = new ArrayList<Long>();
        if (n <= 0) return out;
        long c = nextFree < 2 || nextFree >= clusters + 2 ? 2 : nextFree;
        for (long scanned = 0; out.size() < n && scanned < clusters; scanned++) {
            if (c >= clusters + 2) c = 2;
            if (raw(c) == 0) out.add(c);
            c++;
        }
        if (out.size() < n) throw new IOException(Lang.t("espace libre insuffisant dans la partition"));
        for (int i = 0; i < out.size(); i++) set(out.get(i), i + 1 < out.size() ? out.get(i + 1) : eoc());
        nextFree = out.get(out.size() - 1) + 1;
        fsinfo(-n);
        return out;
    }

    private void freeChain(long c) throws IOException {
        long n = 0, guard = clusters + 2;
        while (c >= 2 && c < clusters + 2 && guard-- > 0) {
            long nx = raw(c);
            set(c, 0);
            n++;
            if (bits == 12 ? nx >= 0xFF8 : bits == 16 ? nx >= 0xFFF8 : nx >= 0x0FFFFFF8) break;
            c = nx;
        }
        fsinfo(n);
    }

    private void zeroCluster(long c) throws IOException { img.write(dataPos + (c - 2) * clusterBytes, new byte[clusterBytes], 0, clusterBytes); }

    private static final String SHORT_OK = "!#$%&'()-@^_`{}~";

    private static boolean shortChar(char c) { return (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || SHORT_OK.indexOf(c) >= 0; }

    private static String shortPart(String s, int max) {
        StringBuilder b = new StringBuilder();
        String n = Normalizer.normalize(s.toUpperCase(Locale.ROOT), Normalizer.Form.NFD);
        for (char c : n.toCharArray()) {
            if (Character.getType(c) == Character.NON_SPACING_MARK || c == ' ' || c == '.') continue;
            b.append(shortChar(c) ? c : '_');
        }
        return b.length() > max ? b.substring(0, max) : b.toString();
    }

    private static byte[] pad83(String stem, String ext) {
        byte[] r = new byte[11];
        java.util.Arrays.fill(r, (byte) ' ');
        for (int i = 0; i < stem.length(); i++) r[i] = (byte) stem.charAt(i);
        for (int i = 0; i < ext.length(); i++) r[8 + i] = (byte) ext.charAt(i);
        return r;
    }

    /** Short 8.3 name of the new item. Returns null in out[0] when no long name is needed. */
    private byte[] shortName(String name, Dir d, boolean[] needLfn) {
        Set<String> used = new HashSet<String>();
        for (int i = 0; i < d.slots(); i++) {
            int f = Bin.u8(d.data, i * 32), a = Bin.u8(d.data, i * 32 + 11);
            if (f == 0) break;
            if (f != 0xE5 && a != 0x0F) used.add(Bin.latin1(d.data, i * 32, 11));
        }
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name, ext = dot > 0 ? name.substring(dot + 1) : "";
        boolean plain = stem.length() >= 1 && stem.length() <= 8 && ext.length() <= 3 && name.equals(name.toUpperCase(Locale.ROOT))
                && !(dot > 0 && ext.isEmpty());
        for (char c : (stem + ext).toCharArray()) if (!shortChar(c)) plain = false;
        if (plain) {
            byte[] r = pad83(stem, ext);
            if (!used.contains(Bin.latin1(r, 0, 11))) {
                needLfn[0] = false;
                return r;
            }
        }
        needLfn[0] = true;
        String s = shortPart(stem.replaceFirst("^\\.+", ""), 8), e = shortPart(ext, 3);
        if (s.isEmpty()) s = "_";
        for (int k = 1; k < 1000000; k++) {
            String tail = "~" + k;
            byte[] r = pad83(s.substring(0, Math.min(s.length(), 8 - tail.length())) + tail, e);
            if (!used.contains(Bin.latin1(r, 0, 11))) return r;
        }
        throw new IllegalStateException(Lang.t("trop de noms courts semblables"));
    }

    private static int checksum(byte[] n) {
        int sum = 0;
        for (int i = 0; i < 11; i++) sum = (((sum & 1) << 7) + (sum >> 1) + (n[i] & 0xFF)) & 0xFF;
        return sum;
    }

    private static void put16(byte[] b, int o, int v) {
        b[o] = (byte) v;
        b[o + 1] = (byte) (v >> 8);
    }

    private static void dosTime(byte[] e, int timeOff, int dateOff, long sec) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(sec * 1000L);
        int y = c.get(Calendar.YEAR);
        if (y < 1980) {
            c.clear();
            c.set(1980, 0, 1);
            y = 1980;
        }
        if (y > 2107) y = 2107;
        int date = (y - 1980) << 9 | (c.get(Calendar.MONTH) + 1) << 5 | c.get(Calendar.DAY_OF_MONTH);
        int time = c.get(Calendar.HOUR_OF_DAY) << 11 | c.get(Calendar.MINUTE) << 5 | c.get(Calendar.SECOND) / 2;
        if (timeOff >= 0) put16(e, timeOff, time);
        put16(e, dateOff, date);
    }

    private static byte[] shortEntry(byte[] name11, int attr, long cluster, long size, long mtime) {
        byte[] e = new byte[32];
        System.arraycopy(name11, 0, e, 0, 11);
        e[11] = (byte) attr;
        dosTime(e, 14, 16, mtime);
        dosTime(e, -1, 18, mtime);
        dosTime(e, 22, 24, mtime);
        put16(e, 20, (int) (cluster >> 16));
        put16(e, 26, (int) cluster);
        e[28] = (byte) size;
        e[29] = (byte) (size >> 8);
        e[30] = (byte) (size >> 16);
        e[31] = (byte) (size >> 24);
        return e;
    }

    /** Writes the long-name entries then the short entry into the folder, growing the folder if needed. */
    private void putEntries(Dir d, String name, byte[] entry, boolean lfn) throws IOException {
        List<byte[]> list = new ArrayList<byte[]>();
        if (lfn) {
            int n = (name.length() + 12) / 13, sum = checksum(entry);
            for (int k = n; k >= 1; k--) {
                byte[] e = new byte[32];
                e[0] = (byte) (k | (k == n ? 0x40 : 0));
                for (int j = 0; j < 13; j++) {
                    int idx = (k - 1) * 13 + j;
                    int ch = idx < name.length() ? name.charAt(idx) : idx == name.length() ? 0 : 0xFFFF;
                    int o = j < 5 ? 1 + 2 * j : j < 11 ? 14 + 2 * (j - 5) : 28 + 2 * (j - 11);
                    put16(e, o, ch);
                }
                e[11] = 0x0F;
                e[13] = (byte) sum;
                list.add(e);
            }
        }
        list.add(entry);
        int need = list.size();
        while (true) {
            int run = 0, start = -1;
            boolean end = false;
            for (int i = 0; i < d.slots(); i++) {
                int f = Bin.u8(d.data, i * 32);
                if (f == 0) end = true;
                if (end || f == 0xE5) {
                    if (run == 0) start = i;
                    if (++run == need) break;
                } else {
                    run = 0;
                }
            }
            if (run == need) {
                for (int k = 0; k < need; k++) img.write(d.slot(start + k), list.get(k), 0, 32);
                return;
            }
            if (d.fixed) throw new IOException(Lang.t("le dossier racine est plein (") + rootEntries + Lang.t(" entrées)"));
            long c = allocate(1).get(0);
            zeroCluster(c);
            set(d.last, c);
            d.last = c;
            d.pos.add(dataPos + (c - 2) * clusterBytes);
            byte[] nd = new byte[d.data.length + clusterBytes];
            System.arraycopy(d.data, 0, nd, 0, d.data.length);
            d.data = nd;
        }
    }

    private void unique(Entry dir, String name, Entry except) throws IOException {
        for (Entry e : list(dir))
            if (e.name.equalsIgnoreCase(name) && (except == null || e.id != except.id || !e.name.equals(except.name)))
                throw new IOException(Lang.t("un élément porte déjà ce nom : ") + name);
    }

    private static final String FORBIDDEN = "\"*:<>?\\|";

    private void checkFatName(String name) throws IOException {
        checkName(name, 255 * 3, FORBIDDEN);
        if (name.length() > 255) throw new IOException(Lang.t("nom trop long : ") + name);
        if (name.endsWith(".") || name.endsWith(" ")) throw new IOException(Lang.t("un nom ne peut pas finir par un point ou une espace"));
    }

    private long clusterOf(Entry dir) {
        long c = ((long[]) dir.handle)[0];
        return c == rootCluster && bits == 32 ? 0 : c;
    }

    @Override public Entry mkdir(Entry dir, String name, long mtime) throws IOException {
        checkFatName(name);
        unique(dir, name, null);
        long c = allocate(1).get(0);
        zeroCluster(c);
        long p = dataPos + (c - 2) * clusterBytes;
        img.write(p, shortEntry(pad83(".", ""), 0x10, c, 0, mtime), 0, 32);
        img.write(p + 32, shortEntry(pad83("..", ""), 0x10, clusterOf(dir), 0, mtime), 0, 32);
        Dir d = dir(dir);
        boolean[] lfn = new boolean[1];
        byte[] sn = shortName(name, d, lfn);
        putEntries(d, name, shortEntry(sn, 0x10, c, 0, mtime), lfn[0]);
        return child(dir, name);
    }

    @Override public Entry addFile(Entry dir, String name, InputStream in, long size, long mtime) throws IOException {
        checkFatName(name);
        if (size > 0xFFFFFFFFL) throw new IOException(Lang.t("fichier de plus de 4 Go, trop grand pour la FAT : ") + name);
        unique(dir, name, null);
        List<Long> chain = allocate((size + clusterBytes - 1) / clusterBytes);
        byte[] buf = new byte[clusterBytes];
        long left = size;
        for (long c : chain) {
            int n = (int) Math.min(left, clusterBytes), got = 0;
            while (got < n) {
                int k = in.read(buf, got, n - got);
                if (k < 0) throw new IOException(Lang.t("fichier source plus court que prévu : ") + name);
                got += k;
            }
            java.util.Arrays.fill(buf, n, clusterBytes, (byte) 0);
            img.write(dataPos + (c - 2) * clusterBytes, buf, 0, clusterBytes);
            left -= n;
        }
        Dir d = dir(dir);
        boolean[] lfn = new boolean[1];
        byte[] sn = shortName(name, d, lfn);
        putEntries(d, name, shortEntry(sn, 0x20, chain.isEmpty() ? 0 : chain.get(0), size, mtime), lfn[0]);
        return child(dir, name);
    }

    private void clearSlots(Entry dir, Entry e) throws IOException {
        long[] h = (long[]) e.handle;
        Dir d = dir(dir);
        for (long i = h[2]; i <= h[3]; i++) img.write(d.slot((int) i), new byte[] { (byte) 0xE5 }, 0, 1);
    }

    @Override public void delete(Entry dir, Entry e) throws IOException {
        long[] h = (long[]) e.handle;
        if (h[2] < 0) throw new IOException(Lang.t("impossible de supprimer la racine"));
        if (e.isDir()) for (Entry c : list(e)) delete(e, c);
        if (h[0] >= 2) freeChain(h[0]);
        clearSlots(dir, e);
    }

    @Override public void rename(Entry dir, Entry e, String name) throws IOException {
        if (name.equals(e.name)) return;
        checkFatName(name);
        unique(dir, name, e);
        long[] h = (long[]) e.handle;
        Dir d = dir(dir);
        byte[] entry = img.read(d.slot((int) h[3]), 32);
        clearSlots(dir, e);
        d = dir(dir);
        boolean[] lfn = new boolean[1];
        byte[] sn = shortName(name, d, lfn);
        System.arraycopy(sn, 0, entry, 0, 11);
        entry[12] = 0;
        putEntries(d, name, entry, lfn[0]);
    }
}
