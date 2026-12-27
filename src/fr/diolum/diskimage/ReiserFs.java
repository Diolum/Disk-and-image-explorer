package fr.diolum.diskimage;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ReiserFS 3.5 and 3.6, the default of SuSE Linux for years. The whole volume is one balanced tree whose leaves hold
 * everything: descriptions of the files, names, block addresses, and the contents of small files or the ends of files.
 */
final class ReiserFs extends FileSystem {
    private static final int SD = 0, INDIRECT = 1, DIRECT = 2, NAMES = 3;
    private final DiskImage img;
    private final long base, blocks, freeBlocks, root;
    private final int bsize, version, umount, bitmaps;
    private final String label, id;
    private final Map<Long, byte[]> cache = new LinkedHashMap<Long, byte[]>(64, 0.75f, true) {
        private static final long serialVersionUID = 1L;

        @Override protected boolean removeEldestEntry(Map.Entry<Long, byte[]> e) { return size() > 512; }
    };

    static FileSystem probe(DiskImage img, long start, long bytes) {
        for (long at : new long[] { 65536, 8192 }) {
            try {
                if (at + 4096 > bytes) continue;
                byte[] s = img.read(start + at, 204);
                String m = Schemes.cstr(s, 52, 10);
                if (!m.equals("ReIsErFs") && !m.equals("ReIsEr2Fs") && !m.equals("ReIsEr3Fs")) continue;
                ReiserFs fs = new ReiserFs(img, start, s, m);
                if (fs.root().isDir()) return fs;
            } catch (IOException | RuntimeException e) {
                // no readable ReiserFS here
            }
        }
        return null;
    }

    private ReiserFs(DiskImage img, long base, byte[] s, String magic) throws IOException {
        this.img = img;
        this.base = base;
        blocks = Bin.u32(s, 0);
        freeBlocks = Bin.u32(s, 4);
        root = Bin.u32(s, 8);
        bsize = Bin.u16(s, 44);
        umount = Bin.u16(s, 50);
        bitmaps = Bin.u16(s, 70);
        version = magic.equals("ReIsErFs") || (magic.equals("ReIsEr3Fs") && Bin.u16(s, 72) == 0) ? 5 : 6;
        label = version == 6 ? Schemes.cstr(s, 100, 16) : "";
        id = version == 6 ? uuid(s, 84) : null;
        if (bsize < 512 || bsize > 65536 || (bsize & (bsize - 1)) != 0 || root <= 0 || root >= blocks) throw new IOException(Lang.t("ReiserFS invalide"));
    }

    // ---------------------------------------------------------------- the tree

    /** A piece of a leaf that belongs to an object. */
    private static final class Item {
        byte[] block;
        int at, length, type, count;
        /** Position in the file, from 0. */
        long offset;
    }

    private byte[] node(long n) throws IOException {
        if (n <= 0 || n >= blocks) throw new IOException(Lang.t("adresse de bloc hors limites"));
        synchronized (cache) {
            byte[] b = cache.get(n);
            if (b != null) return b;
        }
        byte[] b = img.read(base + n * bsize, bsize);
        synchronized (cache) {
            cache.put(n, b);
        }
        return b;
    }

    private static int compare(byte[] b, int o, long dir, long object) {
        int c = Long.compare(Bin.u32(b, o), dir);
        return c != 0 ? c : Long.compare(Bin.u32(b, o + 4), object);
    }

    /** All the pieces of an object, in order. */
    private List<Item> items(long dir, long object) throws IOException {
        List<Item> out = new ArrayList<Item>();
        collect(root, -1, dir, object, out);
        return out;
    }

