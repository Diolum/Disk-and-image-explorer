package fr.diolum.diskimage;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * ZFS pools (FreeBSD, TrueNAS, Proxmox, Ubuntu, Solaris x86): each file system of the pool is read like a partition, and each
 * volume (zvol) like a disk. Mirrors and RAID-Z1, 2 and 3 are read with disks missing as long as the pool allows it.
 */
final class ZfsFs extends FileSystem {
    private static final int START = 0x400000;

    // ================================================================ pool

    /** A piece of the pool: a disk, or disks grouped in a mirror or a RAID-Z. */
    private static final class Vdev {
        String type;
        long guid;
        int parity, shift;
        final List<Vdev> children = new ArrayList<Vdev>();
        DiskImage img;
        long base;

        /** Reads size bytes at this place of the vdev; the block is checked with ok, so that another copy can be tried. */
        boolean read(long pos, byte[] b, Check ok) {
            if (type.equals("raidz")) return raidz(pos, b, ok);
            if (!children.isEmpty()) {
                if (!type.equals("mirror") && !type.equals("replacing") && !type.equals("spare")) return false;
                for (Vdev c : children) if (c.read(pos, b, ok)) return true;
                return false;
            }
            if (img == null) return false;
            try {
                img.read(base + START + pos, b, 0, b.length);
            } catch (IOException e) {
                return false;
            }
            return ok.good(b);
        }

        private boolean raw(long pos, byte[] b) { return read(pos, b, Check.NONE); }

        /** RAID-Z: a block of its own width is spread over the disks, with one to three parities before its data. */
        private boolean raidz(long pos, byte[] b, Check ok) {
            int disks = children.size(), sector = 1 << shift;
            long at = pos >> shift;
            int sectors = (b.length + sector - 1) >> shift, first = (int) (at % disks), data = disks - parity;
            int full = sectors / data, rest = sectors - full * data, big = rest == 0 ? 0 : rest + parity, columns = full == 0 ? big : disks;
            int[] disk = new int[columns], size = new int[columns];
            long[] where = new long[columns];
            for (int c = 0; c < columns; c++) {
                int d = first + c;
                where[c] = at / disks << shift;
                if (d >= disks) {
                    d -= disks;
                    where[c] += sector;
                }
                disk[c] = d;
                size[c] = (c < big ? full + 1 : full) << shift;
            }
            // With a single parity, it moves to the next disk every other megabyte.
            if (parity == 1 && (pos & 1L << 20) != 0) {
                int d = disk[0];
                disk[0] = disk[1];
                disk[1] = d;
                long w = where[0];
                where[0] = where[1];
                where[1] = w;
            }
            byte[][] column = new byte[columns][];
            List<Integer> lost = new ArrayList<Integer>();
            for (int c = parity; c < columns; c++) {
                byte[] x = new byte[size[c]];
                if (children.get(disk[c]).raw(where[c], x)) column[c] = x;
                else lost.add(c);
            }
            if (lost.isEmpty()) {
                join(column, b);
                if (ok.good(b)) return true;
            }
            for (int c = 0; c < parity; c++) {
                byte[] x = new byte[size[c]];
                if (children.get(disk[c]).raw(where[c], x)) column[c] = x;
            }
            if (!lost.isEmpty()) {
                if (!rebuild(column, size, lost)) return false;
                join(column, b);
                if (ok.good(b)) return true;
            }
            // A disk gives wrong data without saying so: each is left out in turn.
            if (ok == Check.NONE || lost.size() >= parity) return false;
            for (int c = parity; c < columns; c++) {
                if (lost.contains(c)) continue;
                byte[] kept = column[c];
                List<Integer> l = new ArrayList<Integer>(lost);
                l.add(c);
                byte[][] t = column.clone();
                for (int x : l) t[x] = null;
                if (rebuild(t, size, l)) {
                    join(t, b);
                    if (ok.good(b)) return true;
                }
                column[c] = kept;
            }
            return false;
        }

        private void join(byte[][] column, byte[] b) {
            int p = 0;
            for (int c = parity; c < column.length; c++) {
                int n = Math.min(column[c].length, b.length - p);
                System.arraycopy(column[c], 0, b, p, n);
                p += n;
            }
        }

