package fr.diolum.diskimage;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.List;

/**
 * Apple HFS+ file systems (and its case-sensitive HFSX variant) and classic HFS (Mac OS 9, hybrid
 * CDs). The catalog is a B-tree whose keys are (parent folder number, name). Files compressed by macOS
 * (decmpfs: zlib, LZVN, LZFSE) are decompressed as they are read.
 */
final class HfsFs extends FileSystem {
    private static final long MAC_EPOCH = 2082844800L;

    private final DiskImage img;
    private final long base;
    private final boolean plus, hfsx;
    private final int blockSize;
    private final long totalBlocks, freeBlocks, dataStart;
    private final String volumeName;
    private final long fileCount, folderCount, modDate;
    private final Tree catalog, extents, attributes;
    private long privateDir = -1;
    private static final Charset MAC_ROMAN = macRoman();

    private static Charset macRoman() {
        try {
            return Charset.forName("x-MacRoman");
        } catch (Exception e) {
            return StandardCharsets.ISO_8859_1;
        }
    }

    /** A run of allocation blocks. */
    private static final class Fork {
        long size;
        long[] start, count;
        long fileId;
        int forkType;
    }

    /** A B-tree (catalog, extents, attributes) read through its fork. */
    private final class Tree {
        final Fork fork;
        int nodeSize;
        long root;

        Tree(Fork f) throws IOException {
            fork = f;
            nodeSize = 512;
            byte[] h = readFork(f, 0, 512);
            nodeSize = Bin.u16be(h, 32);
            root = Bin.be32(h, 16);
            if (nodeSize < 512 || nodeSize > 65536) throw new IOException(Lang.t("arbre B HFS endommagé"));
        }

        byte[] node(long n) throws IOException { return readFork(fork, n * nodeSize, nodeSize); }
    }

    private HfsFs(DiskImage img, long base, byte[] vh, boolean plus) throws IOException {
        this.img = img;
        this.base = base;
        this.plus = plus;
        if (plus) {
            hfsx = Bin.u16be(vh, 0) == 0x4858;
            blockSize = (int) Bin.be32(vh, 40);
            totalBlocks = Bin.be32(vh, 44);
            freeBlocks = Bin.be32(vh, 48);
            fileCount = Bin.be32(vh, 32);
            folderCount = Bin.be32(vh, 36);
            modDate = Bin.be32(vh, 20);
            dataStart = 0;
            extents = new Tree(forkPlus(vh, 192, 3, 0));
            catalog = new Tree(forkPlus(vh, 272, 4, 0));
            Fork af = forkPlus(vh, 352, 8, 0);
            attributes = af.size > 0 ? new Tree(af) : null;
            String n = null;
            try {
                n = threadName(1);
            } catch (IOException e) {
                // name absent
            }
            volumeName = n;
        } else {
            hfsx = false;
            blockSize = (int) Bin.be32(vh, 20);
            totalBlocks = Bin.u16be(vh, 18);
            freeBlocks = Bin.u16be(vh, 34);
            dataStart = Bin.u16be(vh, 28) * 512L;
            fileCount = Bin.be32(vh, 84);
            folderCount = Bin.be32(vh, 88);
            modDate = Bin.be32(vh, 6);
            int nl = Math.min(Bin.u8(vh, 36), 27);
            volumeName = new String(vh, 37, nl, MAC_ROMAN);
            extents = new Tree(forkClassic(vh, 130, 134, 3, 0));
            catalog = new Tree(forkClassic(vh, 146, 150, 4, 0));
            attributes = null;
        }
    }

    static FileSystem probe(DiskImage img, long start, long bytes) {
        try {
            if (bytes < 4096) return null;
            byte[] vh = img.read(start + 1024, 512);
            int sig = Bin.u16be(vh, 0);
            if ((sig == 0x482B && Bin.u16be(vh, 2) == 4) || (sig == 0x4858 && Bin.u16be(vh, 2) == 5)) return new HfsFs(img, start, vh, true);
            if (sig == 0x4244) {
                if (Bin.u16be(vh, 124) == 0x482B) { // HFS+ inside an HFS wrapper
                    long alSt = Bin.u16be(vh, 28) * 512L, alSz = Bin.be32(vh, 20);
                    long emb = start + alSt + Bin.u16be(vh, 126) * alSz;
                    byte[] in = img.read(emb + 1024, 512);
                    if (Bin.u16be(in, 0) == 0x482B) return new HfsFs(img, emb, in, true);
                }
                return new HfsFs(img, start, vh, false);
            }
        } catch (IOException | RuntimeException e) {
            return null;
        }
        return null;
    }