    private void collect(long n, int level, long dir, long object, List<Item> out) throws IOException {
        byte[] b = node(n);
        int l = Bin.u16(b, 0), count = Bin.u16(b, 2);
        if (l < 1 || l > 8 || (level > 0 && l != level)) throw new IOException(Lang.t("arbre ReiserFS endommagé (bloc ") + n + ")");
        if (l > 1) {
            if (24 + 16 * count + 8 * (count + 1) > bsize) throw new IOException(Lang.t("arbre ReiserFS endommagé (bloc ") + n + ")");
            for (int i = 0; i <= count; i++) {
                // Key i is the smallest one of branch i + 1.
                if (i < count && compare(b, 24 + 16 * i, dir, object) < 0) continue;
                if (i > 0 && compare(b, 24 + 16 * (i - 1), dir, object) > 0) break;
                collect(Bin.u32(b, 24 + 16 * count + 8 * i), l - 1, dir, object, out);
            }
            return;
        }
        for (int i = 0; i < count; i++) {
            int h = 24 + 24 * i;
            if (h + 24 > bsize) break;
            int c = compare(b, h, dir, object);
            if (c < 0) continue;
            if (c > 0) break;
            Item t = new Item();
            t.block = b;
            t.count = Bin.u16(b, h + 16);
            t.length = Bin.u16(b, h + 18);
            t.at = Bin.u16(b, h + 20);
            if (t.at + t.length > bsize) throw new IOException(Lang.t("arbre ReiserFS endommagé (bloc ") + n + ")");
            if (Bin.u16(b, h + 22) == 0) {
                // Key of version 3.5: position on 32 bits, then a number that stands for the type.
                long u = Bin.u32(b, h + 12);
                t.offset = Bin.u32(b, h + 8) - 1;
                t.type = u == 0 ? SD : u == 500 ? NAMES : u == 0xFFFFFFFFL ? DIRECT : INDIRECT;
            } else {
                long v = Bin.u64(b, h + 8);
                t.offset = (v & 0x0FFFFFFFFFFFFFFFL) - 1;
                t.type = (int) (v >>> 60);
            }
            out.add(t);
        }
    }

    // ---------------------------------------------------------------- files

    /** What the browser keeps of a file: its two-part number. */
    private static final class Node {
        final long dir, object;

        Node(long dir, long object) {
            this.dir = dir;
            this.object = object;
        }
    }

    private Entry entry(String path, String name, long dir, long object) throws IOException {
        List<Item> items = items(dir, object);
        Item sd = null;
        for (Item i : items) if (i.type == SD) sd = i;
        if (sd == null) throw new IOException(Lang.t("description de fichier introuvable"));
        byte[] b = sd.block;
        int o = sd.at, mode = Bin.u16(b, o), nlink;
        long size, mtime, uid, gid, dev;
        if (sd.length < 44) {
            nlink = Bin.u16(b, o + 2);
            uid = Bin.u16(b, o + 4);
            gid = Bin.u16(b, o + 6);
            size = Bin.u32(b, o + 8);
            mtime = Bin.u32(b, o + 16);
            dev = Bin.u32(b, o + 24);
        } else {
            nlink = (int) Bin.u32(b, o + 4);
            size = Bin.u64(b, o + 8);
            uid = Bin.u32(b, o + 16);
            gid = Bin.u32(b, o + 20);
            mtime = Bin.u32(b, o + 28);
            dev = Bin.u32(b, o + 40);
        }
        char t = itemType(mode);
        String link = null;
        if (t == 'l') {
            java.io.ByteArrayOutputStream s = new java.io.ByteArrayOutputStream();
            copy(items, s, Math.min(size, 65536));
            byte[] x = s.toByteArray();
            int n = 0;
            while (n < x.length && x[n] != 0) n++;
            link = new String(x, 0, n, StandardCharsets.UTF_8);
        }
        return new Entry(this, name, path, t, t == '-' || t == 'l' ? size : 0, mtime, mode & 07777, uid, gid, nlink, object, link,
                t == 'c' || t == 'b' ? (int) ((dev >> 8 & 0xFFF) << 8 | (dev & 0xFF)) : -1, new Node(dir, object));
    }

    private void copy(List<Item> items, OutputStream out, long total) throws IOException {
        long pos = 0;
        byte[] buf = null;
        for (Item i : items) {
            if (i.type != DIRECT && i.type != INDIRECT) continue;
            if (pos >= total) break;
            if (i.offset < pos) throw new IOException(Lang.t("arbre ReiserFS endommagé (morceaux de fichier qui se recouvrent)"));
            pos = zeros(out, pos, Math.min(i.offset, total));
            if (i.type == DIRECT) {
                int n = (int) Math.min(i.length, total - pos);
                out.write(i.block, i.at, n);
                pos += n;
                continue;
            }
            int count = i.length / 4;
            for (int k = 0; k < count && pos < total;) {
                long a = Bin.u32(i.block, i.at + 4 * k);
                int run = 1;
                while (k + run < count && run * bsize < (1 << 20) && Bin.u32(i.block, i.at + 4 * (k + run)) == (a == 0 ? 0 : a + run)) run++;
                int n = (int) Math.min((long) run * bsize, total - pos);
                if (a == 0) {
                    zeros(out, pos, pos + n);
                } else if (!before(out, n)) {
                    if (a + run > blocks) throw new IOException(Lang.t("adresse de bloc hors limites"));
                    if (buf == null || buf.length < n) buf = new byte[n];
                    img.read(base + a * bsize, buf, 0, n);
                    out.write(buf, 0, n);
                }
                pos += n;
                k += run;
            }
        }
        zeros(out, pos, total);
    }

