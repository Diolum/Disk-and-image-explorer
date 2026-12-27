package fr.diolum.diskimage;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The Minix file system, versions 1, 2 and 3: the first one Linux used, still found on old floppies, small embedded
 * systems and Minix itself. Inodes with seven direct zones, then one to three levels of indirection.
 */
final class MinixFs extends FileSystem {
    private final DiskImage img;
    private final long base;
    private final int version, block, zoneBytes, nameLen, imapBlocks, zmapBlocks;
    private final long inodes, zones, firstData, inodeTable;
    private final boolean be, clean;

    static FileSystem probe(DiskImage img, long start, long bytes) {
        try {
            if (bytes < 8192) return null;
            byte[] s = img.read(start + 1024, 64);
            for (int k = 0; k < 2; k++) {
                boolean be = k == 1;
                int m = u16(s, 16, be), version = m == 0x137F || m == 0x138F ? 1 : m == 0x2468 || m == 0x2478 ? 2 : u16(s, 24, be) == 0x4D5A ? 3 : 0;
                if (version == 0) continue;
                MinixFs fs = new MinixFs(img, start, s, version, m == 0x137F || m == 0x2468 ? 14 : version == 3 ? 60 : 30, be);
                if (fs.valid(bytes)) return fs;
            }
        } catch (IOException | RuntimeException e) {
            // no Minix here
        }
        return null;
    }

    private static int u16(byte[] b, int o, boolean be) { return be ? Bin.u16be(b, o) : Bin.u16(b, o); }

    private static long u32(byte[] b, int o, boolean be) { return be ? Bin.be32(b, o) : Bin.u32(b, o); }

    private MinixFs(DiskImage img, long base, byte[] s, int version, int nameLen, boolean be) {
        this.img = img;
        this.base = base;
        this.version = version;
        this.nameLen = nameLen;
        this.be = be;
        int log;
        if (version == 3) {
            inodes = u32(s, 0, be);
            imapBlocks = u16(s, 6, be);
            zmapBlocks = u16(s, 8, be);
            firstData = u16(s, 10, be);
            log = u16(s, 12, be);
            zones = u32(s, 20, be);
            block = u16(s, 28, be);
            clean = true;
        } else {
            inodes = u16(s, 0, be);
            imapBlocks = u16(s, 4, be);
            zmapBlocks = u16(s, 6, be);
            firstData = u16(s, 8, be);
            log = u16(s, 10, be);
            zones = version == 1 ? u16(s, 2, be) : u32(s, 20, be);
            block = 1024;
            int state = u16(s, 18, be);
            clean = (state & 1) != 0 && (state & 2) == 0;
        }
        zoneBytes = log > 8 ? 0 : block << log;
        inodeTable = (2L + imapBlocks + zmapBlocks) * block;
    }

    private boolean valid(long bytes) throws IOException {
        if (block < 1024 || block > 65536 || (block & (block - 1)) != 0 || zoneBytes <= 0 || zoneBytes > (1 << 20)) return false;
        if (inodes < 1 || zones < 8 || imapBlocks < 1 || zmapBlocks < 1 || firstData < 4 || firstData >= zones) return false;
        if ((long) imapBlocks * block * 8 < inodes || zones * zoneBytes > bytes + zoneBytes) return false;
        return (inode(1).mode & 0xF000) == 0x4000;
    }

    private static final class Ino {
        long num, size, mtime;
        int mode, nlink, uid, gid;
        long[] zone;
    }

    private Ino inode(long n) throws IOException {
        if (n < 1 || n > inodes) throw new IOException(Lang.t("numéro d'inode invalide : ") + n);
        int len = version == 1 ? 32 : 64;
        byte[] r = img.read(base + inodeTable + (n - 1) * len, len);
        Ino i = new Ino();
        i.num = n;
        i.mode = u16(r, 0, be);
        if (version == 1) {
            i.uid = u16(r, 2, be);
            i.size = u32(r, 4, be);
            i.mtime = u32(r, 8, be);
            i.gid = Bin.u8(r, 12);
            i.nlink = Bin.u8(r, 13);
            i.zone = new long[9];
            for (int k = 0; k < 9; k++) i.zone[k] = u16(r, 14 + 2 * k, be);
        } else {
            i.nlink = u16(r, 2, be);
            i.uid = u16(r, 4, be);
            i.gid = u16(r, 6, be);
            i.size = u32(r, 8, be);
            i.mtime = u32(r, 16, be);
            i.zone = new long[10];
            for (int k = 0; k < 10; k++) i.zone[k] = u32(r, 24 + 4 * k, be);
        }
        return i;
    }

