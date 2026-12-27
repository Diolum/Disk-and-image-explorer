package fr.diolum.diskimage;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * ReFS 3, the file system of Windows Server and of the Dev Drives of Windows 11. Written from public descriptions of the
 * format (see SOURCES.txt), without a real volume at hand: every page of the tables is checked against its checksum before
 * it is used, so that a misunderstanding gives a refusal and not wrong files.
 */
final class RefsFs extends Runs {
    private static final long[] CRC64 = new long[256];
    private static final int[] CRC32C = new int[256];

    static {
        for (int i = 0; i < 256; i++) {
            long a = i;
            int b = i;
            for (int k = 0; k < 8; k++) {
                a = (a & 1) != 0 ? a >>> 1 ^ 0x9A6C9329AC4BC9B5L : a >>> 1;
                b = (b & 1) != 0 ? b >>> 1 ^ 0x82F63B78 : b >>> 1;
            }
            CRC64[i] = a;
            CRC32C[i] = b;
        }
    }

    private final int cluster, slots, major, minor;
    private final long clusters;
    private long perContainer;
    /** Where each container really is; a negative place when its contents are compressed. */
    private Map<Long, Long> containers;
    private final Map<Long, Row> objects = new HashMap<Long, Row>();
    private final byte[] checkpoint;
    private String label;

    /** The version of a volume that starts here: { major, minor }, or null. */
    static int[] version(byte[] b) { return Bin.latin1(b, 3, 4).equals("ReFS") && Bin.latin1(b, 16, 4).equals("FSRS") ? new int[] { b[40] & 0xFF, b[41] & 0xFF } : null; }

    static FileSystem probe(DiskImage img, long start, long bytes, List<String> notes) {
        try {
            if (bytes < 1 << 20) return null;
            byte[] b = img.read(start, 512);
            int[] v = version(b);
            if (v == null || v[0] != 3) return null;
            try {
                return new RefsFs(img, start, bytes, b);
            } catch (IOException e) {
                if (notes != null) notes.add("ReFS " + v[0] + "." + v[1] + Lang.t(" : ") + e.getMessage());
            }
        } catch (IOException | RuntimeException e) {
            // not readable
        }
        return null;
    }

    private RefsFs(DiskImage img, long base, long bytes, byte[] b) throws IOException {
        super(img, base, bytes);
        long c = Bin.u32(b, 32) * Bin.u32(b, 36);
        if (c != 4096 && c != 65536) throw damaged();
        cluster = (int) c;
        slots = cluster == 4096 ? 4 : 1;
        clusters = Bin.u64(b, 24) / Bin.u32(b, 36);
        major = b[40] & 0xFF;
        minor = b[41] & 0xFF;
        byte[] sup = null;
        for (long at : new long[] { 0x1E, clusters - 2, clusters - 3 }) {
            byte[] s = one(at);
            if (s != null && Bin.latin1(s, 0, 4).equals("SUPB") && (sup == null || !sound(sup, 0x78)) && (sup == null || sound(s, 0x78))) sup = s;
        }
        if (sup == null) throw new IOException(Lang.t("superbloc introuvable"));
        byte[] best = null;
        int list = (int) Bin.u32(sup, 0x70);
        for (int i = 0; i < Math.min(2, Bin.u32(sup, 0x74)) && list + 8 * i + 8 <= cluster; i++) {
            byte[] k = one(Bin.u64(sup, list + 8 * i));
            if (k == null || !Bin.latin1(k, 0, 4).equals("CHKP")) continue;
            boolean good = sound(k, 0x58);
            if (best == null || good && !sound(best, 0x58) || good == sound(best, 0x58) && Bin.u64(k, 0x60) > Bin.u64(best, 0x60)) best = k;
        }
        if (best == null) throw new IOException(Lang.t("point de reprise introuvable"));
        checkpoint = best;
        // These tables exist in two copies; the first two are the only ones whose addresses are real ones.
        Map<Long, Long> places = new HashMap<Long, Long>();
        for (Row r : root(7, 8)) {
            if (r.valueLength < 0xA0 || r.keyLength < 8) continue;
            perContainer = Bin.u32(r.b, r.value + 0x18);
            boolean packed = false;
            for (int i = 0x30; i < 0x4C; i++) packed |= r.b[r.value + i] != 0;
            long at = Bin.u64(r.b, r.value + r.valueLength - 16);
            places.put(Bin.u64(r.b, r.key), packed ? -1 - at : at);
        }
        if (places.isEmpty() || perContainer < 256 || (perContainer & perContainer - 1) != 0) throw damaged();
        containers = places;
        for (Row r : root(0, 5)) if (r.keyLength >= 16 && r.valueLength >= 0x50) objects.put(Bin.u64(r.b, r.key + 8), r);
        if (!objects.containsKey(0x600L)) throw damaged();
        for (long id = 0x500; id <= 0x501 && label == null; id++) {
            try {
                for (Row r : object(id)) if (r.keyLength >= 2 && Bin.u16(r.b, r.key) == 0x510 && r.valueLength > 0) label = new String(r.b, r.value, r.valueLength, StandardCharsets.UTF_16LE);
            } catch (IOException e) {
                // only the label
            }
        }
    }

