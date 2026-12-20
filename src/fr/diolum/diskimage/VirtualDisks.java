package fr.diolum.diskimage;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Virtual disks from other software: VirtualBox (VDI), Hyper-V and Virtual PC (VHD, VHDX), QEMU (QCOW2) and
 * Parallels (HDD). They all split the disk into blocks and keep a table that tells where each block is stored in
 * the file; a missing block reads as zeros, or from the parent disk for a differencing disk (a snapshot).
 */
final class VirtualDisks {
    private VirtualDisks() { }

    /** Recognizes the format from the file's bytes. Returns null if none matches. */
    static DiskImage open(File f, int depth) throws IOException {
        if (depth > 16) throw new IOException(Lang.t("chaîne de disques parents trop longue"));
        RandomAccessFile r = new RandomAccessFile(f, "r");
        byte[] head = new byte[512], tail = new byte[512];
        long len;
        try {
            len = r.length();
            r.readFully(head, 0, (int) Math.min(512, len));
            if (len >= 512) {
                r.seek(len - 512);
                r.readFully(tail);
            }
        } finally {
            r.close();
        }
        if (Bin.i32(head, 0x40) == 0xBEDA107F) return new Vdi(f, depth);
        if (Bin.latin1(head, 0, 8).equals("vhdxfile")) return new Vhdx(f, depth);
        if (Bin.latin1(head, 0, 4).equals("QFIû")) return new Qcow2(f, depth);
        String par = Bin.latin1(head, 0, 16);
        if (par.equals("WithoutFreeSpace") || par.equals("WithouFreSpacExt")) return new Parallels(f);
        if (Bin.latin1(tail, 0, 8).equals("conectix") || Bin.latin1(head, 0, 8).equals("conectix")) return new Vhd(f, depth);
        return null;
    }

    static long be32(byte[] b, int o) {
        return (long) (b[o] & 0xFF) << 24 | (b[o + 1] & 0xFF) << 16 | (b[o + 2] & 0xFF) << 8 | (b[o + 3] & 0xFF);
    }

    static long be64(byte[] b, int o) { return be32(b, o) << 32 | be32(b, o + 4); }

    static byte[] be32b(long v) { return new byte[] { (byte) (v >> 24), (byte) (v >> 16), (byte) (v >> 8), (byte) v }; }

    static byte[] le32(long v) { return new byte[] { (byte) v, (byte) (v >> 8), (byte) (v >> 16), (byte) (v >> 24) }; }

    /** Common base: a file, a size, and reads split by block. */
    abstract static class Blocked extends DiskImage {
        final File file;
        final RandomAccessFile raf;
        long size;
        int blockSize;
        DiskImage parent;

        Blocked(File f) throws IOException {
            file = f;
            raf = new RandomAccessFile(f, "r");
        }

        /**
         * Puts the bytes [off, off+n) of block b into buf (n does not go past the end of the block). Returns false if
         * the block is not in this file: it is then read from the parent, or as zeros.
         */
        abstract boolean readBlock(long b, int off, byte[] buf, int bo, int n) throws IOException;

        @Override public long size() { return size; }

        @Override public synchronized void read(long pos, byte[] buf, int off, int len) throws IOException {
            while (len > 0) {
                if (pos >= size || pos < 0) {
                    Arrays.fill(buf, off, off + len, (byte) 0);
                    return;
                }
                long b = pos / blockSize;
                int o = (int) (pos % blockSize), n = (int) Math.min(Math.min(len, blockSize - o), size - pos);
                if (!readBlock(b, o, buf, off, n)) {
                    if (parent != null) parent.read(pos, buf, off, n);
                    else Arrays.fill(buf, off, off + n, (byte) 0);
                }
                pos += n;
                off += n;
                len -= n;
            }
        }

        private RandomAccessFile rw;

