package fr.diolum.diskimage;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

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
        Input r = Input.open(f);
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
        DiskImage more = MoreDisks.open(f, head, depth);
        if (more != null) return more;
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
        final Input raf;
        private final Handles in;
        long size;
        int blockSize;
        DiskImage parent;
        /** Decrypts the blocks kept in this file, by the number of their sectors on the disk; null for a clear image. */
        VolumeCipher cipher;

        /** readBlock, on whole sectors, then their decryption. */
        private boolean clearBlock(long b, int off, byte[] buf, int bo, int n) throws IOException {
            int from = off / 512 * 512, to = (off + n + 511) / 512 * 512;
            byte[] t = new byte[to - from];
            if (!readBlock(b, from, t, 0, t.length)) return false;
            // A block without contents is all zeros: VirtualBox does not store it, encrypted or not.
            boolean empty = true;
            for (int i = 0; i < t.length && empty; i++) empty = t[i] == 0;
            if (!empty) cipher.decrypt(t, 0, t.length, (b * blockSize + from) / 512);
            System.arraycopy(t, off - from, buf, bo, n);
            return true;
        }

        Blocked(File f) throws IOException {
            file = f;
            raf = Input.open(f);
            in = new Handles(f);
        }

        /** True when readBlock can be called by several threads at once (no table is changed while reading). */
        boolean shared() { return true; }

        /**
         * Puts the bytes [off, off+n) of block b into buf (n does not go past the end of the block). Returns false if
         * the block is not in this file: it is then read from the parent, or as zeros.
         */
        abstract boolean readBlock(long b, int off, byte[] buf, int bo, int n) throws IOException;

        @Override public long size() { return size; }

        @Override public void read(long pos, byte[] buf, int off, int len) throws IOException {
            if (shared()) {
                blocks(pos, buf, off, len);
            } else {
                synchronized (this) {
                    blocks(pos, buf, off, len);
                }
            }
        }

        private void blocks(long pos, byte[] buf, int off, int len) throws IOException {
            while (len > 0) {
                if (pos >= size || pos < 0) {
                    Arrays.fill(buf, off, off + len, (byte) 0);
                    return;
                }
                long b = pos / blockSize;
                int o = (int) (pos % blockSize), n = (int) Math.min(Math.min(len, blockSize - o), size - pos);
                if (!(cipher != null ? clearBlock(b, o, buf, off, n) : readBlock(b, o, buf, off, n))) {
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
            in.read(pos, buf, off, n);
        }

        byte[] readAt(long pos, int n) throws IOException {
            byte[] b = new byte[n];
            readAt(pos, b, 0, n);
            return b;
        }

        @Override public void close() throws IOException {
            raf.close();
            in.close();
            if (rw != null) rw.close();
            if (parent != null) parent.close();
        }

        String parentNote() { return parent == null ? "" : Lang.t(", disque de différences de ") + parent.description(); }
    }

    /** Opens the parent disk of a differencing disk, in any recognized format. */
    static DiskImage openParent(File p, int depth) throws IOException {
        if (p == null || !p.isFile()) throw new IOException(Lang.t("disque parent introuvable") + (p == null ? "" : Lang.t(" : ") + p));
        DiskImage d = open(p, depth + 1);
        if (d == null) d = Vmdk.probe(p, depth + 1);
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
                cipher = Secret.vdi(f);
                ok = true;
            } finally {
                if (!ok) close();
            }
        }

        /** VirtualBox finds the parent by its identifier: it is looked for among the neighbouring VDIs. */
        private static File findVdi(File child, byte[] uuid) throws IOException {
            File dir = child.getAbsoluteFile().getParentFile();
            File[] dirs = { dir, dir.getParentFile(), Input.file(dir, "Snapshots"),
                    dir.getParentFile() == null ? null : Input.file(dir.getParentFile(), "Snapshots") };
            for (File d : dirs) {
                File[] list = d == null ? null : d.listFiles();
                if (list == null) continue;
                for (File c : list) {
                    if (!c.getName().toLowerCase(Locale.ROOT).endsWith(".vdi") || c.equals(child)) continue;
                    Input r = Input.open(c);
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

        /** The bitmaps of a differencing disk are kept in a list that reading reorders. */
        @Override boolean shared() { return type != 4; }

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
                if (!ok) close();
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
                if (!c.isAbsolute() || !c.isFile()) c = Input.file(dir, path.replace('\\', '/').replaceFirst("^\\./", ""));
                if (!c.isFile()) c = Input.file(dir, new File(path.replace('\\', '/')).getName());
                if (c.isFile()) return c;
            }
            String name = new String(dh, 64, 512, StandardCharsets.UTF_16BE).replace('\u0000', ' ').trim();
            File c = Input.file(dir, new File(name.replace('\\', '/')).getName());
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
                SECTOR_SIZE = "8141BF1D-A96F-4709-BA47-F233A8FAAB5F", PARENT = "A8D35F2D-B30B-454D-ABF7-D3D84834AB0C";
        private final long[] bat;
        private final long chunkRatio;
        private final int sectorSize;
        /** The disk was not closed properly: its last table changes are only in its log. */
        private final boolean pendingLog;
        private final MoreDisks.Recent<byte[]> maps = new MoreDisks.Recent<byte[]>(64);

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
                byte[] locator = null;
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
                    } else if (g.equals(PARENT)) {
                        locator = readAt(off, (int) Math.min(Bin.u32(m, o + 20), 1 << 20));
                    }
                }
                if (blockSize <= 0 || size <= 0) throw new IOException(Lang.t("métadonnées VHDX incomplètes"));
                sectorSize = sector;
                chunkRatio = (1L << 23) * sector / blockSize;
                long last = -1;
                boolean log = false;
                for (long at : new long[] { 64 << 10, 128 << 10 }) {
                    byte[] hd = readAt(at, 80);
                    if (!Bin.latin1(hd, 0, 4).equals("head") || Bin.u64(hd, 8) <= last) continue;
                    last = Bin.u64(hd, 8);
                    log = Bin.u64(hd, 48) != 0 || Bin.u64(hd, 56) != 0;
                }
                pendingLog = log;
                if ((flags & 2) != 0) parent = openParent(parentFile(f, locator), depth);
                byte[] b = readAt(batOff, (int) batLen);
                bat = new long[(int) (batLen / 8)];
                for (int i = 0; i < bat.length; i++) bat[i] = Bin.u64(b, 8 * i);
                ok = true;
            } finally {
                if (!ok) close();
            }
        }

        @Override boolean readBlock(long b, int off, byte[] buf, int bo, int n) throws IOException {
            long idx = b + b / chunkRatio;
            long e = idx < bat.length ? bat[(int) idx] : 0;
            int state = (int) (e & 7);
            long at = ((e >>> 20) << 20) + off;
            if (state == 6 || (state == 7 && parent == null)) {
                readAt(at, buf, bo, n);
                return true;
            }
            if (state == 0 && parent != null) return false;
            if (state != 7) {
                Arrays.fill(buf, bo, bo + n, (byte) 0);
                return true;
            }
            // A block changed in part: one bit per sector, in a separate block, says whether it is here or in the parent.
            long pos = b * blockSize + off, mapEntry = (b / chunkRatio + 1) * chunkRatio + b / chunkRatio;
            long m = mapEntry < bat.length ? bat[(int) mapEntry] : 0;
            if ((m & 7) != 6) return false;
            while (n > 0) {
                long s = pos / sectorSize % (1L << 23), piece = (m >>> 20 << 20) + s / 8 / 4096 * 4096;
                byte[] map = maps.get(piece);
                if (map == null) maps.put(piece, map = readAt(piece, 4096));
                boolean here = (map[(int) (s / 8 % 4096)] & 1 << (s & 7)) != 0;
                int k = (int) Math.min(n, sectorSize - pos % sectorSize);
                if (here) readAt(at, buf, bo, k);
                else parent.read(pos, buf, bo, k);
                pos += k;
                at += k;
                bo += k;
                n -= k;
            }
            return true;
        }

        /** The parent named in the disk: a relative path, then a full Windows path; failing that, the same name next to it. */
        private static File parentFile(File child, byte[] l) throws IOException {
            String shown = "";
            if (l != null && l.length >= 20) {
                Map<String, String> v = new LinkedHashMap<String, String>();
                int n = Bin.u16(l, 18);
                for (int i = 0; i < n && 32 + 12 * i <= l.length; i++) {
                    int o = 20 + 12 * i, key = Bin.i32(l, o), val = Bin.i32(l, o + 4), kl = Bin.u16(l, o + 8), vl = Bin.u16(l, o + 10);
                    if (key < 0 || val < 0 || key + kl > l.length || val + vl > l.length) continue;
                    v.put(new String(l, key, kl, StandardCharsets.UTF_16LE), new String(l, val, vl, StandardCharsets.UTF_16LE));
                }
                File dir = child.getAbsoluteFile().getParentFile();
                for (String k : new String[] { "relative_path", "absolute_win32_path", "volume_path" }) {
                    String p = v.get(k);
                    if (p == null) continue;
                    String path = p.replace('\\', '/');
                    if (shown.isEmpty()) shown = path.substring(path.lastIndexOf('/') + 1);
                    for (File f : new File[] { new File(path), Input.file(dir, path), Input.file(dir, path.substring(path.lastIndexOf('/') + 1)) })
                        if (f.isFile() && !f.getCanonicalFile().equals(child.getCanonicalFile())) return f;
                }
            }
            throw new IOException(Lang.t("disque parent du VHDX « ") + child.getName() + Lang.t(" » introuvable : ") + shown);
        }

        @Override public String description() {
            return file.getName() + Lang.t(" (VHDX, disque de ") + Bin.size(size) + (pendingLog ? Lang.t(", journal non rejoué") : "") + parentNote() + ")";
        }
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
        private final MoreDisks.Recent<byte[]> tables = new MoreDisks.Recent<byte[]>(64), plain = new MoreDisks.Recent<byte[]>(32);
        /** The separate file that holds the data, when there is one; null: this file. */
        private Handles dataFile;

        Qcow2(File f, int depth) throws IOException {
            super(f);
            boolean ok = false;
            try {
                byte[] h = readAt(0, 512);
                version = (int) be32(h, 4);
                long backOff = be64(h, 8);
                int backLen = (int) be32(h, 16), bits = (int) be32(h, 20);
                size = be64(h, 24);
                if (bits < 9 || bits > 21) throw new IOException(Lang.t("en-tête QCOW2 invalide"));
                blockSize = 1 << bits;
                int l1Size = (int) be32(h, 36);
                long l1Off = be64(h, 40);
                long incompat = version >= 3 ? be64(h, 72) : 0;
                int ctype = (incompat & 8) != 0 && version >= 3 && be32(h, 100) > 104 ? h[104] & 0xFF : 0;
                if (ctype > 1) throw new IOException(Lang.t("image QCOW2 compressée par une méthode inconnue (") + ctype + ")");
                zstd = ctype == 1;
                extendedL2 = (incompat & 16) != 0;
                l2Entries = blockSize / (extendedL2 ? 16 : 8);
                if ((incompat & 4) != 0) dataFile = new Handles(dataFile(f, h));
                if (be32(h, 32) != 0) decipher(f, h);
                byte[] t = readAt(l1Off, 8 * l1Size);
                l1 = new long[l1Size];
                for (int i = 0; i < l1Size; i++) l1[i] = be64(t, 8 * i) & 0x00FFFFFFFFFFFE00L;
                if (backOff != 0 && backLen > 0 && backLen < 4096) {
                    String name = new String(readAt(backOff, backLen), StandardCharsets.UTF_8);
                    File p = new File(name);
                    if (!p.isAbsolute()) p = Input.file(f.getAbsoluteFile().getParentFile(), name);
                    parent = openParent(p, depth);
                }
                ok = true;
            } finally {
                if (!ok) close();
            }
        }

        @Override boolean readBlock(long b, int off, byte[] buf, int bo, int n) throws IOException {
            int i1 = (int) (b / l2Entries), i2 = (int) (b % l2Entries);
            if (i1 >= l1.length || l1[i1] == 0) return false;
            byte[] l2 = tables.get(l1[i1]);
            if (l2 == null) tables.put(l1[i1], l2 = readAt(l1[i1], blockSize));
            long e = be64(l2, (extendedL2 ? 16 : 8) * i2);
            if ((e & (1L << 62)) != 0) {
                // Compressed cluster: position and number of 512-byte sectors packed into the entry.
                int x = 62 - (Integer.numberOfTrailingZeros(blockSize) - 8);
                long hostOff = e & ((1L << x) - 1);
                long sectors = ((e >>> x) & ((1L << (Integer.numberOfTrailingZeros(blockSize) - 8)) - 1)) + 1;
                byte[] d = plain.get(hostOff);
                if (d == null) {
                    byte[] c = readAt(hostOff, (int) Math.min(sectors * 512 - (hostOff & 511), raf.length() - hostOff));
                    d = zstd ? Arrays.copyOf(Zstd.decompressFirst(c, 0, c.length, blockSize), blockSize) : MoreDisks.inflate(c, blockSize);
                    plain.put(hostOff, d);
                }
                System.arraycopy(d, off, buf, bo, n);
                return true;
            }
            long host = e & 0x00FFFFFFFFFFFE00L;
            // With a separate data file, position 0 is a valid one: the entry's high bit tells it from a missing cluster.
            boolean there = host != 0 || (dataFile != null && e < 0);
            if (extendedL2) {
                // The cluster is cut into 32: 32 bits say which parts are stored, 32 others which ones are all zeros.
                long map = be64(l2, 16 * i2 + 8), pos = b * blockSize + off;
                int part = blockSize / 32;
                while (n > 0) {
                    int s = off / part, k = Math.min(n, part - off % part);
                    if ((map >>> 32 + s & 1) != 0) Arrays.fill(buf, bo, bo + k, (byte) 0);
                    else if ((map >>> s & 1) != 0 && there) data(host + off, buf, bo, k);
                    else if (parent != null) parent.read(pos, buf, bo, k);
                    else Arrays.fill(buf, bo, bo + k, (byte) 0);
                    off += k;
                    pos += k;
                    bo += k;
                    n -= k;
                }
                return true;
            }
            if (version >= 3 && (e & 1) != 0) {
                Arrays.fill(buf, bo, bo + n, (byte) 0);
                return true;
            }
            if (!there) return false;
            data(host + off, buf, bo, n);
            return true;
        }

        private void data(long pos, byte[] buf, int off, int n) throws IOException {
            if (byPlace != null && (pos % 512 != 0 || n % 512 != 0)) {
                byte[] t = new byte[(int) ((pos + n + 511) / 512 * 512 - pos / 512 * 512)];
                data(pos / 512 * 512, t, 0, t.length);
                System.arraycopy(t, (int) (pos % 512), buf, off, n);
                return;
            }
            if (dataFile != null) dataFile.read(pos, buf, off, n);
            else readAt(pos, buf, off, n);
            if (byPlace != null) byPlace.decrypt(buf, off, n, pos / 512);
        }

        /** For LUKS inside QCOW2: the sector number is that of the place in the file, not that of the disk. */
        private VolumeCipher byPlace;

        private void decipher(File f, byte[] h) throws IOException {
            String what = Lang.t("Image QCOW2");
            byte[] password = Secret.ask(what);
            if (be32(h, 32) == 1) {
                // The old way of QEMU: the first 16 bytes of the password are the key, and nothing tells whether it is right.
                cipher = VolumeCipher.linuxCbc(Arrays.copyOf(password, 16), 512, 1, true, null);
                return;
            }
            if (be32(h, 32) != 2) throw new IOException(Lang.t("chiffrement QCOW2 inconnu"));
            byte[] x = extension(h, 0x0537BE77);
            if (x == null || x.length < 16) throw new IOException(Lang.t("en-tête QCOW2 invalide"));
            DiskImage raw = new Raw(f, 0, raf.length());
            try {
                byPlace = Luks.open(raw, be64(x, 0), password);
            } finally {
                raw.close();
            }
            if (byPlace == null) throw Secret.refused(what);
        }

        /** The contents of a header extension, or null. */
        private byte[] extension(byte[] h, int wanted) throws IOException {
            long at = version >= 3 ? be32(h, 100) : 72;
            for (int guard = 0; guard < 64 && at + 8 <= blockSize; guard++) {
                byte[] x = readAt(at, 8);
                long type = be32(x, 0), len = be32(x, 4);
                if (type == 0) break;
                if ((int) type == wanted && len < 4096) return readAt(at + 8, (int) len);
                at += 8 + (len + 7) / 8 * 8;
            }
            return null;
        }

        /** The data file, named in an extension of the header. */
        private File dataFile(File f, byte[] h) throws IOException {
            long at = be32(h, 100);
            for (int guard = 0; guard < 64 && at + 8 <= blockSize; guard++) {
                byte[] x = readAt(at, 8);
                long type = be32(x, 0), len = be32(x, 4);
                if (type == 0) break;
                if (type == 0x44415441 && len < 4096) {
                    String name = new String(readAt(at + 8, (int) len), StandardCharsets.UTF_8);
                    File dir = f.getAbsoluteFile().getParentFile();
                    for (File d : new File[] { new File(name), Input.file(dir, name), Input.file(dir, new File(name).getName()) }) if (d.isFile()) return d;
                    throw new IOException(Lang.t("fichier de données de l'image QCOW2 introuvable : ") + name);
                }
                at += 8 + (len + 7) / 8 * 8;
            }
            throw new IOException(Lang.t("en-tête QCOW2 invalide"));
        }

        @Override public void close() throws IOException {
            super.close();
            if (dataFile != null) dataFile.close();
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
                if (!ok) close();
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