    // ---------------------------------------------------------------- pages

    private byte[] one(long n) {
        try {
            return n <= 0 || n >= clusters ? null : at(n * cluster, cluster);
        } catch (IOException e) {
            return null;
        }
    }

    /** Checks a block that holds its own checksum, in a reference to itself. */
    private static boolean sound(byte[] b, int where) {
        int o = (int) Bin.u32(b, where), n = (int) Bin.u32(b, where + 4);
        if (o < 0x50 || n < 0x30 || o + n > b.length) return false;
        byte[] t = b.clone();
        java.util.Arrays.fill(t, o, o + n, (byte) 0);
        return good(t, b, o);
    }

    /** Compares a block with the checksum of a reference; true when the reference has none. */
    private static boolean good(byte[] page, byte[] ref, int o) {
        int type = ref[o + 34] & 0xFF, at = o + 32 + (ref[o + 35] & 0xFF);
        if (type == 1) {
            int c = -1;
            for (byte x : page) c = c >>> 8 ^ CRC32C[(c ^ x) & 0xFF];
            return ~c == Bin.i32(ref, at);
        }
        if (type == 2) {
            long c = -1;
            for (byte x : page) c = c >>> 8 ^ CRC64[(int) (c ^ x) & 0xFF];
            c = ~c;
            return c == Bin.u64(ref, at) || c == 0xABBAFFFFABBAFFFEL && Bin.u64(ref, at) == 0xABBAFFFFABBAFFFFL;
        }
        if (type == 4) {
            try {
                byte[] d = Kdf.hash("sha256").digest(page);
                for (int i = 0; i < 32; i++) if (d[i] != ref[at + i]) return false;
                return true;
            } catch (IOException e) {
                return false;
            }
        }
        return type == 0;
    }

    /** From the addresses used in the tables to the real ones: the high part names a container, which may have moved. */
    private long real(long v) throws IOException {
        if (containers == null) return v;
        Long c = containers.get(v / (2 * perContainer));
        if (c == null) throw new IOException(Lang.t("adresse de bloc hors limites"));
        if (c < 0) throw new IOException(Lang.t("données compressées par ReFS, non prises en charge"));
        return c + (v & perContainer - 1);
    }

    private byte[] page(byte[] ref, int o) throws IOException {
        byte[] p = new byte[slots * cluster];
        for (int i = 0; i < slots; i++) System.arraycopy(at(real(Bin.u64(ref, o + 8 * i)) * cluster, cluster), 0, p, i * cluster, cluster);
        if (!Bin.latin1(p, 0, 4).equals("MSB+") || !good(p, ref, o)) throw new IOException(Lang.t("page de table ReFS abîmée"));
        return p;
    }

    /** A line of a table: a key and a value, in the page that holds them. */
    private static final class Row {
        byte[] b;
        int start, key, keyLength, value, valueLength;
    }