        /** Writes the bytes [off, off+n) of block b (without going past the end of the block). */
        void writeBlock(long b, int off, byte[] buf, int bo, int n) throws IOException { throw new IOException(writeRefusal()); }

        RandomAccessFile rw() throws IOException {
            if (rw == null) rw = new RandomAccessFile(file, "rw");
            return rw;
        }

        void writeAt(long pos, byte[] buf, int off, int n) throws IOException {
            rw().seek(pos);
            rw().write(buf, off, n);
        }

        String fileRefusal() { return file.canWrite() ? null : Lang.t("fichier en lecture seule : ") + file; }

        @Override public synchronized void write(long pos, byte[] buf, int off, int len) throws IOException {
            String why = writeRefusal();
            if (why != null) throw new IOException(why);
            while (len > 0) {
                if (pos < 0 || pos >= size) throw new IOException(Lang.t("écriture hors du disque"));
                long b = pos / blockSize;
                int o = (int) (pos % blockSize), n = (int) Math.min(Math.min(len, blockSize - o), size - pos);
                writeBlock(b, o, buf, off, n);
                pos += n;
                off += n;
                len -= n;
            }
        }

        @Override public void flush() throws IOException { if (rw != null) rw.getFD().sync(); }

        void readAt(long pos, byte[] buf, int off, int n) throws IOException {
            raf.seek(pos);
            raf.readFully(buf, off, n);
        }

        byte[] readAt(long pos, int n) throws IOException {
            byte[] b = new byte[n];
            readAt(pos, b, 0, n);
            return b;
        }

        @Override public void close() throws IOException {
            raf.close();
            if (rw != null) rw.close();
            if (parent != null) parent.close();
        }

        String parentNote() { return parent == null ? "" : Lang.t(", disque de différences de ") + parent.description(); }
    }

    /** Opens the parent disk of a differencing disk, in any recognized format. */
    static DiskImage openParent(File p, int depth) throws IOException {
        if (p == null || !p.isFile()) throw new IOException(Lang.t("disque parent introuvable") + (p == null ? "" : Lang.t(" : ") + p));
        DiskImage d = open(p, depth + 1);
        if (d == null) d = DiskImage.open(p);
        return d;
    }

    // ------------------------------------------------------------------------------------------- VDI

    /**
     * VirtualBox. Header: signature 0xBEDA107F at 0x40, image type, position of the block table and of the data,
     * size of the disk and of the blocks (1 MB in general). The table gives each block its rank in the data area,
     * 0xFFFFFFFF for a missing block and 0xFFFFFFFE for an all-zero block.
     */
    static final class Vdi extends Blocked {
        private final long[] map;
        private final long dataOff, mapOff;
        private final int extra, type;

        Vdi(File f, int depth) throws IOException {
            super(f);
            boolean ok = false;
            try {
                byte[] h = readAt(0, 512);
                type = Bin.i32(h, 0x4C);
                mapOff = Bin.u32(h, 0x154);
                dataOff = Bin.u32(h, 0x158);
                size = Bin.u64(h, 0x170);
                blockSize = Bin.i32(h, 0x178);
                extra = Bin.i32(h, 0x17C);
                int blocks = Bin.i32(h, 0x180);
                if (blockSize <= 0 || blocks < 0 || size <= 0) throw new IOException(Lang.t("en-tête VDI invalide"));
                byte[] m = readAt(mapOff, 4 * blocks);
                map = new long[blocks];
                for (int i = 0; i < blocks; i++) map[i] = Bin.u32(m, 4 * i);
                if (type == 4) {
                    byte[] uuid = Arrays.copyOfRange(h, 0x1A8, 0x1B8);
                    parent = openParent(findVdi(f, uuid), depth);
                }
                ok = true;
            } finally {
                if (!ok) raf.close();
            }
        }

