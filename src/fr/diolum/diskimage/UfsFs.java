package fr.diolum.diskimage;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * The BSD UFS (Unix File System, or FFS): UFS1 (old FreeBSD, NetBSD, OpenBSD) and UFS2 (FreeBSD), in both
 * byte orders. Like ext2 and the SCO file systems: inodes, 12 direct addresses and three levels of
 * indirection, with addresses counted in fragments.
 */
final class UfsFs extends FileSystem {
    private final DiskImage img;
    private final long base;
    private final boolean ufs2, be;
    private final int bsize, fsize, frag, ipg, inopb, fragShift, cgOffset, cgMask, inodeSize, nindir;
    private final long fpg, iblkno, ncg, totalFrags, freeFrags, time;
    private final String volName;

    static FileSystem probe(DiskImage img, long start, long bytes) {
        for (long sb : new long[] { 65536, 8192, 0, 262144 }) {
            try {
                if (sb + 1376 > bytes) continue;
                byte[] s = img.read(start + sb, 1536);
                long le = Bin.u32(s, 1372), bem = Bin.be32(s, 1372);
                if (le == 0x011954 || le == 0x19540119) return new UfsFs(img, start, s, le == 0x19540119, false);
                if (bem == 0x011954 || bem == 0x19540119) return new UfsFs(img, start, s, bem == 0x19540119, true);
            } catch (IOException | RuntimeException e) {
                // no UFS here
            }
        }
        return null;
    }

    private long u32(byte[] b, int o) { return be ? Bin.be32(b, o) : Bin.u32(b, o); }

    private int i32(byte[] b, int o) { return (int) u32(b, o); }

    private long u64(byte[] b, int o) { return be ? Bin.be64(b, o) : Bin.u64(b, o); }

    private int u16(byte[] b, int o) { return be ? Bin.u16be(b, o) : Bin.u16(b, o); }

    private UfsFs(DiskImage img, long base, byte[] s, boolean ufs2, boolean be) throws IOException {
        this.img = img;
        this.base = base;
        this.ufs2 = ufs2;
        this.be = be;
        iblkno = i32(s, 16);
        cgOffset = i32(s, 24);
        cgMask = i32(s, 28);
        ncg = u32(s, 44);
        bsize = i32(s, 48);
        fsize = i32(s, 52);
        frag = i32(s, 56);
        fragShift = i32(s, 96);
        nindir = i32(s, 116);
        inopb = i32(s, 120);
        ipg = i32(s, 184);
        fpg = i32(s, 188);
        if (bsize < 4096 || bsize > 65536 || fsize < 512 || ipg <= 0 || fpg <= 0 || inopb <= 0) throw new IOException(Lang.t("UFS invalide"));
        inodeSize = ufs2 ? 256 : 128;
        if (ufs2) {
            totalFrags = u64(s, 1080);
            freeFrags = u64(s, 1208) * frag + u64(s, 1216);
            time = u64(s, 1064);
        } else {
            totalFrags = u32(s, 36);
            freeFrags = (long) i32(s, 196) * frag + i32(s, 204);
            time = u32(s, 32);
        }
        volName = Schemes.cstr(s, 680, 32);
    }

    // ---------------------------------------------------------------- inodes

    private static final class Ino {
        long num, size, mtime, uid, gid;
        int mode, nlink;
        long[] db = new long[12], ib = new long[3];
        byte[] raw;
        boolean fastLink;
    }

    private Ino inode(long n) throws IOException {
        long cg = n / ipg;
        long cgStart = fpg * cg + (ufs2 ? 0 : (long) cgOffset * (cg & ~cgMask));
        long fsba = cgStart + iblkno + (((n % ipg) / inopb) << fragShift);
        long pos = base + fsba * fsize + (n % inopb) * inodeSize;
        byte[] r = img.read(pos, inodeSize);
        Ino i = new Ino();
        i.num = n;
        i.raw = r;
        i.mode = u16(r, 0);
        i.nlink = (short) u16(r, 2);
        if (ufs2) {
            i.uid = u32(r, 4);
            i.gid = u32(r, 8);
            i.size = u64(r, 16);
            i.mtime = u64(r, 40);
            for (int k = 0; k < 12; k++) i.db[k] = u64(r, 112 + 8 * k);
            for (int k = 0; k < 3; k++) i.ib[k] = u64(r, 208 + 8 * k);
            i.fastLink = (i.mode & 0xF000) == 0xA000 && i.size < 120 && u64(r, 24) == 0;
        } else {
            i.size = u64(r, 8);
            i.mtime = u32(r, 24);
            for (int k = 0; k < 12; k++) i.db[k] = u32(r, 40 + 4 * k);
            for (int k = 0; k < 3; k++) i.ib[k] = u32(r, 88 + 4 * k);
            i.uid = u32(r, 112);
            i.gid = u32(r, 116);
            i.fastLink = (i.mode & 0xF000) == 0xA000 && i.size < 60 && u32(r, 104) == 0;
        }
        return i;
    }

