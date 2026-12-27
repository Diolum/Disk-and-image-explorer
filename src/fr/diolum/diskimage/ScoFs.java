package fr.diolum.diskimage;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * SCO OpenServer file systems: HTFS, EAFS and the old System V format (AFS, S51K).
 *
 * They all share the same layout: a superblock at byte 512, an inode table from block 2 on, the root at
 * inode 2, thirteen block addresses per inode (ten direct, then single, double and triple indirection). HTFS
 * doubles the inode size and uses variable-length directory entries.
 */
public final class ScoFs extends FileSystem {
    public static final int MAGIC_S5 = 0xFD187E20, MAGIC_EAFS = 0xFD187E21, MAGIC_HTFS = 0xA060492A;
    private static final int FS_OKAY = 0x7C269D38, FS_ACTIVE = 0x5E72D81A;
    private static final int NDIRECT = 10;
    private static final int ROOT_INODE = 2;
    /** Inode number that marks, on EAFS, a piece of a long name. */
    private static final int CONT_INODE = 0xFFFF;

    private final DiskImage img;
    private final long base;
    public final int magic, bsize, inodeSize, state;
    /** true for HTFS (128-byte inodes, 32-bit inode numbers). */
    public final boolean ht;
    public final long isize, fsize, freeBlocks, freeInodes, time;
    private final int nindir;
    private long[] groupBlock, groupInode, groupCount;
    private final long maxInode;

    private final LinkedHashMap<Long, List<Raw>> dirCache = new LinkedHashMap<Long, List<Raw>>(64, 0.75f, true) {
        private static final long serialVersionUID = 1L;

        @Override protected boolean removeEldestEntry(Map.Entry<Long, List<Raw>> e) { return size() > 256; }
    };

    /** A raw directory entry: a name and an inode number. */
    private static final class Raw {
        final String name;
        final long ino;

        Raw(String name, long ino) {
            this.name = name;
            this.ino = ino;
        }
    }

    /** An inode as written on the disk. */
    static final class Inode {
        long num, uid, gid, size, atime, mtime, ctime;
        int mode, nlink;
        final long[] addr = new long[13];
        byte[] raw;

        int kind() { return mode & 0xF000; }
    }

    private interface Run {
        void run(long start, long count) throws IOException;
    }

    /** Groups a file's consecutive blocks to read them in one go. */
    private final class Runs {
        private final Run handler;
        long remaining;
        private long start, count;

        Runs(Run handler, long blocks) {
            this.handler = handler;
            remaining = blocks;
        }

        void add(long block) throws IOException {
            if (remaining <= 0) return;
            if (block >= fsize) throw new IOException(Lang.t("adresse de bloc hors limites (") + block + ")");
            remaining--;
            if (count > 0 && (start == 0 ? block == 0 : block == start + count)) {
                count++;
            } else {
                flush();
                start = block;
                count = 1;
            }
        }

        void holes(long n) throws IOException {
            n = Math.min(n, remaining);
            if (n <= 0) return;
            remaining -= n;
            if (count > 0 && start == 0) {
                count += n;
            } else {
                flush();
                start = 0;
                count = n;
            }
        }

        void flush() throws IOException {
            if (count > 0) handler.run(start, count);
            count = 0;
        }
    }

    private ScoFs(DiskImage img, long base, byte[] sb) {
        this.img = img;
        this.base = base;
        magic = Bin.i32(sb, 0x1F8);
        int type = Bin.i32(sb, 0x1FC);
        bsize = type == 1 ? 512 : type == 3 ? 2048 : 1024;
        ht = magic == MAGIC_HTFS;
        inodeSize = ht ? 128 : 64;
        nindir = bsize / 4;
        isize = ht ? Bin.u32(sb, 0) : Bin.u16(sb, 0);
        fsize = Bin.u32(sb, 4);
        time = Bin.u32(sb, 0x1A4);
        freeBlocks = Bin.u32(sb, 0x1B0);
        freeInodes = ht ? Bin.u32(sb, 0x1D8) : Bin.u16(sb, 0x1B4);
        state = Bin.i32(sb, 0x1F4);
        long max = (isize - 2) * bsize / inodeSize;
        if (ht) max = Math.max(max, readGroups(sb));
        maxInode = max;
    }