        /** Solves the missing columns from as many parities; in parity j, column c counts times (2^j)^(rank from the end). */
        private boolean rebuild(byte[][] column, int[] size, List<Integer> lost) {
            int n = lost.size(), columns = column.length;
            List<Integer> use = new ArrayList<Integer>();
            for (int j = 0; j < parity && use.size() < n; j++) if (column[j] != null) use.add(j);
            if (use.size() < n) return false;
            int length = size[0];
            int[][] m = new int[n][n];
            byte[][] v = new byte[n][];
            for (int r = 0; r < n; r++) {
                int j = use.get(r);
                v[r] = column[j].clone();
                for (int c = parity; c < columns; c++) {
                    int power = j * (columns - 1 - c) % 255;
                    int k = lost.indexOf(c);
                    if (k >= 0) m[r][k] = Raid.EXP[power] & 0xFF;
                    else for (int i = 0; i < column[c].length; i++) v[r][i] ^= Raid.times(column[c][i] & 0xFF, power);
                }
            }
            for (int k = 0; k < n; k++) {
                int r = k;
                while (r < n && m[r][k] == 0) r++;
                if (r == n) return false;
                int[] mr = m[r];
                m[r] = m[k];
                m[k] = mr;
                byte[] vr = v[r];
                v[r] = v[k];
                v[k] = vr;
                int inverse = 255 - Raid.LOG[m[k][k]];
                for (int i = 0; i < n; i++) m[k][i] = Raid.times(m[k][i], inverse) & 0xFF;
                for (int i = 0; i < length; i++) v[k][i] = Raid.times(v[k][i] & 0xFF, inverse);
                for (int o = 0; o < n; o++) {
                    if (o == k || m[o][k] == 0) continue;
                    int e = Raid.LOG[m[o][k]];
                    for (int i = 0; i < n; i++) m[o][i] ^= Raid.times(m[k][i], e) & 0xFF;
                    for (int i = 0; i < length; i++) v[o][i] ^= Raid.times(v[k][i] & 0xFF, e);
                }
            }
            for (int k = 0; k < n; k++) column[lost.get(k)] = Arrays.copyOf(v[k], size[lost.get(k)]);
            return true;
        }
    }

    /** What a block must sum up to. */
    private static class Check {
        static final Check NONE = new Check();

        boolean good(byte[] b) { return true; }
    }

    private static final class Sum extends Check {
        private final int kind;
        private final long[] want = new long[4];

        Sum(int kind, byte[] bp, int o) {
            this.kind = kind;
            for (int i = 0; i < 4; i++) want[i] = Bin.u64(bp, o + 96 + 8 * i);
        }

        @Override boolean good(byte[] b) {
            if (kind == 7) {
                long p = 0, q = 0, r = 0, s = 0;
                for (int i = 0; i + 4 <= b.length; i += 4) {
                    p += Bin.u32(b, i);
                    q += p;
                    r += q;
                    s += r;
                }
                return p == want[0] && q == want[1] && r == want[2] && s == want[3];
            }
            if (kind == 8) {
                try {
                    byte[] d = Kdf.hash("sha256").digest(b);
                    for (int i = 0; i < 4; i++) if (Bin.be64(d, 8 * i) != want[i]) return false;
                } catch (IOException e) {
                    return true;
                }
            }
            return true;
        }
    }

    /** The pool that a disk belongs to: { identifier, name, number of disks, not null when there may be more }, or null. */
    static String[] group(DiskImage img, long base, long bytes) throws IOException {
        Map<String, Object> l = label(img, base, bytes);
        if (l == null || !l.containsKey("name")) return null;
        // The label only describes the group of disks that this one is in: the others are at least one disk each.
        int disks = leaves(l.get("vdev_tree")) + (int) Math.max(0, num(l, "vdev_children") - 1);
        return new String[] { Long.toHexString(num(l, "pool_guid")), String.valueOf(l.get("name")), String.valueOf(disks), num(l, "vdev_children") > 1 ? "+" : null };
    }

    private static int leaves(Object tree) {
        if (!(tree instanceof Map)) return 0;
        Object c = ((Map<?, ?>) tree).get("children");
        if (!(c instanceof List)) return 1;
        int n = 0;
        for (Object x : (List<?>) c) n += leaves(x);
        return n;
    }

    private static long num(Map<String, Object> m, String k) {
        Object o = m.get(k);
        return o instanceof Long ? (Long) o : 0;
    }

    /** The description kept in four copies, two at each end; null when there is none. */
    private static Map<String, Object> label(DiskImage img, long base, long bytes) throws IOException {
        if (bytes < 64 << 20) return null;
        long end = bytes / 262144 * 262144;
        for (long at : new long[] { 0, 262144, end - 524288, end - 262144 }) {
            byte[] b = img.read(base + at + 16384, 8);
            // An encoded list: XDR, whatever the computer that made it.
            if (b[0] != 1 || Bin.be32(b, 4) != 0) continue;
            try {
                Map<String, Object> m = new Xdr(img.read(base + at + 16384, 112 << 10)).list();
                if (m.containsKey("pool_guid")) return m;
            } catch (RuntimeException e) {
                // a damaged copy: the next one
            }
        }
        return null;
    }

