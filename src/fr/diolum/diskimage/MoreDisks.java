package fr.diolum.diskimage;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Less common virtual disks: QCOW version 1 and QED (older QEMU), ASIF (Apple's sparse images since macOS 26) and the
 * "sparse" images of Android phones (fastboot).
 */
final class MoreDisks {
    private MoreDisks() { }

    static DiskImage open(File f, byte[] head, int depth) throws IOException {
        String m = Bin.latin1(head, 0, 4);
        if (m.equals("QFI\u00fb") && Bin.be32(head, 4) == 1) return new Qcow1(f, depth);
        if (m.equals("QED\0")) return new Qed(f, depth);
        if (m.equals("shdw") && Bin.be32(head, 64) >= 512) return new Asif(f);
        if (Bin.u32(head, 0) == 0xED26FF3AL && Bin.u16(head, 4) == 1) return new AndroidSparse(f);
        return null;
    }

    /** The disk an image is based on, named in it (relative to the image's folder), or null. */
    static DiskImage backing(File f, String name, int depth) throws IOException {
        if (name.isEmpty()) return null;
        File p = new File(name);
        if (!p.isAbsolute() || !p.isFile()) {
            File dir = f.getAbsoluteFile().getParentFile(), q = Input.file(dir, name);
            p = q.isFile() ? q : Input.file(dir, p.getName());
        }
        return VirtualDisks.openParent(p, depth);
    }

    static byte[] inflate(byte[] in, int size) throws IOException {
        byte[] out = new byte[size];
        Inflater inf = new Inflater(true);
        try {
            inf.setInput(in);
            int got = 0;
            while (got < size && !inf.finished()) {
                int k = inf.inflate(out, got, size - got);
                if (k == 0 && (inf.needsInput() || inf.needsDictionary())) break;
                got += k;
            }
        } catch (DataFormatException e) {
            throw new IOException(Lang.t("cluster QCOW2 compressé endommagé"));
        } finally {
            inf.end();
        }
        return out;
    }

    /** A few tables or decompressed blocks kept for the next reads, by their position in the file. */
    static final class Recent<T> {
        private final Map<Long, T> map;

        Recent(final int most) {
            map = new LinkedHashMap<Long, T>(16, 0.75f, true) {
                private static final long serialVersionUID = 1L;

                @Override protected boolean removeEldestEntry(Map.Entry<Long, T> e) { return size() > most; }
            };
        }

        synchronized T get(long key) { return map.get(key); }

        synchronized void put(long key, T value) { map.put(key, value); }
    }

    // ---------------------------------------------------------------- QCOW 1

    private static final class Qcow1 extends VirtualDisks.Blocked {
        private final long[] l1;
        private final int perTable, bits;
        private final Recent<byte[]> tables = new Recent<byte[]>(64), plain = new Recent<byte[]>(32);

        Qcow1(File f, int depth) throws IOException {
            super(f);
            boolean ok = false;
            try {
                byte[] h = readAt(0, 48);
                size = Bin.be64(h, 24);
                bits = h[32];
                int l2bits = h[33];
                if (Bin.be32(h, 36) != 0) cipher = VolumeCipher.linuxCbc(java.util.Arrays.copyOf(Secret.ask(Lang.t("Image QCOW")), 16), 512, 1, true, null);
                if (bits < 9 || bits > 16 || l2bits < 6 || l2bits > 13 || size <= 0) throw new IOException(Lang.t("en-tête QCOW invalide"));
                blockSize = 1 << bits;
                perTable = 1 << l2bits;
                int n = (int) ((size + ((long) blockSize << l2bits) - 1) >> bits + l2bits);
                byte[] t = readAt(Bin.be64(h, 40), 8 * n);
                l1 = new long[n];
                for (int i = 0; i < n; i++) l1[i] = Bin.be64(t, 8 * i);
                long at = Bin.be64(h, 8);
                int len = (int) Bin.be32(h, 16);
                if (at != 0 && len > 0 && len < 4096) parent = backing(f, new String(readAt(at, len), StandardCharsets.UTF_8), depth);
                ok = true;
            } finally {
                if (!ok) close();
            }
        }

        @Override boolean readBlock(long b, int off, byte[] buf, int bo, int n) throws IOException {
            int i = (int) (b / perTable);
            if (i >= l1.length || l1[i] == 0) return false;
            byte[] t = tables.get(l1[i]);
            if (t == null) tables.put(l1[i], t = readAt(l1[i], 8 * perTable));
            long e = Bin.be64(t, 8 * (int) (b % perTable));
            if (e == 0) return false;
            if (e > 0) {
                readAt(e + off, buf, bo, n);
                return true;
            }
            // Compressed: the high bits give the length, the others the position.
            byte[] d = plain.get(e);
            if (d == null) {
                long at = e & (1L << 63 - bits) - 1;
                int len = (int) (e >> 63 - bits & blockSize - 1);
                plain.put(e, d = inflate(readAt(at, len), blockSize));
            }
            System.arraycopy(d, off, buf, bo, n);
            return true;
        }

        @Override public String description() { return file.getName() + Lang.t(" (QCOW version 1, disque de ") + Bin.size(size) + parentNote() + ")"; }
    }

    // ---------------------------------------------------------------- QED

    private static final class Qed extends VirtualDisks.Blocked {
        private final int perTable;
        private final long root;
        private final Recent<byte[]> tables = new Recent<byte[]>(64);

        Qed(File f, int depth) throws IOException {
            super(f);
            boolean ok = false;
            try {
                byte[] h = readAt(0, 64);
                blockSize = Bin.i32(h, 4);
                int clusters = Bin.i32(h, 8);
                size = Bin.u64(h, 48);
                root = Bin.u64(h, 40);
                if (blockSize < 4096 || blockSize > (64 << 20) || clusters < 1 || clusters > 16 || size <= 0) throw new IOException(Lang.t("en-tête QED invalide"));
                perTable = blockSize / 8 * clusters;
                int at = Bin.i32(h, 56), len = Bin.i32(h, 60);
                if ((Bin.u64(h, 16) & 1) != 0 && len > 0 && len < 4096) parent = backing(f, new String(readAt(at, len), StandardCharsets.UTF_8), depth);
                ok = true;
            } finally {
                if (!ok) close();
            }
        }

        private long entry(long table, long i) throws IOException {
            // Tables can be large (a quarter of a megabyte): they are kept by pieces of 4 KB.
            long at = table + i * 8 / 4096 * 4096;
            byte[] t = tables.get(at);
            if (t == null) tables.put(at, t = readAt(at, 4096));
            return Bin.u64(t, (int) (i * 8 % 4096));
        }

        @Override boolean readBlock(long b, int off, byte[] buf, int bo, int n) throws IOException {
            long table = b / perTable < perTable ? entry(root, b / perTable) : 0;
            if (table == 0) return false;
            long e = entry(table, b % perTable);
            if (e == 0) return false;
            if (e == 1) Arrays.fill(buf, bo, bo + n, (byte) 0);
            else readAt(e + off, buf, bo, n);
            return true;
        }

        @Override public String description() { return file.getName() + Lang.t(" (QED, disque de ") + Bin.size(size) + parentNote() + ")"; }
    }

    // ---------------------------------------------------------------- ASIF

    /**
     * Apple Sparse Image Format: a directory, in two copies of which the latest is current, points to tables, which point
     * to chunks of 1 MB. One entry of the tables out of so many is not a chunk of the disk, and is skipped.
     */
    private static final class Asif extends VirtualDisks.Blocked {
        private final long[] directory;
        private final int perTable, usable, group;
        private final Recent<byte[]> tables = new Recent<byte[]>(16);

        Asif(File f) throws IOException {
            super(f);
            boolean ok = false;
            try {
                byte[] h = readAt(0, 128);
                blockSize = (int) Bin.be32(h, 64);
                int sector = Bin.u16be(h, 68);
                if (blockSize < 4096 || blockSize > (64 << 20) || sector < 512 || blockSize % sector != 0) throw new IOException(Lang.t("en-tête ASIF invalide"));
                size = Bin.be64(h, 48) * sector;
                long max = Bin.be64(h, 56) * sector;
                group = Math.max(1, 4 * sector);
                int all = blockSize / 8;
                perTable = all - all % (group + 1);
                usable = perTable - (group + perTable) / (group + 1);
                long span = (long) usable * blockSize;
                int n = (int) Math.min(1 << 20, (max + span - 1) / span);
                byte[] a = readAt(Bin.be64(h, 16), 8), b = readAt(Bin.be64(h, 24), 8);
                long at = Bin.be64(b, 0) > Bin.be64(a, 0) ? Bin.be64(h, 24) : Bin.be64(h, 16);
                byte[] d = readAt(at + 8, 8 * n);
                directory = new long[n];
                for (int i = 0; i < n; i++) directory[i] = Bin.be64(d, 8 * i) & 0x7FFFFFFFFFFFFFL;
                if (size <= 0) throw new IOException(Lang.t("en-tête ASIF invalide"));
                ok = true;
            } finally {
                if (!ok) close();
            }
        }

        @Override boolean readBlock(long b, int off, byte[] buf, int bo, int n) throws IOException {
            int i = (int) (b / usable), k = (int) (b % usable);
            if (i >= directory.length || directory[i] == 0) return false;
            byte[] t = tables.get(directory[i]);
            if (t == null) tables.put(directory[i], t = readAt(directory[i] * blockSize, 8 * perTable));
            long e = Bin.be64(t, 8 * (k + k / group)) & 0x7FFFFFFFFFFFFFL;
            if (e == 0) return false;
            readAt(e * blockSize + off, buf, bo, n);
            return true;
        }

        @Override public String description() { return file.getName() + Lang.t(" (image ASIF Apple, disque de ") + Bin.size(size) + ")"; }
    }

    // ---------------------------------------------------------------- Android

    /** The "sparse" form in which phone systems are flashed: chunks stored, filled with a repeated value, or skipped. */
    private static final class AndroidSparse extends DiskImage {
        private final File file;
        private final Handles in;
        private final long[] from, at;
        private final int[] fill;
        private final long size;
        private int count;

        AndroidSparse(File f) throws IOException {
            file = f;
            in = new Handles(f);
            boolean ok = false;
            try {
                byte[] h = new byte[28];
                in.read(0, h, 0, 28);
                int head = Bin.u16(h, 8), chunkHead = Bin.u16(h, 10), n = Bin.i32(h, 20);
                long block = Bin.u32(h, 12);
                if (head < 28 || chunkHead < 12 || block < 512 || block > (1 << 20) || n < 0 || n > (64 << 20)) throw new IOException(Lang.t("en-tête d'image Android invalide"));
                size = Bin.u32(h, 16) * block;
                from = new long[n + 1];
                at = new long[n + 1];
                fill = new int[n + 1];
                long p = head, out = 0;
                byte[] c = new byte[16];
                for (int i = 0; i < n; i++) {
                    in.read(p, c, 0, 12);
                    int type = Bin.u16(c, 0);
                    long blocks = Bin.u32(c, 4), total = Bin.u32(c, 8);
                    if (type != 0xCAC4) {
                        from[count] = out;
                        if (type == 0xCAC1) {
                            at[count] = p + chunkHead;
                        } else if (type == 0xCAC2) {
                            in.read(p + chunkHead, c, 12, 4);
                            fill[count] = Bin.i32(c, 12);
                        } else if (type != 0xCAC3) {
                            throw new IOException(Lang.t("en-tête d'image Android invalide"));
                        }
                        count++;
                        out += blocks * block;
                    }
                    p += total;
                }
                from[count] = Math.max(out, size);
                ok = true;
            } finally {
                if (!ok) in.close();
            }
        }

        @Override public long size() { return size; }

        @Override public String description() { return file.getName() + Lang.t(" (image Android « sparse », ") + Bin.size(size) + ")"; }

        @Override public void close() throws IOException { in.close(); }

        @Override public void read(long pos, byte[] buf, int off, int len) throws IOException {
            while (len > 0) {
                if (pos < 0 || pos >= size) {
                    Arrays.fill(buf, off, off + len, (byte) 0);
                    return;
                }
                int i = Arrays.binarySearch(from, 0, count, pos);
                if (i < 0) i = -i - 2;
                while (i + 1 < count && from[i + 1] <= pos) i++;
                int n = (int) Math.min(len, Math.min(size, from[i + 1]) - pos);
                if (at[i] != 0) in.read(at[i] + pos - from[i], buf, off, n);
                else if (fill[i] == 0) Arrays.fill(buf, off, off + n, (byte) 0);
                else for (int k = 0; k < n; k++) buf[off + k] = (byte) (fill[i] >>> 8 * (int) (pos + k & 3));
                pos += n;
                off += n;
                len -= n;
            }
        }
    }
}