    // ---------------------------------------------------------------- forks

    private Fork forkPlus(byte[] b, int o, long fileId, int type) {
        Fork f = new Fork();
        f.size = Bin.be64(b, o);
        f.start = new long[8];
        f.count = new long[8];
        for (int i = 0; i < 8; i++) {
            f.start[i] = Bin.be32(b, o + 16 + 8 * i);
            f.count[i] = Bin.be32(b, o + 20 + 8 * i);
        }
        f.fileId = fileId;
        f.forkType = type;
        return f;
    }

    private Fork forkClassic(byte[] b, int sizeOff, int extOff, long fileId, int type) {
        Fork f = new Fork();
        f.size = Bin.be32(b, sizeOff);
        f.start = new long[3];
        f.count = new long[3];
        for (int i = 0; i < 3; i++) {
            f.start[i] = Bin.u16be(b, extOff + 4 * i);
            f.count[i] = Bin.u16be(b, extOff + 4 * i + 2);
        }
        f.fileId = fileId;
        f.forkType = type;
        return f;
    }

    private long forkBlocks(Fork f) {
        long n = 0;
        for (long c : f.count) n += c;
        return n;
    }

    /** Completes a fork with its extents stored in the extents tree. */
    private void overflow(Fork f) throws IOException {
        long need = (f.size + blockSize - 1) / blockSize;
        int guard = 0;
        while (forkBlocks(f) < need && f.fileId > 4 && guard++ < 10000) {
            long startBlock = forkBlocks(f);
            byte[] rec = findExtent(f.fileId, f.forkType, startBlock);
            if (rec == null) break;
            int n = plus ? 8 : 3;
            long[] ns = new long[f.start.length + n], nc = new long[f.count.length + n];
            System.arraycopy(f.start, 0, ns, 0, f.start.length);
            System.arraycopy(f.count, 0, nc, 0, f.count.length);
            for (int i = 0; i < n; i++) {
                ns[f.start.length + i] = plus ? Bin.be32(rec, 8 * i) : Bin.u16be(rec, 4 * i);
                nc[f.count.length + i] = plus ? Bin.be32(rec, 8 * i + 4) : Bin.u16be(rec, 4 * i + 2);
            }
            f.start = ns;
            f.count = nc;
        }
    }

    private byte[] findExtent(long fileId, int forkType, long startBlock) throws IOException {
        long n = extents.root;
        for (int depth = 0; depth < 16 && n != 0; depth++) {
            byte[] node = extents.node(n);
            int kind = node[8], recs = Bin.u16be(node, 10);
            long next = 0;
            for (int r = 0; r < recs; r++) {
                int o = Bin.u16be(node, extents.nodeSize - 2 * (r + 1));
                int kl = plus ? Bin.u16be(node, o) : Bin.u8(node, o);
                int ft = plus ? Bin.u8(node, o + 2) : Bin.u8(node, o + 1);
                long id = plus ? Bin.be32(node, o + 4) : Bin.be32(node, o + 2);
                long sb = plus ? Bin.be32(node, o + 8) : Bin.u16be(node, o + 6);
                int cmp = Long.compare(id, fileId);
                if (cmp == 0) cmp = Integer.compare(ft, forkType);
                if (cmp == 0) cmp = Long.compare(sb, startBlock);
                int data = o + (plus ? 2 + kl : ((kl + 2) & ~1));
                if (kind == -1) {
                    if (cmp == 0) return java.util.Arrays.copyOfRange(node, data, data + (plus ? 64 : 12));
                } else if (cmp <= 0) {
                    next = Bin.be32(node, plus && (o + 2 + kl) == data ? data : data);
                }
            }
            if (kind == -1) return null;
            n = next;
        }
        return null;
    }

    /** Reads len bytes of the fork starting at pos. */
    private byte[] readFork(Fork f, long pos, int len) throws IOException {
        byte[] out = new byte[len];
        readFork(f, pos, out, 0, len);
        return out;
    }