    /** The lists of named values of ZFS, in their portable form. */
    private static final class Xdr {
        private final byte[] b;
        private int p = 4;

        Xdr(byte[] b) { this.b = b; }

        private int i32() {
            p += 4;
            return (int) Bin.be32(b, p - 4);
        }

        private long i64() {
            p += 8;
            return Bin.be64(b, p - 8);
        }

        private String text() {
            int n = i32();
            String s = new String(b, p, n, StandardCharsets.UTF_8);
            p += (n + 3) / 4 * 4;
            return s;
        }

        Map<String, Object> list() {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            p += 8;
            while (true) {
                int start = p, size = i32();
                i32();
                if (size == 0) return m;
                String name = text();
                int type = i32(), count = i32();
                Object v = null;
                if (type == 1) v = 1L;
                else if (type == 8 || type == 7) v = i64();
                else if (type == 6 || type == 5) v = (long) i32();
                else if (type == 9) v = text();
                else if (type == 19) v = list();
                else if (type == 20) {
                    List<Object> l = new ArrayList<Object>();
                    for (int i = 0; i < count; i++) l.add(list());
                    v = l;
                } else p = start + size;
                m.put(name, v);
            }
        }
    }

    private static final class Pool {
        final TreeMap<Integer, Vdev> top = new TreeMap<Integer, Vdev>();
        String name;
        long guid;
        int children;
        final Map<Long, Object[]> disks = new HashMap<Long, Object[]>();
        Objects mos;
        private final Map<String, byte[]> cache = new LinkedHashMap<String, byte[]>(64, 0.75f, true) {
            private static final long serialVersionUID = 1L;

            @Override protected boolean removeEldestEntry(Map.Entry<String, byte[]> e) { return size() > 256; }
        };

        /** The tree of a group of disks, as its labels describe it. */
        private Vdev tree(Map<String, Object> m, int shift) {
            Vdev v = new Vdev();
            v.type = String.valueOf(m.get("type"));
            v.guid = num(m, "guid");
            v.parity = (int) num(m, "nparity");
            v.shift = m.containsKey("ashift") ? (int) num(m, "ashift") : shift;
            Object c = m.get("children");
            if (c instanceof List)
                for (Object x : (List<?>) c) {
                    @SuppressWarnings("unchecked") Map<String, Object> k = (Map<String, Object>) x;
                    v.children.add(tree(k, v.shift));
                }
            Object[] d = disks.get(v.guid);
            if (d != null && v.children.isEmpty()) {
                v.img = (DiskImage) d[0];
                v.base = (Long) d[1];
            }
            return v;
        }

        /** Reads and decompresses the block that a pointer describes; null for a hole. */
        byte[] block(byte[] b, int o) throws IOException {
            long prop = Bin.u64(b, o + 48);
            if ((prop & 1L << 39) != 0) return embedded(b, o, prop);
            if (Bin.u64(b, o) == 0 && Bin.u64(b, o + 8) == 0) return null;
            if (prop >= 0) throw new IOException(Lang.t("réserve ZFS créée sur un processeur gros-boutiste (SPARC, PowerPC), non prise en charge"));
            if ((prop & 1L << 61) != 0 && (int) (prop >> 48 & 0xFF) != 0 && encrypted((int) (prop >> 48 & 0xFF))) throw new IOException(Lang.t("jeu de données ZFS chiffré, non pris en charge"));
            int lsize = (int) ((prop & 0xFFFF) + 1) * 512, psize = (int) ((prop >> 16 & 0xFFFF) + 1) * 512, method = (int) (prop >> 32 & 0x7F), sum = (int) (prop >> 40 & 0xFF);
            String key = Bin.u64(b, o) + ":" + Bin.u64(b, o + 8) + ":" + psize;
            synchronized (cache) {
                byte[] c = cache.get(key);
                if (c != null) return c;
            }
            Check ok = sum == 7 || sum == 8 ? new Sum(sum, b, o) : Check.NONE;
            byte[] raw = null;
            for (int k = 0; k < 3 && raw == null; k++) {
                long w = Bin.u64(b, o + 16 * k), off = Bin.u64(b, o + 16 * k + 8);
                if (w == 0 && off == 0) continue;
                if (off < 0) raw = gang(w, off, psize, ok);
                else raw = place(w, off, psize, ok);
            }
            if (raw == null) throw new IOException(Lang.t("bloc ZFS illisible : disque absent ou données abîmées"));
            byte[] out = unpack(raw, 0, psize, lsize, method);
            synchronized (cache) {
                cache.put(key, out);
            }
            return out;
        }

