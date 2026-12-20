package fr.diolum.diskimage;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.Arrays;

/**
 * Enlarges an ext2, ext3 or ext4 file system kept in a file (the copy of a partition) up to the size of the file,
 * without any outside tool. Nothing already on the volume moves: block groups are added in the new space, each with
 * its bitmaps and its inode table, and the group descriptor table grows into the blocks that mke2fs reserved for
 * that (the "resize inode"). The volume must have been unmounted cleanly.
 */
final class ExtGrow {

    private static final int COMPAT_RESIZE_INODE = 0x10, COMPAT_SPARSE_SUPER2 = 0x200;
    private static final int INCOMPAT_RECOVER = 0x4, INCOMPAT_META_BG = 0x10, INCOMPAT_64BIT = 0x80, INCOMPAT_CSUM_SEED = 0x2000;
    private static final int RO_SPARSE = 0x1, RO_HUGE = 0x8, RO_GDT_CSUM = 0x10, RO_BIGALLOC = 0x200, RO_CSUM = 0x400;
    private static final int BG_INODE_UNINIT = 1, BG_BLOCK_UNINIT = 2, BG_INODE_ZEROED = 4;
    private static final int RESIZE_INO = 7;

    private final RandomAccessFile f;
    private final byte[] sb = new byte[1024];
    private final int bs, bpg, ipg, fdb, descSize, inodeSize, compat, incompat, ro;
    private final long oldBlocks, oldGroups;
    private final int oldDescBlocks, oldRsv;
    private final boolean csum, gdtCsum, wide;
    private final int seed;

    /** f: the file being enlarged, or null when only the superblock is checked. */
    private ExtGrow(byte[] superblock, RandomAccessFile f) throws IOException {
        this.f = f;
        System.arraycopy(superblock, 0, sb, 0, 1024);
        if (Bin.u16(sb, 56) != 0xEF53) throw new IOException(Lang.t("pas de système de fichiers ext"));
        bs = 1024 << Bin.u32(sb, 24);
        bpg = (int) Bin.u32(sb, 32);
        ipg = (int) Bin.u32(sb, 40);
        fdb = (int) Bin.u32(sb, 20);
        compat = (int) Bin.u32(sb, 92);
        incompat = (int) Bin.u32(sb, 96);
        ro = (int) Bin.u32(sb, 100);
        wide = (incompat & INCOMPAT_64BIT) != 0;
        descSize = wide ? Math.max(32, Bin.u16(sb, 254)) : 32;
        inodeSize = Bin.u32(sb, 76) == 0 ? 128 : Bin.u16(sb, 88);
        oldBlocks = Bin.u32(sb, 4) | (wide ? Bin.u32(sb, 336) << 32 : 0);
        oldGroups = (oldBlocks - fdb + bpg - 1) / bpg;
        oldDescBlocks = (int) ((oldGroups + bs / descSize - 1) / (bs / descSize));
        oldRsv = (compat & COMPAT_RESIZE_INODE) != 0 ? Bin.u16(sb, 206) : 0;
        csum = (ro & RO_CSUM) != 0;
        gdtCsum = !csum && (ro & RO_GDT_CSUM) != 0;
        seed = (incompat & INCOMPAT_CSUM_SEED) != 0 ? Bin.i32(sb, 0x270) : ExtFs.crc32c(-1, sb, 104, 16);
    }

    /** Why the ext file system held at the start of this superblock area cannot be enlarged here, or null. */
    private String refusal() {
        int state = Bin.u16(sb, 58);
        if ((incompat & INCOMPAT_RECOVER) != 0 || (state & 1) == 0)
            return Lang.t("le système de fichiers ext n'a pas été démonté proprement : le monter puis le démonter une fois sous Linux (ou lancer e2fsck) avant de l'agrandir");
        if ((state & 2) != 0) return Lang.t("le système de fichiers ext est marqué comme contenant des erreurs : lancer e2fsck avant de l'agrandir");
        if ((incompat & INCOMPAT_META_BG) != 0 || (compat & COMPAT_SPARSE_SUPER2) != 0 || (ro & RO_BIGALLOC) != 0)
            return Lang.t("ce système de fichiers ext utilise une organisation (meta_bg, sparse_super2 ou bigalloc) qui ne s'agrandit pas ici");
        if (csum && Bin.u8(sb, 0x175) != 1) return Lang.t("type de somme de contrôle ext inconnu");
        if (bpg <= 0 || bpg > 8 * bs || ipg <= 0 || ipg > 8 * bs) return Lang.t("superbloc ext incohérent");
        return null;
    }

    /** Why the ext file system at the start of this volume cannot be enlarged, or null. */
    static String refusal(DiskImage img, long start) {
        try {
            return new ExtGrow(img.read(start + 1024, 1024), null).refusal();
        } catch (IOException e) {
            return e.getMessage();
        }
    }