    private void readFork(Fork f, long pos, byte[] out, int off, int len) throws IOException {
        long blockPos = 0;
        int i = 0;
        while (len > 0) {
            while (i < f.start.length && pos >= (blockPos + f.count[i]) * blockSize) {
                blockPos += f.count[i];
                i++;
            }
            if (i >= f.start.length) {
                java.util.Arrays.fill(out, off, off + len, (byte) 0);
                return;
            }
            long inExt = pos - blockPos * blockSize;
            int n = (int) Math.min(len, f.count[i] * blockSize - inExt);
            img.read(base + dataStart + f.start[i] * blockSize + inExt, out, off, n);
            pos += n;
            off += n;
            len -= n;
        }
    }

    // ---------------------------------------------------------------- catalog

    /** A catalog leaf record. */
    private static final class Rec {
        long parent;
        String name;
        byte[] node;
        int data;
        int type;
    }

    private String key(byte[] node, int o) {
        if (plus) {
            int nl = Bin.u16be(node, o + 6);
            char[] c = new char[nl];
            for (int i = 0; i < nl; i++) c[i] = (char) Bin.u16be(node, o + 8 + 2 * i);
            return new String(c);
        }
        int nl = Bin.u8(node, o + 6);
        return new String(node, o + 7, Math.min(nl, 31), MAC_ROMAN);
    }

    /** Catalog records whose parent is pid (in tree order). */
    private List<Rec> children(long pid) throws IOException {
        List<Rec> out = new ArrayList<Rec>();
        long n = catalog.root;
        int depth = 0;
        while (n != 0 && depth++ < 16) {
            byte[] node = catalog.node(n);
            int kind = node[8], recs = Bin.u16be(node, 10);
            if (kind == -1) break;
            long next = 0, first = 0;
            for (int r = 0; r < recs; r++) {
                int o = Bin.u16be(node, catalog.nodeSize - 2 * (r + 1));
                int kl = plus ? Bin.u16be(node, o) : Bin.u8(node, o);
                long parent = plus ? Bin.be32(node, o + 2) : Bin.be32(node, o + 2);
                int data = plus ? o + 2 + kl : o + ((kl + 2) & ~1);
                long child = Bin.be32(node, data);
                if (r == 0) first = child;
                if (parent < pid) next = child;
            }
            n = next != 0 ? next : first;
        }
        int guard = 0;
        while (n != 0 && guard++ < 10000000) {
            byte[] node = catalog.node(n);
            int recs = Bin.u16be(node, 10);
            if (node[8] != -1) break;
            for (int r = 0; r < recs; r++) {
                int o = Bin.u16be(node, catalog.nodeSize - 2 * (r + 1));
                int kl = plus ? Bin.u16be(node, o) : Bin.u8(node, o);
                long parent = Bin.be32(node, o + 2);
                if (parent > pid) return out;
                if (parent < pid) continue;
                Rec rec = new Rec();
                rec.parent = parent;
                rec.name = key(node, o);
                rec.node = node;
                rec.data = plus ? o + 2 + kl : o + ((kl + 2) & ~1);
                rec.type = plus ? Bin.u16be(node, rec.data) : Bin.u8(node, rec.data);
                out.add(rec);
            }
            n = Bin.be32(node, 0);
        }
        return out;
    }

    private String threadName(long id) throws IOException {
        for (Rec r : children(id)) {
            if (r.name.isEmpty() && (r.type == 3 || r.type == 4)) {
                if (plus) {
                    int nl = Bin.u16be(r.node, r.data + 8);
                    char[] c = new char[nl];
                    for (int i = 0; i < nl; i++) c[i] = (char) Bin.u16be(r.node, r.data + 10 + 2 * i);
                    return display(new String(c));
                }
                int nl = Bin.u8(r.node, r.data + 14);
                return new String(r.node, r.data + 15, Math.min(nl, 31), MAC_ROMAN);
            }
        }
        return null;
    }

    private static String display(String n) { return Normalizer.normalize(n.replace('/', ':'), Normalizer.Form.NFC); }

    /** The data needed to read a file. */
    private static final class Node {
        long id;
        Fork data, rsrc;
        boolean compressed;
    }

    @Override boolean parallel() { return true; }

    @Override public String typeName() { return plus ? (hfsx ? "HFSX" : "HFS+") : "HFS"; }

    @Override public Entry root() throws IOException {
        Node n = new Node();
        n.id = 2;
        return new Entry(this, "", "/", 'd', 0, modDate > 0 ? modDate - MAC_EPOCH : 0, plus ? 0755 : -1, 0, 0, 1, 2, null, -1, n);
    }