        /** VirtualBox finds the parent by its identifier: it is looked for among the neighbouring VDIs. */
        private static File findVdi(File child, byte[] uuid) throws IOException {
            File dir = child.getAbsoluteFile().getParentFile();
            File[] dirs = { dir, dir.getParentFile(), new File(dir, "Snapshots"),
                    dir.getParentFile() == null ? null : new File(dir.getParentFile(), "Snapshots") };
            for (File d : dirs) {
                File[] list = d == null ? null : d.listFiles();
                if (list == null) continue;
                for (File c : list) {
                    if (!c.getName().toLowerCase(Locale.ROOT).endsWith(".vdi") || c.equals(child)) continue;
                    RandomAccessFile r = new RandomAccessFile(c, "r");
                    try {
                        byte[] h = new byte[512];
                        r.readFully(h);
                        if (Bin.i32(h, 0x40) == 0xBEDA107F && Arrays.equals(Arrays.copyOfRange(h, 0x188, 0x198), uuid)) return c;
                    } catch (IOException e) {
                        // unreadable file: move on to the next
                    } finally {
                        r.close();
                    }
                }
            }
            throw new IOException(Lang.t("disque parent du VDI « ") + child.getName() + Lang.t(" » introuvable (il doit être dans le même dossier)"));
        }

        @Override boolean readBlock(long b, int off, byte[] buf, int bo, int n) throws IOException {
            long e = b < map.length ? map[(int) b] : 0xFFFFFFFFL;
            if (e == 0xFFFFFFFEL) {
                Arrays.fill(buf, bo, bo + n, (byte) 0);
                return true;
            }
            if (e == 0xFFFFFFFFL) return false;
            readAt(dataOff + e * (blockSize + (long) extra) + extra + off, buf, bo, n);
            return true;
        }

        @Override public String writeRefusal() {
            if (type != 1 && type != 2 && type != 4) return Lang.t("type de VDI non modifiable (") + type + ")";
            return fileRefusal();
        }

        /** A missing block is added after the last present block, with the content it had (parent or zeros). */
        @Override void writeBlock(long b, int off, byte[] buf, int bo, int n) throws IOException {
            if (b >= map.length) throw new IOException(Lang.t("écriture hors du disque"));
            long e = map[(int) b];
            if (e >= 0xFFFFFFFEL) {
                byte[] full = new byte[blockSize];
                if (e == 0xFFFFFFFFL && parent != null) parent.read(b * blockSize, full, 0, blockSize);
                System.arraycopy(buf, bo, full, off, n);
                long idx = 0;
                int count = 0;
                for (long m : map) if (m < 0xFFFFFFFEL) { idx = Math.max(idx, m + 1); count++; }
                writeAt(dataOff + idx * (blockSize + (long) extra), new byte[extra], 0, extra);
                writeAt(dataOff + idx * (blockSize + (long) extra) + extra, full, 0, blockSize);
                map[(int) b] = idx;
                writeAt(mapOff + 4 * b, le32(idx), 0, 4);
                writeAt(0x184, le32(count + 1), 0, 4);
            } else {
                writeAt(dataOff + e * (blockSize + (long) extra) + extra + off, buf, bo, n);
            }
        }

        @Override public String description() {
            String t = type == 2 ? Lang.t("taille fixe") : type == 4 ? Lang.t("différences") : Lang.t("dynamique");
            return file.getName() + Lang.t(" (VDI VirtualBox ") + t + Lang.t(", disque de ") + Bin.size(size) + parentNote() + ")";
        }
    }

    // ------------------------------------------------------------------------------------------- VHD

    /**
     * Virtual PC and Hyper-V (old format). A 512-byte footer ("conectix") ends the file. Fixed disk: the file is
     * the disk, followed by the footer. Dynamic disk: a "cxsparse" header gives the block table (start sector of each
     * block, 0xFFFFFFFF if missing). Each block starts with a bitmap, useful to differencing disks: a bit set to 1
     * means a sector present in this file, a bit set to 0 a sector to read from the parent.
     */
    static final class Vhd extends Blocked {
        private final int type;
        private long[] bat;
        private long table;
        private int bitmapBytes;
        private final Map<Long, byte[]> bitmaps = new LinkedHashMap<Long, byte[]>(16, 0.75f, true) {
            private static final long serialVersionUID = 1L;

            @Override protected boolean removeEldestEntry(Map.Entry<Long, byte[]> e) { return size() > 64; }
        };

