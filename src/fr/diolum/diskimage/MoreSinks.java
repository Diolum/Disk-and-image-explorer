package fr.diolum.diskimage;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.zip.Adler32;
import java.util.zip.CRC32;
import java.util.zip.Deflater;

/**
 * More formats to write a disk image to: QCOW2 (QEMU), VHDX (Hyper-V), E01 (EnCase, compressed and with its own sums), a
 * compressed raw image, and a raw image cut into pieces that fit on a FAT32 drive.
 */
final class MoreSinks {
    private MoreSinks() { }

    private static void text(byte[] b, int o, String s) {
        byte[] t = s.getBytes(StandardCharsets.ISO_8859_1);
        System.arraycopy(t, 0, b, o, t.length);
    }

    private static void be32(byte[] b, int o, long v) { for (int i = 0; i < 4; i++) b[o + i] = (byte) (v >> 24 - 8 * i); }

    private static void be64(byte[] b, int o, long v) { for (int i = 0; i < 8; i++) b[o + i] = (byte) (v >> 56 - 8 * i); }

    /** The next file of a former image would be read as the rest of the new one. */
    private static void free(File next) throws IOException {
        if (next.exists()) throw new IOException(Lang.t("la suite d'une ancienne image est au même endroit : supprimer ") + next.getName() + Lang.t(" et les suivants, ou choisir un autre nom"));
    }

    // ---------------------------------------------------------------- QCOW2

    /** QCOW2 version 3, clusters of 64 KB. The index of each 512 MB is written as soon as they have gone by. */
    static final class Qcow2 implements Imager.Sink {
        private static final int CLUSTER = 1 << 16, PER = CLUSTER / 8;
        private final RandomAccessFile w;
        private final long size;
        private final long[] l1;
        private final byte[] l2 = new byte[CLUSTER];
        private final byte[] pad = new byte[CLUSTER];
        private long region = -1, next;
        private boolean used;

        Qcow2(RandomAccessFile w, long size) throws IOException {
            this.w = w;
            this.size = size;
            l1 = new long[(int) ((size + (long) CLUSTER * PER - 1) / ((long) CLUSTER * PER))];
            next = 1 + clusters(8L * l1.length);
            w.setLength(next * CLUSTER);
        }

        private static long clusters(long bytes) { return (bytes + CLUSTER - 1) / CLUSTER; }

        private void flush() throws IOException {
            if (used) {
                w.seek(next * CLUSTER);
                w.write(l2);
                l1[(int) region] = next++ * CLUSTER | 1L << 63;
                Arrays.fill(l2, (byte) 0);
            }
            used = false;
        }

        @Override public long write(long pos, byte[] b, int n) throws IOException {
            long stored = 0;
            for (int o = 0; o < n; o += CLUSTER) {
                int k = Math.min(CLUSTER, n - o);
                if (Imager.zero(b, o, k)) continue;
                long c = (pos + o) / CLUSTER;
                if (c / PER != region) {
                    flush();
                    region = c / PER;
                }
                w.seek(next * CLUSTER);
                w.write(b, o, k);
                if (k < CLUSTER) w.write(pad, 0, CLUSTER - k);
                be64(l2, (int) (c % PER) * 8, next++ * CLUSTER | 1L << 63);
                used = true;
                stored += k;
            }
            return stored;
        }

        @Override public void finish(byte[] md5) throws IOException {
            flush();
            // Every cluster of the file is used once, those that hold these counts included.
            long blocks = 0, table = 0, total;
            while (true) {
                total = next + table + blocks;
                long b = (total + CLUSTER / 2 - 1) / (CLUSTER / 2), t = clusters(8 * b);
                if (b == blocks && t == table) break;
                blocks = b;
                table = t;
            }
            byte[] t = new byte[(int) table * CLUSTER];
            for (int i = 0; i < blocks; i++) be64(t, 8 * i, (next + table + i) * CLUSTER);
            w.seek(next * CLUSTER);
            w.write(t);
            byte[] one = new byte[CLUSTER];
            for (long i = 0; i < blocks; i++) {
                Arrays.fill(one, (byte) 0);
                long left = Math.min(CLUSTER / 2, total - i * (CLUSTER / 2));
                for (int k = 0; k < left; k++) one[2 * k + 1] = 1;
                w.write(one);
            }
            byte[] l = new byte[(int) clusters(8L * l1.length) * CLUSTER];
            for (int i = 0; i < l1.length; i++) be64(l, 8 * i, l1[i]);
            w.seek(CLUSTER);
            w.write(l);
            byte[] h = new byte[112];
            text(h, 0, "QFI\u00FB");
            be32(h, 4, 3);
            be32(h, 20, 16);
            be64(h, 24, size);
            be32(h, 36, l1.length);
            be64(h, 40, CLUSTER);
            be64(h, 48, next * CLUSTER);
            be32(h, 56, table);
            be32(h, 96, 4);
            be32(h, 100, 104);
            w.seek(0);
            w.write(h);
        }
    }