    /**
     * Enlarges the file system in file up to the file's length. zeroFrom: offset from which the file is known to be
     * empty (the space added after the copy of the partition); inode tables placed before it are cleared.
     * Returns the new size of the file system in bytes.
     */
    static long grow(File file, long zeroFrom) throws IOException {
        RandomAccessFile f = new RandomAccessFile(file, "rw");
        try {
            byte[] s = new byte[1024];
            f.seek(1024);
            f.readFully(s);
            ExtGrow g = new ExtGrow(s, f);
            String no = g.refusal();
            if (no != null) throw new IOException(no);
            return g.run(f.length(), zeroFrom);
        } finally {
            f.close();
        }
    }

    // ---------------------------------------------------------------- layout

    /** True if the group keeps a copy of the superblock and of the group descriptors. */
    private boolean hasBackup(long g) {
        if (g <= 1 || (ro & RO_SPARSE) == 0) return true;
        return power(g, 3) || power(g, 5) || power(g, 7);
    }

    private static boolean power(long g, int b) {
        long p = b;
        while (p < g) p *= b;
        return p == g;
    }

    private int itableBlocks() { return (int) (((long) ipg * inodeSize + bs - 1) / bs); }

    private long groupStart(long g) { return fdb + g * (long) bpg; }

    private int descBlocks(long groups) { return (int) ((groups + bs / descSize - 1) / (bs / descSize)); }

    private byte[] readBlock(long b) throws IOException {
        byte[] x = new byte[bs];
        f.seek(b * bs);
        f.readFully(x);
        return x;
    }

    private void writeBlock(long b, byte[] x) throws IOException {
        f.seek(b * bs);
        f.write(x, 0, bs);
    }

    // ---------------------------------------------------------------- descriptors

    private long get(byte[] d, int o, int lo, int hi, boolean w32) {
        long v = w32 ? Bin.u32(d, o + lo) : Bin.u16(d, o + lo);
        if (descSize >= 64) v |= (w32 ? Bin.u32(d, o + hi) : (long) Bin.u16(d, o + hi)) << (w32 ? 32 : 16);
        return v;
    }

    private void set(byte[] d, int o, int lo, int hi, boolean w32, long v) {
        if (w32) Bin.p32(d, o + lo, v);
        else Bin.p16(d, o + lo, (int) v);
        if (descSize >= 64) {
            if (w32) Bin.p32(d, o + hi, v >>> 32);
            else Bin.p16(d, o + hi, (int) (v >>> 16));
        }
    }

    private void bitmapCsums(byte[] d, int o, byte[] blockBitmap, byte[] inodeBitmap) {
        if (!csum) return;
        if (blockBitmap != null) set(d, o, 0x18, 0x38, false, ExtFs.crc32c(seed, blockBitmap, 0, bpg / 8) & 0xFFFFFFFFL);
        if (inodeBitmap != null) set(d, o, 0x1A, 0x3A, false, ExtFs.crc32c(seed, inodeBitmap, 0, ipg / 8) & 0xFFFFFFFFL);
    }

    private void descCsum(byte[] d, int o, long g) {
        if (csum) {
            Bin.p16(d, o + 0x1E, 0);
            int c = ExtFs.crc32c(seed, le32(g), 0, 4);
            c = ExtFs.crc32c(c, d, o, descSize);
            Bin.p16(d, o + 0x1E, c & 0xFFFF);
        } else if (gdtCsum) {
            int c = ExtFs.crc16(0xFFFF, sb, 104, 16);
            c = ExtFs.crc16(c, le32(g), 0, 4);
            c = ExtFs.crc16(c, d, o, 0x1E);
            if (descSize > 0x20) c = ExtFs.crc16(c, d, o + 0x20, descSize - 0x20);
            Bin.p16(d, o + 0x1E, c);
        }
    }

    private static byte[] le32(long v) { return new byte[] { (byte) v, (byte) (v >> 8), (byte) (v >> 16), (byte) (v >> 24) }; }

    private static void setBits(byte[] bm, long from, long to) {
        for (long i = from; i < to; i++) bm[(int) (i >> 3)] |= 1 << (i & 7);
    }

    private static void clearBits(byte[] bm, long from, long to) {
        for (long i = from; i < to; i++) bm[(int) (i >> 3)] &= ~(1 << (i & 7));
    }

    private static int count(byte[] bm, long from, long to) {
        int n = 0;
        for (long i = from; i < to; i++) if ((bm[(int) (i >> 3)] & (1 << (i & 7))) == 0) n++;
        return n;
    }

    // ---------------------------------------------------------------- growing