        Vhd(File f, int depth) throws IOException {
            super(f);
            boolean ok = false;
            try {
                long len = raf.length();
                byte[] foot = readAt(len - 512, 512);
                if (!Bin.latin1(foot, 0, 8).equals("conectix")) foot = readAt(0, 512);
                size = be64(foot, 48);
                type = (int) be32(foot, 60);
                if (type == 2) {
                    blockSize = 1 << 20;
                    if (size > len) size = len - 512;
                } else if (type == 3 || type == 4) {
                    byte[] dh = readAt(be64(foot, 16), 1024);
                    if (!Bin.latin1(dh, 0, 8).equals("cxsparse")) throw new IOException(Lang.t("en-tête VHD dynamique introuvable"));
                    table = be64(dh, 16);
                    int entries = (int) be32(dh, 28);
                    blockSize = (int) be32(dh, 32);
                    bitmapBytes = ((blockSize / 512 / 8) + 511) / 512 * 512;
                    byte[] t = readAt(table, 4 * entries);
                    bat = new long[entries];
                    for (int i = 0; i < entries; i++) bat[i] = be32(t, 4 * i);
                    if (type == 4) parent = openParent(vhdParent(f, dh), depth);
                } else {
                    throw new IOException(Lang.t("type de VHD inconnu (") + type + ")");
                }
                ok = true;
            } finally {
                if (!ok) raf.close();
            }
        }

        /** Location of the parent: locators (relative or absolute Windows path, Mac path), or the name alone. */
        private File vhdParent(File child, byte[] dh) throws IOException {
            File dir = child.getAbsoluteFile().getParentFile();
            for (int i = 0; i < 8; i++) {
                int o = 576 + 24 * i;
                String code = Bin.latin1(dh, o, 4);
                int dlen = (int) be32(dh, o + 8);
                long doff = be64(dh, o + 16);
                if (dlen <= 0 || dlen > 4096) continue;
                byte[] d = readAt(doff, dlen);
                String path;
                if (code.equals("W2ru") || code.equals("W2ku")) path = new String(d, StandardCharsets.UTF_16LE);
                else if (code.equals("MacX")) path = new String(d, StandardCharsets.UTF_8).replaceFirst("^file://", "");
                else continue;
                path = path.replace('\u0000', ' ').trim();
                File c = new File(path.replace('\\', File.separatorChar));
                if (!c.isAbsolute() || !c.isFile()) c = new File(dir, path.replace('\\', '/').replaceFirst("^\\./", ""));
                if (!c.isFile()) c = new File(dir, new File(path.replace('\\', '/')).getName());
                if (c.isFile()) return c;
            }
            String name = new String(dh, 64, 512, StandardCharsets.UTF_16BE).replace('\u0000', ' ').trim();
            File c = new File(dir, new File(name.replace('\\', '/')).getName());
            if (c.isFile()) return c;
            throw new IOException(Lang.t("disque parent du VHD « ") + child.getName() + Lang.t(" » introuvable : ") + name);
        }