    // ---------------------------------------------------------------- VHDX

    /** A dynamic VHDX with 2 MB blocks: two headers, two region tables, an empty log, metadata, block table, then the blocks. */
    static final class Vhdx implements Imager.Sink {
        private static final int MB = 1 << 20, BLOCK = 2 << 20;
        private final RandomAccessFile w;
        private final long size, ratio = (1L << 23) * 512 / BLOCK;
        private final long[] bat;
        private final long batBytes;
        private long next;

        Vhdx(RandomAccessFile w, long size) throws IOException {
            this.w = w;
            this.size = size;
            long blocks = (size + BLOCK - 1) / BLOCK;
            bat = new long[(int) (blocks + (blocks - 1) / ratio)];
            batBytes = (8L * bat.length + MB - 1) / MB * MB;
            next = 3L * MB + batBytes;
            w.setLength(next);
        }

        @Override public long write(long pos, byte[] b, int n) throws IOException {
            if (Imager.zero(b, 0, n)) return 0;
            w.seek(next);
            w.write(b, 0, n);
            if (n < BLOCK) w.write(new byte[BLOCK - n]);
            long i = pos / BLOCK;
            bat[(int) (i + i / ratio)] = next | 6;
            next += BLOCK;
            return n;
        }

        private static void guid(byte[] b, int o, String s) {
            UUID u = UUID.fromString(s);
            long hi = u.getMostSignificantBits(), lo = u.getLeastSignificantBits();
            Bin.p32(b, o, hi >>> 32);
            Bin.p16(b, o + 4, (int) (hi >>> 16) & 0xFFFF);
            Bin.p16(b, o + 6, (int) hi & 0xFFFF);
            be64(b, o + 8, lo);
        }

        private static final int[] CRC = new int[256];

        static {
            for (int i = 0; i < 256; i++) {
                int c = i;
                for (int k = 0; k < 8; k++) c = c >>> 1 ^ ((c & 1) != 0 ? 0x82F63B78 : 0);
                CRC[i] = c;
            }
        }

        private static void seal(byte[] b) {
            int c = -1;
            for (byte x : b) c = c >>> 8 ^ CRC[(c ^ x) & 0xFF];
            Bin.p32(b, 4, ~c);
        }

        private void at(long pos, byte[] b) throws IOException {
            w.seek(pos);
            w.write(b);
        }

        @Override public void finish(byte[] md5) throws IOException {
            byte[] id = new byte[520];
            text(id, 0, "vhdxfile");
            byte[] who = (Main.NAME + " " + Main.VERSION).getBytes(StandardCharsets.UTF_16LE);
            System.arraycopy(who, 0, id, 8, who.length);
            at(0, id);
            String file = UUID.randomUUID().toString(), data = UUID.randomUUID().toString();
            for (int i = 0; i < 2; i++) {
                byte[] h = new byte[4096];
                text(h, 0, "head");
                Bin.p64(h, 8, i + 1);
                guid(h, 16, file);
                guid(h, 32, data);
                Bin.p16(h, 66, 1);
                Bin.p32(h, 68, MB);
                Bin.p64(h, 72, MB);
                seal(h);
                at(65536L * (1 + i), h);
                byte[] r = new byte[65536];
                text(r, 0, "regi");
                Bin.p32(r, 8, 2);
                guid(r, 16, "2DC27766-F623-4200-9D64-115E9BFD4A08");
                Bin.p64(r, 32, 3L * MB);
                Bin.p32(r, 40, batBytes);
                Bin.p32(r, 44, 1);
                guid(r, 48, "8B7CA206-4790-4B9A-B8FE-575F050F886E");
                Bin.p64(r, 64, 2L * MB);
                Bin.p32(r, 72, MB);
                Bin.p32(r, 76, 1);
                seal(r);
                at(65536L * (3 + i), r);
            }
            byte[] m = new byte[65536 + 64];
            text(m, 0, "metadata");
            Bin.p16(m, 10, 5);
            String[] names = { "CAA16737-FA36-4D43-B3B6-33F0AA44E76B", "2FA54224-CD1B-4876-B211-5DBED83BF4B8", "BECA12AB-B2E6-4523-93EF-C309E000C746",
                    "8141BF1D-A96F-4709-BA47-F233A8FAAB5F", "CDA348C7-445D-4471-9CC9-E9885251C556" };
            int[] lengths = { 8, 8, 16, 4, 4 };
            int o = 65536;
            for (int i = 0; i < 5; i++) {
                guid(m, 32 + 32 * i, names[i]);
                Bin.p32(m, 48 + 32 * i, o);
                Bin.p32(m, 52 + 32 * i, lengths[i]);
                Bin.p32(m, 56 + 32 * i, i == 0 ? 4 : 6);
                if (i == 0) Bin.p32(m, o, BLOCK);
                else if (i == 1) Bin.p64(m, o, size);
                else if (i == 2) guid(m, o, UUID.randomUUID().toString());
                else Bin.p32(m, o, i == 3 ? 512 : 4096);
                o += lengths[i];
            }
            at(2L * MB, m);
            byte[] t = new byte[8 * bat.length];
            for (int i = 0; i < bat.length; i++) Bin.p64(t, 8 * i, bat[i]);
            at(3L * MB, t);
        }
    }