    /** One of the main tables, from its first copy or from the second one. */
    private List<Row> root(int first, int second) throws IOException {
        IOException trouble = null;
        boolean table = (Bin.u32(checkpoint, 0x78) & 0x200) != 0;
        int at = table ? (int) Bin.u32(checkpoint, 0x94) : 0x94;
        for (int n : new int[] { first, second }) {
            if (n < 0 || at < 0 || at + 52 > cluster) continue;
            int o = (int) Bin.u32(checkpoint, at + 4 * n);
            if (o < 0x50 || o + 0x30 > cluster) continue;
            try {
                List<Row> l = new ArrayList<Row>();
                byte[] p = page(checkpoint, o);
                rows(p, 0x50 + (int) Bin.u32(p, 0x50), false, l, 0);
                return l;
            } catch (IOException e) {
                trouble = e;
            } catch (RuntimeException e) {
                trouble = damaged();
            }
        }
        throw trouble != null ? trouble : damaged();
    }

    /** The lines of a node and of those under it. Places are counted from the header of the node. */
    private void rows(byte[] b, int node, boolean places, List<Row> out, int depth) throws IOException {
        if (depth > 12 || node < 0 || node + 40 > b.length) throw damaged();
        int level = b[node + 12] & 0xFF, count = (int) Bin.u32(b, node + 20), index = node + (int) Bin.u32(b, node + 16);
        if (count < 0 || index < node || index + 4L * count > b.length) throw damaged();
        for (int i = 0; i < count; i++) {
            Row r = new Row();
            r.b = b;
            r.start = node + Bin.u16(b, index + 4 * i);
            if (r.start + 16 > b.length) throw damaged();
            // The leaves of the list of places of a file have lines of their own, without the usual header.
            if (places && level == 0) {
                if (r.start + 24 > b.length) throw damaged();
                out.add(r);
                continue;
            }
            r.key = r.start + Bin.u16(b, r.start + 4);
            r.keyLength = Bin.u16(b, r.start + 6);
            r.value = r.start + Bin.u16(b, r.start + 10);
            r.valueLength = (int) Bin.u32(b, r.start + 12);
            if (r.valueLength < 0 || r.key + r.keyLength > b.length || r.value + r.valueLength > b.length) throw damaged();
            if (level == 0) out.add(r);
            else {
                if (r.valueLength < 0x30) throw damaged();
                byte[] p = page(b, r.value);
                rows(p, 0x50 + (int) Bin.u32(p, 0x50), places, out, depth + 1);
            }
        }
    }

    private List<Row> object(long id) throws IOException {
        Row o = objects.get(id);
        if (o == null) throw new IOException(Lang.t("objet ReFS absent : ") + Long.toHexString(id));
        List<Row> l = new ArrayList<Row>();
        byte[] p = page(o.b, o.value + 0x20);
        try {
            rows(p, 0x50 + (int) Bin.u32(p, 0x50), false, l, 0);
        } catch (RuntimeException e) {
            throw damaged();
        }
        return l;
    }

    // ---------------------------------------------------------------- files

    private static final class Item extends Node {
        /** The record of the file; for a file with several names it is elsewhere, in the folder where it was created. */
        Row record;
        long home, ordinal;
    }

    private static long seconds(long t) { return t / 10000000 - 11644473600L; }

    @Override Node top() {
        Item n = new Item();
        n.id = 0x600;
        n.mode = 040755;
        return n;
    }