        @Override boolean readBlock(long b, int off, byte[] buf, int bo, int n) throws IOException {
            if (type == 2) {
                readAt(b * blockSize + off, buf, bo, n);
                return true;
            }
            long e = b < bat.length ? bat[(int) b] : 0xFFFFFFFFL;
            if (e == 0xFFFFFFFFL) return false;
            long data = e * 512 + bitmapBytes;
            if (type == 3) {
                readAt(data + off, buf, bo, n);
                return true;
            }
            // Differencing disk: sector by sector according to the block's bitmap.
            byte[] bm = bitmaps.get(b);
            if (bm == null) {
                bm = readAt(e * 512, bitmapBytes);
                bitmaps.put(b, bm);
            }
            long base = b * blockSize;
            while (n > 0) {
                int s = off / 512, k = Math.min(n, 512 - off % 512);
                if ((bm[s >> 3] & (0x80 >> (s & 7))) != 0) readAt(data + off, buf, bo, k);
                else parent.read(base + off, buf, bo, k);
                off += k;
                bo += k;
                n -= k;
            }
            return true;
        }

        @Override public String writeRefusal() { return fileRefusal(); }

        private byte[] bitmap(long b, long e) throws IOException {
            byte[] bm = bitmaps.get(b);
            if (bm == null) {
                bm = readAt(e * 512, bitmapBytes);
                bitmaps.put(b, bm);
            }
            return bm;
        }

        /**
         * Dynamic disk: a missing block is placed where the footer was, which is copied to the new end of the file.
         * Differencing disk: each written sector is marked in the bitmap.
         */
        @Override void writeBlock(long b, int off, byte[] buf, int bo, int n) throws IOException {
            if (type == 2) {
                writeAt(b * blockSize + off, buf, bo, n);
                return;
            }
            if (b >= bat.length) throw new IOException(Lang.t("écriture hors du disque"));
            long e = bat[(int) b];
            if (e == 0xFFFFFFFFL) {
                byte[] full = new byte[blockSize];
                if (parent != null) parent.read(b * blockSize, full, 0, blockSize);
                System.arraycopy(buf, bo, full, off, n);
                long len = rw().length();
                byte[] foot = readAt(len - 512, 512);
                long sector = (len - 512 + 511) / 512;
                byte[] bm = new byte[bitmapBytes];
                Arrays.fill(bm, 0, Math.min(bitmapBytes, blockSize / 512 / 8), (byte) 0xFF);
                writeAt(sector * 512, bm, 0, bitmapBytes);
                writeAt(sector * 512 + bitmapBytes, full, 0, blockSize);
                writeAt(sector * 512 + bitmapBytes + blockSize, foot, 0, 512);
                bat[(int) b] = sector;
                bitmaps.remove(b);
                writeAt(table + 4 * b, be32b(sector), 0, 4);
                return;
            }
            long data = e * 512 + bitmapBytes;
            if (type == 3) {
                writeAt(data + off, buf, bo, n);
                return;
            }
            byte[] bm = bitmap(b, e);
            while (n > 0) {
                int s = off / 512, so = off % 512, k = Math.min(n, 512 - so);
                if ((bm[s >> 3] & (0x80 >> (s & 7))) == 0) {
                    byte[] sec = new byte[512];
                    parent.read(b * blockSize + s * 512L, sec, 0, 512);
                    System.arraycopy(buf, bo, sec, so, k);
                    writeAt(data + s * 512L, sec, 0, 512);
                    bm[s >> 3] |= (byte) (0x80 >> (s & 7));
                    writeAt(e * 512 + (s >> 3), bm, s >> 3, 1);
                } else {
                    writeAt(data + off, buf, bo, k);
                }
                off += k;
                bo += k;
                n -= k;
            }
        }

        @Override public String description() {
            String t = type == 2 ? Lang.t("taille fixe") : type == 4 ? Lang.t("différences") : Lang.t("dynamique");
            return file.getName() + " (VHD " + t + Lang.t(", disque de ") + Bin.size(size) + parentNote() + ")";
        }
    }

    // ------------------------------------------------------------------------------------------- VHDX