    private static long zeros(OutputStream out, long pos, long to) throws IOException {
        if (pos >= to) return pos;
        byte[] z = new byte[(int) Math.min(1 << 16, to - pos)];
        while (pos < to) {
            int n = (int) Math.min(z.length, to - pos);
            out.write(z, 0, n);
            pos += n;
        }
        return pos;
    }

    // ---------------------------------------------------------------- FileSystem

    @Override boolean parallel() { return true; }

    @Override public String typeName() { return "ReiserFS 3." + version; }

    @Override public String label() { return label.isEmpty() ? null : label; }

    @Override String uuid() { return id; }

    @Override long length() { return blocks * bsize; }

    @Override public Entry root() throws IOException { return entry("/", "", 1, 2); }

    @Override public List<Entry> list(Entry dir) throws IOException {
        Node d = (Node) dir.handle;
        List<Entry> out = new ArrayList<Entry>();
        for (Item i : items(d.dir, d.object)) {
            if (i.type != NAMES) continue;
            int end = i.length;
            for (int k = 0; k < i.count; k++) {
                int h = i.at + 16 * k;
                if (16 * (k + 1) > i.length) break;
                int from = Bin.u16(i.block, h + 12), to = end;
                end = from;
                if ((Bin.u16(i.block, h + 14) & 4) == 0 || from >= to || to > i.length) continue;
                int n = 0;
                while (from + n < to && i.block[i.at + from + n] != 0) n++;
                String name = new String(i.block, i.at + from, n, StandardCharsets.UTF_8);
                // The hidden folder where ReiserFS keeps the extended attributes is not part of the contents.
                if (name.isEmpty() || name.equals(".") || name.equals("..") || (d.object == 2 && name.equals(".reiserfs_priv"))) continue;
                long pd = Bin.u32(i.block, h + 4), po = Bin.u32(i.block, h + 8);
                try {
                    out.add(entry(dir.childPath(name), name, pd, po));
                } catch (IOException e) {
                    out.add(new Entry(this, name, dir.childPath(name), '?', 0, 0, -1, 0, 0, 0, po, null, -1, null));
                }
            }
        }
        return out;
    }

    @Override public void copy(Entry file, OutputStream out, long max) throws IOException {
        if (!file.isFile() || file.handle == null) throw new IOException(Lang.t("ce n'est pas un fichier : ") + file.path);
        Node n = (Node) file.handle;
        copy(items(n.dir, n.object), out, Math.min(file.size, max));
    }

    @Override public DiskImage freeImage() { return img; }

    /** Free blocks: one bitmap block for bsize * 8 blocks, at the start of each group (the first one after the superblock). */
    @Override public List<long[]> freeExtents() throws IOException {
        List<long[]> out = new ArrayList<long[]>();
        long per = bsize * 8L;
        for (long g = 0; g * per < blocks; g++) {
            byte[] m = img.read(base + (g == 0 ? 65536 / bsize + 1 : g * per) * bsize, bsize);
            for (int i = 0; i < per && g * per + i < blocks; i++) if ((m[i >> 3] & 1 << (i & 7)) == 0) addRun(out, base + (g * per + i) * bsize, bsize);
        }
        return out;
    }

    @Override public long usedBytes() { return (blocks - freeBlocks) * bsize; }

    @Override public String state() { return umount == 1 ? Lang.t("propre") : Lang.t("non démonté proprement (journal à rejouer)"); }

    @Override public List<String[]> info() {
        List<String[]> l = new ArrayList<String[]>();
        l.add(new String[] { Lang.t("Système de fichiers"), typeName() });
        l.add(new String[] { Lang.t("Taille"), Bin.size(blocks * bsize) });
        l.add(new String[] { Lang.t("Espace occupé"), Bin.size(usedBytes()) });
        if (!label.isEmpty()) l.add(new String[] { Lang.t("Étiquette"), label });
        l.add(new String[] { Lang.t("Taille de bloc"), bsize + Lang.t(" octets") });
        l.add(new String[] { Lang.t("État"), state() });
        return l;
    }
}