    @Override public List<Entry> list(Entry dir) throws IOException {
        long id = ((Node) dir.handle).id;
        List<Entry> out = new ArrayList<Entry>();
        for (Rec r : children(id)) {
            if (r.name.isEmpty() || r.type > 2) continue;
            String name = display(r.name);
            if (id == 2 && (name.startsWith("\0") || name.endsWith("\r") || name.equals(".journal") || name.equals(".journal_info_block")
                    || name.equals(".HFS+ Private Directory Data\r"))) continue;
            Entry e = entry(dir, name, r);
            if (e != null) out.add(e);
        }
        return out;
    }

    private Entry entry(Entry dir, String name, Rec r) throws IOException {
        byte[] b = r.node;
        int d = r.data;
        Node n = new Node();
        if (!plus) {
            if (r.type == 1) {
                n.id = Bin.be32(b, d + 6);
                return new Entry(this, name, dir.childPath(name), 'd', 0, date(Bin.be32(b, d + 14)), -1, 0, 0, 1, n.id, null, -1, n);
            }
            n.id = Bin.be32(b, d + 20);
            n.data = forkClassic(b, d + 26, d + 74, n.id, 0);
            n.rsrc = forkClassic(b, d + 36, d + 86, n.id, 0xFF);
            overflow(n.data);
            return new Entry(this, name, dir.childPath(name), '-', n.data.size, date(Bin.be32(b, d + 48)), -1, 0, 0, 1, n.id, null, -1, n);
        }
        long uid = Bin.be32(b, d + 32), gid = Bin.be32(b, d + 36);
        int ownerFlags = Bin.u8(b, d + 41), mode = Bin.u16be(b, d + 42);
        long special = Bin.be32(b, d + 44);
        long mtime = date(Bin.be32(b, d + 16));
        if (r.type == 1) {
            n.id = Bin.be32(b, d + 8);
            return new Entry(this, name, dir.childPath(name), 'd', 0, mtime, mode == 0 ? 0755 : mode & 07777, uid, gid, 1, n.id, null, -1, n);
        }
        n.id = Bin.be32(b, d + 8);
        String fdType = Bin.latin1(b, d + 48, 4), creator = Bin.latin1(b, d + 52, 4);
        n.data = forkPlus(b, d + 88, n.id, 0);
        n.rsrc = forkPlus(b, d + 168, n.id, 0xFF);
        if (fdType.equals("hlnk") && creator.equals("hfs+")) {
            Entry t = hardLink(special);
            if (t != null) {
                Node tn = (Node) t.handle;
                return new Entry(this, name, dir.childPath(name), '-', t.size, t.mtime, t.mode, t.uid, t.gid, (int) Math.max(1, t.nlink),
                        tn.id, null, -1, tn);
            }
        }
        overflow(n.data);
        overflow(n.rsrc);
        n.compressed = (ownerFlags & 0x20) != 0;
        int kind = mode & 0xF000;
        long size = n.data.size;
        if (n.compressed) size = compressedSize(n);
        if (kind == 0xA000) {
            byte[] t = n.compressed ? Decmpfs.decode(xattr(n.id, "com.apple.decmpfs"), resourceOf(n), 4096) : readFork(n.data, 0, (int) Math.min(n.data.size, 4096));
            return new Entry(this, name, dir.childPath(name), 'l', t.length, mtime, mode & 07777, uid, gid, 1, n.id,
                    new String(t, StandardCharsets.UTF_8), -1, n);
        }
        char type = kind == 0x2000 ? 'c' : kind == 0x6000 ? 'b' : kind == 0x1000 ? 'p' : kind == 0xC000 ? 's' : '-';
        return new Entry(this, name, dir.childPath(name), type, type == '-' ? size : 0, mtime, mode == 0 ? 0644 : mode & 07777, uid, gid, 1,
                n.id, null, type == 'c' || type == 'b' ? (int) special : -1, n);
    }

    /** File pointed to by a hard link: iNode<num> in the private "HFS+ Private Data" folder. */
    private Entry hardLink(long inode) throws IOException {
        if (privateDir < 0) {
            privateDir = 0;
            for (Rec r : children(2)) {
                if (r.type == 1 && r.name.startsWith("\0\0\0\0HFS+ Private Data")) privateDir = Bin.be32(r.node, r.data + 8);
            }
        }
        if (privateDir == 0) return null;
        String want = "iNode" + inode;
        for (Rec r : children(privateDir)) {
            if (r.type == 2 && r.name.equals(want)) {
                Node pd = new Node();
                pd.id = privateDir;
                Entry dir = new Entry(this, "", "/", 'd', 0, 0, 0, 0, 0, 1, privateDir, null, -1, pd);
                return entry(dir, want, r);
            }
        }
        return null;
    }