    @Override List<Object[]> names(Node dir) throws IOException {
        List<Object[]> out = new ArrayList<Object[]>();
        for (Row r : object(dir.id)) {
            if (r.keyLength < 6 || Bin.u16(r.b, r.key) != 0x30) continue;
            Item n = new Item();
            boolean inside = (Bin.u16(r.b, r.key + 2) & 1) != 0;
            if (r.valueLength < (inside ? 0xA8 : 72)) continue;
            int v = r.value;
            long flags = Bin.u32(r.b, v + (inside ? 0x48 : 0x40)), tag = Bin.u32(r.b, v + (inside ? 0x7C : 0x44));
            n.mtime = seconds(Bin.u64(r.b, v + (inside ? 0x30 : 0x18)));
            n.size = Bin.u64(r.b, v + (inside ? 0x58 : 0x38));
            n.mode = 0100000 | ((flags & 1) != 0 ? 0444 : 0644);
            if (inside) {
                n.record = r;
                n.home = dir.id;
                n.ordinal = Bin.u64(r.b, v + 0x80);
            } else {
                n.ordinal = Bin.u64(r.b, v);
                n.home = Bin.u64(r.b, v + 8);
                if ((flags & 0x10000000L) != 0) {
                    n.mode = 040755;
                    n.size = 0;
                    n.id = objects.containsKey(n.home) && n.home != dir.id ? n.home : n.ordinal;
                }
            }
            if (n.id == 0) n.id = n.ordinal;
            if ((n.mode & 0170000) != 040000 && (tag == 0xA000000CL || tag == 0xA000001DL)) link(n);
            out.add(new Object[] { new String(r.b, r.key + 4, r.keyLength - 4, StandardCharsets.UTF_16LE), n });
        }
        return out;
    }

    /** The record of a file whose name does not hold it. */
    private Row record(Item n) throws IOException {
        if (n.record != null) return n.record;
        for (Row r : object(n.home))
            if (r.keyLength >= 16 && r.valueLength >= 0xA8 && Bin.u16(r.b, r.key) == 0x40 && (Bin.u64(r.b, r.key + 8) == n.ordinal || Bin.u64(r.b, r.value + 0x80) == n.ordinal)) return n.record = r;
        throw new IOException(Lang.t("contenu du fichier ReFS introuvable"));
    }

    private List<Row> attributes(Item n) throws IOException {
        Row r = record(n);
        List<Row> l = new ArrayList<Row>();
        try {
            rows(r.b, r.value + (int) Bin.u32(r.b, r.value), false, l, 0);
        } catch (RuntimeException e) {
            throw damaged();
        }
        return l;
    }

    /** What an attribute is; from version 3.7 on, a mark comes before its type. */
    private static int type(Row r) {
        if (r.keyLength < 12) return 0;
        return marked(r) ? Bin.u16(r.b, r.key + 12) : (int) Bin.u32(r.b, r.key + 8);
    }

    private static boolean marked(Row r) { return Bin.u32(r.b, r.key + 8) >>> 4 == 0x8000000L; }

    private void link(Item n) {
        try {
            for (Row r : attributes(n)) {
                if (type(r) != 0xC0 || r.valueLength < 24) continue;
                int v = r.value;
                if (Bin.u32(r.b, v + 12) == 0xA000001DL) n.target = new String(r.b, v + 24, Bin.u16(r.b, v + 16) - 4, StandardCharsets.UTF_8);
                else {
                    int o = Bin.u16(r.b, v + 24), k = Bin.u16(r.b, v + 26);
                    n.target = new String(r.b, v + 32 + o, k, StandardCharsets.UTF_16LE);
                }
                n.mode = 0120777;
            }
        } catch (IOException | RuntimeException e) {
            // stays a file
        }
    }

    @Override List<long[]> runs(Node node) throws IOException {
        Item n = (Item) node;
        for (Row r : attributes(n)) {
            if (type(r) != 0x80) continue;
            try {
                int v = r.value;
                boolean mark = marked(r);
                if (mark && Bin.u32(r.b, r.key + 8) == 0x80000001L) {
                    // A small file is kept with its attributes.
                    int size = (int) Bin.u64(r.b, v + 0x20);
                    if (size < 0 || v + 0x3C + size > r.b.length) throw damaged();
                    n.inside = java.util.Arrays.copyOfRange(r.b, v + 0x3C, v + 0x3C + size);
                    return new ArrayList<long[]>();
                }
                if (Bin.u32(r.b, v) != 0x88 || mark && r.keyLength >= 24 && Bin.u64(r.b, r.key + 16) != 0x1000) continue;
                return places(n, r, v, Bin.u64(r.b, v + (mark ? 0x38 : 0x3C)), Bin.u64(r.b, v + (mark ? 0x40 : 0x44)), Bin.u32(r.b, v + (mark ? 0x50 : 0x28)));
            } catch (RuntimeException e) {
                throw damaged();
            }
        }
        if (n.size > 0) throw new IOException(Lang.t("contenu du fichier ReFS introuvable"));
        return new ArrayList<long[]>();
    }