    // ---------------------------------------------------------------- several threads for the compression

    private static ExecutorService pool() { return Executors.newFixedThreadPool(Math.max(1, Ordered.threads()), Ordered.daemons("diskimage-compression")); }

    // ---------------------------------------------------------------- E01

    /**
     * EnCase images: chunks of 32 KB, compressed one by one, followed by the table of their positions. A new file starts
     * before 1.9 GB, which suits FAT32 as well.
     */
    static final class E01 implements Imager.Sink {
        private static final int CHUNK = 32768, PER_TABLE = 16375;
        static long segment = 1900L * 1000 * 1000;
        private final File first;
        private final long size, limit;
        private final ExecutorService pool = pool();
        private final List<File> files = new ArrayList<File>();
        private RandomAccessFile w;
        private long at, sectorsAt, written;
        private final int[] table = new int[PER_TABLE];
        private int count;
        private final byte[] volume;

        E01(RandomAccessFile w, File out, long size) throws IOException {
            this.w = w;
            this.size = size;
            first = out;
            free(part(2));
            files.add(out);
            limit = (size / (700 * segment) + 1) * segment;
            volume = volume();
            begin(1);
            byte[] h = header();
            section("header", h);
            section("header", h);
            section("volume", volume);
        }

        /** « disk.E02 » after « disk.E01 », then EAA, EAB... */
        private File part(int n) {
            String s = first.getPath(), base = s.substring(0, s.length() - 3);
            char e = s.charAt(s.length() - 3);
            boolean lower = Character.isLowerCase(e);
            if (n < 100) return new File(base + String.format("%c%02d", e, n));
            return new File(base + e + (char) ((lower ? 'a' : 'A') + (n - 100) / 26) + (char) ((lower ? 'a' : 'A') + (n - 100) % 26));
        }

        private void begin(int n) throws IOException {
            if (n > 1) {
                if (n >= 100 + 26 * 26) throw new IOException(Lang.t("disque trop grand pour ce format"));
                File f = part(n);
                files.add(f);
                w = new RandomAccessFile(f, "rw");
                w.setLength(0);
            }
            byte[] h = new byte[13];
            text(h, 0, "EVF\t\r\n\u00FF\u0000\u0001");
            Bin.p16(h, 9, n);
            w.seek(0);
            w.write(h);
            at = 13;
        }

        private static long adler(byte[] b, int off, int len) {
            Adler32 a = new Adler32();
            a.update(b, off, len);
            return a.getValue();
        }

        /** The 76 bytes that open a section; next: where the following one starts. */
        private void descriptor(String type, long place, long next, long length) throws IOException {
            byte[] d = new byte[76];
            text(d, 0, type);
            Bin.p64(d, 16, next);
            Bin.p64(d, 24, length);
            Bin.p32(d, 72, adler(d, 0, 72));
            w.seek(place);
            w.write(d);
        }

        private void section(String type, byte[] data) throws IOException {
            descriptor(type, at, at + 76 + data.length, 76 + data.length);
            w.write(data);
            at += 76 + data.length;
        }

        private byte[] header() throws IOException {
            String when = new java.text.SimpleDateFormat("yyyy M d H m s").format(new java.util.Date());
            String t = "1\r\nmain\r\nc\tn\ta\te\tt\tav\tov\tm\tu\tp\r\n\t\t\t\t\t" + Main.NAME + " " + Main.VERSION + "\t" + System.getProperty("os.name", "").replace('\t', ' ') + "\t" + when + "\t" + when + "\t0\r\n\r\n";
            Deflater z = new Deflater(9);
            z.setInput(t.getBytes(StandardCharsets.ISO_8859_1));
            z.finish();
            byte[] b = new byte[t.length() + 64];
            int n = z.deflate(b);
            z.end();
            return Arrays.copyOf(b, n);
        }