        private static boolean encrypted(int type) { return type >= 19 && type <= 20 || type == 10 || type == 11; }

        private byte[] place(long w, long off, int size, Check ok) {
            Vdev v = top.get((int) (w >>> 32));
            byte[] r = new byte[size];
            return v != null && v.read((off & Long.MAX_VALUE) << 9, r, ok) ? r : null;
        }

        /** A block for which no single place was found: a header gives up to three pieces. */
        private byte[] gang(long w, long off, int size, Check ok) throws IOException {
            byte[] h = place(w, off, 512, Check.NONE), out = new byte[size];
            if (h == null) return null;
            int p = 0;
            for (int i = 0; i < 3 && p < size; i++) {
                byte[] x = block(h, 128 * i);
                if (x == null) continue;
                System.arraycopy(x, 0, out, p, Math.min(x.length, size - p));
                p += x.length;
            }
            return ok.good(out) ? out : null;
        }

        /** A tiny block, kept in its pointer. */
        private static byte[] embedded(byte[] b, int o, long prop) throws IOException {
            int lsize = (int) (prop & 0x1FFFFFF) + 1, psize = (int) (prop >> 25 & 0x7F) + 1;
            byte[] in = new byte[112];
            int n = 0;
            for (int i = 0; i < 128; i++) if ((i < 48 || i >= 56) && (i < 80 || i >= 88)) in[n++] = b[o + i];
            return unpack(in, 0, psize, lsize, (int) (prop >> 32 & 0x7F));
        }
    }

    static byte[] unpack(byte[] in, int off, int n, int size, int method) throws IOException {
        if (method == 2) return n == size && off == 0 && in.length == size ? in : Arrays.copyOf(Arrays.copyOfRange(in, off, off + Math.min(n, size)), size);
        byte[] out = new byte[size];
        if (method >= 5 && method <= 13) return Arrays.copyOf(Codecs.inflate(in, off, n, size, false), size);
        if (method == 15) {
            Codecs.lz4(in, off + 4, (int) Bin.be32(in, off), out, 0, size);
            return out;
        }
        if (method == 16) {
            // The usual mark of zstd is left out to save room.
            int k = (int) Bin.be32(in, off);
            byte[] z = new byte[k + 4];
            z[0] = 0x28;
            z[1] = (byte) 0xB5;
            z[2] = 0x2F;
            z[3] = (byte) 0xFD;
            System.arraycopy(in, off + 8, z, 4, k);
            return Arrays.copyOf(Zstd.decompressFirst(z, 0, z.length, size), size);
        }
        int p = off, o = 0;
        if (method == 14) {
            while (o < size) {
                int c = in[p++] & 0xFF;
                if (c < 64) {
                    int k = Math.min(c + 1, size - o);
                    System.arraycopy(in, p, out, o, k);
                    p += c + 1;
                    o += k;
                } else o += c - 63;
            }
            return out;
        }
        if (method == 1 || method == 3) {
            for (int map = 0, bit = 256; o < size;) {
                if (bit == 256) {
                    bit = 1;
                    map = in[p++] & 0xFF;
                }
                if ((map & bit) != 0) {
                    int a = in[p] & 0xFF, c = in[p + 1] & 0xFF, length = (a >> 2) + 3, back = (a << 8 | c) & 0x3FF;
                    p += 2;
                    if (back == 0 || back > o) throw new IOException(Lang.t("données compressées ZFS abîmées"));
                    for (int i = 0; i < length && o < size; i++, o++) out[o] = out[o - back];
                } else out[o++] = in[p++];
                bit <<= 1;
            }
            return out;
        }
        throw new IOException(Lang.t("compression ZFS inconnue (") + method + ")");
    }

    // ================================================================ objects

    /** An object: a file, a folder, a table; its contents are cut into blocks reached through a tree of pointers. */
    private static final class Node {
        byte[] b;
        int type, levels, pointers, bonusType, bonusLength, indirect, slots;
        long last;
        int blockSize;

        Node(byte[] src, int o) {
            slots = (src[o + 12] & 0xFF) + 1;
            b = Arrays.copyOfRange(src, o, Math.min(src.length, o + 512 * slots));
            type = b[0] & 0xFF;
            indirect = b[1] & 0xFF;
            levels = b[2] & 0xFF;
            pointers = b[3] & 0xFF;
            bonusType = b[4] & 0xFF;
            blockSize = Bin.u16(b, 8) * 512;
            bonusLength = Bin.u16(b, 10);
            last = Bin.u64(b, 16);
        }