    private List<long[]> places(Item n, Row r, int v, long size, long valid, long flags) throws IOException {
        if ((flags & 0x40000000L) != 0) throw new IOException(Lang.t("fichier chiffré par Windows (EFS)"));
        List<Row> l = new ArrayList<Row>();
        rows(r.b, v + 0x88, true, l, 0);
        Collections.sort(l, new Comparator<Row>() {
            @Override public int compare(Row a, Row b) { return Long.compare(Bin.u64(a.b, a.start + 12), Bin.u64(b.b, b.start + 12)); }
        });
        List<long[]> out = new ArrayList<long[]>();
        long end = 0, last = Math.max(size, n.size);
        for (Row x : l) {
            long place = Bin.u64(x.b, x.start), at = Bin.u64(x.b, x.start + 12), count = Bin.u32(x.b, x.start + 20);
            int state = Bin.u16(x.b, x.start + 8);
            if (at * cluster < end) throw damaged();
            if ((state & 0x800) != 0) throw new IOException(Lang.t("fichier chiffré par Windows (EFS)"));
            // Holes, and places reserved but never written.
            if ((state & 0x20) != 0 || state != 0 && (state & 0x10) == 0) continue;
            while (count > 0) {
                long k = Math.min(count, perContainer - (place & perContainer - 1)), bytes = Math.min(k * cluster, valid - at * cluster);
                if (bytes > 0) out.add(new long[] { at * cluster, real(place) * cluster, bytes });
                end = (at + k) * cluster;
                place += k;
                // Half of the numbers are not used: the next container starts further.
                if ((place & perContainer - 1) == 0) place += perContainer;
                at += k;
                count -= k;
            }
        }
        // What was never written reads as zeros.
        long done = out.isEmpty() ? 0 : out.get(out.size() - 1)[0] + out.get(out.size() - 1)[2];
        if (done < last) out.add(new long[] { done, -1, last - done });
        return out;
    }

    // ---------------------------------------------------------------- FileSystem

    @Override public List<long[]> freeExtents() throws IOException {
        if (minor < 7) return null;
        List<long[]> out = new ArrayList<long[]>();
        try {
            for (Row r : root(1, -1)) {
                if (r.valueLength < 24) continue;
                long first = Bin.u64(r.b, r.value), count = Bin.u64(r.b, r.value + 8);
                if (first < 0 || count < 0 || first + count > clusters) throw damaged();
                if ((r.b[r.value + 18] & 1) != 0) {
                    int o = r.b[r.value + 20] & 0xFF;
                    bitmap(out, java.util.Arrays.copyOfRange(r.b, r.value + o, r.value + r.valueLength), first * cluster, cluster, count, false);
                } else if (Bin.u16(r.b, r.value + 16) != 0) addRun(out, base + first * cluster, count * cluster);
            }
        } catch (RuntimeException e) {
            throw damaged();
        }
        return out;
    }

    @Override public String typeName() { return "ReFS " + major + "." + minor; }

    @Override public String label() { return label; }

    @Override public long usedBytes() { return used(clusters * cluster); }

    @Override public List<String[]> info() {
        List<String[]> l = new ArrayList<String[]>();
        l.add(new String[] { Lang.t("Système de fichiers"), typeName() });
        if (label != null) l.add(new String[] { Lang.t("Nom du volume"), label });
        l.add(new String[] { Lang.t("Taille"), Bin.size(clusters * cluster) });
        l.add(new String[] { Lang.t("Taille de bloc"), cluster + Lang.t(" octets") });
        l.add(new String[] { Lang.t("Remarque"), Lang.t("lecture écrite d'après la documentation du format, à confirmer sur un vrai volume") });
        return l;
    }
}
