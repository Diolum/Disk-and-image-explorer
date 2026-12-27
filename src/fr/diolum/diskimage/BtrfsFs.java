package fr.diolum.diskimage;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Btrfs (a single disk): everything lives in B-trees addressed by "logical" byte offsets, mapped to positions
 * on the disk by the chunk tree. Compressed files (zlib, LZO, Zstandard) are decompressed; subvolumes show up
 * as folders.
 */
final class BtrfsFs extends FileSystem {
    private static final int INODE_ITEM = 1, DIR_INDEX = 96, EXTENT_DATA = 108, ROOT_ITEM = 132, CHUNK_ITEM = 228;

    private final DiskImage img;
    private final long base;
    private final int nodeSize, sectorSize;
    private final long devid, totalBytes, bytesUsed, generation;
    private final String label;
    /** Chunks: logical start, length, physical position. */
    private final List<long[]> chunks = new ArrayList<long[]>();
    private final long rootTree;
    private final int rootLevel;

    static FileSystem probe(DiskImage img, long start, long bytes) {
        try {
            if (bytes < 0x11000) return null;
            byte[] s = img.read(start + 0x10000, 4096);
            if (!Bin.latin1(s, 64, 8).equals("_BHRfS_M")) return null;
            return new BtrfsFs(img, start, s);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private final String id;

    @Override String uuid() { return id; }

    private BtrfsFs(DiskImage img, long base, byte[] s) throws IOException {
        this.img = img;
        this.base = base;
        id = uuid(s, 32);
        generation = Bin.u64(s, 72);
        long root = Bin.u64(s, 80), chunkRoot = Bin.u64(s, 88);
        totalBytes = Bin.u64(s, 112);
        bytesUsed = Bin.u64(s, 120);
        if (Bin.u64(s, 136) > 1) {
            // multiple disks: only the data present on this one can be read
        }
        sectorSize = (int) Bin.u32(s, 144);
        nodeSize = (int) Bin.u32(s, 148);
        int sysSize = (int) Bin.u32(s, 160);
        rootLevel = Bin.u8(s, 198);
        devid = Bin.u64(s, 201);
        label = Schemes.cstr(s, 299, 256);
        int p = 811;
        while (p < 811 + sysSize) {
            long logical = Bin.u64(s, p + 9);
            p += 17;
            p += addChunk(s, p, logical);
        }
        readChunkTree(chunkRoot, 0);
        rootTree = root;
    }

    /** Adds a chunk described at p; returns the size of the item. */
    private int addChunk(byte[] b, int p, long logical) {
        long length = Bin.u64(b, p);
        int stripes = Bin.u16(b, p + 44);
        long phys = -1;
        for (int k = 0; k < stripes; k++) {
            long dev = Bin.u64(b, p + 48 + 32 * k), off = Bin.u64(b, p + 56 + 32 * k);
            if (dev == devid || phys < 0) {
                phys = off;
                if (dev == devid) break;
            }
        }
        for (long[] c : chunks) if (c[0] == logical) return 48 + 32 * stripes;
        chunks.add(new long[] { logical, length, phys });
        return 48 + 32 * stripes;
    }

    private long phys(long logical) throws IOException {
        for (long[] c : chunks) if (logical >= c[0] && logical < c[0] + c[1]) return base + c[2] + (logical - c[0]);
        throw new IOException(Lang.t("adresse Btrfs hors des morceaux connus"));
    }

    private byte[] node(long logical) throws IOException { return img.read(phys(logical), nodeSize); }

    private void readChunkTree(long logical, int depth) throws IOException {
        if (depth > 8) return;
        byte[] n = node(logical);
        int items = (int) Bin.u32(n, 96), level = Bin.u8(n, 100);
        for (int i = 0; i < items; i++) {
            if (level > 0) {
                readChunkTree(Bin.u64(n, 101 + 33 * i + 17), depth + 1);
            } else {
                int it = 101 + 25 * i;
                if (Bin.u8(n, it + 8) != CHUNK_ITEM) continue;
                long logicalStart = Bin.u64(n, it + 9);
                int off = 101 + (int) Bin.u32(n, it + 17);
                addChunk(n, off, logicalStart);
            }
        }
    }

    // ---------------------------------------------------------------- tree search

    private static final class Item {
        long objectid, offset;
        int type;
        byte[] data;
    }

    private static int cmp(long oa, int ta, long ob, int tb) {
        int c = Long.compareUnsigned(oa, ob);
        return c != 0 ? c : Integer.compare(ta, tb);
    }

    /** Items (objectid, type) of a tree. */
    private List<Item> items(long tree, long objectid, int type) throws IOException {
        List<Item> out = new ArrayList<Item>();
        scan(tree, objectid, type, out, 0);
        return out;
    }

    private void scan(long logical, long oid, int type, List<Item> out, int depth) throws IOException {
        if (depth > 10) throw new IOException(Lang.t("arbre Btrfs trop profond"));
        byte[] n = node(logical);
        int items = (int) Bin.u32(n, 96), level = Bin.u8(n, 100);
        if (level == 0) {
            for (int i = 0; i < items; i++) {
                int it = 101 + 25 * i;
                long o = Bin.u64(n, it);
                int t = Bin.u8(n, it + 8);
                int c = cmp(o, t, oid, type);
                if (c > 0) break;
                if (c < 0) continue;
                Item x = new Item();
                x.objectid = o;
                x.type = t;
                x.offset = Bin.u64(n, it + 9);
                int off = 101 + (int) Bin.u32(n, it + 17), size = (int) Bin.u32(n, it + 21);
                x.data = Arrays.copyOfRange(n, off, off + size);
                out.add(x);
            }
            return;
        }
        for (int i = 0; i < items; i++) {
            int kp = 101 + 33 * i;
            if (cmp(Bin.u64(n, kp), Bin.u8(n, kp + 8), oid, type) > 0) break;
            if (i + 1 < items) {
                int k2 = kp + 33;
                if (cmp(Bin.u64(n, k2), Bin.u8(n, k2 + 8), oid, type) < 0) continue;
            }
            scan(Bin.u64(n, kp + 17), oid, type, out, depth + 1);
        }
    }

    /** Root (logical address) of the tree of subvolume id. */
    private long treeRoot(long id) throws IOException {
        List<Item> l = items(rootTree, id, ROOT_ITEM);
        if (l.isEmpty()) throw new IOException(Lang.t("sous-volume Btrfs ") + id + Lang.t(" introuvable"));
        return Bin.u64(l.get(l.size() - 1).data, 176);
    }

    // ---------------------------------------------------------------- inodes

    private static final class Ino {
        long tree, num, size, mtime, uid, gid, rdev, nlink;
        int mode;
    }

    private Ino inode(long tree, long num) throws IOException {
        List<Item> l = items(tree, num, INODE_ITEM);
        if (l.isEmpty()) return null;
        byte[] d = l.get(0).data;
        Ino i = new Ino();
        i.tree = tree;
        i.num = num;
        i.size = Bin.u64(d, 16);
        i.nlink = Bin.u32(d, 40);
        i.uid = Bin.u32(d, 44);
        i.gid = Bin.u32(d, 48);
        i.mode = (int) Bin.u32(d, 52);
        i.rdev = Bin.u64(d, 56);
        i.mtime = Bin.u64(d, 136);
        return i;
    }

    @Override boolean parallel() { return true; }

    @Override public String typeName() { return "Btrfs"; }

    private Entry entry(Entry dir, String name, Ino i) throws IOException {
        int kind = i.mode & 0xF000;
        char t = kind == 0x4000 ? 'd' : kind == 0xA000 ? 'l' : kind == 0x2000 ? 'c' : kind == 0x6000 ? 'b' : kind == 0x1000 ? 'p'
                : kind == 0xC000 ? 's' : '-';
        String link = null;
        if (t == 'l') {
            byte[] b = content(i, 4096);
            link = new String(b, StandardCharsets.UTF_8);
        }
        return new Entry(this, name, dir == null ? "/" : dir.childPath(name), t, t == '-' || t == 'l' ? i.size : 0, i.mtime,
                i.mode & 07777, i.uid, i.gid, (int) i.nlink, i.num, link, t == 'c' || t == 'b' ? (int) i.rdev : -1, i);
    }

    @Override public Entry root() throws IOException {
        long tree = treeRoot(5);
        Ino i = inode(tree, 256);
        if (i == null) throw new IOException(Lang.t("racine Btrfs introuvable"));
        return entry(null, "", i);
    }

    @Override public List<Entry> list(Entry dir) throws IOException {
        Ino d = (Ino) dir.handle;
        List<Entry> out = new ArrayList<Entry>();
        for (Item it : items(d.tree, d.num, DIR_INDEX)) {
            byte[] v = it.data;
            long locId = Bin.u64(v, 0);
            int locType = Bin.u8(v, 8);
            int nl = Bin.u16(v, 27);
            String name = new String(v, 30, nl, StandardCharsets.UTF_8);
            Ino c;
            if (locType == ROOT_ITEM) {
                long tree = treeRoot(locId);
                c = inode(tree, 256);
            } else {
                c = inode(d.tree, locId);
            }
            if (c != null) out.add(entry(dir, name, c));
        }
        return out;
    }

    /** Contents of a file, extent by extent (at most max bytes). */
    private byte[] content(Ino i, long max) throws IOException {
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
        copyTo(i, b, max);
        return b.toByteArray();
    }

    private void copyTo(Ino i, OutputStream out, long max) throws IOException {
        long size = (i.mode & 0xF000) == 0xA000 ? Long.MAX_VALUE : i.size;
        long want = Math.min(size, max), pos = 0;
        for (Item it : items(i.tree, i.num, EXTENT_DATA)) {
            if (pos >= want) break;
            long fileOff = it.offset;
            if (fileOff > pos) {
                long gap = Math.min(fileOff, want) - pos;
                zeros(out, gap);
                pos += gap;
            }
            byte[] d = it.data;
            long ram = Bin.u64(d, 8);
            int comp = Bin.u8(d, 16), type = Bin.u8(d, 20);
            byte[] data;
            long skip = 0, len;
            if (type == 0) {
                byte[] raw = Arrays.copyOfRange(d, 21, d.length);
                data = comp == 0 ? raw : decompress(raw, comp, (int) ram);
                len = data.length;
                if ((i.mode & 0xF000) == 0xA000) want = Math.min(want, len);
            } else {
                long disk = Bin.u64(d, 21), diskLen = Bin.u64(d, 29), off = Bin.u64(d, 37);
                len = Bin.u64(d, 45);
                if (disk == 0 || type == 2) {
                    long n = Math.min(len, want - pos);
                    zeros(out, n);
                    pos += n;
                    continue;
                }
                if (comp == 0) {
                    long n = Math.min(len, want - pos);
                    copyLogical(disk + off, n, out);
                    pos += n;
                    continue;
                }
                long whole = Math.min(Math.min(len, ram - off), want - pos);
                if (whole > 0 && before(out, whole)) {
                    pos += whole;
                    continue;
                }
                byte[] raw = readLogical(disk, (int) diskLen);
                data = decompress(raw, comp, (int) ram);
                skip = off;
            }
            long n = Math.min(Math.min(len, data.length - skip), want - pos);
            if (n > 0) out.write(data, (int) skip, (int) n);
            pos += Math.max(n, 0);
        }
        if ((i.mode & 0xF000) != 0xA000 && pos < want) zeros(out, want - pos);
    }

    private static void zeros(OutputStream out, long n) throws IOException {
        byte[] z = new byte[(int) Math.min(n, 1 << 20)];
        while (n > 0) {
            int k = (int) Math.min(n, z.length);
            out.write(z, 0, k);
            n -= k;
        }
    }

    private byte[] readLogical(long logical, int len) throws IOException {
        byte[] b = new byte[len];
        int done = 0;
        while (done < len) {
            long p = logical + done;
            long[] c = null;
            for (long[] x : chunks) if (p >= x[0] && p < x[0] + x[1]) c = x;
            if (c == null) throw new IOException(Lang.t("adresse Btrfs hors des morceaux connus"));
            int n = (int) Math.min(len - done, c[0] + c[1] - p);
            img.read(base + c[2] + (p - c[0]), b, done, n);
            done += n;
        }
        return b;
    }

    private void copyLogical(long logical, long n, OutputStream out) throws IOException {
        while (n > 0) {
            int k = (int) Math.min(n, 1 << 20);
            if (!before(out, k)) out.write(readLogical(logical, k));
            logical += k;
            n -= k;
        }
    }

    private byte[] decompress(byte[] raw, int comp, int ram) throws IOException {
        switch (comp) {
            case 1:
                return Codecs.inflate(raw, 0, raw.length, ram, false);
            case 2: {
                byte[] out = new byte[ram];
                int total = (int) Bin.u32(raw, 0), p = 4, o = 0;
                while (p + 4 <= Math.min(total, raw.length) && o < ram) {
                    int seg = (int) Bin.u32(raw, p);
                    p += 4;
                    o += Codecs.lzo1x(raw, p, seg, out, o, Math.min(4096, ram - o));
                    p += seg;
                    int page = 4096 - (p % 4096);
                    if (page < 4) p += page;
                }
                return out;
            }
            case 3:
                return Zstd.decompress(raw, 0, raw.length, ram);
            default:
                throw new IOException(Lang.t("compression Btrfs ") + comp + Lang.t(" non prise en charge"));
        }
    }

    @Override public void copy(Entry file, OutputStream out, long max) throws IOException { copyTo((Ino) file.handle, out, max); }

    @Override public List<String[]> info() {
        List<String[]> l = new ArrayList<String[]>();
        l.add(new String[] { Lang.t("Système de fichiers"), "Btrfs" });
        if (!label.isEmpty()) l.add(new String[] { Lang.t("Nom du volume"), label });
        l.add(new String[] { Lang.t("Taille"), Bin.size(totalBytes) });
        l.add(new String[] { Lang.t("Espace occupé"), Bin.size(bytesUsed) });
        l.add(new String[] { Lang.t("Taille des nœuds"), nodeSize + Lang.t(" octets") });
        l.add(new String[] { Lang.t("Génération"), String.valueOf(generation) });
        return l;
    }

    @Override public long usedBytes() { return bytesUsed; }

    @Override public String label() { return label.isEmpty() ? null : label; }
}