        byte[] bonus() { return Arrays.copyOfRange(b, 64 + 128 * pointers, 64 + 128 * pointers + bonusLength); }
    }

    private static final class Objects {
        final Pool pool;
        final Node meta;
        final int kind;

        Objects(Pool pool, byte[] b, int o) throws IOException {
            this.pool = pool;
            byte[] x = pool.block(b, o);
            if (x == null) throw new IOException(Lang.t("jeu de données ZFS vide"));
            meta = new Node(x, 0);
            kind = (int) Bin.u64(x, 704);
        }

        byte[] block(Node n, long id) throws IOException {
            if (id > n.last || n.levels == 0) return null;
            int per = n.indirect - 7;
            byte[] b = n.b;
            int o = 64;
            for (int level = n.levels - 1; level >= 0; level--) {
                long i = id >> per * level;
                if (level < n.levels - 1) i &= (1L << per) - 1;
                else if (i >= n.pointers) return null;
                o = (level == n.levels - 1 ? 64 : 0) + (int) i * 128;
                b = pool.block(b, o);
                if (b == null) return null;
            }
            return b;
        }

        Node node(long id) throws IOException {
            long at = id * 512;
            byte[] b = block(meta, at / meta.blockSize);
            if (b == null) throw new IOException(Lang.t("objet ZFS absent : ") + id);
            Node n = new Node(b, (int) (at % meta.blockSize));
            if (n.type == 0) throw new IOException(Lang.t("objet ZFS absent : ") + id);
            return n;
        }

        /** A table of names: a single block when it is small, a series of leaves otherwise. */
        Map<String, Object> table(long id) throws IOException {
            Map<String, Object> out = new TreeMap<String, Object>();
            Node n = node(id);
            byte[] b = block(n, 0);
            if (b == null) return out;
            long kind = Bin.u64(b, 0);
            if (kind == (1L << 63) + 3) {
                for (int o = 64; o + 64 <= b.length; o += 64) {
                    int e = o + 14;
                    while (e < o + 64 && b[e] != 0) e++;
                    if (e > o + 14) out.put(new String(b, o + 14, e - o - 14, StandardCharsets.UTF_8), Bin.u64(b, o));
                }
                return out;
            }
            if (kind != (1L << 63) + 1) throw new IOException(Lang.t("table ZFS illisible"));
            for (long k = 1; k <= n.last; k++) {
                byte[] l = block(n, k);
                if (l != null && Bin.u64(l, 0) == 1L << 63 && Bin.u32(l, 24) == 0x2AB1EAF) leaf(l, out);
            }
            return out;
        }

        private static void leaf(byte[] l, Map<String, Object> out) {
            int shift = 31 - Integer.numberOfLeadingZeros(l.length), first = 48 + (2 << shift - 5), chunks = (l.length - first) / 24;
            for (int c = 0; c < chunks; c++) {
                int o = first + 24 * c;
                if ((l[o] & 0xFF) != 252) continue;
                int width = l[o + 1] & 0xFF, name = Bin.u16(l, o + 6), count = Bin.u16(l, o + 10);
                byte[] s = array(l, first, Bin.u16(l, o + 4), name), v = array(l, first, Bin.u16(l, o + 8), width * count);
                int e = 0;
                while (e < s.length && s[e] != 0) e++;
                Object value = v;
                if (width == 8 && count == 1) value = Bin.be64(v, 0);
                out.put(new String(s, 0, e, StandardCharsets.UTF_8), value);
            }
        }

        private static byte[] array(byte[] l, int first, int chunk, int n) {
            byte[] r = new byte[n];
            for (int p = 0; p < n && chunk != 0xFFFF; p += 21) {
                int o = first + 24 * chunk;
                System.arraycopy(l, o + 1, r, p, Math.min(21, n - p));
                chunk = Bin.u16(l, o + 22);
            }
            return r;
        }
    }

    // ================================================================ opening

