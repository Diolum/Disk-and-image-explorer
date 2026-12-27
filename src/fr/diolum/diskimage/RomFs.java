package fr.diolum.diskimage;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Small read-only Linux file systems: cramfs (zlib-compressed) and romfs. */
final class RomFs extends FileSystem {
    private final DiskImage img;
    private final long base;
    private final boolean cram, be;
    private final String name;
    private final long size;

    static FileSystem probe(DiskImage img, long start, long bytes) {
        try {
            byte[] s = img.read(start, 1024);
            if (Bin.latin1(s, 0, 8).equals("-rom1fs-")) return new RomFs(img, start, false, false, Bin.be32(s, 8), Schemes.cstr(s, 16, 64));
            for (int at : new int[] { 0, 512 }) {
                long le = Bin.u32(s, at), bm = Bin.be32(s, at);
                if ((le == 0x28CD3D45L || bm == 0x28CD3D45L) && Bin.latin1(s, at + 16, 16).equals("Compressed ROMFS"))
                    return new RomFs(img, start + at, true, bm == 0x28CD3D45L, le == 0x28CD3D45L ? Bin.u32(s, at + 4) : Bin.be32(s, at + 4),
                            Schemes.cstr(s, at + 48, 16));
            }
        } catch (IOException | RuntimeException e) {
            return null;
        }
        return null;
    }

    private RomFs(DiskImage img, long base, boolean cram, boolean be, long size, String name) {
        this.img = img;
        this.base = base;
        this.cram = cram;
        this.be = be;
        this.size = size;
        this.name = name;
    }

    private long u32(byte[] b, int o) { return be ? Bin.be32(b, o) : Bin.u32(b, o); }

    @Override public String typeName() { return cram ? "cramfs" : "romfs"; }

    /** cramfs inode: {mode, uid, size, gid, data offset}. */
    private Entry cramEntry(Entry dir, long at) throws IOException {
        byte[] h = img.read(base + at, 12 + 256);
        int mode = be ? Bin.u16be(h, 0) : Bin.u16(h, 0), uid = be ? Bin.u16be(h, 2) : Bin.u16(h, 2);
        long w = u32(h, 4), w2 = u32(h, 8);
        long sz, gid, nl, off;
        if (be) {
            sz = w >>> 8;
            gid = w & 0xFF;
            nl = (w2 >>> 26) & 0x3F;
            off = w2 & 0x3FFFFFF;
        } else {
            sz = w & 0xFFFFFF;
            gid = w >>> 24;
            nl = w2 & 0x3F;
            off = w2 >>> 6;
        }
        String n = dir == null ? "" : Schemes.utf8z(h, 12, (int) nl * 4);
        long[] hd = { mode, sz, off * 4, at + 12 + nl * 4 };
        char t = type(mode);
        String link = null;
        if (t == 'l') {
            java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
            cramData(hd, b, 4096);
            link = new String(b.toByteArray(), StandardCharsets.UTF_8);
        }
        return new Entry(this, n, dir == null ? "/" : dir.childPath(n), t, t == '-' || t == 'l' ? sz : 0, 0, mode & 07777, uid, gid, 1, at,
                link, t == 'c' || t == 'b' ? (int) sz : -1, hd);
    }

    private static char type(int mode) {
        int k = mode & 0xF000;
        return k == 0x4000 ? 'd' : k == 0xA000 ? 'l' : k == 0x2000 ? 'c' : k == 0x6000 ? 'b' : k == 0x1000 ? 'p' : k == 0xC000 ? 's' : '-';
    }

