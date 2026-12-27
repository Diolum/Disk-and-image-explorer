package fr.diolum.diskimage;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * XFS (versions 4 and 5): the volume is split into allocation groups; an inode keeps its contents inside the
 * inode itself, in a list of extents, or in a B-tree of extents. Directories can be short (inside the inode),
 * in a single block, or spread over several data blocks.
 */
final class XfsFs extends FileSystem {
    private final DiskImage img;
    private final long base;
    private final int bs, inodeSize, agblklog, inopblog, dirBlock;
    private final long agblocks, rootIno, dblocks, fdblocks, icount;
    private final boolean v5, ftype;
    private final String volName;

    static FileSystem probe(DiskImage img, long start, long bytes) {
        try {
            if (bytes < 4096) return null;
            byte[] s = img.read(start, 512);
            if (!Bin.latin1(s, 0, 4).equals("XFSB")) return null;
            return new XfsFs(img, start, s);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private final String id;

    @Override String uuid() { return id; }

    @Override long length() { return dblocks * bs; }

    private XfsFs(DiskImage img, long base, byte[] s) throws IOException {
        this.img = img;
        this.base = base;
        id = uuid(s, 32);
        bs = (int) Bin.be32(s, 4);
        dblocks = Bin.be64(s, 8);
        rootIno = Bin.be64(s, 56);
        agblocks = Bin.be32(s, 84);
        int version = Bin.u16be(s, 100) & 0xF;
        v5 = version == 5;
        inodeSize = Bin.u16be(s, 104);
        volName = Schemes.cstr(s, 108, 12);
        agblklog = Bin.u8(s, 124);
        inopblog = Bin.u8(s, 123);
        icount = Bin.be64(s, 128);
        fdblocks = Bin.be64(s, 144);
        dirBlock = bs << Bin.u8(s, 192);
        long features2 = Bin.be32(s, 200), incompat = v5 ? Bin.be32(s, 216) : 0;
        ftype = v5 ? (incompat & 1) != 0 : (features2 & 0x200) != 0;
        if (bs < 512 || bs > 65536 || inodeSize < 256) throw new IOException(Lang.t("XFS invalide"));
    }

    private long fsb(long fsbno) {
        long ag = fsbno >>> agblklog, b = fsbno & ((1L << agblklog) - 1);
        return base + (ag * agblocks + b) * bs;
    }

    // ---------------------------------------------------------------- inodes

    private static final class Ino {
        long num, size, mtime, uid, gid;
        int mode, nlink, format;
        byte[] raw;
        int fork, forkSize;
        long[][] extents; // logical, physical (fsbno), count
    }

    private Ino inode(long n) throws IOException {
        long ag = n >>> (agblklog + inopblog), agb = (n >>> inopblog) & ((1L << agblklog) - 1), idx = n & ((1L << inopblog) - 1);
        byte[] r = img.read(base + (ag * agblocks + agb) * bs + idx * inodeSize, inodeSize);
        if (r[0] != 'I' || r[1] != 'N') throw new IOException(Lang.t("inode XFS ") + n + Lang.t(" illisible"));
        Ino i = new Ino();
        i.num = n;
        i.raw = r;
        i.mode = Bin.u16be(r, 2);
        int ver = Bin.u8(r, 4);
        i.format = Bin.u8(r, 5);
        i.uid = Bin.be32(r, 8);
        i.gid = Bin.be32(r, 12);
        i.nlink = ver == 1 ? Bin.u16be(r, 6) : (int) Bin.be32(r, 16);
        i.mtime = Bin.be32(r, 40);
        i.size = Bin.be64(r, 56);
        int forkoff = Bin.u8(r, 82);
        i.fork = ver >= 3 ? 176 : 100;
        i.forkSize = forkoff != 0 ? forkoff * 8 : inodeSize - i.fork;
        return i;
    }

    private static long[] bmbt(byte[] b, int o) {
        long hi = Bin.be64(b, o), lo = Bin.be64(b, o + 8);
        long startoff = (hi >>> 9) & ((1L << 54) - 1);
        long startblock = ((hi & 0x1FF) << 43) | (lo >>> 21);
        long count = lo & 0x1FFFFF;
        return new long[] { startoff, startblock, count };
    }

    private long[][] extents(Ino i) throws IOException {
        if (i.extents != null) return i.extents;
        List<long[]> l = new ArrayList<long[]>();
        if (i.format == 2) {
            long n = Bin.be32(i.raw, 76);
            for (int k = 0; k < n && i.fork + 16 * k + 16 <= i.raw.length; k++) l.add(bmbt(i.raw, i.fork + 16 * k));
        } else if (i.format == 3) {
            int level = Bin.u16be(i.raw, i.fork), recs = Bin.u16be(i.raw, i.fork + 2);
            int max = (i.forkSize - 4) / 16;
            for (int k = 0; k < recs; k++) btree(Bin.be64(i.raw, i.fork + 4 + 8 * max + 8 * k), level - 1, l, 0);
        }
        i.extents = l.toArray(new long[0][]);
        return i.extents;
    }

    private void btree(long fsbno, int level, List<long[]> out, int depth) throws IOException {
        if (depth > 12) throw new IOException(Lang.t("arbre XFS trop profond"));
        byte[] b = img.read(fsb(fsbno), bs);
        int hdr = v5 ? 72 : 24;
        int lvl = Bin.u16be(b, 4), recs = Bin.u16be(b, 6);
        if (lvl == 0) {
            for (int k = 0; k < recs; k++) out.add(bmbt(b, hdr + 16 * k));
            return;
        }
        int max = (bs - hdr) / 16;
        for (int k = 0; k < recs; k++) btree(Bin.be64(b, hdr + 8 * max + 8 * k), lvl - 1, out, depth + 1);
    }

    private void read(Ino i, long pos, byte[] out, int off, int len) throws IOException {
        if (i.format == 1) {
            int n = (int) Math.max(0, Math.min(len, Math.min(i.size, i.forkSize) - pos));
            if (n > 0) System.arraycopy(i.raw, i.fork + (int) pos, out, off, n);
            Arrays.fill(out, off + Math.max(n, 0), off + len, (byte) 0);
            return;
        }
        long[][] ex = extents(i);
        while (len > 0) {
            long b = pos / bs;
            int o = (int) (pos % bs), n = Math.min(len, bs - o);
            long phys = -1;
            for (long[] e : ex) {
                if (b >= e[0] && b < e[0] + e[2]) {
                    phys = e[1] + (b - e[0]);
                    int run = (int) Math.min(len, (e[0] + e[2] - b) * bs - o);
                    n = Math.max(n, run);
                    break;
                }
            }
            if (phys < 0) {
                n = Math.min(len, bs - o);
                Arrays.fill(out, off, off + n, (byte) 0);
            } else {
                img.read(fsb(phys) + o, out, off, n);
            }
            pos += n;
            off += n;
            len -= n;
        }
    }

    // ---------------------------------------------------------------- FileSystem

    @Override boolean parallel() { return true; }

    @Override public String typeName() { return v5 ? "XFS v5" : "XFS v4"; }

    private Entry entry(Entry dir, String name, Ino i) throws IOException {
        int kind = i.mode & 0xF000;
        char t = kind == 0x4000 ? 'd' : kind == 0xA000 ? 'l' : kind == 0x2000 ? 'c' : kind == 0x6000 ? 'b' : kind == 0x1000 ? 'p'
                : kind == 0xC000 ? 's' : '-';
        String link = null;
        if (t == 'l') {
            byte[] b = new byte[(int) Math.min(i.size, 4096)];
            if (i.format == 1) {
                read(i, 0, b, 0, b.length);
            } else {
                byte[] all = new byte[(int) Math.min(i.size + (v5 ? 56 : 0), 8192)];
                read(i, 0, all, 0, all.length);
                if (v5 && Bin.latin1(all, 0, 4).equals("XSLM")) b = Arrays.copyOfRange(all, 56, 56 + b.length);
                else b = Arrays.copyOf(all, b.length);
            }
            link = new String(b, StandardCharsets.UTF_8);
        }
        int rdev = t == 'c' || t == 'b' ? (int) Bin.be32(i.raw, i.fork) : -1;
        return new Entry(this, name, dir == null ? "/" : dir.childPath(name), t, t == '-' || t == 'l' ? i.size : 0, i.mtime,
                i.mode & 07777, i.uid, i.gid, i.nlink, i.num, link, rdev, i);
    }

    @Override public Entry root() throws IOException { return entry(null, "", inode(rootIno)); }

    @Override public List<Entry> list(Entry dir) throws IOException {
        Ino d = (Ino) dir.handle;
        List<long[]> found = new ArrayList<long[]>();
        List<String> names = new ArrayList<String>();
        if (d.format == 1) {
            byte[] r = d.raw;
            int p = d.fork, count = Bin.u8(r, p), i8 = Bin.u8(r, p + 1);
            int isz = i8 > 0 ? 8 : 4;
            p += 2 + isz;
            for (int k = 0; k < Math.max(count, i8); k++) {
                int nl = Bin.u8(r, p);
                String name = new String(r, p + 3, nl, StandardCharsets.UTF_8);
                p += 3 + nl + (ftype ? 1 : 0);
                long ino = isz == 8 ? Bin.be64(r, p) : Bin.be32(r, p);
                p += isz;
                names.add(name);
                found.add(new long[] { ino });
            }
        } else {
            long[][] ex = extents(d);
            long leafOff = (32L << 30) / bs;
            for (long[] e : ex) {
                for (long b = 0; b < e[2]; b += dirBlock / bs) {
                    if (e[0] + b >= leafOff) break;
                    byte[] blk = img.read(fsb(e[1] + b), dirBlock);
                    String magic = Bin.latin1(blk, 0, 4);
                    int hdr = magic.equals("XDB3") || magic.equals("XDD3") ? 64 : magic.equals("XD2B") || magic.equals("XD2D") ? 16 : -1;
                    if (hdr < 0) continue;
                    int end = dirBlock;
                    if (magic.equals("XD2B") || magic.equals("XDB3")) {
                        long cnt = Bin.be32(blk, dirBlock - 8);
                        end = (int) (dirBlock - 8 - cnt * 8);
                    }
                    int p = hdr;
                    while (p + 8 < end) {
                        if (Bin.u16be(blk, p) == 0xFFFF) {
                            int len = Bin.u16be(blk, p + 2);
                            if (len <= 0) break;
                            p += len;
                            continue;
                        }
                        long ino = Bin.be64(blk, p);
                        int nl = Bin.u8(blk, p + 8);
                        String name = new String(blk, p + 9, nl, StandardCharsets.UTF_8);
                        int len = (8 + 1 + nl + (ftype ? 1 : 0) + 2 + 7) & ~7;
                        p += len;
                        if (name.equals(".") || name.equals("..")) continue;
                        names.add(name);
                        found.add(new long[] { ino });
                    }
                }
            }
        }
        List<Entry> out = new ArrayList<Entry>();
        for (int k = 0; k < names.size(); k++) out.add(entry(dir, names.get(k), inode(found.get(k)[0])));
        return out;
    }

    @Override public void copy(Entry file, OutputStream out, long max) throws IOException {
        Ino i = (Ino) file.handle;
        long left = Math.min(i.size, max), pos = 0;
        byte[] buf = buffer(left);
        while (left > 0) {
            int k = (int) Math.min(buf.length, left);
            if (!before(out, k)) {
                read(i, pos, buf, 0, k);
                out.write(buf, 0, k);
            }
            pos += k;
            left -= k;
        }
    }

    @Override public List<String[]> info() {
        List<String[]> l = new ArrayList<String[]>();
        l.add(new String[] { Lang.t("Système de fichiers"), typeName() });
        if (!volName.isEmpty()) l.add(new String[] { Lang.t("Nom du volume"), volName });
        l.add(new String[] { Lang.t("Taille de bloc"), bs + Lang.t(" octets") });
        l.add(new String[] { Lang.t("Taille"), Bin.size(dblocks * bs) });
        l.add(new String[] { Lang.t("Espace libre"), Bin.size(fdblocks * bs) });
        l.add(new String[] { "Inodes", String.valueOf(icount) });
        return l;
    }

    @Override public long usedBytes() { return Math.max(0, (dblocks - fdblocks) * bs); }

    @Override public String label() { return volName.isEmpty() ? null : volName; }
}