    /**
     * HTFS stores its inodes in groups. The superblock gives the number of groups and the block that describes
     * them (32 bytes per group: free inodes, first block, number of blocks, first inode number).
     */
    private long readGroups(byte[] sb) {
        long n = Bin.u32(sb, 0xD4), summary = Bin.u32(sb, 0xF4);
        if (n < 1 || n > 32 || summary < 2 || summary >= fsize) return 0;
        try {
            byte[] b = img.read(base + summary * bsize, bsize);
            long[] blk = new long[(int) n], ino = new long[(int) n], cnt = new long[(int) n];
            long last = 0;
            for (int g = 0; g < n; g++) {
                blk[g] = Bin.u32(b, 32 * g + 4);
                cnt[g] = Bin.u32(b, 32 * g + 8) * bsize / inodeSize;
                ino[g] = Bin.u32(b, 32 * g + 12);
                if (blk[g] < 2 || blk[g] >= fsize || ino[g] <= last) return 0;
                last = ino[g] + cnt[g] - 1;
            }
            if (blk[0] != 2 || ino[0] != 1) return 0;
            groupBlock = blk;
            groupInode = ino;
            groupCount = cnt;
            return last;
        } catch (IOException e) {
            return 0;
        }
    }

    /** Looks for a valid superblock at address base. Returns null if there is none. */
    public static ScoFs probe(DiskImage img, long base, long maxBytes) {
        try {
            if (base < 0 || base + 1024 > img.size()) return null;
            byte[] sb = img.read(base + 512, 512);
            int magic = Bin.i32(sb, 0x1F8), type = Bin.i32(sb, 0x1FC);
            if (magic != MAGIC_S5 && magic != MAGIC_EAFS && magic != MAGIC_HTFS) return null;
            if (type < 1 || type > 3) return null;
            ScoFs fs = new ScoFs(img, base, sb);
            if (fs.isize < 3 || fs.fsize <= fs.isize) return null;
            if (maxBytes > 0 && fs.fsize * fs.bsize > maxBytes + 2048) return null;
            return fs;
        } catch (IOException e) {
            return null;
        }
    }

    @Override boolean parallel() { return true; }

    @Override public String typeName() { return magic == MAGIC_HTFS ? "HTFS" : magic == MAGIC_EAFS ? "EAFS" : "System V"; }

    /** true if the file system was unmounted cleanly. */
    public boolean clean() { return state == FS_OKAY - (int) time; }

    @Override public String state() { return clean() ? Lang.t("propre") : Lang.t("non démonté proprement"); }

    @Override public long usedBytes() { return Math.max(0, fsize - isize - freeBlocks) * bsize; }

    @Override public List<String[]> info() {
        List<String[]> l = new ArrayList<String[]>();
        l.add(new String[] { Lang.t("Système de fichiers"), typeName() });
        l.add(new String[] { Lang.t("Taille"), Bin.size(fsize * bsize) + " (" + fsize + Lang.t(" blocs de ") + bsize + Lang.t(" octets)") });
        l.add(new String[] { Lang.t("Espace occupé"), Bin.size(usedBytes()) });
        l.add(new String[] { Lang.t("Espace libre"), Bin.size(freeBlocks * bsize) });
        l.add(new String[] { Lang.t("Inodes libres"), String.valueOf(freeInodes) });
        l.add(new String[] { Lang.t("Dernière écriture"), Bin.date(time) });
        l.add(new String[] { Lang.t("État"), clean() ? Lang.t("propre") : state == FS_ACTIVE
                ? Lang.t("non démonté proprement (lecture possible)") : Lang.t("inconnu") });
        return l;
    }

    // ---------------------------------------------------------------- inodes

    private long inodePos(long n) throws IOException {
        if (n < 1 || n > maxInode) throw new IOException(Lang.t("numéro d'inode invalide (") + n + ")");
        if (groupInode != null) {
            for (int g = groupInode.length - 1; g >= 0; g--) {
                if (n >= groupInode[g]) {
                    if (n - groupInode[g] >= groupCount[g]) break;
                    return base + groupBlock[g] * bsize + (n - groupInode[g]) * inodeSize;
                }
            }
            throw new IOException(Lang.t("numéro d'inode invalide (") + n + ")");
        }
        return base + 2L * bsize + (n - 1) * inodeSize;
    }

    Inode inode(long n) throws IOException {
        byte[] d = img.read(inodePos(n), inodeSize);
        Inode i = new Inode();
        i.num = n;
        i.raw = d;
        i.mode = Bin.u16(d, 0);
        i.nlink = (short) Bin.u16(d, 2);
        if (ht) {
            i.uid = Bin.u32(d, 4);
            i.gid = Bin.u32(d, 8);
            i.size = Bin.u64(d, 12);
            for (int k = 0; k < 13; k++) i.addr[k] = Bin.u32(d, 20 + 4 * k);
            i.atime = Bin.u32(d, 76);
            i.mtime = Bin.u32(d, 80);
            i.ctime = Bin.u32(d, 84);
        } else {
            i.uid = Bin.u16(d, 4);
            i.gid = Bin.u16(d, 6);
            i.size = Bin.u32(d, 8);
            for (int k = 0; k < 13; k++) {
                int o = 12 + 3 * k;
                i.addr[k] = Bin.u8(d, o) | Bin.u8(d, o + 1) << 8 | Bin.u8(d, o + 2) << 16;
            }
            i.atime = Bin.u32(d, 52);
            i.mtime = Bin.u32(d, 56);
            i.ctime = Bin.u32(d, 60);
        }
        if (i.size < 0) throw new IOException(Lang.t("taille invalide dans l'inode ") + n);
        return i;
    }