        private byte[] volume() {
            byte[] v = new byte[1052];
            v[0] = 1;
            Bin.p32(v, 4, (size + CHUNK - 1) / CHUNK);
            Bin.p32(v, 8, CHUNK / 512);
            Bin.p32(v, 12, 512);
            Bin.p64(v, 16, size / 512);
            v[36] = 1;
            v[52] = 1;
            Bin.p32(v, 56, CHUNK / 512);
            UUID u = UUID.randomUUID();
            be64(v, 64, u.getMostSignificantBits());
            be64(v, 72, u.getLeastSignificantBits());
            Bin.p32(v, 1048, adler(v, 0, 1048));
            return v;
        }

        private static final class Packed {
            final byte[] b;
            final int n;
            final boolean small;

            Packed(byte[] b, int n, boolean small) {
                this.b = b;
                this.n = n;
                this.small = small;
            }
        }

        private static Packed pack(byte[] b, int off, int n) {
            Deflater z = new Deflater(Deflater.DEFAULT_COMPRESSION);
            byte[] o = new byte[n + 4];
            z.setInput(b, off, n);
            z.finish();
            int k = 0;
            while (!z.finished() && k < n) k += z.deflate(o, k, n - k);
            boolean ok = z.finished();
            z.end();
            if (ok) return new Packed(o, k, true);
            System.arraycopy(b, off, o, 0, n);
            Bin.p32(o, n, adler(o, 0, n));
            return new Packed(o, n + 4, false);
        }

        @Override public long write(long pos, final byte[] b, int n) throws IOException {
            List<Future<Packed>> l = new ArrayList<Future<Packed>>();
            for (int o = 0; o < n; o += CHUNK) {
                final int off = o, k = Math.min(CHUNK, n - o);
                l.add(pool.submit(new Callable<Packed>() {
                    @Override public Packed call() { return pack(b, off, k); }
                }));
            }
            for (Future<Packed> f : l) {
                Packed p = Ordered.get(f);
                if (count == PER_TABLE || at + (count == 0 ? 0 : 76) + p.n + 400000 > limit) turn(at + p.n + 400000 > limit);
                if (count == 0) {
                    sectorsAt = at;
                    at += 76;
                    w.seek(at);
                }
                table[count++] = (int) (at - sectorsAt) | (p.small ? 0x80000000 : 0);
                w.write(p.b, 0, p.n);
                at += p.n;
            }
            return n;
        }

        /** Closes the current group of chunks with its two tables, and the file as well when it is full. */
        private void turn(boolean file) throws IOException {
            if (count > 0) {
                descriptor("sectors", sectorsAt, at, at - sectorsAt);
                byte[] t = new byte[24 + 4 * count + 4];
                Bin.p32(t, 0, count);
                Bin.p64(t, 8, sectorsAt);
                Bin.p32(t, 20, adler(t, 0, 20));
                for (int i = 0; i < count; i++) Bin.p32(t, 24 + 4 * i, table[i] & 0xFFFFFFFFL);
                Bin.p32(t, 24 + 4 * count, adler(t, 24, 4 * count));
                section("table", t);
                section("table2", t);
                count = 0;
            }
            if (!file) return;
            descriptor("next", at, at, 76);
            written += w.length();
            w.close();
            begin(files.size() + 1);
            section("data", volume);
        }

        @Override public void finish(byte[] md5) throws IOException {
            turn(false);
            byte[] h = new byte[36];
            System.arraycopy(md5, 0, h, 0, 16);
            Bin.p32(h, 32, adler(h, 0, 32));
            section("hash", h);
            descriptor("done", at, at, 76);
            written += w.length();
            if (files.size() > 1) w.close();
            pool.shutdown();
        }

        @Override public long fileBytes() { return written; }

        @Override public List<File> files() { return files; }

        @Override public void abort() {
            pool.shutdownNow();
            try {
                w.close();
            } catch (IOException e) {
                // the files are deleted next
            }
        }
    }

    // ---------------------------------------------------------------- compressed raw image

    /** A .gz file that any tool opens: the pieces are compressed side by side, then follow one another in a single stream. */
    static final class Gz implements Imager.Sink {
        private static final int PIECE = 1 << 18;
        private final RandomAccessFile w;
        private final ExecutorService pool = pool();
        private final CRC32 crc = new CRC32();
        private long total;