    /**
     * Hyper-V (recent format). The file starts with "vhdxfile". A region table, at 192 KB, locates the block table
     * (BAT) and the metadata (block size, disk size, sector size). Each BAT entry gives the block's state (missing,
     * all-zero, present) and its position in MB in the file; a bitmap entry comes in every "chunk ratio" blocks.
     */
    static final class Vhdx extends Blocked {
        private static final String BAT = "2DC27766-F623-4200-9D64-115E9BFD4A08", META = "8B7CA206-4790-4B9A-B8FE-575F050F886E",
                FILE_PARAMS = "CAA16737-FA36-4D43-B3B6-33F0AA44E76B", DISK_SIZE = "2FA54224-CD1B-4876-B211-5DBED83BF4B8",
                SECTOR_SIZE = "8141BF1D-A96F-4709-BA47-F233A8FAAB5F";
        private final long[] bat;
        private final long chunkRatio;

        Vhdx(File f, int depth) throws IOException {
            super(f);
            boolean ok = false;
            try {
                long batOff = -1, batLen = 0, metaOff = -1;
                for (long rt : new long[] { 192 << 10, 256 << 10 }) {
                    byte[] t = readAt(rt, 64 << 10);
                    if (!Bin.latin1(t, 0, 4).equals("regi")) continue;
                    int n = Bin.i32(t, 8);
                    for (int i = 0; i < n && 16 + 32 * i + 32 <= t.length; i++) {
                        int o = 16 + 32 * i;
                        String g = guid(t, o);
                        if (g.equals(BAT)) {
                            batOff = Bin.u64(t, o + 16);
                            batLen = Bin.u32(t, o + 24);
                        } else if (g.equals(META)) {
                            metaOff = Bin.u64(t, o + 16);
                        }
                    }
                    break;
                }
                if (batOff < 0 || metaOff < 0) throw new IOException(Lang.t("table des régions VHDX introuvable"));
                byte[] m = readAt(metaOff, 64 << 10);
                if (!Bin.latin1(m, 0, 8).equals("metadata")) throw new IOException(Lang.t("métadonnées VHDX introuvables"));
                int count = Bin.u16(m, 10), sector = 512, flags = 0;
                for (int i = 0; i < count; i++) {
                    int o = 32 + 32 * i;
                    String g = guid(m, o);
                    long off = metaOff + Bin.u32(m, o + 16);
                    if (g.equals(FILE_PARAMS)) {
                        byte[] v = readAt(off, 8);
                        blockSize = Bin.i32(v, 0);
                        flags = Bin.i32(v, 4);
                    } else if (g.equals(DISK_SIZE)) {
                        size = Bin.u64(readAt(off, 8), 0);
                    } else if (g.equals(SECTOR_SIZE)) {
                        sector = Bin.i32(readAt(off, 4), 0);
                    }
                }
                if ((flags & 2) != 0) throw new IOException(Lang.t("disque de différences VHDX non pris en charge"));
                if (blockSize <= 0 || size <= 0) throw new IOException(Lang.t("métadonnées VHDX incomplètes"));
                chunkRatio = (1L << 23) * sector / blockSize;
                byte[] b = readAt(batOff, (int) batLen);
                bat = new long[(int) (batLen / 8)];
                for (int i = 0; i < bat.length; i++) bat[i] = Bin.u64(b, 8 * i);
                ok = true;
            } finally {
                if (!ok) raf.close();
            }
        }

        @Override boolean readBlock(long b, int off, byte[] buf, int bo, int n) throws IOException {
            long idx = b + b / chunkRatio;
            long e = idx < bat.length ? bat[(int) idx] : 0;
            int state = (int) (e & 7);
            if (state == 6 || state == 7) {
                readAt(((e >>> 20) << 20) + off, buf, bo, n);
                return true;
            }
            Arrays.fill(buf, bo, bo + n, (byte) 0);
            return true;
        }

        @Override public String description() { return file.getName() + Lang.t(" (VHDX, disque de ") + Bin.size(size) + ")"; }
    }