    /** The pool that starts at base, or null. notes: remarks for the user. */
    private static Pool open(DiskImage img, long base, long bytes, List<String> notes) throws IOException {
        Map<String, Object> mine = label(img, base, bytes);
        if (mine == null || !mine.containsKey("name")) return null;
        Pool p = new Pool();
        p.name = String.valueOf(mine.get("name"));
        p.guid = num(mine, "pool_guid");
        p.children = (int) Math.max(1, num(mine, "vdev_children"));
        List<Object[]> labels = new ArrayList<Object[]>();
        labels.add(new Object[] { mine, img, base, bytes });
        for (int i = 0; i < (img.pool == null ? 1 : img.pool.count()); i++) {
            DiskImage d = i == 0 ? img : img.pool.disk(i);
            for (long[] r : Groups.regions(d)) {
                if (i == 0 && r[0] == base) continue;
                Map<String, Object> l = label(d, r[0], r[1]);
                if (l != null && num(l, "pool_guid") == p.guid) labels.add(new Object[] { l, d, r[0], r[1] });
            }
        }
        for (Object[] l : labels) {
            @SuppressWarnings("unchecked") Map<String, Object> m = (Map<String, Object>) l[0];
            if (!p.disks.containsKey(num(m, "guid"))) p.disks.put(num(m, "guid"), new Object[] { l[1], l[2] });
        }
        for (Object[] l : labels) {
            @SuppressWarnings("unchecked") Map<String, Object> m = (Map<String, Object>) l[0];
            if (!(m.get("vdev_tree") instanceof Map)) continue;
            @SuppressWarnings("unchecked") Map<String, Object> t = (Map<String, Object>) m.get("vdev_tree");
            int id = (int) num(t, "id");
            if (!p.top.containsKey(id)) p.top.put(id, p.tree(t, 9));
        }
        // The most recent state whose root can be read; a pool in use keeps the last ones for that.
        TreeMap<Long, byte[]> states = new TreeMap<Long, byte[]>();
        for (Object[] l : labels) {
            long b = (Long) l[2], end = (Long) l[3] / 262144 * 262144;
            for (long at : new long[] { 0, 262144, end - 524288, end - 262144 }) {
                byte[] u = ((DiskImage) l[1]).read(b + at + 131072, 131072);
                for (int o = 0; o < u.length; o += 1024) if (Bin.u64(u, o) == 0x00BAB10CL) states.put(Bin.u64(u, o + 16), Arrays.copyOfRange(u, o, o + 1024));
            }
        }
        IOException trouble = null;
        for (byte[] u : states.descendingMap().values()) {
            try {
                p.mos = new Objects(p, u, 40);
                p.mos.table(1);
                return p;
            } catch (IOException e) {
                if (trouble == null) trouble = e;
            } catch (RuntimeException e) {
                if (trouble == null) trouble = new IOException(Lang.t("structure incohérente"));
            }
        }
        throw trouble != null ? trouble : new IOException(Lang.t("aucun état lisible"));
    }

    /** Everything a pool holds: file systems (ZfsFs) and volumes (DiskImage), by name; null when there is no pool here. */
    static Map<String, Object> read(DiskImage img, long base, long bytes, List<String> notes) {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        try {
            if (label(img, base, bytes) == null) return null;
        } catch (IOException e) {
            return null;
        }
        try {
            Pool p = open(img, base, bytes, notes);
            if (p == null) return null;
            if (p.top.size() < p.children) notes.add("ZFS " + p.name + Lang.t(" : ") + p.top.size() + Lang.t(" groupes de disques sur ") + p.children + Lang.t(", certains fichiers seront illisibles"));
            walk(p, (Long) p.mos.table(1).get("root_dataset"), p.name, out, notes, 0);
        } catch (IOException e) {
            notes.add("ZFS : " + e.getMessage());
        } catch (RuntimeException e) {
            notes.add("ZFS : " + Lang.t("structure incohérente"));
        }
        return out;
    }

    private static void walk(Pool p, long dir, String name, Map<String, Object> out, List<String> notes, int depth) throws IOException {
        if (depth > 50 || out.size() > 500) return;
        byte[] d = p.mos.node(dir).bonus();
        long head = Bin.u64(d, 8), children = Bin.u64(d, 32);
        if (head != 0) {
            byte[] s = p.mos.node(head).bonus();
            try {
                if (Bin.u64(s, 128 + 48) != 0) {
                    Objects o = new Objects(p, s, 128);
                    if (o.kind == 2) out.put(name, new ZfsFs(p, o, name, Bin.u64(s, 72), Bin.u64(s, 48)));
                    else if (o.kind == 3) out.put(name, new Zvol(o, name));
                }
            } catch (IOException e) {
                notes.add("ZFS " + name + Lang.t(" : ") + e.getMessage());
            }
        }
        if (children == 0) return;
        for (Map.Entry<String, Object> c : p.mos.table(children).entrySet())
            // The names in $ are those of the pool's own housekeeping.
            if (c.getValue() instanceof Long && !c.getKey().startsWith("$")) walk(p, (Long) c.getValue(), name + "/" + c.getKey(), out, notes, depth + 1);
    }