    private static long date(long mac) { return mac == 0 ? 0 : mac - MAC_EPOCH; }

    // ---------------------------------------------------------------- compression (decmpfs)

    /** A file's inline extended attribute, or null. */
    private byte[] xattr(long fileId, String name) throws IOException {
        if (attributes == null) return null;
        long n = attributes.root;
        int depth = 0;
        while (n != 0 && depth++ < 16) {
            byte[] node = attributes.node(n);
            if (node[8] == -1) break;
            int recs = Bin.u16be(node, 10);
            long next = 0, first = 0;
            for (int r = 0; r < recs; r++) {
                int o = Bin.u16be(node, attributes.nodeSize - 2 * (r + 1));
                int kl = Bin.u16be(node, o);
                long id = Bin.be32(node, o + 4);
                long child = Bin.be32(node, o + 2 + kl);
                if (r == 0) first = child;
                if (id < fileId) next = child;
            }
            n = next != 0 ? next : first;
        }
        int guard = 0;
        while (n != 0 && guard++ < 1000000) {
            byte[] node = attributes.node(n);
            if (node[8] != -1) break;
            int recs = Bin.u16be(node, 10);
            for (int r = 0; r < recs; r++) {
                int o = Bin.u16be(node, attributes.nodeSize - 2 * (r + 1));
                int kl = Bin.u16be(node, o);
                long id = Bin.be32(node, o + 4);
                if (id > fileId) return null;
                if (id < fileId) continue;
                int nl = Bin.u16be(node, o + 12);
                char[] c = new char[nl];
                for (int i = 0; i < nl; i++) c[i] = (char) Bin.u16be(node, o + 14 + 2 * i);
                if (!new String(c).equals(name)) continue;
                int d = o + 2 + kl;
                if (Bin.be32(node, d) != 0x10) return null;
                int size = (int) Bin.be32(node, d + 12);
                return java.util.Arrays.copyOfRange(node, d + 16, d + 16 + size);
            }
            n = Bin.be32(node, 0);
        }
        return null;
    }

    private long compressedSize(Node n) throws IOException {
        byte[] x = xattr(n.id, "com.apple.decmpfs");
        return Decmpfs.valid(x) ? Decmpfs.size(x) : n.data.size;
    }

    /** Contents of a file compressed by macOS. */
    private Decmpfs.Rsrc resourceOf(final Node n) {
        return new Decmpfs.Rsrc() {
            @Override public byte[] read(long pos, int len) throws IOException { return readFork(n.rsrc, pos, len); }
        };
    }

    // ---------------------------------------------------------------- reading

    @Override public void copy(Entry file, OutputStream out, long max) throws IOException {
        Node n = (Node) file.handle;
        if (n.data == null) return;
        if (n.compressed) {
            Decmpfs.copy(xattr(n.id, "com.apple.decmpfs"), resourceOf(n), out, max);
            return;
        }
        long left = Math.min(n.data.size, max);
        byte[] buf = buffer(left);
        long pos = 0;
        while (left > 0) {
            int k = (int) Math.min(buf.length, left);
            if (!before(out, k)) {
                readFork(n.data, pos, buf, 0, k);
                out.write(buf, 0, k);
            }
            pos += k;
            left -= k;
        }
    }

    @Override public List<String[]> info() {
        List<String[]> l = new ArrayList<String[]>();
        l.add(new String[] { Lang.t("Système de fichiers"), typeName() + (hfsx ? Lang.t(" (sensible à la casse)") : "") });
        if (volumeName != null) l.add(new String[] { Lang.t("Nom du volume"), volumeName });
        l.add(new String[] { Lang.t("Taille de bloc"), blockSize + Lang.t(" octets") });
        l.add(new String[] { Lang.t("Taille"), Bin.size(totalBlocks * blockSize) });
        l.add(new String[] { Lang.t("Espace libre"), Bin.size(freeBlocks * blockSize) });
        l.add(new String[] { Lang.t("Fichiers, dossiers"), fileCount + ", " + folderCount });
        if (modDate > 0) l.add(new String[] { Lang.t("Dernière modification"), Bin.date(modDate - MAC_EPOCH) });
        return l;
    }

    @Override public long usedBytes() { return (totalBlocks - freeBlocks) * blockSize; }

    @Override public String label() { return volumeName; }
}