    private long run(long fileBytes, long zeroFrom) throws IOException {
        long newBlocks = fileBytes / bs;
        if (!wide) newBlocks = Math.min(newBlocks, 0xFFFFFFFFL);
        int itb = itableBlocks();
        long newGroups = (newBlocks - fdb + bpg - 1) / bpg;
        // The descriptor table can only grow into the blocks reserved for it: past that, the volume stops there.
        long maxGroups = (long) (oldDescBlocks + oldRsv) * (bs / descSize);
        if (newGroups > maxGroups) {
            newGroups = maxGroups;
            newBlocks = groupStart(maxGroups);
        }
        int newDesc = descBlocks(newGroups);
        // The last group must hold its own tables and some room besides; otherwise the volume stops at the group before.
        if (newGroups > oldGroups) {
            long last = newBlocks - groupStart(newGroups - 1);
            long overhead = 2 + itb + (hasBackup(newGroups - 1) ? 1 + newDesc + (oldRsv - (newDesc - oldDescBlocks)) : 0);
            if (last < overhead + 50) {
                newGroups--;
                newBlocks = groupStart(newGroups);
                newDesc = descBlocks(newGroups);
            }
        }
        if (newBlocks <= oldBlocks) return oldBlocks * bs;
        int extra = newDesc - oldDescBlocks;
        int newRsv = oldRsv - extra;
        if ((oldGroups + (newGroups - oldGroups)) * (long) ipg > 0xFFFFFFFFL) throw new IOException(Lang.t("trop d'inodes pour un système de fichiers ext"));

        // Descriptors: the old ones from the primary table, room for the new ones.
        byte[] desc = new byte[newDesc * bs];
        f.seek((fdb + 1L) * bs);
        f.readFully(desc, 0, (int) (oldGroups * descSize));

        // The old last group was cut short: its blocks past the old end become free.
        long oldLastStart = groupStart(oldGroups - 1);
        long oldLastSize = oldBlocks - oldLastStart;
        if (oldLastSize < bpg) {
            int o = (int) ((oldGroups - 1) * descSize);
            if ((Bin.u16(desc, o + 0x12) & BG_BLOCK_UNINIT) != 0) throw new IOException(Lang.t("dernier groupe de blocs ext non initialisé : lancer e2fsck avant d'agrandir"));
            long bmBlock = get(desc, o, 0, 0x20, true);
            byte[] bm = readBlock(bmBlock);
            long upTo = newGroups > oldGroups ? bpg : newBlocks - oldLastStart;
            // The padding bits are set to 1 in a sound volume; they are counted from the bitmap to stay exact.
            int freed = (int) (upTo - oldLastSize) - count(bm, oldLastSize, upTo);
            clearBits(bm, oldLastSize, upTo);
            set(desc, o, 0x0C, 0x2C, false, get(desc, o, 0x0C, 0x2C, false) + freed);
            bitmapCsums(desc, o, bm, null);
            writeBlock(bmBlock, bm);
        }

        // New groups, each with its tables at its start (after the copies of the superblock and descriptors).
        long overheadAdded = 0;
        for (long g = oldGroups; g < newGroups; g++) {
            long start = groupStart(g);
            long size = g == newGroups - 1 ? newBlocks - start : bpg;
            long used = hasBackup(g) ? 1 + newDesc + newRsv : 0;
            long blockBitmap = start + used, inodeBitmap = blockBitmap + 1, itable = blockBitmap + 2;
            used += 2 + itb;
            overheadAdded += used;
            byte[] bbm = new byte[bs];
            setBits(bbm, 0, used);
            setBits(bbm, size, 8L * bs);
            byte[] ibm = new byte[bs];
            setBits(ibm, ipg, 8L * bs);
            writeBlock(blockBitmap, bbm);
            writeBlock(inodeBitmap, ibm);
            // An inode table placed where the old partition had data is cleared; past it, the file is already empty.
            byte[] zero = new byte[bs];
            for (long b = itable; b < itable + itb && b * bs < zeroFrom; b++) writeBlock(b, zero);
            int o = (int) (g * descSize);
            Arrays.fill(desc, o, o + descSize, (byte) 0);
            set(desc, o, 0, 0x20, true, blockBitmap);
            set(desc, o, 4, 0x24, true, inodeBitmap);
            set(desc, o, 8, 0x28, true, itable);
            set(desc, o, 0x0C, 0x2C, false, size - used);
            set(desc, o, 0x0E, 0x2E, false, ipg);
            if (csum || gdtCsum) {
                Bin.p16(desc, o + 0x12, BG_INODE_UNINIT | BG_INODE_ZEROED);
                set(desc, o, 0x1C, 0x32, false, ipg);
            }
            bitmapCsums(desc, o, bbm, ibm);
        }
        for (long g = 0; g < newGroups; g++) descCsum(desc, (int) (g * descSize), g);

        // Superblock counters, from the descriptors.
        long freeBlocks = 0, freeInodes = 0;
        for (long g = 0; g < newGroups; g++) {
            freeBlocks += get(desc, (int) (g * descSize), 0x0C, 0x2C, false);
            freeInodes += get(desc, (int) (g * descSize), 0x0E, 0x2E, false);
        }
        long rBlocks = Bin.u32(sb, 8) | (wide ? Bin.u32(sb, 340) << 32 : 0);
        rBlocks = (long) ((double) rBlocks * newBlocks / oldBlocks);
        Bin.p32(sb, 4, newBlocks);
        Bin.p32(sb, 8, rBlocks);
        Bin.p32(sb, 12, freeBlocks);
        if (wide) {
            Bin.p32(sb, 336, newBlocks >>> 32);
            Bin.p32(sb, 340, rBlocks >>> 32);
            Bin.p32(sb, 344, freeBlocks >>> 32);
        }
        Bin.p32(sb, 0, newGroups * ipg);
        Bin.p32(sb, 16, freeInodes);
        if ((compat & COMPAT_RESIZE_INODE) != 0) Bin.p16(sb, 206, newRsv);
        long overheadClusters = Bin.u32(sb, 0x248);
        if (overheadClusters != 0) Bin.p32(sb, 0x248, overheadClusters + overheadAdded);

        if ((compat & COMPAT_RESIZE_INODE) != 0) rebuildResizeInode(desc, newGroups, newDesc, newRsv);

        // Descriptor table and superblock, in group 0 and in every group that keeps a copy.
        for (long g = 0; g < newGroups; g++) {
            if (!hasBackup(g)) continue;
            f.seek((groupStart(g) + 1) * bs);
            f.write(desc, 0, newDesc * bs);
            byte[] copy = sb.clone();
            Bin.p16(copy, 0x5A, (int) g);
            if (csum) Bin.p32(copy, 0x3FC, ExtFs.crc32c(-1, copy, 0, 0x3FC));
            f.seek(g == 0 ? 1024 : groupStart(g) * bs);
            f.write(copy);
        }
        return newBlocks * bs;
    }