    // ---------------------------------------------------------------- file contents

    private void walk(long block, int level, Runs r) throws IOException {
        if (r.remaining <= 0) return;
        long span = 1;
        for (int i = 0; i < level; i++) span *= nindir;
        if (block == 0) {
            r.holes(span);
            return;
        }
        if (block >= fsize) throw new IOException(Lang.t("bloc d'index hors limites (") + block + ")");
        byte[] b = img.read(base + block * bsize, bsize);
        for (int i = 0; i < nindir && r.remaining > 0; i++) {
            long p = Bin.u32(b, 4 * i);
            if (level == 1) r.add(p);
            else walk(p, level - 1, r);
        }
    }

    private void runs(Inode ino, long blocks, Run handler) throws IOException {
        Runs r = new Runs(handler, blocks);
        for (int i = 0; i < NDIRECT; i++) r.add(ino.addr[i]);
        walk(ino.addr[10], 1, r);
        walk(ino.addr[11], 2, r);
        walk(ino.addr[12], 3, r);
        r.flush();
    }

    private void copyInode(Inode ino, final OutputStream out, long max) throws IOException {
        final long total = Math.min(ino.size, max);
        if (total <= 0) return;
        final long[] left = { total };
        final byte[] buf = new byte[1 << 18];
        runs(ino, (total + bsize - 1) / bsize, new Run() {
            @Override public void run(long start, long count) throws IOException {
                long bytes = Math.min(count * bsize, left[0]), done = 0;
                while (done < bytes) {
                    int n = (int) Math.min(buf.length, bytes - done);
                    if (before(out, n)) {
                        done += n;
                        continue;
                    }
                    if (start == 0) Arrays.fill(buf, 0, n, (byte) 0);
                    else img.read(base + start * bsize + done, buf, 0, n);
                    out.write(buf, 0, n);
                    done += n;
                }
                left[0] -= bytes;
            }
        });
    }

