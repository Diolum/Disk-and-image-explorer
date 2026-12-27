package fr.diolum.diskimage;

import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The Amiga file systems, OFS and FFS, on floppies (ADF images) and hard disks. The root is in the middle of the volume;
 * a folder is a hash table of names, a file a header block followed by lists of its data blocks.
 */
final class AmigaFs extends FileSystem {
    /** Seconds between 1970 and 1978, where the Amiga starts counting. */
    private static final long EPOCH = 252460800L;
    private final DiskImage img;
    private final long base, blocks, rootBlock;
    private final int bsize, kind;
    private final String label;

    static FileSystem probe(DiskImage img, long start, long bytes) {
        try {
            byte[] b = img.read(start, 4);
            if (b[0] != 'D' || b[1] != 'O' || b[2] != 'S' || b[3] < 0 || b[3] > 7) return null;
            for (int bs = 512; bs <= 8192; bs *= 2) {
                long n = bytes / bs;
                for (long root : new long[] { (n + 1) / 2, n / 2 }) {
                    if (root < 2 || root >= n) continue;
                    byte[] r = img.read(start + root * bs, bs);
                    if (Bin.be32(r, 0) == 2 && Bin.be32(r, bs - 4) == 1 && sum(r) == 0) return new AmigaFs(img, start, n, bs, root, b[3], r);
                }
            }
        } catch (IOException | RuntimeException e) {
            // no Amiga volume here
        }
        return null;
    }

    private static int sum(byte[] b) {
        int s = 0;
        for (int i = 0; i < b.length; i += 4) s += (int) Bin.be32(b, i);
        return s;
    }

    private AmigaFs(DiskImage img, long base, long blocks, int bsize, long root, int kind, byte[] r) {
        this.img = img;
        this.base = base;
        this.blocks = blocks;
        this.bsize = bsize;
        this.kind = kind;
        rootBlock = root;
        label = text(r, bsize - 80, 30);
    }

    /** A text preceded by its length. */
    private static String text(byte[] b, int o, int max) { return Bin.latin1(b, o + 1, Math.min(Bin.u8(b, o), max)); }

    private byte[] block(long n) throws IOException {
        if (n < 1 || n >= blocks) throw new IOException(Lang.t("adresse de bloc hors limites"));
        return img.read(base + n * bsize, bsize);
    }

    private static long date(byte[] b, int o) {
        long days = Bin.be32(b, o), minutes = Bin.be32(b, o + 4), ticks = Bin.be32(b, o + 8);
        return days == 0 || days > 60000 || minutes >= 1440 || ticks >= 3000 ? 0 : EPOCH + days * 86400 + minutes * 60 + ticks / 50;
    }

    private Entry entry(String path, long n, byte[] h, int depth) throws IOException {
        if (Bin.be32(h, 0) != 2 || Bin.be32(h, 4) != n) throw new IOException(Lang.t("bloc d'en-tête Amiga invalide : ") + n);
        // Volumes with long names keep the name and the comment together, and the date a little further.
        boolean longNames = kind >= 6;
        String name = longNames ? text(h, bsize - 184, 110) : text(h, bsize - 80, 30);
        long mtime = date(h, longNames ? bsize - 60 : bsize - 92);
        int type = (int) Bin.be32(h, bsize - 4);
        String full = path.equals("/") ? "/" + name : path + "/" + name;
        long size = 0;
        String link = null;
        char t;
        switch (type) {
            case 2:
                t = 'd';
                break;
            case -3:
                t = '-';
                size = Bin.be32(h, bsize - 188);
                break;
            case 3:
                t = 'l';
                link = Schemes.cstr(h, 24, bsize - 224);
                break;
            case 4: case -4:
                // A hard link: a second name for the item whose header is given.
                if (depth > 8) throw new IOException(Lang.t("lien physique en boucle"));
                long to = Bin.be32(h, bsize - 44);
                Entry e = entry(path, to, block(to), depth + 1);
                return new Entry(this, name, full, e.type, e.size, e.mtime, -1, 0, 0, 0, to, e.link, -1, to);
            default:
                t = '?';
        }
        return new Entry(this, name, full, t, size, mtime, -1, 0, 0, 0, n, link, -1, n);
    }

    // ---------------------------------------------------------------- FileSystem

    @Override boolean parallel() { return true; }

    @Override public String typeName() { return (kind & 1) == 0 ? "Amiga OFS" : "Amiga FFS"; }

    @Override public String label() { return label.isEmpty() ? null : label; }

    @Override public Entry root() throws IOException {
        return new Entry(this, "", "/", 'd', 0, date(block(rootBlock), bsize - 92), -1, 0, 0, 0, rootBlock, null, -1, rootBlock);
    }