    /** A volume of the pool, usually the disk of a virtual machine. */
    private static final class Zvol extends DiskImage {
        private final Objects set;
        private final Node data;
        private final long size;
        private final String name;

        Zvol(Objects set, String name) throws IOException {
            this.set = set;
            this.name = name;
            data = set.node(1);
            size = (Long) set.table(2).get("size");
        }

        @Override public long size() { return size; }

        @Override public String description() { return Lang.t("volume ZFS ") + name; }

        @Override public String writeRefusal() { return Lang.t("un volume ZFS est en lecture seule"); }

        @Override public void close() { }

        @Override public void read(long pos, byte[] buf, int off, int len) throws IOException {
            while (len > 0) {
                int in = (int) (pos % data.blockSize), n = Math.min(len, data.blockSize - in);
                byte[] b = pos >= size ? null : set.block(data, pos / data.blockSize);
                if (b == null) Arrays.fill(buf, off, off + n, (byte) 0);
                else System.arraycopy(b, in, buf, off, n);
                pos += n;
                off += n;
                len -= n;
            }
        }
    }

    // ================================================================ one file system

    private final Pool pool;
    private final Objects set;
    private final String name;
    private final long used, created, rootId;
    /** What the attributes of the files are, and in which order: for each layout, their numbers; for each number, name and size. */
    private final Map<Integer, int[]> layouts = new HashMap<Integer, int[]>();
    private final Map<Integer, String> attributes = new HashMap<Integer, String>();
    private final Map<Integer, Integer> sizes = new HashMap<Integer, Integer>();

    private ZfsFs(Pool pool, Objects set, String name, long used, long created) throws IOException {
        this.pool = pool;
        this.set = set;
        this.name = name;
        this.used = used;
        this.created = created;
        Map<String, Object> master = set.table(1);
        Object r = master.get("ROOT"), sa = master.get("SA_ATTRS");
        if (!(r instanceof Long)) throw new IOException(Lang.t("racine ZFS introuvable"));
        rootId = (Long) r;
        if (sa instanceof Long && (Long) sa != 0) {
            Map<String, Object> t = set.table((Long) sa);
            for (Map.Entry<String, Object> e : set.table((Long) t.get("REGISTRY")).entrySet()) {
                long v = (Long) e.getValue();
                attributes.put((int) (v & 0xFFFF), e.getKey());
                sizes.put((int) (v & 0xFFFF), (int) (v >> 24 & 0xFFFF));
            }
            for (Map.Entry<String, Object> e : set.table((Long) t.get("LAYOUTS")).entrySet()) {
                if (!(e.getValue() instanceof byte[])) continue;
                byte[] b = (byte[]) e.getValue();
                int[] l = new int[b.length / 2];
                for (int i = 0; i < l.length; i++) l[i] = Bin.u16be(b, 2 * i);
                layouts.put(Integer.parseInt(e.getKey()), l);
            }
        }
    }

    private static final class Info {
        Node node;
        long id, size, mtime, uid, gid, links, rdev;
        int mode;
        byte[] link;
    }

    private Info info(long id) throws IOException {
        Info i = new Info();
        i.id = id;
        i.node = set.node(id);
        byte[] b = i.node.bonus();
        if (i.node.bonusType == 17) {
            // The fixed layout of the first versions.
            i.mtime = Bin.u64(b, 16);
            i.mode = (int) Bin.u64(b, 72);
            i.size = Bin.u64(b, 80);
            i.links = Bin.u64(b, 96);
            i.rdev = Bin.u64(b, 112);
            i.uid = Bin.u64(b, 128);
            i.gid = Bin.u64(b, 136);
            if ((i.mode & 0xF000) == 0xA000 && b.length > 264) i.link = Arrays.copyOfRange(b, 264, (int) Math.min(b.length, 264 + i.size));
            return i;
        }
        attributes(b, i);
        if ((i.node.b[7] & 4) != 0) {
            byte[] spill = pool.block(i.node.b, i.node.b.length - 128);
            if (spill != null) attributes(spill, i);
        }
        return i;
    }