    private byte[] content(Inode ino, long max) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream((int) Math.min(Math.min(ino.size, max), 1 << 20));
        copyInode(ino, b, max);
        return b.toByteArray();
    }

    @Override public void copy(Entry file, OutputStream out, long max) throws IOException {
        if (!file.isFile()) throw new IOException(Lang.t("ce n'est pas un fichier : ") + file.path);
        copyInode((Inode) file.handle, out, max);
    }

    /**
     * A symbolic link's target. On HTFS, a target of at most 52 bytes is stored in the inode, in place of the
     * block addresses. Beyond that it takes up a data block.
     */
    private String linkTarget(Inode ino) throws IOException {
        int n = (int) Math.min(ino.size, 4096);
        if (ht) {
            if (n <= 52) return Bin.latin1(ino.raw, 20, n);
        } else if (n <= 39) {
            boolean inline = n > 0;
            for (int i = 0; i < 39 && inline; i++) {
                int c = Bin.u8(ino.raw, 12 + i);
                inline = i < n ? c >= 0x20 : c == 0;
            }
            if (inline) return Bin.latin1(ino.raw, 12, n);
        }
        return Bin.latin1(content(ino, n), 0, n);
    }

    // ---------------------------------------------------------------- directories

    private List<Raw> rawList(Inode dir) throws IOException {
        synchronized (dirCache) {
            List<Raw> c = dirCache.get(dir.num);
            if (c != null) return c;
        }
        if (dir.kind() != 0x4000) throw new IOException(Lang.t("ce n'est pas un dossier (inode ") + dir.num + ")");
        byte[] d = content(dir, 64L << 20);
        List<Raw> l = new ArrayList<Raw>();
        if (ht) {
            // Variable-length entries, stored in 512-byte slices:
            // inode (4), version (2), entry length (2), name length (1), name.
            int p = 0;
            while (p + 9 <= d.length) {
                int limit = Math.min(d.length, (p / 512 + 1) * 512);
                long ino = Bin.u32(d, p);
                int version = Bin.u16(d, p + 4), reclen = Bin.u16(d, p + 6), namlen = Bin.u8(d, p + 8);
                if (reclen < 12 || (reclen & 3) != 0 || p + reclen > limit) {
                    p = limit;
                    continue;
                }
                if (ino != 0 && namlen > 0 && 9 + namlen <= reclen) {
                    String name = Bin.latin1(d, p + 9, namlen);
                    l.add(new Raw(version == 0 ? name : name + ";" + version, ino));
                }
                p += reclen;
            }
        } else {
            // Fixed 16-byte entries: inode (2), name (14).
            int n = d.length / 16;
            int[] ino = new int[n];
            String[] nm = new String[n];
            for (int i = 0; i < n; i++) {
                ino[i] = Bin.u16(d, 16 * i);
                int k = 0;
                while (k < 14 && d[16 * i + 2 + k] != 0) k++;
                nm[i] = Bin.latin1(d, 16 * i + 2, k);
            }
            // On EAFS a name longer than 14 characters takes up several entries in a row. Only one
            // carries the real inode number, the others carry 0xFFFF. Depending on the case the entry with the real number
            // is the first or the last of the group: it is worked out from the length of the pieces, since only the
            // last piece of a name may be shorter than 14 characters.
            boolean eafs = magic == MAGIC_EAFS, headFirst = true;
            if (eafs) {
                boolean first = false, last = false;
                for (int i = 0; i < n; i++) {
                    if (ino[i] != CONT_INODE) continue;
                    if (nm[i].length() < 14) first = true;
                    boolean runStart = i == 0 || ino[i - 1] != CONT_INODE;
                    if (runStart && (i == 0 || ino[i - 1] == 0 || nm[i - 1].length() < 14)) last = true;
                }
                headFirst = first || !last;
            }
            StringBuilder acc = new StringBuilder();
            for (int i = 0; i < n; i++) {
                if (ino[i] == 0) {
                    acc.setLength(0);
                } else if (!eafs) {
                    l.add(new Raw(nm[i], ino[i]));
                } else if (headFirst) {
                    if (ino[i] == CONT_INODE) continue;
                    StringBuilder name = new StringBuilder(nm[i]);
                    int j = i;
                    while (j + 1 < n && ino[j + 1] == CONT_INODE && nm[j].length() == 14) name.append(nm[++j]);
                    l.add(new Raw(name.toString(), ino[i]));
                    i = j;
                } else {
                    acc.append(nm[i]);
                    if (ino[i] == CONT_INODE) continue;
                    l.add(new Raw(acc.toString(), ino[i]));
                    acc.setLength(0);
                }
            }
        }
        synchronized (dirCache) {
            dirCache.put(dir.num, l);
        }
        return l;
    }

    private Entry entry(String path, String name, long num) {
        try {
            Inode i = inode(num);
            char type;
            String link = null;
            int rdev = -1;
            switch (i.kind()) {
                case 0x4000: type = 'd'; break;
                case 0x8000: type = '-'; break;
                case 0xA000: type = 'l'; link = linkTarget(i); break;
                case 0x2000: type = 'c'; rdev = (int) i.addr[0] & 0xFFFF; break;
                case 0x6000: type = 'b'; rdev = (int) i.addr[0] & 0xFFFF; break;
                case 0x1000: type = 'p'; break;
                case 0xC000: type = 's'; break;
                default: type = '?';
            }
            return new Entry(this, name, path, type, i.size, i.mtime, i.mode & 07777, i.uid, i.gid, i.nlink, num,
                    link, rdev, i);
        } catch (IOException e) {
            return new Entry(this, name, path, '?', 0, 0, 0, 0, 0, 0, num, null, -1, null);
        }
    }

    @Override public Entry root() throws IOException {
        Inode i = inode(ROOT_INODE);
        if (i.kind() != 0x4000) throw new IOException(Lang.t("la racine n'est pas un dossier"));
        return entry("/", "", ROOT_INODE);
    }

    @Override public List<Entry> list(Entry dir) throws IOException {
        if (dir.handle == null) throw new IOException(Lang.t("dossier illisible : ") + dir.path);
        List<Raw> raw = rawList((Inode) dir.handle);
        List<Entry> l = new ArrayList<Entry>(raw.size());
        for (Raw r : raw) {
            if (r.name.equals(".") || r.name.equals("..")) continue;
            l.add(entry(dir.childPath(r.name), r.name, r.ino));
        }
        return l;
    }

    @Override public Entry child(Entry dir, String name) throws IOException {
        if (dir.handle == null || !dir.isDir()) return null;
        for (Raw r : rawList((Inode) dir.handle)) if (r.name.equals(name)) return entry(dir.childPath(name), name, r.ino);
        return null;
    }
}
