package fr.diolum.diskimage;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** HPFS, the file system of OS/2 (also read by Windows NT 3 and 4). Everything in it is counted in 512-byte sectors. */
final class HpfsFs extends Runs {
    private static final long FNODE = 0xF7E40AAEL, ANODE = 0x37E40AAEL, DNODE = 0x77E40AAEL;
    private final long sectors, rootFnode, bitmaps;
    private final String label;
    private final boolean dirty;
    private final Charset[] pages;
    /** Bad sectors that the system replaced by others: what must be read instead. */
    private final Map<Long, Long> fixed = new HashMap<Long, Long>();

    static FileSystem probe(DiskImage img, long start, long bytes) {
        try {
            if (bytes < 20 * 512) return null;
            byte[] b = img.read(start + 16 * 512, 1024);
            if (Bin.u32(b, 0) != 0xF995E849L || Bin.u32(b, 4) != 0xFA53E9C5L) return null;
            HpfsFs fs = new HpfsFs(img, start, bytes, b);
            fs.top();
            return fs;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private HpfsFs(DiskImage img, long base, long bytes, byte[] b) throws IOException {
        super(img, base, bytes);
        rootFnode = Bin.u32(b, 12);
        sectors = Bin.u32(b, 16);
        bitmaps = Bin.u32(b, 24);
        boolean spare = Bin.u32(b, 512) == 0xF9911849L && Bin.u32(b, 516) == 0xFA5229C5L;
        dirty = spare && (b[520] & 1) != 0;
        byte[] boot = img.read(base, 512);
        String l = boot[38] == 0x28 || boot[38] == 0x29 ? Bin.latin1(boot, 43, 11).trim() : "";
        label = l.isEmpty() || l.indexOf('\0') >= 0 ? null : l;
        Charset[] found = { page(850) };
        if (spare) {
            int n = (int) Bin.u32(b, 512 + 16), all = (int) Bin.u32(b, 512 + 20);
            if (n > 0 && n <= all && all <= 256) {
                byte[] m = at(Bin.u32(b, 512 + 12) * 512, 2048);
                for (int i = 0; i < n; i++) fixed.put(Bin.u32(m, 4 * i), Bin.u32(m, 4 * (all + i)));
            }
            try {
                byte[] d = sector(Bin.u32(b, 512 + 32));
                int k = (int) Bin.u32(d, 4);
                if (Bin.u32(d, 0) == 0x494521F7L && k > 0 && k <= 31) {
                    found = new Charset[k];
                    for (int i = 0; i < k; i++) found[i] = page(Bin.u16(d, 16 + 16 * i + 2));
                }
            } catch (IOException e) {
                // the names are read with the usual page
            }
        }
        pages = found;
    }

    private static Charset page(int number) {
        for (String s : new String[] { "IBM" + (number < 100 ? "0" : "") + number, "Cp" + number, "IBM850", "IBM437" }) if (Charset.isSupported(s)) return Charset.forName(s);
        return StandardCharsets.ISO_8859_1;
    }

    private byte[] sector(long n) throws IOException {
        Long other = fixed.get(n);
        return at((other != null ? other : n) * 512, 512);
    }

    private byte[] fnode(long n) throws IOException {
        byte[] f = sector(n);
        if (Bin.u32(f, 0) != FNODE) throw damaged();
        return f;
    }

    private Node node(long n) throws IOException {
        byte[] f = fnode(n);
        Node x = new Node();
        x.id = n;
        boolean dir = (f[55] & 1) != 0;
        x.mode = dir ? 040755 : 0100644;
        x.size = dir ? 0 : Bin.u32(f, 160);
        // Linux keeps its links in an extended attribute.
        int p = Bin.u16(f, 184), end = p + Bin.u16(f, 40) + Bin.u16(f, 52);
        for (p += Bin.u16(f, 40); p >= 196 && p + 4 < end && end <= 512;) {
            int name = f[p + 1] & 0xFF, value = Bin.u16(f, p + 2);
            if (p + 5 + name + value > end) break;
            if ((f[p] & 1) == 0 && Bin.latin1(f, p + 4, name).equals("SYMLINK")) {
                x.target = new String(f, p + 5 + name, value, pages[0]);
                x.mode = 0120777;
                x.size = value;
            }
            p += 5 + name + value;
        }
        return x;
    }

    @Override Node top() throws IOException {
        Node n = node(rootFnode);
        if ((n.mode & 0170000) != 040000) throw damaged();
        return n;
    }

    @Override List<long[]> runs(Node n) throws IOException {
        List<long[]> l = new ArrayList<long[]>();
        tree(fnode(n.id), 56, l, 0);
        return l;
    }

    /** The places of a file: in its own sector when there are few, in a tree of other sectors otherwise. */
    private void tree(byte[] b, int o, List<long[]> out, int depth) throws IOException {
        if (depth > 12) throw damaged();
        int used = b[o + 5] & 0xFF;
        if ((b[o] & 0x80) != 0) {
            for (int i = 0; i < used && o + 16 + 8 * i <= 512; i++) {
                byte[] a = sector(Bin.u32(b, o + 8 + 8 * i + 4));
                if (Bin.u32(a, 0) != ANODE) throw damaged();
                tree(a, 12, out, depth + 1);
            }
            return;
        }
        for (int i = 0; i < used && o + 20 + 12 * i <= 512; i++) {
            int e = o + 8 + 12 * i;
            long at = Bin.u32(b, e), length = Bin.u32(b, e + 4), place = Bin.u32(b, e + 8);
            long[] last = out.isEmpty() ? null : out.get(out.size() - 1);
            if (last != null && last[0] + last[2] > at * 512) throw damaged();
            boolean moved = false;
            for (Long s : fixed.keySet()) moved |= s >= place && s < place + length;
            if (!moved) out.add(new long[] { at * 512, place * 512, length * 512 });
            else for (long k = 0; k < length; k++) out.add(new long[] { (at + k) * 512, (fixed.containsKey(place + k) ? fixed.get(place + k) : place + k) * 512, 512 });
        }
    }

    @Override List<Object[]> names(Node dir) throws IOException {
        List<Object[]> l = new ArrayList<Object[]>();
        folder(Bin.u32(fnode(dir.id), 72), l, new HashSet<Long>());
        return l;
    }

    /** A folder is a sorted tree: each name may lead to a block of those that come before it. */
    private void folder(long n, List<Object[]> out, Set<Long> seen) throws IOException {
        if (!seen.add(n)) throw damaged();
        byte[] d = new byte[2048];
        for (int i = 0; i < 4; i++) System.arraycopy(sector(n + i), 0, d, 512 * i, 512);
        if (Bin.u32(d, 0) != DNODE) throw damaged();
        for (int p = 20; p + 32 <= 2048;) {
            int length = Bin.u16(d, p), flags = d[p + 2], size = d[p + 30] & 0xFF;
            if (length < 32 || p + length > 2048) throw damaged();
            if ((flags & 4) != 0) folder(Bin.u32(d, p + length - 4), out, seen);
            if ((flags & 8) != 0) return;
            if ((flags & 1) == 0) {
                int page = d[p + 29] & 0x7F;
                String name = new String(d, p + 31, Math.min(size, length - 31), pages[page < pages.length ? page : 0]);
                Node x = null;
                try {
                    x = node(Bin.u32(d, p + 4));
                    x.mtime = Bin.u32(d, p + 8);
                    if ((d[p + 3] & 1) != 0 && x.target == null) x.mode &= ~0222;
                } catch (IOException e) {
                    // shown as unreadable
                }
                out.add(new Object[] { name, x });
            }
            p += length;
        }
    }

    @Override public List<long[]> freeExtents() throws IOException {
        List<long[]> out = new ArrayList<long[]>();
        // One bitmap of four sectors for each band of 8 MB; their places are in a list.
        for (long band = 0; band * 16384 < sectors; band++) {
            long place = Bin.u32(sector(bitmaps + band / 128), (int) (band % 128) * 4);
            bitmap(out, at(place * 512, 2048), band * 16384 * 512, 512, Math.min(16384, sectors - band * 16384), true);
        }
        return out;
    }

    @Override public String typeName() { return "HPFS"; }

    @Override public String label() { return label; }

    @Override public long usedBytes() { return used(sectors * 512); }

    @Override public String state() { return dirty ? Lang.t("non démonté proprement") : Lang.t("propre"); }

    @Override public List<String[]> info() {
        List<String[]> l = new ArrayList<String[]>();
        l.add(new String[] { Lang.t("Système de fichiers"), "HPFS (OS/2)" });
        if (label != null) l.add(new String[] { Lang.t("Nom du volume"), label });
        l.add(new String[] { Lang.t("Taille"), Bin.size(sectors * 512) });
        if (!fixed.isEmpty()) l.add(new String[] { Lang.t("Secteurs défectueux remplacés"), String.valueOf(fixed.size()) });
        return l;
    }
}