    /** A 16-byte identifier written as in GPT (the first three fields little-endian). */
    static String guid(byte[] b, int o) {
        return String.format("%08X-%04X-%04X-%02X%02X-%02X%02X%02X%02X%02X%02X", Bin.u32(b, o), Bin.u16(b, o + 4),
                Bin.u16(b, o + 6), b[o + 8], b[o + 9], b[o + 10], b[o + 11], b[o + 12], b[o + 13], b[o + 14], b[o + 15]);
    }

    // ------------------------------------------------------------------------------------------- QCOW2

    /**
     * QEMU. Two levels of tables: the L1 table points to L2 tables, which give the position of each cluster (64 KB
     * in general). A cluster may be compressed (deflate), missing (read from the backing file if there is one,
     * otherwise zeros) or marked all-zero. All the numbers are big-endian.
     */
    static final class Qcow2 extends Blocked {
        private final long[] l1;
        private final int l2Entries, version;
        private final boolean extendedL2;
        private boolean zstd;
        private final Map<Long, long[]> l2Cache = new LinkedHashMap<Long, long[]>(16, 0.75f, true) {
            private static final long serialVersionUID = 1L;

            @Override protected boolean removeEldestEntry(Map.Entry<Long, long[]> e) { return size() > 64; }
        };
        private long cachedCluster = -1;
        private byte[] cached;

        Qcow2(File f, int depth) throws IOException {
            super(f);
            boolean ok = false;
            try {
                byte[] h = readAt(0, 512);
                version = (int) be32(h, 4);
                long backOff = be64(h, 8);
                int backLen = (int) be32(h, 16), bits = (int) be32(h, 20);
                size = be64(h, 24);
                if (be32(h, 32) != 0) throw new IOException(Lang.t("image QCOW2 chiffrée, non prise en charge"));
                if (bits < 9 || bits > 21) throw new IOException(Lang.t("en-tête QCOW2 invalide"));
                blockSize = 1 << bits;
                int l1Size = (int) be32(h, 36);
                long l1Off = be64(h, 40);
                long incompat = version >= 3 ? be64(h, 72) : 0;
                if ((incompat & 4) != 0) throw new IOException(Lang.t("image QCOW2 à fichier de données externe, non prise en charge"));
                int ctype = (incompat & 8) != 0 && version >= 3 && be32(h, 100) > 104 ? h[104] & 0xFF : 0;
                if (ctype > 1) throw new IOException(Lang.t("image QCOW2 compressée par une méthode inconnue (") + ctype + ")");
                zstd = ctype == 1;
                extendedL2 = (incompat & 16) != 0;
                if (extendedL2) throw new IOException(Lang.t("image QCOW2 à sous-clusters, non prise en charge"));
                l2Entries = blockSize / 8;
                byte[] t = readAt(l1Off, 8 * l1Size);
                l1 = new long[l1Size];
                for (int i = 0; i < l1Size; i++) l1[i] = be64(t, 8 * i) & 0x00FFFFFFFFFFFE00L;
                if (backOff != 0 && backLen > 0 && backLen < 4096) {
                    String name = new String(readAt(backOff, backLen), StandardCharsets.UTF_8);
                    File p = new File(name);
                    if (!p.isAbsolute()) p = new File(f.getAbsoluteFile().getParentFile(), name);
                    parent = openParent(p, depth);
                }
                ok = true;
            } finally {
                if (!ok) raf.close();
            }
        }