        Gz(RandomAccessFile w) throws IOException {
            this.w = w;
            w.write(new byte[] { 0x1F, (byte) 0x8B, 8, 0, 0, 0, 0, 0, 0, (byte) 0xFF });
        }

        @Override public long write(long pos, final byte[] b, int n) throws IOException {
            List<Future<byte[]>> l = new ArrayList<Future<byte[]>>();
            for (int o = 0; o < n; o += PIECE) {
                final int off = o, k = Math.min(PIECE, n - o);
                l.add(pool.submit(new Callable<byte[]>() {
                    @Override public byte[] call() {
                        Deflater z = new Deflater(Deflater.DEFAULT_COMPRESSION, true);
                        z.setInput(b, off, k);
                        ByteArrayOutputStream out = new ByteArrayOutputStream(k / 2 + 64);
                        byte[] t = new byte[1 << 15];
                        // Each piece ends on a whole byte, so that they can be put end to end.
                        for (int x; (x = z.deflate(t, 0, t.length, Deflater.SYNC_FLUSH)) > 0;) {
                            out.write(t, 0, x);
                            if (x < t.length) break;
                        }
                        z.end();
                        return out.toByteArray();
                    }
                }));
            }
            crc.update(b, 0, n);
            total += n;
            for (Future<byte[]> f : l) w.write(Ordered.get(f));
            return n;
        }

        @Override public void finish(byte[] md5) throws IOException {
            byte[] e = { 3, 0, 0, 0, 0, 0, 0, 0, 0, 0 };
            Bin.p32(e, 2, crc.getValue());
            Bin.p32(e, 6, total & 0xFFFFFFFFL);
            w.write(e);
            pool.shutdown();
        }

        @Override public void abort() { pool.shutdownNow(); }
    }

    /** Reads a compressed image from start to end, to check what was just written without unpacking it on the disk. */
    static final class GzCheck extends DiskImage {
        private final java.io.InputStream in;
        private final long size;
        private long at;

        GzCheck(File f, long size) throws IOException {
            in = new java.util.zip.GZIPInputStream(new java.io.FileInputStream(f), 1 << 16);
            this.size = size;
        }

        @Override public long size() { return size; }

        @Override public String description() { return "gzip"; }

        @Override public void read(long pos, byte[] b, int off, int len) throws IOException {
            if (pos != at) throw new IOException("sequential");
            for (int k; len > 0; off += k, len -= k, at += k) if ((k = in.read(b, off, len)) < 0) throw new java.io.EOFException();
            // The sum of the whole is only compared once its end has been asked for.
            if (at == size && in.read() >= 0) throw new IOException("longer");
        }

        @Override public void close() throws IOException { in.close(); }
    }

    // ---------------------------------------------------------------- pieces

    /** A raw image in files of just under 4 GB, disk.001, disk.002... : the largest a FAT32 drive accepts. */
    static final class Pieces implements Imager.Sink {
        static long piece = (4L << 30) - (1 << 20);
        private final File first;
        private final long size;
        private final List<File> files = new ArrayList<File>();
        private RandomAccessFile w;
        private int now;
        private long written;

        Pieces(RandomAccessFile w, File out, long size) throws IOException {
            free(new File(out.getPath().substring(0, out.getPath().length() - 3) + "002"));
            this.w = w;
            this.size = size;
            first = out;
            files.add(out);
        }

        private void go(int part) throws IOException {
            while (now < part) {
                w.setLength(piece);
                written += piece;
                if (now > 0) w.close();
                now++;
                String s = first.getPath();
                File f = new File(s.substring(0, s.length() - 3) + String.format("%03d", now + 1));
                files.add(f);
                w = new RandomAccessFile(f, "rw");
                w.setLength(0);
            }
        }

        @Override public long write(long pos, byte[] b, int n) throws IOException {
            long stored = 0;
            for (int o = 0; o < n; o += 65536) {
                int k = Math.min(65536, n - o);
                if (Imager.zero(b, o, k)) continue;
                // Pieces are a whole number of blocks long: a block never straddles two of them.
                go((int) ((pos + o) / piece));
                w.seek((pos + o) % piece);
                w.write(b, o, k);
                stored += k;
            }
            return stored;
        }

        @Override public void finish(byte[] md5) throws IOException {
            go((int) ((size - 1) / piece));
            w.setLength(size - now * piece);
            written += w.length();
            if (now > 0) w.close();
        }

        @Override public long fileBytes() { return written; }

        @Override public List<File> files() { return files; }

        @Override public void abort() {
            try {
                w.close();
            } catch (IOException e) {
                // the files are deleted next
            }
        }
    }
}