    private void attributes(byte[] b, Info i) {
        if (b.length < 8 || Bin.u32(b, 0) != 0x2F505AL) return;
        int info = Bin.u16(b, 4), p = (info >> 10 & 0x3F) << 3, variable = 0;
        int[] l = layouts.get(info & 0x3FF);
        if (l == null) return;
        for (int a : l) {
            Integer n = sizes.get(a);
            String s = attributes.get(a);
            if (n == null || s == null) return;
            if (n == 0) n = Bin.u16(b, 6 + 2 * variable++);
            if (p + n > b.length) return;
            if (s.equals("ZPL_MODE")) i.mode = (int) Bin.u64(b, p);
            else if (s.equals("ZPL_SIZE")) i.size = Bin.u64(b, p);
            else if (s.equals("ZPL_MTIME")) i.mtime = Bin.u64(b, p);
            else if (s.equals("ZPL_UID")) i.uid = Bin.u64(b, p);
            else if (s.equals("ZPL_GID")) i.gid = Bin.u64(b, p);
            else if (s.equals("ZPL_LINKS")) i.links = Bin.u64(b, p);
            else if (s.equals("ZPL_RDEV")) i.rdev = Bin.u64(b, p);
            else if (s.equals("ZPL_SYMLINK")) i.link = Arrays.copyOfRange(b, p, p + n);
            p += (n + 7) / 8 * 8;
        }
    }

    @Override boolean parallel() { return true; }

    @Override public String typeName() { return "ZFS"; }

    /** The name of its partition already says it, unless it is under another one. */
    @Override public String label() { return name.indexOf('/') < 0 ? null : name; }

    @Override public long usedBytes() { return used; }

    @Override public List<String[]> info() {
        List<String[]> l = new ArrayList<String[]>();
        l.add(new String[] { Lang.t("Système de fichiers"), "ZFS" });
        l.add(new String[] { Lang.t("Réserve"), pool.name });
        l.add(new String[] { Lang.t("Jeu de données"), name });
        l.add(new String[] { Lang.t("Espace occupé"), Bin.size(used) });
        l.add(new String[] { Lang.t("Créé le"), Bin.date(created) });
        return l;
    }

    @Override public Entry root() throws IOException { return entry("", "/", info(rootId)); }

    private Entry entry(String name, String path, Info i) throws IOException {
        int kind = i.mode & 0xF000;
        char t = kind == 0x4000 ? 'd' : kind == 0x8000 ? '-' : kind == 0xA000 ? 'l' : kind == 0x2000 ? 'c' : kind == 0x6000 ? 'b' : kind == 0x1000 ? 'p' : kind == 0xC000 ? 's' : '?';
        String link = null;
        if (t == 'l') {
            byte[] b = i.link != null ? i.link : read(i, 0, (int) Math.min(4096, i.size));
            link = new String(b, StandardCharsets.UTF_8);
        }
        return new Entry(this, name, path, t, t == '-' || t == 'l' ? i.size : 0, i.mtime, i.mode & 07777, i.uid, i.gid, (int) i.links, i.id, link, t == 'c' || t == 'b' ? (int) i.rdev : -1, i);
    }

    @Override public List<Entry> list(Entry dir) throws IOException {
        List<Entry> l = new ArrayList<Entry>();
        for (Map.Entry<String, Object> e : set.table(((Info) dir.handle).id).entrySet()) {
            if (!(e.getValue() instanceof Long)) continue;
            long id = (Long) e.getValue() & 0xFFFFFFFFFFFFL;
            try {
                l.add(entry(e.getKey(), dir.childPath(e.getKey()), info(id)));
            } catch (IOException x) {
                l.add(new Entry(this, e.getKey(), dir.childPath(e.getKey()), '?', 0, 0, 0, 0, 0, 0, id, null, -1, null));
            }
        }
        return l;
    }

    private byte[] read(Info i, long pos, int n) throws IOException {
        byte[] out = new byte[n];
        int size = i.node.blockSize;
        for (int done = 0; done < n;) {
            long at = pos + done;
            int in = (int) (at % size), k = Math.min(n - done, size - in);
            byte[] b = set.block(i.node, at / size);
            if (b != null) System.arraycopy(b, in, out, done, Math.min(k, b.length - in));
            done += k;
        }
        return out;
    }

    @Override byte[] read(Entry file, long pos, int n) throws IOException {
        Info i = (Info) file.handle;
        byte[] b = read(i, pos, (int) Math.max(0, Math.min(n, i.size - pos)));
        return b.length == n ? b : Arrays.copyOf(b, n);
    }

    @Override public void copy(Entry file, OutputStream out, long max) throws IOException {
        if (!(file.handle instanceof Info)) throw new IOException(Lang.t("ce n'est pas un fichier : ") + file.path);
        Info i = (Info) file.handle;
        long total = Math.min(max, i.size);
        for (long p = 0; p < total; p += 1 << 20) {
            int n = (int) Math.min(1 << 20, total - p);
            if (!before(out, n)) out.write(read(i, p, n));
        }
    }
}