    private void cramData(long[] hd, OutputStream out, long max) throws IOException {
        long sz = Math.min(hd[1], max);
        if (sz <= 0) return;
        int nblocks = (int) ((hd[1] + 4095) / 4096);
        byte[] ptr = img.read(base + hd[2], 4 * nblocks);
        long start = hd[2] + 4L * nblocks, left = sz;
        for (int k = 0; k < nblocks && left > 0; k++) {
            long end = u32(ptr, 4 * k);
            int len = (int) (end - start);
            if (before(out, Math.min(left, 4096))) {
                left -= Math.min(left, 4096);
                start = end;
                continue;
            }
            byte[] d = len == 0 ? new byte[4096] : Codecs.inflate(img.read(base + start, len), 0, len, 4096, false);
            int n = (int) Math.min(left, 4096);
            out.write(d.length >= n ? d : java.util.Arrays.copyOf(d, n), 0, n);
            left -= n;
            start = end;
        }
    }

    @Override public Entry root() throws IOException {
        if (cram) return cramEntry(null, 64);
        byte[] s = img.read(base, 128);
        int nameLen = Schemes.cstr(s, 16, 96).length();
        long first = (16 + nameLen + 16) & ~15L;
        return new Entry(this, "", "/", 'd', 0, 0, 0755, 0, 0, 1, first, null, -1, new long[] { 1, first, first });
    }

    @Override public List<Entry> list(Entry dir) throws IOException {
        List<Entry> out = new ArrayList<Entry>();
        long[] hd = (long[]) dir.handle;
        if (cram) {
            long at = hd[2], end = hd[2] + hd[1];
            while (at < end) {
                Entry e = cramEntry(dir, at);
                out.add(e);
                at = ((long[]) e.handle)[3];
            }
            return out;
        }
        long at = hd[1];
        for (int guard = 0; guard < 1000000 && at != 0; guard++) {
            byte[] h = img.read(base + at, 16 + 256);
            long next = Bin.be32(h, 0);
            int type = (int) (next & 7);
            long spec = Bin.be32(h, 4), sz = Bin.be32(h, 8);
            String n = Schemes.utf8z(h, 16, 256);
            int nameLen = (n.getBytes(StandardCharsets.UTF_8).length + 16) & ~15;
            long data = at + 16 + nameLen;
            if (type == 0) { // hard link: read the target item
                byte[] t = img.read(base + spec, 16 + 256);
                type = (int) (Bin.be32(t, 0) & 7);
                sz = Bin.be32(t, 8);
                String tn = Schemes.utf8z(t, 16, 256);
                data = spec + 16 + ((tn.getBytes(StandardCharsets.UTF_8).length + 16) & ~15);
                spec = Bin.be32(t, 4);
            }
            if (!n.equals(".") && !n.equals("..")) {
                char t = type == 1 ? 'd' : type == 3 ? 'l' : type == 4 ? 'b' : type == 5 ? 'c' : type == 6 ? 's' : type == 7 ? 'p' : '-';
                String link = t == 'l' ? new String(img.read(base + data, (int) Math.min(sz, 4096)), StandardCharsets.UTF_8) : null;
                out.add(new Entry(this, n, dir.childPath(n), t, t == '-' || t == 'l' ? sz : 0, 0, (next & 8) != 0 || t == 'd' ? 0755 : 0644, 0,
                        0, 1, at, link, t == 'c' || t == 'b' ? (int) spec : -1, new long[] { type, spec, data, sz }));
            }
            at = next & ~15L;
        }
        return out;
    }

    @Override public void copy(Entry file, OutputStream out, long max) throws IOException {
        long[] hd = (long[]) file.handle;
        if (cram) {
            cramData(hd, out, max);
            return;
        }
        long left = Math.min(hd[3], max), pos = hd[2];
        while (left > 0) {
            int k = (int) Math.min(left, 1 << 20);
            if (!before(out, k)) out.write(img.read(base + pos, k));
            pos += k;
            left -= k;
        }
    }

    @Override public List<String[]> info() {
        List<String[]> l = new ArrayList<String[]>();
        l.add(new String[] { Lang.t("Système de fichiers"), typeName() });
        if (!name.isEmpty()) l.add(new String[] { Lang.t("Nom du volume"), name });
        l.add(new String[] { Lang.t("Taille"), Bin.size(size) });
        return l;
    }

    @Override public long usedBytes() { return size; }

    @Override public String label() { return name.isEmpty() ? null : name; }
}