    /** Zone that holds the n-th zone of the file, 0 for a hole. */
    private long zone(Ino i, long n) throws IOException {
        if (n < 7) return i.zone[(int) n];
        n -= 7;
        int width = version == 1 ? 2 : 4, per = block / width;
        long span = per;
        for (int level = 1; 6 + level < i.zone.length; level++) {
            if (n < span) {
                long z = i.zone[6 + level];
                for (long s = span / per; z != 0; s /= per) {
                    byte[] e = img.read(base + z * zoneBytes + n / s % per * width, width);
                    z = width == 2 ? u16(e, 0, be) : u32(e, 0, be);
                    if (s == 1) return z;
                }
                return 0;
            }
            n -= span;
            span *= per;
        }
        throw new IOException(Lang.t("adresse de bloc hors limites"));
    }

    private void read(Ino i, long pos, byte[] out, int off, int len) throws IOException {
        while (len > 0) {
            long first = pos / zoneBytes, z = zone(i, first);
            int o = (int) (pos % zoneBytes), n = Math.min(len, zoneBytes - o);
            // Zones that follow one another are read together.
            for (long k = 1; z != 0 && n < len && zone(i, first + k) == z + k; k++) n = Math.min(len, n + zoneBytes);
            if (z == 0) Arrays.fill(out, off, off + n, (byte) 0);
            else if (z >= zones) throw new IOException(Lang.t("adresse de bloc hors limites"));
            else img.read(base + z * zoneBytes + o, out, off, n);
            pos += n;
            off += n;
            len -= n;
        }
    }

    private Entry entry(String path, String name, Ino i) throws IOException {
        char t = itemType(i.mode);
        String link = null;
        if (t == 'l') {
            byte[] b = new byte[(int) Math.min(i.size, 4096)];
            read(i, 0, b, 0, b.length);
            link = new String(b, StandardCharsets.UTF_8);
        }
        return new Entry(this, name, path, t, t == '-' || t == 'l' ? i.size : 0, i.mtime, i.mode & 07777, i.uid, i.gid, i.nlink, i.num, link,
                t == 'c' || t == 'b' ? (int) i.zone[0] : -1, i);
    }

    // ---------------------------------------------------------------- FileSystem

    @Override boolean parallel() { return true; }

    @Override public String typeName() { return "Minix v" + version; }

    @Override public Entry root() throws IOException { return entry("/", "", inode(1)); }

    @Override public List<Entry> list(Entry dir) throws IOException {
        Ino d = (Ino) dir.handle;
        byte[] b = new byte[(int) Math.min(d.size, 64 << 20)];
        read(d, 0, b, 0, b.length);
        List<Entry> out = new ArrayList<Entry>();
        int head = version == 3 ? 4 : 2, step = head + nameLen;
        for (int p = 0; p + step <= b.length; p += step) {
            long n = version == 3 ? u32(b, p, be) : u16(b, p, be);
            int len = 0;
            while (len < nameLen && b[p + head + len] != 0) len++;
            String name = new String(b, p + head, len, StandardCharsets.UTF_8);
            if (n == 0 || len == 0 || name.equals(".") || name.equals("..")) continue;
            try {
                out.add(entry(dir.childPath(name), name, inode(n)));
            } catch (IOException e) {
                out.add(new Entry(this, name, dir.childPath(name), '?', 0, 0, -1, 0, 0, 0, n, null, -1, null));
            }
        }
        return out;
    }

    @Override public void copy(Entry file, OutputStream out, long max) throws IOException {
        if (!file.isFile()) throw new IOException(Lang.t("ce n'est pas un fichier : ") + file.path);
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

    @Override public DiskImage freeImage() { return img; }

    @Override public List<long[]> freeExtents() throws IOException {
        List<long[]> out = new ArrayList<long[]>();
        byte[] map = img.read(base + (2L + imapBlocks) * block, zmapBlocks * block);
        for (long z = firstData; z < zones; z++) {
            int bit = (int) (z - firstData + 1);
            if (bit >> 3 >= map.length) break;
            // In a big-endian volume the bitmap is made of 16-bit words of that order.
            if ((map[be ? bit >> 3 ^ 1 : bit >> 3] & 1 << (bit & 7)) == 0) addRun(out, base + z * zoneBytes, zoneBytes);
        }
        return out;
    }

    @Override public long usedBytes() {
        long free = 0;
        try {
            for (long[] r : freeExtents()) free += r[1];
        } catch (IOException e) {
            return 0;
        }
        return zones * zoneBytes - free;
    }

    @Override public String state() { return version == 3 ? "" : clean ? Lang.t("propre") : Lang.t("non démonté proprement"); }

    @Override public List<String[]> info() {
        List<String[]> l = new ArrayList<String[]>();
        l.add(new String[] { Lang.t("Système de fichiers"), typeName() + (be ? Lang.t(" (gros-boutiste)") : "") });
        l.add(new String[] { Lang.t("Taille"), Bin.size(zones * zoneBytes) });
        l.add(new String[] { Lang.t("Taille de bloc"), zoneBytes + Lang.t(" octets") });
        l.add(new String[] { Lang.t("Longueur des noms"), Lang.t("jusqu'à ") + nameLen + Lang.t(" caractères") });
        l.add(new String[] { "Inodes", String.valueOf(inodes) });
        return l;
    }
}