    /**
     * Rebuilds the resize inode (inode 7) for the blocks still reserved for the descriptor table: its double
     * indirect block points to each reserved block of group 0, which lists the same block in the groups that keep
     * a copy. Same layout as mke2fs.
     */
    private void rebuildResizeInode(byte[] desc, long groups, int descBlocks, int rsv) throws IOException {
        long itable = get(desc, 0, 8, 0x28, true);
        long pos = itable * bs + (long) (RESIZE_INO - 1) * inodeSize;
        byte[] ino = new byte[inodeSize];
        f.seek(pos);
        f.readFully(ino);
        long dind = Bin.u32(ino, 0x28 + 13 * 4);
        if (dind == 0) throw new IOException(Lang.t("inode de redimensionnement ext abîmé : lancer e2fsck avant d'agrandir"));
        int apb = bs / 4;
        long sbBlock = fdb;
        byte[] d = new byte[bs];
        long blocks = 1;
        for (int r = 0; r < rsv; r++) {
            long gdtBlock = sbBlock + 1 + descBlocks + r;
            Bin.p32(d, ((descBlocks + r) % apb) * 4, gdtBlock);
            blocks++;
            byte[] list = new byte[bs];
            int last = 0;
            for (long g = 1; g < groups; g++) {
                if (!hasBackup(g)) continue;
                Bin.p32(list, last++ * 4, gdtBlock + g * (long) bpg);
                blocks++;
            }
            writeBlock(gdtBlock, list);
        }
        writeBlock(dind, d);
        boolean huge = (ro & RO_HUGE) != 0 && (Bin.u32(ino, 0x20) & 0x40000) != 0;
        long iblocks = huge ? blocks : blocks * (bs / 512);
        Bin.p32(ino, 0x1C, iblocks);
        Bin.p16(ino, 0x74, (int) (iblocks >>> 32));
        if (csum) {
            boolean hi = inodeSize > 128 && Bin.u16(ino, 0x80) >= 4;
            Bin.p16(ino, 0x7C, 0);
            if (hi) Bin.p16(ino, 0x82, 0);
            int c = ExtFs.crc32c(seed, le32(RESIZE_INO), 0, 4);
            c = ExtFs.crc32c(c, ino, 0x64, 4);
            c = ExtFs.crc32c(c, ino, 0, inodeSize);
            Bin.p16(ino, 0x7C, c & 0xFFFF);
            if (hi) Bin.p16(ino, 0x82, (c >>> 16) & 0xFFFF);
        }
        f.seek(pos);
        f.write(ino);
    }
}