    /** Address (in fragments) of logical block b of the file, 0 for a hole. */
    private long blockAddr(Ino i, long b) throws IOException {
        if (b < 12) return i.db[(int) b];
        b -= 12;
        long span = 1;
        for (int lvl = 0; lvl < 3; lvl++) {
            span *= nindir;
            if (b < span) return walk(i.ib[lvl], b, lvl, span / nindir);
            b -= span;
        }
        return 0;
    }

    private long walk(long addr, long b, int lvl, long span) throws IOException {
        while (true) {
            if (addr == 0) return 0;
            int idx = (int) (b / span);
            int ptr = ufs2 ? 8 : 4;
            byte[] e = img.read(base + addr * fsize + (long) idx * ptr, ptr);
            addr = ufs2 ? u64(e, 0) : u32(e, 0);
            if (lvl == 0) return addr;
            b %= span;
            span /= nindir;
            lvl--;
        }
    }

    private void read(Ino i, long pos, byte[] out, int off, int len) throws IOException {
        while (len > 0) {
            long b = pos / bsize;
            int o = (int) (pos % bsize), n = Math.min(len, bsize - o);
            long a = blockAddr(i, b);
            if (a == 0) java.util.Arrays.fill(out, off, off + n, (byte) 0);
            else img.read(base + a * fsize + o, out, off, n);
            pos += n;
            off += n;
            len -= n;
        }
    }

    private Entry entry(Entry dir, String name, Ino i) throws IOException {
        int kind = i.mode & 0xF000;
        char t = kind == 0x4000 ? 'd' : kind == 0xA000 ? 'l' : kind == 0x2000 ? 'c' : kind == 0x6000 ? 'b' : kind == 0x1000 ? 'p'
                : kind == 0xC000 ? 's' : '-';
        String link = null;
        if (t == 'l') {
            byte[] b;
            if (i.fastLink) {
                b = java.util.Arrays.copyOfRange(i.raw, ufs2 ? 112 : 40, (ufs2 ? 112 : 40) + (int) i.size);
            } else {
                b = new byte[(int) Math.min(i.size, 4096)];
                read(i, 0, b, 0, b.length);
            }
            link = new String(b, StandardCharsets.UTF_8);
        }
        int rdev = t == 'c' || t == 'b' ? (int) i.db[0] : -1;
        String path = dir == null ? "/" : dir.childPath(name);
        return new Entry(this, name, path, t, t == '-' ? i.size : t == 'l' ? i.size : 0, i.mtime, i.mode & 07777, i.uid, i.gid,
                i.nlink, i.num, link, rdev, i);
    }

    // ---------------------------------------------------------------- FileSystem

    @Override boolean parallel() { return true; }

    @Override public String typeName() { return ufs2 ? "UFS2" : "UFS1"; }

    @Override public Entry root() throws IOException { return entry(null, "", inode(2)); }

    @Override public List<Entry> list(Entry dir) throws IOException {
        Ino d = (Ino) dir.handle;
        byte[] data = new byte[(int) Math.min(d.size, 64 << 20)];
        read(d, 0, data, 0, data.length);
        List<Entry> out = new ArrayList<Entry>();
        int p = 0;
        while (p + 8 <= data.length) {
            long ino = u32(data, p);
            int rec = u16(data, p + 4), nl = Bin.u8(data, p + 7);
            if (rec < 8 || p + rec > data.length) {
                p = (p / 512 + 1) * 512;
                continue;
            }
            if (ino != 0 && nl > 0 && 8 + nl <= rec) {
                String name = new String(data, p + 8, nl, StandardCharsets.UTF_8);
                if (!name.equals(".") && !name.equals("..")) out.add(entry(dir, name, inode(ino)));
            }
            p += rec;
        }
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
        l.add(new String[] { Lang.t("Système de fichiers"), typeName() + (be ? Lang.t(" (gros-boutiste)") : "") });
        if (!volName.isEmpty()) l.add(new String[] { Lang.t("Nom du volume"), volName });
        l.add(new String[] { Lang.t("Taille de bloc, de fragment"), bsize + ", " + fsize + Lang.t(" octets") });
        l.add(new String[] { Lang.t("Taille"), Bin.size(totalFrags * fsize) });
        l.add(new String[] { Lang.t("Espace libre"), Bin.size(freeFrags * fsize) });
        l.add(new String[] { Lang.t("Groupes de cylindres"), String.valueOf(ncg) });
        if (time > 0) l.add(new String[] { Lang.t("Dernière écriture"), Bin.date(time) });
        return l;
    }

    @Override public long usedBytes() { return (totalFrags - freeFrags) * fsize; }

    @Override public String label() { return volName.isEmpty() ? null : volName; }
}