        @Override boolean readBlock(long b, int off, byte[] buf, int bo, int n) throws IOException {
            int i1 = (int) (b / l2Entries), i2 = (int) (b % l2Entries);
            if (i1 >= l1.length || l1[i1] == 0) return false;
            long[] l2 = l2Cache.get(l1[i1]);
            if (l2 == null) {
                byte[] t = readAt(l1[i1], blockSize);
                l2 = new long[l2Entries];
                for (int i = 0; i < l2Entries; i++) l2[i] = be64(t, 8 * i);
                l2Cache.put(l1[i1], l2);
            }
            long e = l2[i2];
            if ((e & (1L << 62)) != 0) {
                // Compressed cluster: position and number of 512-byte sectors packed into the entry.
                int x = 62 - (Integer.numberOfTrailingZeros(blockSize) - 8);
                long hostOff = e & ((1L << x) - 1);
                long sectors = ((e >>> x) & ((1L << (Integer.numberOfTrailingZeros(blockSize) - 8)) - 1)) + 1;
                if (cachedCluster != hostOff) {
                    int clen = (int) Math.min(sectors * 512 - (hostOff & 511), raf.length() - hostOff);
                    byte[] c = readAt(hostOff, clen);
                    byte[] out = new byte[blockSize];
                    if (zstd) {
                        byte[] z = Zstd.decompressFirst(c, 0, c.length, blockSize);
                        System.arraycopy(z, 0, out, 0, Math.min(z.length, blockSize));
                        cached = out;
                        cachedCluster = hostOff;
                        System.arraycopy(cached, off, buf, bo, n);
                        return true;
                    }
                    Inflater inf = new Inflater(true);
                    try {
                        inf.setInput(c);
                        int got = 0;
                        while (got < blockSize && !inf.finished()) {
                            int k = inf.inflate(out, got, blockSize - got);
                            if (k == 0 && (inf.needsInput() || inf.needsDictionary())) break;
                            got += k;
                        }
                    } catch (DataFormatException ex) {
                        throw new IOException(Lang.t("cluster QCOW2 compressé endommagé"));
                    } finally {
                        inf.end();
                    }
                    cached = out;
                    cachedCluster = hostOff;
                }
                System.arraycopy(cached, off, buf, bo, n);
                return true;
            }
            if (version >= 3 && (e & 1) != 0) {
                Arrays.fill(buf, bo, bo + n, (byte) 0);
                return true;
            }
            long host = e & 0x00FFFFFFFFFFFE00L;
            if (host == 0) return false;
            readAt(host + off, buf, bo, n);
            return true;
        }

        @Override public String description() {
            return file.getName() + " (QCOW2 version " + version + Lang.t(", disque de ") + Bin.size(size)
                    + (parent == null ? "" : Lang.t(", basé sur ") + parent.description()) + ")";
        }
    }

    // ------------------------------------------------------------------------------------------- Parallels

    /**
     * Parallels. A "WithoutFreeSpace" (or "WithouFreSpacExt") header then a table of 4 bytes per cluster: the
     * cluster's position in sectors (in clusters for the "Ext" variant), 0 if missing.
     */
    static final class Parallels extends Blocked {
        private final long[] bat;
        private final long unit;

        Parallels(File f) throws IOException {
            super(f);
            boolean ok = false;
            try {
                byte[] h = readAt(0, 64);
                boolean ext = Bin.latin1(h, 0, 16).equals("WithouFreSpacExt");
                long tracks = Bin.u32(h, 28);
                int entries = Bin.i32(h, 32);
                size = Bin.u64(h, 36) * 512;
                if (tracks <= 0 || entries < 0) throw new IOException(Lang.t("en-tête Parallels invalide"));
                blockSize = (int) (tracks * 512);
                unit = ext ? blockSize : 512;
                byte[] t = readAt(64, 4 * entries);
                bat = new long[entries];
                for (int i = 0; i < entries; i++) bat[i] = Bin.u32(t, 4 * i);
                ok = true;
            } finally {
                if (!ok) raf.close();
            }
        }

        @Override boolean readBlock(long b, int off, byte[] buf, int bo, int n) throws IOException {
            long e = b < bat.length ? bat[(int) b] : 0;
            if (e == 0) return false;
            readAt(e * unit + off, buf, bo, n);
            return true;
        }

        @Override public String description() { return file.getName() + Lang.t(" (Parallels, disque de ") + Bin.size(size) + ")"; }
    }
}