    @Override public List<Entry> list(Entry dir) throws IOException {
        byte[] d = block((Long) dir.handle);
        List<Entry> out = new ArrayList<Entry>();
        Set<Long> seen = new HashSet<Long>();
        for (int i = 24; i < bsize - 200; i += 4) {
            for (long n = Bin.be32(d, i); n != 0;) {
                if (!seen.add(n)) break;
                byte[] h;
                try {
                    h = block(n);
                    out.add(entry(dir.path, n, h, 0));
                } catch (IOException e) {
                    out.add(new Entry(this, Lang.t("illisible_") + n, dir.childPath(Lang.t("illisible_") + n), '?', 0, 0, -1, 0, 0, 0, n, null, -1, null));
                    break;
                }
                n = Bin.be32(h, bsize - 16);
            }
        }
        Collections.sort(out, new Comparator<Entry>() {
            @Override public int compare(Entry a, Entry b) { return a.name.compareToIgnoreCase(b.name); }
        });
        return out;
    }

    @Override public void copy(Entry file, OutputStream out, long max) throws IOException {
        if (!file.isFile()) throw new IOException(Lang.t("ce n'est pas un fichier : ") + file.path);
        long left = Math.min(file.size, max), guard = blocks;
        boolean old = (kind & 1) == 0;
        int per = bsize / 4 - 56, room = old ? bsize - 24 : bsize;
        byte[] buf = buffer(left);
        byte[] h = block((Long) file.handle);
        while (left > 0) {
            // The addresses are stored from the end of the table to its start.
            for (int i = per - 1; i >= 0 && left > 0;) {
                long a = Bin.be32(h, 24 + 4 * i);
                if (a == 0) throw new IOException(Lang.t("liste de blocs interrompue"));
                if (old) {
                    byte[] b = block(a);
                    int n = (int) Math.min(left, Math.min(room, Bin.be32(b, 12)));
                    if (Bin.be32(b, 0) != 8 || n <= 0) throw new IOException(Lang.t("bloc de données Amiga invalide : ") + a);
                    out.write(b, 24, n);
                    left -= n;
                    i--;
                    continue;
                }
                int run = 1;
                while (run <= i && (run + 1) * bsize <= buf.length && Bin.be32(h, 24 + 4 * (i - run)) == a + run) run++;
                if (a + run > blocks) throw new IOException(Lang.t("adresse de bloc hors limites"));
                int n = (int) Math.min(left, (long) run * bsize);
                if (buf.length < n) buf = new byte[n];
                if (!before(out, n)) {
                    img.read(base + a * bsize, buf, 0, n);
                    out.write(buf, 0, n);
                }
                left -= n;
                i -= run;
            }
            if (left <= 0) break;
            long next = Bin.be32(h, bsize - 8);
            if (next == 0 || guard-- <= 0) throw new IOException(Lang.t("liste de blocs interrompue"));
            h = block(next);
        }
    }

    @Override public DiskImage freeImage() { return img; }

    /** The free blocks: bitmap blocks named in the root, one bit per block (1: free) after a checksum. */
    @Override public List<long[]> freeExtents() throws IOException {
        byte[] r = block(rootBlock);
        List<Long> pages = new ArrayList<Long>();
        for (int i = 0; i < 25; i++) if (Bin.be32(r, bsize - 196 + 4 * i) != 0) pages.add(Bin.be32(r, bsize - 196 + 4 * i));
        for (long x = Bin.be32(r, bsize - 96); x != 0 && pages.size() < 100000;) {
            byte[] b = block(x);
            for (int i = 0; i < bsize - 4; i += 4) if (Bin.be32(b, i) != 0) pages.add(Bin.be32(b, i));
            x = Bin.be32(b, bsize - 4);
        }
        List<long[]> out = new ArrayList<long[]>();
        long n = 2;
        for (long p : pages) {
            byte[] b = block(p);
            for (int o = 4; o < bsize && n < blocks; o += 4) {
                int w = (int) Bin.be32(b, o);
                for (int k = 0; k < 32 && n < blocks; k++, n++) if ((w & 1 << k) != 0) addRun(out, base + n * bsize, bsize);
            }
        }
        return out;
    }

    @Override public long usedBytes() {
        try {
            long free = 0;
            for (long[] f : freeExtents()) free += f[1];
            return blocks * bsize - free;
        } catch (IOException e) {
            return 0;
        }
    }

    @Override public List<String[]> info() {
        List<String[]> l = new ArrayList<String[]>();
        l.add(new String[] { Lang.t("Système de fichiers"), typeName() + " (DOS\\" + kind + ")" });
        l.add(new String[] { Lang.t("Taille"), Bin.size(blocks * bsize) });
        if (!label.isEmpty()) l.add(new String[] { Lang.t("Étiquette"), label });
        l.add(new String[] { Lang.t("Taille de bloc"), bsize + Lang.t(" octets") });
        return l;
    }
}
